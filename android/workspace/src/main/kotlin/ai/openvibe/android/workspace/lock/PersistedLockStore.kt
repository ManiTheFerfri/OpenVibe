package ai.openvibe.android.workspace.lock

import ai.openvibe.android.core.database.ActiveWorkspaceLockEntity
import ai.openvibe.android.core.database.PersistedLockOwner
import ai.openvibe.android.core.database.PersistedLockState
import ai.openvibe.android.core.database.WorkspaceConflictAndLockDao
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

enum class WorkspaceLockState {
    UNLOCKED_USER_EDITABLE,
    INITIAL_IMPORT_LOCKED,
    FLUSHING_PRE_TURN_USER_EDITS,
    LOCKED_AGENT_EXCLUSIVE,
    PAUSED_USER_EDITING,
    FLUSHING_POST_TURN_SAF_SYNC,
    UPDATE_CONFIRMATION_LEASE,
    ;

    fun toPersistedOrNull(): PersistedLockState? = when (this) {
        UNLOCKED_USER_EDITABLE -> null
        INITIAL_IMPORT_LOCKED -> PersistedLockState.INITIAL_IMPORT_LOCKED
        FLUSHING_PRE_TURN_USER_EDITS -> PersistedLockState.FLUSHING_PRE_TURN_USER_EDITS
        LOCKED_AGENT_EXCLUSIVE -> PersistedLockState.LOCKED_AGENT_EXCLUSIVE
        PAUSED_USER_EDITING -> PersistedLockState.PAUSED_USER_EDITING
        FLUSHING_POST_TURN_SAF_SYNC -> PersistedLockState.FLUSHING_POST_TURN_SAF_SYNC
        UPDATE_CONFIRMATION_LEASE -> PersistedLockState.UPDATE_CONFIRMATION_LEASE
    }

    companion object {
        fun fromPersisted(state: PersistedLockState?): WorkspaceLockState = when (state) {
            null -> UNLOCKED_USER_EDITABLE
            PersistedLockState.INITIAL_IMPORT_LOCKED -> INITIAL_IMPORT_LOCKED
            PersistedLockState.FLUSHING_PRE_TURN_USER_EDITS -> FLUSHING_PRE_TURN_USER_EDITS
            PersistedLockState.LOCKED_AGENT_EXCLUSIVE -> LOCKED_AGENT_EXCLUSIVE
            PersistedLockState.PAUSED_USER_EDITING -> PAUSED_USER_EDITING
            PersistedLockState.FLUSHING_POST_TURN_SAF_SYNC -> FLUSHING_POST_TURN_SAF_SYNC
            PersistedLockState.UPDATE_CONFIRMATION_LEASE -> UPDATE_CONFIRMATION_LEASE
        }
    }
}

@Serializable
data class PersistedLockStateRecord(
    val projectUuid: String,
    val turnUuid: String,
    val lockState: WorkspaceLockState,
    val lockOwner: String,
    val acquiredAtEpochMs: Long,
    val bootId: String,
    val prePauseMerklePath: String? = null,
)

/**
 * Persists active two-tier workspace locks synchronously in atomic `<filesDir>/runtime/active_lock.state`
 * AND in Room `active_workspace_locks` (Invariant 3, Section 2.7).
 */
class PersistedLockStore(
    private val filesDir: File,
    private val lockDao: WorkspaceConflictAndLockDao? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    val activeLockFile: File
        get() = File(File(filesDir, "runtime"), ACTIVE_LOCK_FILENAME)

    /**
     * Reads `<filesDir>/runtime/active_lock.state` synchronously on cold app startup BEFORE any UI
     * composable or background SAF worker executes.
     */
    fun readSynchronousState(): PersistedLockStateRecord? {
        val file = activeLockFile
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(PersistedLockStateRecord.serializer(), file.readText())
        }.getOrNull()
    }

    suspend fun persistLock(
        projectUuid: String,
        turnUuid: String,
        state: WorkspaceLockState,
        owner: PersistedLockOwner,
        prePauseMerklePath: String? = null,
    ): PersistedLockStateRecord? {
        val persistedState = state.toPersistedOrNull()
        if (persistedState == null) {
            clearLock(projectUuid)
            return null
        }
        val nowEpoch = clock.currentTimeMillis()
        val bootId = clock.bootId()
        val record = PersistedLockStateRecord(
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            lockState = state,
            lockOwner = owner.name,
            acquiredAtEpochMs = nowEpoch,
            bootId = bootId,
            prePauseMerklePath = prePauseMerklePath,
        )
        val encoded = json.encodeToString(PersistedLockStateRecord.serializer(), record)
        AtomicFilePersistence.writeBytesBlocking(activeLockFile, encoded.toByteArray(Charsets.UTF_8))

        if (projectUuid != UPDATE_LEASE_PROJECT_KEY) {
            lockDao?.upsertLock(
                ActiveWorkspaceLockEntity(
                    projectUuid = projectUuid,
                    turnUuid = turnUuid,
                    lockState = persistedState,
                    lockOwner = owner,
                    acquiredAtEpochMs = nowEpoch,
                    bootId = bootId,
                    prePauseMerklePathNullable = prePauseMerklePath,
                ),
            )
        }
        return record
    }

    suspend fun clearLock(projectUuid: String) {
        val current = readSynchronousState()
        if (current == null || current.projectUuid == projectUuid || projectUuid == UPDATE_LEASE_PROJECT_KEY) {
            activeLockFile.delete()
        }
        if (projectUuid != UPDATE_LEASE_PROJECT_KEY) {
            lockDao?.deleteLock(projectUuid)
        }
    }

    suspend fun loadAuthoritativeRecord(projectUuid: String? = null): PersistedLockStateRecord? {
        val fileRecord = readSynchronousState()
        if (fileRecord != null && (projectUuid == null || fileRecord.projectUuid == projectUuid)) {
            return fileRecord
        }
        val dbRow = if (projectUuid != null && projectUuid != UPDATE_LEASE_PROJECT_KEY) {
            lockDao?.getLock(projectUuid)
        } else {
            lockDao?.listAllLocks()?.firstOrNull()
        } ?: return fileRecord
        return PersistedLockStateRecord(
            projectUuid = dbRow.projectUuid,
            turnUuid = dbRow.turnUuid,
            lockState = WorkspaceLockState.fromPersisted(dbRow.lockState),
            lockOwner = dbRow.lockOwner.name,
            acquiredAtEpochMs = dbRow.acquiredAtEpochMs,
            bootId = dbRow.bootId,
            prePauseMerklePath = dbRow.prePauseMerklePathNullable,
        )
    }

    companion object {
        const val ACTIVE_LOCK_FILENAME = "active_lock.state"
        const val UPDATE_LEASE_PROJECT_KEY = "__openvibe_update_lease__"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
