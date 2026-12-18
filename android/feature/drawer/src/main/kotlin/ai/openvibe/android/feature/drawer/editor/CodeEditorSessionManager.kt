// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.drawer.editor

import ai.openvibe.android.ui.state.UiHarnessConstants
import ai.openvibe.android.workspace.lock.DirtyTabBufferWrite
import ai.openvibe.android.workspace.lock.DirtyTabFlushSource
import ai.openvibe.android.workspace.lock.EditorBufferPreTurnGate
import ai.openvibe.android.workspace.lock.ManualWorkspaceFileWriter
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import androidx.compose.runtime.Immutable
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

@Immutable
data class OpenCodeTabState(
    val projectUuid: String,
    val relativePath: String,
    val content: String,
    val savedDiskContent: String,
    val initialLine: Int = 0,
    val lastAccessedSeq: Long = 0L,
    val isDirty: Boolean = content != savedDiskContent,
    val fontSizeSp: Float = UiHarnessConstants.EDITOR_DEFAULT_FONT_SP,
)

/**
 * Lock-gated 8-tab clean-LRU code editor session manager (`§4.4`, `§4.7`, `M19`):
 * - Caps open tabs at `MAX_OPEN_TABS = 8`. Opening a 9th tab evicts the oldest clean tab
 *   (`isDirty == false`), or refuses with a non-destructive notice when all 8 tabs are dirty.
 * - Rejects binary files (`NUL` byte inside first `8,192 B`) and files `> 2 MiB`.
 * - Persists edits strictly through [ManualWorkspaceFileWriter] and [WorkspaceLockCoordinator].
 * - Implements [DirtyTabFlushSource] for [EditorBufferPreTurnGate] (`500 ms` pre-turn flush).
 */
class CodeEditorSessionManager(
    private val filesDir: File,
    private val lockCoordinator: WorkspaceLockCoordinator,
    private val fileWriter: ManualWorkspaceFileWriter = ManualWorkspaceFileWriter(filesDir, lockCoordinator),
    private val preTurnGate: EditorBufferPreTurnGate = EditorBufferPreTurnGate(flushSource = DirtyTabFlushSource { emptyList() }),
) : DirtyTabFlushSource {

    private val lock = Any()
    private val accessClock = AtomicLong(1L)
    private val tabsByPath = LinkedHashMap<String, OpenCodeTabState>()

    private val _openTabs = MutableStateFlow<List<OpenCodeTabState>>(emptyList())
    val openTabs: StateFlow<List<OpenCodeTabState>> = _openTabs.asStateFlow()

    private val _activeTabPath = MutableStateFlow<String?>(null)
    val activeTabPath: StateFlow<String?> = _activeTabPath.asStateFlow()

    private val _tabCapErrorNotice = MutableStateFlow<String?>(null)
    val tabCapErrorNotice: StateFlow<String?> = _tabCapErrorNotice.asStateFlow()

    fun dismissNotice() {
        _tabCapErrorNotice.value = null
    }

    /**
     * Exact §4.7 contract: opens [relativePath] inside [projectUuid] or focuses it if already open.
     * Evicts oldest clean LRU tab when `size == 8`; refuses if all 8 tabs have unsaved dirty edits.
     */
    suspend fun openOrFocusTab(
        projectUuid: String,
        relativePath: String,
        initialLine: Int = 0,
    ): Result<OpenCodeTabState> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedRel = relativePath.trim().replace('\\', '/').trimStart('/').trimEnd('/')
            val segments = normalizedRel.split('/')
            require(
                normalizedRel.isNotBlank() &&
                    !normalizedRel.contains('\u0000') &&
                    segments.none { it.isEmpty() || it == "." || it == ".." },
            ) {
                "Invalid workspace relative path: '$relativePath'"
            }

            synchronized(lock) {
                val existing = tabsByPath[normalizedRel]
                if (existing != null && existing.projectUuid == projectUuid) {
                    val focused = existing.copy(
                        initialLine = if (initialLine > 0) initialLine else existing.initialLine,
                        lastAccessedSeq = accessClock.getAndIncrement(),
                    )
                    tabsByPath[normalizedRel] = focused
                    _activeTabPath.value = normalizedRel
                    _tabCapErrorNotice.value = null
                    publishLocked()
                    return@runCatching focused
                }
            }

            val workspaceRoot = File(File(filesDir, "workspace"), projectUuid).canonicalFile
            var cursor = workspaceRoot
            for (segment in segments) {
                cursor = File(cursor, segment)
                if (Files.isSymbolicLink(cursor.toPath())) {
                    throw SecurityException("Symlink blocked in code editor: $normalizedRel")
                }
            }
            val targetFile = cursor
            require(targetFile.exists() && targetFile.isFile) {
                "File does not exist in project workspace: $normalizedRel"
            }
            val canonRoot = workspaceRoot.canonicalPath
            val canonFile = targetFile.canonicalPath
            if (!canonFile.startsWith(canonRoot + File.separator)) {
                throw SecurityException("Path escape blocked: $normalizedRel")
            }

            val fileLength = targetFile.length()
            if (fileLength > UiHarnessConstants.MAX_EDITABLE_FILE_SIZE_BYTES) {
                throw IllegalStateException(
                    "File '$normalizedRel' ($fileLength B) exceeds ${UiHarnessConstants.MAX_EDITABLE_FILE_SIZE_BYTES} B editable limit",
                )
            }

            val headerLen = minOf(fileLength, UiHarnessConstants.BINARY_SNIFF_HEADER_BYTES.toLong()).toInt()
            if (headerLen > 0) {
                val sniff = ByteArray(headerLen)
                FileInputStream(targetFile).use { fis ->
                    val read = fis.read(sniff)
                    for (i in 0 until read.coerceAtLeast(0)) {
                        if (sniff[i] == 0.toByte()) {
                            throw IllegalStateException("Binary file '$normalizedRel' cannot be opened in manual text editor")
                        }
                    }
                }
            }

            val text = targetFile.readText(StandardCharsets.UTF_8)

            synchronized(lock) {
                if (tabsByPath.size >= UiHarnessConstants.MAX_OPEN_TABS && !tabsByPath.containsKey(normalizedRel)) {
                    val evictCandidate = tabsByPath.values
                        .filter { !it.isDirty }
                        .minByOrNull { it.lastAccessedSeq }
                    if (evictCandidate == null) {
                        val msg = "All ${UiHarnessConstants.MAX_OPEN_TABS} open tabs have unsaved changes. Save or close a tab before opening '$normalizedRel'."
                        _tabCapErrorNotice.value = msg
                        throw IllegalStateException(msg)
                    }
                    tabsByPath.remove(evictCandidate.relativePath)
                }

                val tab = OpenCodeTabState(
                    projectUuid = projectUuid,
                    relativePath = normalizedRel,
                    content = text,
                    savedDiskContent = text,
                    initialLine = initialLine,
                    lastAccessedSeq = accessClock.getAndIncrement(),
                    isDirty = false,
                )
                tabsByPath[normalizedRel] = tab
                _activeTabPath.value = normalizedRel
                _tabCapErrorNotice.value = null
                publishLocked()
                tab
            }
        }
    }

    fun updateTabContent(relativePath: String, newContent: String) {
        synchronized(lock) {
            val current = tabsByPath[relativePath] ?: return
            if (!lockCoordinator.isManualEditPermitted) return
            tabsByPath[relativePath] = current.copy(
                content = newContent,
                isDirty = newContent != current.savedDiskContent,
                lastAccessedSeq = accessClock.getAndIncrement(),
            )
            publishLocked()
        }
    }

    fun updateFontSize(relativePath: String, fontSizeSp: Float) {
        synchronized(lock) {
            val current = tabsByPath[relativePath] ?: return
            val clamped = fontSizeSp.coerceIn(
                UiHarnessConstants.EDITOR_FONT_RANGE_SP.start,
                UiHarnessConstants.EDITOR_FONT_RANGE_SP.endInclusive,
            )
            tabsByPath[relativePath] = current.copy(fontSizeSp = clamped)
            publishLocked()
        }
    }

    fun saveTab(relativePath: String): Result<File> = runCatching {
        val snapshot = synchronized(lock) {
            tabsByPath[relativePath]
                ?: throw IllegalArgumentException("Tab '$relativePath' is not open")
        }
        val written = fileWriter.writeFile(
            projectUuid = snapshot.projectUuid,
            relativePath = snapshot.relativePath,
            content = snapshot.content.toByteArray(StandardCharsets.UTF_8),
        )
        synchronized(lock) {
            tabsByPath[relativePath]?.let { latest ->
                tabsByPath[relativePath] = latest.copy(
                    savedDiskContent = snapshot.content,
                    isDirty = latest.content != snapshot.content,
                )
                publishLocked()
            }
        }
        written
    }

    fun closeTab(relativePath: String) {
        synchronized(lock) {
            tabsByPath.remove(relativePath)
            if (_activeTabPath.value == relativePath) {
                _activeTabPath.value = tabsByPath.values.maxByOrNull { it.lastAccessedSeq }?.relativePath
            }
            publishLocked()
        }
    }

    /** Exact §4.7 contract: flushes all open dirty buffers within [deadlineMs]. */
    fun flushAllDirtyTabsWithinDeadline(
        deadlineMs: Long = EditorBufferPreTurnGate.PRE_TURN_FLUSH_DEADLINE_MS,
    ): Result<Int> {
        val writes = synchronized(lock) {
            tabsByPath.values
                .filter { it.isDirty }
                .map { tab -> toDirtyWrite(tab) }
        }
        return preTurnGate.flushAllDirtyTabsWithinDeadline(writes, deadlineMs)
    }

    override fun dirtyTabsForProject(projectUuid: String): List<DirtyTabBufferWrite> = synchronized(lock) {
        tabsByPath.values
            .filter { it.projectUuid == projectUuid && it.isDirty }
            .map { tab -> toDirtyWrite(tab) }
    }

    private fun toDirtyWrite(tab: OpenCodeTabState): DirtyTabBufferWrite = DirtyTabBufferWrite(
        relativePath = tab.relativePath,
        writer = {
            saveTab(tab.relativePath).getOrThrow()
        },
    )

    private fun publishLocked() {
        _openTabs.value = tabsByPath.values.toList()
    }
}
