// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.database

import ai.openvibe.android.core.time.MonotonicClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * File-before-row retention pruner (Section 8.1 & M03):
 * 1. `agent_turn_ledger` + `<filesDir>/snapshots/<projectUuid>/`: keeps newest 200 terminal
 *    (`COMPLETED` / `HALTED_BY_USER`) turns within 30 days per project. Active/paused/frozen/unrecovered
 *    turns are never pruned. Deletes disk files BEFORE deleting Room rows.
 * 2. `crash_forensics_log`: keeps newest 500 incidents within 90 days.
 * 3. `workspace_conflicts`: keeps newest 20 resolved conflict backups per file within 30 days
 *    (unresolved `resolved == 0` rows are never pruned). Deletes backup file BEFORE deleting Room row.
 * 4. `<filesDir>/rootfs/root/.local/share/opencode/{tool-output,log}/` and
 *    `<filesDir>/runtime/guest_home/.local/share/opencode/{tool-output,log}/`: deletes entries older than 14 days.
 */
class StorageRetentionPruner(
    private val database: OpenVibeCoreDatabase,
    private val filesDir: File,
    private val clock: MonotonicClock,
    private val onBeforeRowDelete: (String) -> Unit = {},
) {
    data class PruneSummary(
        val prunedTurns: Int = 0,
        val prunedConflicts: Int = 0,
        val prunedCrashIncidents: Int = 0,
        val prunedOpenCodeFiles: Int = 0,
    )

    suspend fun pruneAll(): PruneSummary = withContext(Dispatchers.IO) {
        val nowMs = clock.currentTimeMillis()
        val turns = pruneTerminalTurns(nowMs)
        val conflicts = pruneResolvedConflicts(nowMs)
        val crashes = pruneCrashForensics(nowMs)
        val openCodeFiles = pruneOldOpenCodeData(nowMs)
        PruneSummary(
            prunedTurns = turns,
            prunedConflicts = conflicts,
            prunedCrashIncidents = crashes,
            prunedOpenCodeFiles = openCodeFiles,
        )
    }

    private suspend fun pruneTerminalTurns(nowMs: Long): Int {
        val dao = database.agentTurnLedgerDao()
        val cutoffMs = nowMs - TURN_RETENTION_MS
        val grouped = dao.listTerminalTurnsOrdered().groupBy { it.projectUuid }
        val toDeleteByProject = mutableMapOf<String, MutableList<AgentTurnLedgerEntity>>()
        for ((projectUuid, turns) in grouped) {
            turns.forEachIndexed { index, turn ->
                val ts = turn.completedAtEpochMs ?: turn.startedAtEpochMs
                if (index >= MAX_TURNS_PER_PROJECT || ts < cutoffMs) {
                    toDeleteByProject.getOrPut(projectUuid) { mutableListOf() }.add(turn)
                }
            }
        }
        val safelyDeletedTurnUuids = mutableListOf<String>()
        for ((projectUuid, toDelete) in toDeleteByProject) {
            val deletingIds = toDelete.map { it.turnUuid }.toSet()
            val retainedTurns = dao.listForProject(projectUuid).filter { it.turnUuid !in deletingIds }
            val retainedWalPaths = retainedTurns
                .mapNotNull { it.walFilePath.takeIf(String::isNotBlank)?.let(::canonicalOrNull) }
                .toSet()
            val retainedSnapshotPaths = retainedTurns
                .mapNotNull { it.frozenSnapshotPath?.takeIf(String::isNotBlank)?.let(::canonicalOrNull) }
                .toSet()

            for (turn in toDelete) {
                var allFilesGone = true
                if (turn.walFilePath.isNotBlank()) {
                    val wal = File(turn.walFilePath)
                    val walCanon = canonicalOrNull(turn.walFilePath)
                    if (walCanon != null && walCanon !in retainedWalPaths && wal.exists() && !wal.delete()) {
                        allFilesGone = false
                    }
                }
                val snapPath = turn.frozenSnapshotPath
                if (!snapPath.isNullOrBlank()) {
                    val snap = File(snapPath)
                    val snapCanon = canonicalOrNull(snapPath)
                    if (snapCanon != null && snapCanon !in retainedSnapshotPaths && snap.exists() && !snap.delete()) {
                        allFilesGone = false
                    }
                }
                val turnUndoDir = File(filesDir, "snapshots/${turn.projectUuid}/undo_staging/${turn.turnUuid}")
                if (turnUndoDir.exists() && !turnUndoDir.deleteRecursively()) allFilesGone = false
                if (allFilesGone) {
                    onBeforeRowDelete("turn:${turn.turnUuid}")
                    safelyDeletedTurnUuids.add(turn.turnUuid)
                }
            }
        }
        if (safelyDeletedTurnUuids.isNotEmpty()) {
            safelyDeletedTurnUuids.chunked(SQLITE_BIND_BATCH).forEach { batch ->
                dao.deleteByUuids(batch)
            }
        }
        return safelyDeletedTurnUuids.size
    }

    private suspend fun pruneResolvedConflicts(nowMs: Long): Int {
        val dao = database.workspaceConflictAndLockDao()
        val cutoffMs = nowMs - CONFLICT_RETENTION_MS
        val grouped = dao.listAllResolvedConflictsOrdered()
            .groupBy { it.projectUuid to it.relativePath }
        val toDelete = mutableListOf<WorkspaceConflictEntity>()
        for ((_, conflicts) in grouped) {
            conflicts.forEachIndexed { index, conflict ->
                if (index >= MAX_RESOLVED_CONFLICTS_PER_FILE || conflict.detectedAtEpochMs < cutoffMs) {
                    toDelete.add(conflict)
                }
            }
        }
        val safelyDeletedIds = mutableListOf<Long>()
        for (conflict in toDelete) {
            val projectRoot = File(filesDir, "workspace/${conflict.projectUuid}")
            val backupFile = File(projectRoot, conflict.conflictBackupRelativePath)
            val rootPrefix = runCatching { projectRoot.canonicalPath + File.separator }.getOrNull()
            val backupCanon = runCatching { backupFile.canonicalPath }.getOrNull()
            val contained = rootPrefix != null && backupCanon != null && backupCanon.startsWith(rootPrefix)
            if (!contained || !backupFile.exists() || backupFile.delete()) {
                onBeforeRowDelete("conflict:${conflict.conflictId}")
                safelyDeletedIds.add(conflict.conflictId)
            }
        }
        if (safelyDeletedIds.isNotEmpty()) {
            safelyDeletedIds.chunked(SQLITE_BIND_BATCH).forEach { batch ->
                dao.deleteConflictsByIds(batch)
            }
        }
        return safelyDeletedIds.size
    }

    private suspend fun pruneCrashForensics(nowMs: Long): Int {
        val dao = database.crashForensicsDao()
        val cutoffMs = nowMs - CRASH_RETENTION_MS
        val all = dao.listAllOrdered()
        val toDeleteIds = all.mapIndexedNotNull { index, incident ->
            if (index >= MAX_CRASH_INCIDENTS || incident.occurredAtEpochMs < cutoffMs) incident.incidentId else null
        }
        if (toDeleteIds.isNotEmpty()) {
            toDeleteIds.chunked(SQLITE_BIND_BATCH).forEach { batch ->
                dao.deleteByIds(batch)
            }
        }
        return toDeleteIds.size
    }

    private fun pruneOldOpenCodeData(nowMs: Long): Int {
        val cutoffMs = nowMs - OPENCODE_LOG_RETENTION_MS
        var count = 0
        val homeRoots = listOf(
            "rootfs/root/.local/share/opencode",
            "runtime/guest_home/.local/share/opencode",
        )
        for (homeRoot in homeRoots) {
            for (subDirName in listOf("tool-output", "log")) {
                val dir = File(filesDir, "$homeRoot/$subDirName")
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { child ->
                    if (java.nio.file.Files.isSymbolicLink(child.toPath())) return@forEach
                    if (child.lastModified() in 1 until cutoffMs) {
                        if (if (child.isDirectory) child.deleteRecursively() else child.delete()) {
                            count++
                        }
                    }
                }
            }
        }
        return count
    }

    private fun canonicalOrNull(path: String): String? =
        runCatching { File(path).canonicalPath }.getOrNull()

    companion object {
        const val MAX_TURNS_PER_PROJECT = 200
        const val TURN_RETENTION_DAYS = 30L
        const val TURN_RETENTION_MS = TURN_RETENTION_DAYS * 86_400_000L

        const val MAX_CRASH_INCIDENTS = 500
        const val CRASH_RETENTION_DAYS = 90L
        const val CRASH_RETENTION_MS = CRASH_RETENTION_DAYS * 86_400_000L

        const val MAX_RESOLVED_CONFLICTS_PER_FILE = 20
        const val CONFLICT_RETENTION_DAYS = 30L
        const val CONFLICT_RETENTION_MS = CONFLICT_RETENTION_DAYS * 86_400_000L

        const val OPENCODE_LOG_RETENTION_DAYS = 14L
        const val OPENCODE_LOG_RETENTION_MS = OPENCODE_LOG_RETENTION_DAYS * 86_400_000L

        private const val SQLITE_BIND_BATCH = 500
    }
}
