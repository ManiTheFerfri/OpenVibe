// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.lock

import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

enum class PauseReconcileChoice {
    REQUIRE_DECISION,
    APPLY_MANUAL_EDITS,
    REVERT_TO_PRE_PAUSE,
}

data class PauseDiffReport(
    val modifiedPaths: List<String>,
    val addedPaths: List<String>,
    val deletedPaths: List<String>,
) {
    val hasChanges: Boolean
        get() = modifiedPaths.isNotEmpty() || addedPaths.isNotEmpty() || deletedPaths.isNotEmpty()

    val allChangedPaths: List<String>
        get() = (modifiedPaths + addedPaths + deletedPaths).distinct().sorted()
}

class PauseEditDivergentConflictException(
    val report: PauseDiffReport,
) : IllegalStateException(
    "Workspace modified manually while paused (${report.allChangedPaths.size} paths: ${report.allChangedPaths.take(5).joinToString()})",
)

@Serializable
data class PrePauseMerkleSnapshot(
    val projectUuid: String,
    val turnUuid: String,
    val fileSha256ByRelPath: Map<String, String>,
)

/**
 * Computes pre-pause workspace SHA-256 baselines, stores recoverable backups for `Pause & Edit`,
 * and reconciles user edits vs. parked agent state upon resume (`TC-36`, Section 2.7).
 */
class PauseAndEditReconciler(
    private val filesDir: File,
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    fun workspaceProjectDir(projectUuid: String): File =
        File(File(filesDir, "workspace"), projectUuid)

    fun snapshotFile(projectUuid: String): File =
        File(File(File(filesDir, "snapshots"), projectUuid), SNAPSHOT_FILENAME)

    private fun backupDir(projectUuid: String): File =
        File(File(File(filesDir, "snapshots"), projectUuid), BACKUP_DIR_NAME)

    fun capturePrePauseBaseline(
        projectUuid: String,
        turnUuid: String,
    ): File {
        val projectDir = workspaceProjectDir(projectUuid).apply { mkdirs() }
        val hashes = computeWorkspaceHashes(projectDir)
        val snap = PrePauseMerkleSnapshot(
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            fileSha256ByRelPath = hashes,
        )
        val snapFile = snapshotFile(projectUuid)
        AtomicFilePersistence.writeBytesBlocking(
            snapFile,
            json.encodeToString(PrePauseMerkleSnapshot.serializer(), snap).toByteArray(Charsets.UTF_8),
        )

        // Stage compact byte backups for files <= 4 MiB so REVERT_TO_PRE_PAUSE can restore losslessly
        val bDir = backupDir(projectUuid).apply {
            deleteRecursively()
            mkdirs()
        }
        for (rel in hashes.keys) {
            val src = File(projectDir, rel)
            if (src.isFile && src.length() <= MAX_REVERT_BACKUP_BYTES) {
                val dst = File(bDir, rel)
                dst.parentFile?.mkdirs()
                AtomicFilePersistence.writeBytesBlocking(dst, src.readBytes())
            }
        }
        return snapFile
    }

    fun inspectChangesSincePause(projectUuid: String): PauseDiffReport {
        val snapFile = snapshotFile(projectUuid)
        if (!snapFile.isFile) {
            return PauseDiffReport(emptyList(), emptyList(), emptyList())
        }
        val baseline = json.decodeFromString(PrePauseMerkleSnapshot.serializer(), snapFile.readText())
        val current = computeWorkspaceHashes(workspaceProjectDir(projectUuid))

        val modified = mutableListOf<String>()
        val added = mutableListOf<String>()
        val deleted = mutableListOf<String>()

        for ((rel, oldHash) in baseline.fileSha256ByRelPath) {
            val curHash = current[rel]
            if (curHash == null) {
                deleted.add(rel)
            } else if (curHash != oldHash) {
                modified.add(rel)
            }
        }
        for (rel in current.keys) {
            if (rel !in baseline.fileSha256ByRelPath) {
                added.add(rel)
            }
        }
        return PauseDiffReport(
            modifiedPaths = modified.sorted(),
            addedPaths = added.sorted(),
            deletedPaths = deleted.sorted(),
        )
    }

    fun reconcileOnResume(
        projectUuid: String,
        choice: PauseReconcileChoice,
    ): PauseDiffReport {
        val report = inspectChangesSincePause(projectUuid)
        if (!report.hasChanges) {
            clearSnapshot(projectUuid)
            return report
        }
        return when (choice) {
            PauseReconcileChoice.REQUIRE_DECISION -> {
                throw PauseEditDivergentConflictException(report)
            }
            PauseReconcileChoice.APPLY_MANUAL_EDITS -> {
                clearSnapshot(projectUuid)
                report
            }
            PauseReconcileChoice.REVERT_TO_PRE_PAUSE -> {
                val projectDir = workspaceProjectDir(projectUuid)
                val canonProjectPrefix = projectDir.canonicalPath + File.separator
                val bDir = backupDir(projectUuid)
                for (added in report.addedPaths) {
                    val target = File(projectDir, added)
                    val targetCanon = runCatching { target.canonicalPath }.getOrNull() ?: continue
                    if (targetCanon.startsWith(canonProjectPrefix)) {
                        target.delete()
                    }
                }
                for (rel in report.modifiedPaths + report.deletedPaths) {
                    val target = File(projectDir, rel)
                    val targetCanon = runCatching { target.canonicalPath }.getOrNull() ?: continue
                    val backup = File(bDir, rel)
                    if (targetCanon.startsWith(canonProjectPrefix) && backup.isFile) {
                        AtomicFilePersistence.writeBytesBlocking(target, backup.readBytes())
                    }
                }
                clearSnapshot(projectUuid)
                report
            }
        }
    }

    fun clearSnapshot(projectUuid: String) {
        snapshotFile(projectUuid).delete()
        backupDir(projectUuid).deleteRecursively()
    }

    fun computeWorkspaceHashes(projectDir: File): Map<String, String> {
        if (!projectDir.isDirectory) return emptyMap()
        val canonRoot = projectDir.canonicalPath
        val out = sortedMapOf<String, String>()
        walkDeterministic(projectDir, canonRoot, "", out)
        return out
    }

    private fun walkDeterministic(
        dir: File,
        canonRoot: String,
        relPrefix: String,
        out: MutableMap<String, String>,
    ) {
        val children = dir.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            val name = child.name
            if (name in SKIPPED_DIRS && child.isDirectory) continue
            if (name.startsWith(".openvibe-tmp-")) continue
            val canon = runCatching { child.canonicalPath }.getOrNull() ?: continue
            if (!canon.startsWith(canonRoot + File.separator) && canon != canonRoot) continue

            val rel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
            if (child.isDirectory) {
                walkDeterministic(child, canonRoot, rel, out)
            } else if (child.isFile) {
                out[rel] = sha256Hex(child)
            }
        }
    }

    companion object {
        const val SNAPSHOT_FILENAME = "pre_pause_merkle.snapshot"
        const val BACKUP_DIR_NAME = "pre_pause_backups"
        private const val MAX_REVERT_BACKUP_BYTES = 4L * 1024L * 1024L
        private val SKIPPED_DIRS = setOf(".git", "node_modules", ".gradle", "build")
        private val json = Json { ignoreUnknownKeys = true }

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
