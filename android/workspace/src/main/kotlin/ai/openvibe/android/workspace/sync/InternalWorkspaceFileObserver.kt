// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import android.os.FileObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Recursive `FileObserver(File, Int)` manager enforcing `MAX_ACTIVE_INOTIFY_DIRS = 2,048`,
 * `350 ms` trailing event coalescing, heavy-directory filtering, and degraded `Files.walkFileTree`
 * stat reconciliation after `> 2,048` directories or `shell` tool calls (Section 2.8.2).
 */
class InternalWorkspaceFileObserver(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val maxWatchDirs: Int = MAX_ACTIVE_INOTIFY_DIRS,
    private val coalesceWindowMs: Long = EVENT_COALESCE_WINDOW_MS,
    private val onCoalescedChanges: suspend (Set<String>) -> Unit = {},
) {
    private val watchesByDir = ConcurrentHashMap<File, FileObserver>()
    private val debounceLock = Any()
    private val pendingRelPaths = Collections.synchronizedSet(LinkedHashSet<String>())
    private var coalesceJob: Job? = null
    @Volatile
    private var isStopped = false

    private val _degradedWalkRequired = AtomicBoolean(false)
    val degradedWalkRequired: Boolean
        get() = _degradedWalkRequired.get()

    val activeWatchDescriptorCount: Int
        get() = watchesByDir.size

    fun startWatching(workspaceRoot: File, gitignoreBuildDistPatterns: Set<String> = emptySet()) {
        stopWatching()
        isStopped = false
        _degradedWalkRequired.set(false)
        if (!workspaceRoot.isDirectory) return
        val canonRoot = workspaceRoot.canonicalPath
        registerRecursive(workspaceRoot, canonRoot, "", gitignoreBuildDistPatterns)
    }

    fun stopWatching() {
        isStopped = true
        synchronized(debounceLock) {
            coalesceJob?.cancel()
            coalesceJob = null
            pendingRelPaths.clear()
        }
        val snapshot = watchesByDir.values.toList()
        watchesByDir.clear()
        for (obs in snapshot) {
            runCatching { obs.stopWatching() }
        }
    }

    /** Called by test harnesses or live `FileObserver.onEvent` to push coalesced events cleanly. */
    fun notifyPathEvent(relativePath: String) {
        if (isStopped) return
        val cleaned = relativePath.trim('/').replace('\\', '/')
        if (cleaned.isEmpty()) return
        val fileName = cleaned.substringAfterLast('/')
        if (HeavyDependencyPolicyController.isAlwaysInternalEphemeral(cleaned, fileName)) return
        if (HeavyDependencyPolicyController.isHeavyDirectoryOrChild(cleaned, setOf("dist", "build"))) return

        synchronized(debounceLock) {
            if (isStopped) return
            pendingRelPaths.add(cleaned)
            coalesceJob?.cancel()
            coalesceJob = scope.launch(Dispatchers.IO) {
                delay(coalesceWindowMs)
                val drained = synchronized(debounceLock) {
                    if (isStopped) {
                        pendingRelPaths.clear()
                        emptySet()
                    } else {
                        val copy = LinkedHashSet(pendingRelPaths)
                        pendingRelPaths.clear()
                        copy
                    }
                }
                if (drained.isNotEmpty()) {
                    onCoalescedChanges(drained)
                }
            }
        }
    }

    private fun registerRecursive(
        dir: File,
        canonRoot: String,
        relPrefix: String,
        gitignoreBuildDistPatterns: Set<String>,
    ) {
        if (watchesByDir.size >= maxWatchDirs) {
            _degradedWalkRequired.set(true)
            return
        }
        val observer = object : FileObserver(dir, OBSERVER_MASK) {
            override fun onEvent(event: Int, path: String?) {
                val rel = when {
                    path.isNullOrEmpty() -> relPrefix
                    relPrefix.isEmpty() -> path
                    else -> "$relPrefix/$path"
                }
                if (rel.isNotEmpty()) {
                    notifyPathEvent(rel)
                }
            }
        }
        watchesByDir[dir] = observer
        observer.startWatching()

        val children = dir.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            if (!child.isDirectory || Files.isSymbolicLink(child.toPath())) continue
            val canon = runCatching { child.canonicalPath }.getOrNull() ?: continue
            if (!canon.startsWith(canonRoot + File.separator)) continue
            val nextRel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
            if (HeavyDependencyPolicyController.isExcludedDirectory(nextRel, child.name, gitignoreBuildDistPatterns)) {
                continue
            }
            registerRecursive(child, canonRoot, nextRel, gitignoreBuildDistPatterns)
        }
    }

    /**
     * Fallback `(size, mtime)` stat walk triggered when directory count exceeds `2,048` OR after
     * any `shell` tool call (Section 2.8.2).
     */
    fun performDegradedPostTurnStatWalk(
        workspaceRoot: File,
        baselineEntries: List<SyncMerkleJournalEntity>,
        gitignoreBuildDistPatterns: Set<String> = emptySet(),
    ): Set<String> {
        if (!workspaceRoot.isDirectory) return emptySet()
        val baselineByRel = baselineEntries.associateBy { it.relativePath }
        val changed = LinkedHashSet<String>()
        val seen = HashSet<String>()
        val rootPath = workspaceRoot.toPath()

        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == rootPath) return FileVisitResult.CONTINUE
                    val rel = rootPath.relativize(dir).toString().replace(File.separatorChar, '/')
                    val name = dir.fileName.toString()
                    if (name == ".git" || HeavyDependencyPolicyController.isExcludedDirectory(rel, name, gitignoreBuildDistPatterns)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val rel = rootPath.relativize(file).toString().replace(File.separatorChar, '/')
                    val name = file.fileName.toString()
                    if (HeavyDependencyPolicyController.isAlwaysInternalEphemeral(rel, name)) {
                        return FileVisitResult.CONTINUE
                    }
                    seen.add(rel)
                    val base = baselineByRel[rel]
                    val size = attrs.size()
                    val mtime = attrs.lastModifiedTime().toMillis()
                    if (base == null ||
                        size != base.internalSizeBytes ||
                        abs(mtime - base.internalMtimeEpochMs) > SafContentChangeTracker.INTERNAL_MTIME_TOLERANCE_MS
                    ) {
                        changed.add(rel)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        for (rel in baselineByRel.keys) {
            if (rel !in seen && !HeavyDependencyPolicyController.isHeavyDirectoryOrChild(rel, gitignoreBuildDistPatterns)) {
                changed.add(rel)
            }
        }
        return changed
    }

    companion object {
        const val MAX_ACTIVE_INOTIFY_DIRS = 2_048
        const val EVENT_COALESCE_WINDOW_MS = 350L
        const val OBSERVER_MASK: Int =
            FileObserver.CREATE or
                FileObserver.CLOSE_WRITE or
                FileObserver.DELETE or
                FileObserver.DELETE_SELF or
                FileObserver.MOVED_FROM or
                FileObserver.MOVED_TO or
                FileObserver.ATTRIB
    }
}
