// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface WorkspaceProjectDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(project: WorkspaceProjectEntity)

    @Query("SELECT * FROM workspace_projects ORDER BY last_opened_epoch_ms DESC")
    fun observeAll(): Flow<List<WorkspaceProjectEntity>>

    @Query("SELECT * FROM workspace_projects ORDER BY last_opened_epoch_ms DESC")
    suspend fun listAll(): List<WorkspaceProjectEntity>

    @Query("SELECT * FROM workspace_projects WHERE project_uuid = :projectUuid")
    suspend fun getByUuid(projectUuid: String): WorkspaceProjectEntity?

    @Query("SELECT * FROM workspace_projects WHERE saf_tree_uri = :safTreeUri")
    suspend fun getBySafTreeUri(safTreeUri: String): WorkspaceProjectEntity?

    @Query("UPDATE workspace_projects SET sync_heavy_dependencies = :enabled WHERE project_uuid = :projectUuid")
    suspend fun setSyncHeavyDependencies(projectUuid: String, enabled: Int)

    @Query("UPDATE workspace_projects SET cached_opencode_session_id = :sessionId WHERE project_uuid = :projectUuid")
    suspend fun setCachedSessionId(projectUuid: String, sessionId: String?)

    @Query("DELETE FROM workspace_projects WHERE project_uuid = :projectUuid")
    suspend fun deleteByUuid(projectUuid: String)
}

@Dao
interface SyncJournalAndCacheDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertJournalEntries(entries: List<SyncMerkleJournalEntity>)

    @Query("SELECT * FROM sync_merkle_journal WHERE project_uuid = :projectUuid")
    suspend fun listJournalForProject(projectUuid: String): List<SyncMerkleJournalEntity>

    @Query("SELECT * FROM sync_merkle_journal WHERE project_uuid = :projectUuid AND relative_path = :relativePath")
    suspend fun getJournalEntry(projectUuid: String, relativePath: String): SyncMerkleJournalEntity?

    @Query("DELETE FROM sync_merkle_journal WHERE project_uuid = :projectUuid AND relative_path = :relativePath")
    suspend fun deleteJournalEntry(projectUuid: String, relativePath: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDirCache(entry: SafDirectoryIdCacheEntity)

    @Query("SELECT * FROM saf_directory_id_cache WHERE project_uuid = :projectUuid AND relative_dir_path = :relativeDirPath")
    suspend fun getDirCache(projectUuid: String, relativeDirPath: String): SafDirectoryIdCacheEntity?

    @Query("DELETE FROM saf_directory_id_cache WHERE project_uuid = :projectUuid")
    suspend fun clearDirCacheForProject(projectUuid: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDeferredDelta(delta: DeferredSafDeltaEntity): Long

    @Query("SELECT * FROM deferred_saf_deltas WHERE project_uuid = :projectUuid ORDER BY event_seq ASC")
    suspend fun listDeferredDeltas(projectUuid: String): List<DeferredSafDeltaEntity>

    @Query("DELETE FROM deferred_saf_deltas WHERE delta_id IN (:deltaIds)")
    suspend fun deleteDeferredDeltas(deltaIds: List<Long>)
}

@Dao
interface WorkspaceConflictAndLockDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertConflict(conflict: WorkspaceConflictEntity): Long

    @Query("SELECT * FROM workspace_conflicts WHERE project_uuid = :projectUuid ORDER BY detected_at_epoch_ms DESC")
    suspend fun listConflictsForProject(projectUuid: String): List<WorkspaceConflictEntity>

    @Query(
        "SELECT * FROM workspace_conflicts WHERE resolved = 1 " +
            "ORDER BY project_uuid ASC, relative_path ASC, detected_at_epoch_ms DESC",
    )
    suspend fun listAllResolvedConflictsOrdered(): List<WorkspaceConflictEntity>

    @Query("UPDATE workspace_conflicts SET resolved = 1, exported_to_saf = :exportedToSaf WHERE conflict_id = :conflictId")
    suspend fun markConflictResolved(conflictId: Long, exportedToSaf: Int)

    @Query("DELETE FROM workspace_conflicts WHERE conflict_id IN (:conflictIds)")
    suspend fun deleteConflictsByIds(conflictIds: List<Long>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLock(lock: ActiveWorkspaceLockEntity)

    @Query("SELECT * FROM active_workspace_locks WHERE project_uuid = :projectUuid")
    suspend fun getLock(projectUuid: String): ActiveWorkspaceLockEntity?

    @Query("SELECT * FROM active_workspace_locks")
    suspend fun listAllLocks(): List<ActiveWorkspaceLockEntity>

    @Query("DELETE FROM active_workspace_locks WHERE project_uuid = :projectUuid")
    suspend fun deleteLock(projectUuid: String)
}

@Dao
interface AgentTurnLedgerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(turn: AgentTurnLedgerEntity)

    @Query("SELECT * FROM agent_turn_ledger WHERE turn_uuid = :turnUuid")
    suspend fun getByUuid(turnUuid: String): AgentTurnLedgerEntity?

    @Query("SELECT * FROM agent_turn_ledger WHERE project_uuid = :projectUuid ORDER BY started_at_epoch_ms DESC")
    suspend fun listForProject(projectUuid: String): List<AgentTurnLedgerEntity>

    @Query(
        "SELECT * FROM agent_turn_ledger WHERE turn_lifecycle_status IN ('COMPLETED', 'HALTED_BY_USER') " +
            "ORDER BY project_uuid ASC, started_at_epoch_ms DESC",
    )
    suspend fun listTerminalTurnsOrdered(): List<AgentTurnLedgerEntity>

    @Query("SELECT COUNT(*) FROM agent_turn_ledger WHERE project_uuid = :projectUuid")
    suspend fun countForProject(projectUuid: String): Int

    @Query("DELETE FROM agent_turn_ledger WHERE turn_uuid IN (:turnUuids)")
    suspend fun deleteByUuids(turnUuids: List<String>)

    @Query(
        "SELECT COUNT(*) FROM agent_turn_ledger WHERE project_uuid = :projectUuid " +
            "AND cause_signature_sha256 = :causeSha256 AND turn_lifecycle_status = 'FAILED_CRASH_LOOP'",
    )
    suspend fun countCrashLoopFailuresForCause(projectUuid: String, causeSha256: String): Int
}

@Dao
interface CrashForensicsDao {
    @Insert
    suspend fun insert(incident: CrashForensicsEntity): Long

    @Query("SELECT * FROM crash_forensics_log ORDER BY occurred_at_epoch_ms DESC")
    suspend fun listAllOrdered(): List<CrashForensicsEntity>

    @Query("SELECT COUNT(*) FROM crash_forensics_log")
    suspend fun count(): Int

    @Query("DELETE FROM crash_forensics_log WHERE incident_id IN (:incidentIds)")
    suspend fun deleteByIds(incidentIds: List<Long>)
}

@Dao
interface AutonomousUpdateStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: AutonomousUpdateStateEntity)

    @Query("SELECT * FROM autonomous_update_state WHERE singleton_id = 1")
    suspend fun get(): AutonomousUpdateStateEntity?

    @Query("SELECT * FROM autonomous_update_state WHERE singleton_id = 1")
    fun observe(): Flow<AutonomousUpdateStateEntity?>
}
