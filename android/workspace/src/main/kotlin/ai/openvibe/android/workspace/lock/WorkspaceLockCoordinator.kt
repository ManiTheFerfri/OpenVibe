// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.lock

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.PersistedLockOwner
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class FileAccessKind {
    READ,
    EDIT,
    WRITE,
    PATCH,
}

data class ActiveFileLockDescriptor(
    val relativePath: String,
    val accessKind: FileAccessKind,
    val turnUuid: String,
    val updatedAtElapsedMs: Long,
)

enum class TurnEndReason {
    COMPLETED,
    HALTED_BY_USER,
    FAILED_FATAL,
    FROZEN_OFFLINE,
}

data class TurnLockToken(
    val projectUuid: String,
    val sessionId: String,
    val turnUuid: String,
    val issuedAtElapsedMs: Long,
)

data class UpdateLeaseToken(
    val leaseId: String,
    val issuedAtElapsedMs: Long,
)

class WorkspaceLockedException(
    val projectUuid: String,
    val currentLockState: WorkspaceLockState,
    message: String,
) : IllegalStateException(message)

/**
 * Authoritative Zone-1 7-state `WorkspaceLockState` DFSM coordinator (Section 2.7, 2.9, 14.2).
 * Synchronously rehydrates active locks on cold start before UI composables or SAF workers run.
 */
class WorkspaceLockCoordinator(
    private val lockStore: PersistedLockStore,
    private val pauseReconciler: PauseAndEditReconciler,
    private val preTurnGate: EditorBufferPreTurnGate? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val onFlushPostTurnSafSync: suspend (projectUuid: String) -> Unit = {},
) {
    private val workspaceMutex = Mutex()
    private val targetFilesMap = ConcurrentHashMap<String, ActiveFileLockDescriptor>()

    private val initialRecord = lockStore.readSynchronousState()

    private val _lockState = MutableStateFlow(
        initialRecord?.lockState ?: WorkspaceLockState.UNLOCKED_USER_EDITABLE,
    )
    val lockState: StateFlow<WorkspaceLockState> = _lockState.asStateFlow()

    private val _activeLockedProjectUuid = MutableStateFlow(
        initialRecord?.projectUuid?.takeIf { it != PersistedLockStore.UPDATE_LEASE_PROJECT_KEY },
    )
    val activeLockedProjectUuid: StateFlow<String?> = _activeLockedProjectUuid.asStateFlow()

    @Volatile
    private var activeSessionId: String? = null

    private val _targetFileLocks = MutableStateFlow<Map<String, ActiveFileLockDescriptor>>(emptyMap())
    val targetFileLocks: StateFlow<Map<String, ActiveFileLockDescriptor>> = _targetFileLocks.asStateFlow()

    val isManualEditPermitted: Boolean
        get() = _lockState.value == WorkspaceLockState.UNLOCKED_USER_EDITABLE ||
            _lockState.value == WorkspaceLockState.PAUSED_USER_EDITING

    suspend fun beginInitialImportLock(projectUuid: String): Result<Unit> = runCatching {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            val state = _lockState.value
            check(state == WorkspaceLockState.UNLOCKED_USER_EDITABLE) {
                "Cannot enter INITIAL_IMPORT_LOCKED from $state"
            }
            val importTurnId = "import-${UUID.randomUUID()}"
            lockStore.persistLock(
                projectUuid = projectUuid,
                turnUuid = importTurnId,
                state = WorkspaceLockState.INITIAL_IMPORT_LOCKED,
                owner = PersistedLockOwner.SAF_IMPORT,
            )
            _activeLockedProjectUuid.value = projectUuid
            _lockState.value = WorkspaceLockState.INITIAL_IMPORT_LOCKED
        }
    }

    suspend fun endInitialImportLock(projectUuid: String) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            lockStore.clearLock(projectUuid)
            _activeLockedProjectUuid.value = null
            _lockState.value = WorkspaceLockState.UNLOCKED_USER_EDITABLE
        }
    }

    suspend fun acquireForAgentTurn(
        projectUuid: String,
        sessionId: String,
        turnUuid: String,
    ): Result<TurnLockToken> = runCatching {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            val cur = _lockState.value
            check(cur == WorkspaceLockState.UNLOCKED_USER_EDITABLE) {
                "Workspace lock unavailable ($cur) for project=$projectUuid"
            }
            _activeLockedProjectUuid.value = projectUuid
            _lockState.value = WorkspaceLockState.FLUSHING_PRE_TURN_USER_EDITS

            try {
                if (preTurnGate != null) {
                    val flushResult = preTurnGate.flushRegisteredDirtyBuffers(projectUuid)
                    if (flushResult.isFailure) {
                        throw flushResult.exceptionOrNull()!!
                    }
                }

                lockStore.persistLock(
                    projectUuid = projectUuid,
                    turnUuid = turnUuid,
                    state = WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE,
                    owner = PersistedLockOwner.AGENT_RUNTIME,
                )
            } catch (t: Throwable) {
                _activeLockedProjectUuid.value = null
                _lockState.value = WorkspaceLockState.UNLOCKED_USER_EDITABLE
                throw t
            }
            targetFilesMap.clear()
            _targetFileLocks.value = emptyMap()
            activeSessionId = sessionId
            _lockState.value = WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE

            TurnLockToken(
                projectUuid = projectUuid,
                sessionId = sessionId,
                turnUuid = turnUuid,
                issuedAtElapsedMs = clock.elapsedRealtime(),
            )
        }
    }

    /** Non-blocking O(1) UI badge registration (`< 2 ms`, Section 2.9 & `TC-45`). */
    fun registerTargetFileActivity(
        token: TurnLockToken,
        relativePath: String,
        accessKind: FileAccessKind,
    ) {
        if (_lockState.value != WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE ||
            _activeLockedProjectUuid.value != token.projectUuid
        ) {
            return
        }
        synchronized(targetFilesMap) {
            targetFilesMap[relativePath] = ActiveFileLockDescriptor(
                relativePath = relativePath,
                accessKind = accessKind,
                turnUuid = token.turnUuid,
                updatedAtElapsedMs = clock.elapsedRealtime(),
            )
            _targetFileLocks.value = LinkedHashMap(targetFilesMap)
        }
    }

    suspend fun pauseTurnForManualEdit(
        projectUuid: String,
        turnUuid: String,
    ): Result<Unit> = runCatching {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            val cur = _lockState.value
            check(cur == WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE && _activeLockedProjectUuid.value == projectUuid) {
                "Pause & Edit invalid from state=$cur project=${_activeLockedProjectUuid.value}"
            }
            val merkleFile = pauseReconciler.capturePrePauseBaseline(projectUuid, turnUuid)
            lockStore.persistLock(
                projectUuid = projectUuid,
                turnUuid = turnUuid,
                state = WorkspaceLockState.PAUSED_USER_EDITING,
                owner = PersistedLockOwner.AGENT_RUNTIME,
                prePauseMerklePath = merkleFile.absolutePath,
            )
            _lockState.value = WorkspaceLockState.PAUSED_USER_EDITING
        }
    }

    suspend fun resumeFromPausedEdit(
        projectUuid: String,
        turnUuid: String,
        choice: PauseReconcileChoice,
    ): Result<TurnLockToken> = runCatching {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            val cur = _lockState.value
            check(cur == WorkspaceLockState.PAUSED_USER_EDITING && _activeLockedProjectUuid.value == projectUuid) {
                "Cannot resume paused edit from state=$cur"
            }
            pauseReconciler.reconcileOnResume(projectUuid, choice)
            lockStore.persistLock(
                projectUuid = projectUuid,
                turnUuid = turnUuid,
                state = WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE,
                owner = PersistedLockOwner.AGENT_RUNTIME,
            )
            _lockState.value = WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE
            TurnLockToken(
                projectUuid = projectUuid,
                sessionId = activeSessionId ?: "resumed",
                turnUuid = turnUuid,
                issuedAtElapsedMs = clock.elapsedRealtime(),
            )
        }
    }

    suspend fun acquireUpdateInstallLease(): Result<UpdateLeaseToken> = runCatching {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            val cur = _lockState.value
            check(cur == WorkspaceLockState.UNLOCKED_USER_EDITABLE) {
                "Cannot acquire update confirmation lease while workspace state is $cur"
            }
            val leaseId = "upd-${UUID.randomUUID()}"
            lockStore.persistLock(
                projectUuid = PersistedLockStore.UPDATE_LEASE_PROJECT_KEY,
                turnUuid = leaseId,
                state = WorkspaceLockState.UPDATE_CONFIRMATION_LEASE,
                owner = PersistedLockOwner.UPDATER_QUIESCER,
            )
            _activeLockedProjectUuid.value = null
            _lockState.value = WorkspaceLockState.UPDATE_CONFIRMATION_LEASE
            UpdateLeaseToken(leaseId = leaseId, issuedAtElapsedMs = clock.elapsedRealtime())
        }
    }

    suspend fun releaseUpdateInstallLease(@Suppress("UNUSED_PARAMETER") token: UpdateLeaseToken) {
        releaseAnyUpdateInstallLease()
    }

    suspend fun releaseAnyUpdateInstallLease() {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            if (_lockState.value == WorkspaceLockState.UPDATE_CONFIRMATION_LEASE) {
                lockStore.clearLock(PersistedLockStore.UPDATE_LEASE_PROJECT_KEY)
                _lockState.value = WorkspaceLockState.UNLOCKED_USER_EDITABLE
            }
        }
    }

    suspend fun releaseAfterAgentTurn(
        token: TurnLockToken,
        terminalReason: TurnEndReason,
    ) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, workspaceMutex) {
            val cur = _lockState.value
            if (cur == WorkspaceLockState.UNLOCKED_USER_EDITABLE) return@withOrderedLock
            if (terminalReason != TurnEndReason.FROZEN_OFFLINE) {
                lockStore.persistLock(
                    projectUuid = token.projectUuid,
                    turnUuid = token.turnUuid,
                    state = WorkspaceLockState.FLUSHING_POST_TURN_SAF_SYNC,
                    owner = PersistedLockOwner.AGENT_RUNTIME,
                )
                _lockState.value = WorkspaceLockState.FLUSHING_POST_TURN_SAF_SYNC
                runCatching { onFlushPostTurnSafSync(token.projectUuid) }
            }
            targetFilesMap.clear()
            _targetFileLocks.value = emptyMap()
            pauseReconciler.clearSnapshot(token.projectUuid)
            lockStore.clearLock(token.projectUuid)
            activeSessionId = null
            _activeLockedProjectUuid.value = null
            _lockState.value = WorkspaceLockState.UNLOCKED_USER_EDITABLE
        }
    }

    fun assertManualWritePermitted(
        projectUuid: String,
        relativePath: String,
    ) {
        val state = _lockState.value
        val activeProj = _activeLockedProjectUuid.value
        if (state == WorkspaceLockState.UNLOCKED_USER_EDITABLE) return
        if (state == WorkspaceLockState.PAUSED_USER_EDITING && activeProj == projectUuid) return
        throw WorkspaceLockedException(
            projectUuid = projectUuid,
            currentLockState = state,
            message = "Manual write to '$relativePath' blocked while workspace is in $state",
        )
    }

    companion object Key : DependencyKey<WorkspaceLockCoordinator> {
        @Volatile
        var activeDirtyTabSource: DirtyTabFlushSource? = null

        override val liveValue: WorkspaceLockCoordinator by lazy {
            val app = dependency(AppContext)
            val clock = dependency(MonotonicClock)
            val store = PersistedLockStore(
                filesDir = app.filesDir,
                lockDaoProvider = { dependency(OpenVibeCoreDatabase).workspaceConflictAndLockDao() },
                clock = clock,
            )
            WorkspaceLockCoordinator(
                lockStore = store,
                pauseReconciler = PauseAndEditReconciler(app.filesDir, clock),
                preTurnGate = EditorBufferPreTurnGate(
                    clock = clock,
                    flushSource = DirtyTabFlushSource { projectUuid ->
                        activeDirtyTabSource?.dirtyTabsForProject(projectUuid).orEmpty()
                    },
                ),
                clock = clock,
            )
        }
    }
}
