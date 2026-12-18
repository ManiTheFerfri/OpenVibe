// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.database.AgentTurnLedgerDao
import ai.openvibe.android.core.database.AgentTurnLedgerEntity
import ai.openvibe.android.core.database.CrashForensicsDao
import ai.openvibe.android.core.database.CrashForensicsEntity
import ai.openvibe.android.core.database.CrashRecoveryOutcome
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.TurnLifecycleStatus
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.io.File
import kotlin.math.roundToLong

/** Authoritative 7-state `LmkdRecoveryState` DFSM (Section 14.2). */
enum class LmkdRecoveryState {
    MONITORING_HEALTHY,
    COLLECTING_FORENSICS,
    SCRUBBING_WORKSPACE_AND_SQLITE,
    AWAITING_USER_SHELL_RECOVERY_APPROVAL,
    NEEDS_USER_FILE_REVIEW,
    REBOOTING_DAEMON_AND_RESUMING,
    AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP,
}

data class LmkdRecoverySnapshot(
    val state: LmkdRecoveryState = LmkdRecoveryState.MONITORING_HEALTHY,
    val projectUuid: String? = null,
    val turnUuid: String? = null,
    val forensics: ExitForensicsReport? = null,
    val auditResult: CrashAuditResult? = null,
    val dbReport: DbIntegrityReport? = null,
    val haltedReason: String? = null,
    val poisonCauseDescription: String? = null,
    val attemptsForCause: Int = 0,
    val ramStepDownFactor: Double = 1.0,
)

data class RecoverySessionHandle(
    val server: OpenCodeServer,
    val transport: OpenCodeTransport,
)

/**
 * Coordinates detached two-plane `lmkd` / child-signal crash recovery across Zone-1 Room + WAL
 * and Zone-2 `PRoot` / `opencode.db` (Phase 5, Section 5.2–5.4).
 *
 * Acquires Level 0 (`orchestrationGateMutex`) -> Level 1 (`recoveryMutex`) per Section 13.1.
 */
class LmkdRecoveryCoordinator(
    private val filesDir: File,
    private val forensicsCollector: LmkdForensicsCollector,
    private val snapshotStore: ContextSnapshotStore,
    private val workspaceAuditor: CrashWorkspaceAuditor,
    private val sqliteInspector: OpenCodeSqliteSessionInspector,
    private val promptBuilder: ContinuationPromptBuilder = ContinuationPromptBuilder(),
    private val turnLedgerDao: AgentTurnLedgerDao,
    private val crashForensicsDao: CrashForensicsDao,
    private val orchestrationGateMutex: Mutex = Mutex(),
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val onFlushSafOnlyPostIdle: suspend (projectUuid: String) -> Result<Int> = { Result.success(0) },
    private val onUnlockWorkspace: suspend (projectUuid: String) -> Unit = {},
    private val onStepDownGuestMemoryFactor: suspend (factor: Double) -> Unit = {},
    private val onEnsureDaemonReady: suspend (projectUuid: String) -> Result<RecoverySessionHandle> = {
        Result.failure(IllegalStateException("Daemon boot handler not attached"))
    },
    private val onDismissDaemon: suspend () -> Unit = {},
) {
    private val recoveryMutex = Mutex()
    private val _snapshot = MutableStateFlow(LmkdRecoverySnapshot())
    val snapshot: StateFlow<LmkdRecoverySnapshot> = _snapshot.asStateFlow()

    fun opencodeDbFile(): File =
        File(filesDir, "rootfs/root/.local/share/opencode/opencode.db")

    suspend fun coordinateRecoveryIfNeeded(
        projectUuid: String,
        isStickyNullIntentRestart: Boolean = false,
        autoResumeIdempotentTurns: Boolean = true,
        childProcessKillStatus: Int? = null,
    ): LmkdRecoverySnapshot = LockOrderTracker.withOrderedLock(
        LockLevel.LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE,
        orchestrationGateMutex,
    ) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_1_ORCHESTRATOR_MUTEX, recoveryMutex) {
            _snapshot.value = _snapshot.value.copy(
                state = LmkdRecoveryState.COLLECTING_FORENSICS,
                projectUuid = projectUuid,
            )

            val appExit = if (childProcessKillStatus == null) {
                forensicsCollector.inspectLatestExitForensics()
            } else {
                null
            }
            val forensics = if (childProcessKillStatus != null) {
                forensicsCollector.classifyChildProcessKill(childProcessKillStatus)
            } else {
                appExit
            }

            val ledgerTurns = turnLedgerDao.listForProject(projectUuid)
            val interruptedLedger = ledgerTurns.firstOrNull { !it.turnLifecycleStatus.isTerminalForRetention }

            val stalePriorForceStop = forensics != null &&
                forensics.blocksAutoRestart &&
                interruptedLedger != null &&
                forensics.occurredAtEpochMs < (interruptedLedger.startedAtEpochMs - 2_000L)

            if (forensics?.blocksAutoRestart == true && !stalePriorForceStop) {
                recordCrashForensics(
                    forensics = forensics,
                    turnUuid = interruptedLedger?.turnUuid,
                    causeSha = interruptedLedger?.causeSignatureSha256,
                    outcome = CrashRecoveryOutcome.MANUAL_PROMPTED,
                )
                val halted = LmkdRecoverySnapshot(
                    state = LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP,
                    projectUuid = projectUuid,
                    turnUuid = interruptedLedger?.turnUuid,
                    forensics = forensics,
                    haltedReason = "Explicit user Force-Stop detected (REASON_USER_REQUESTED); waiting for manual resume.",
                )
                _snapshot.value = halted
                return@withOrderedLock halted
            }

            val effectiveForensicsInput = if (stalePriorForceStop) null else forensics
            val transcript = snapshotStore.readAndSanitizeActiveWal(
                projectUuid = projectUuid,
                expectedTurnUuid = interruptedLedger?.turnUuid,
            )

            if (transcript == null && interruptedLedger == null && effectiveForensicsInput == null) {
                val healthy = LmkdRecoverySnapshot(state = LmkdRecoveryState.MONITORING_HEALTHY)
                _snapshot.value = healthy
                return@withOrderedLock healthy
            }

            val effectiveTurnUuid = transcript?.turnUuid ?: interruptedLedger?.turnUuid
            val effectiveSessionId = transcript?.turnInitiated?.opencodeSessionId ?: interruptedLedger?.opencodeSessionId
            val effectiveForensics = effectiveForensicsInput ?: forensicsCollector.classifyChildProcessKill(
                exitStatus = LmkdForensicsCollector.SIGKILL_EXIT_STATUS,
            )

            // Post-SESSION_IDLE_REACHED SAF-Only Crash Fast-Path (Section 5.3.1, TC-19)
            if (transcript != null && transcript.postIdleFastPathEligible) {
                _snapshot.value = _snapshot.value.copy(
                    state = LmkdRecoveryState.SCRUBBING_WORKSPACE_AND_SQLITE,
                    turnUuid = effectiveTurnUuid,
                    forensics = effectiveForensics,
                )
                val syncedCount = onFlushSafOnlyPostIdle(projectUuid).getOrElse { 0 }
                snapshotStore.recordTurnCompletedCleanly(
                    projectUuid = projectUuid,
                    turnUuid = transcript.turnUuid,
                    finishedAtEpochMs = clock.currentTimeMillis(),
                    safSyncedFilesCount = syncedCount,
                )
                if (interruptedLedger != null) {
                    turnLedgerDao.upsert(
                        interruptedLedger.copy(
                            turnLifecycleStatus = TurnLifecycleStatus.COMPLETED,
                            completedAtEpochMs = clock.currentTimeMillis(),
                        ),
                    )
                }
                onUnlockWorkspace(projectUuid)
                recordCrashForensics(
                    forensics = effectiveForensics,
                    turnUuid = effectiveTurnUuid,
                    causeSha = interruptedLedger?.causeSignatureSha256,
                    outcome = CrashRecoveryOutcome.SAF_ONLY_FAST_PATH,
                )
                val completed = LmkdRecoverySnapshot(
                    state = LmkdRecoveryState.MONITORING_HEALTHY,
                    projectUuid = projectUuid,
                    turnUuid = effectiveTurnUuid,
                    forensics = effectiveForensics,
                )
                _snapshot.value = completed
                return@withOrderedLock completed
            }

            // Full Crash Scrub + Read-Only SQLite Forensics (PRoot stopped!)
            _snapshot.value = _snapshot.value.copy(
                state = LmkdRecoveryState.SCRUBBING_WORKSPACE_AND_SQLITE,
                turnUuid = effectiveTurnUuid,
                forensics = effectiveForensics,
            )
            onDismissDaemon()

            val audit = workspaceAuditor.auditAndScrub(projectUuid, transcript)
            val dbReport = sqliteInspector.inspectReadOnly(opencodeDbFile()).getOrNull()

            val firstInFlight = audit.allOrphanedTools.firstOrNull()
            val causeSha = LmkdForensicsCollector.computeCauseSignatureSha256(
                category = effectiveForensics.category,
                toolName = firstInFlight?.toolName ?: interruptedLedger?.causeSignatureSha256,
                targetPaths = firstInFlight?.targetRelativePaths ?: emptyList(),
                stepIndex = transcript?.steps?.lastOrNull()?.stepIndex ?: 0,
            )

            // Gate 1: Secret or >= 4 MiB oversized file drift -> NEEDS_USER_FILE_REVIEW
            if (audit.gateDecision == RecoveryGateDecision.NEEDS_USER_FILE_REVIEW) {
                updateLedgerStatus(interruptedLedger, causeSha, TurnLifecycleStatus.NEEDS_USER_FILE_REVIEW, incrementAttempt = false)
                recordCrashForensics(effectiveForensics, effectiveTurnUuid, causeSha, CrashRecoveryOutcome.AWAITING_USER_APPROVAL)
                val paused = LmkdRecoverySnapshot(
                    state = LmkdRecoveryState.NEEDS_USER_FILE_REVIEW,
                    projectUuid = projectUuid,
                    turnUuid = effectiveTurnUuid,
                    forensics = effectiveForensics,
                    auditResult = audit,
                    dbReport = dbReport,
                    haltedReason = "Unbacked >=4MiB or secret files changed before crash: ${audit.reviewRequiredFiles.joinToString()}",
                )
                _snapshot.value = paused
                return@withOrderedLock paused
            }

            // Gate 2: Fail-closed shell/subagent/unknown tool -> AWAITING_USER_SHELL_RECOVERY_APPROVAL
            if (audit.gateDecision == RecoveryGateDecision.AWAITING_USER_SHELL_RECOVERY_APPROVAL) {
                updateLedgerStatus(interruptedLedger, causeSha, TurnLifecycleStatus.AWAITING_SHELL_RECOVERY_APPROVAL, incrementAttempt = false)
                recordCrashForensics(effectiveForensics, effectiveTurnUuid, causeSha, CrashRecoveryOutcome.AWAITING_USER_APPROVAL)
                val paused = LmkdRecoverySnapshot(
                    state = LmkdRecoveryState.AWAITING_USER_SHELL_RECOVERY_APPROVAL,
                    projectUuid = projectUuid,
                    turnUuid = effectiveTurnUuid,
                    forensics = effectiveForensics,
                    auditResult = audit,
                    dbReport = dbReport,
                    haltedReason = "Interrupted side-effecting tool (${audit.interruptedShellTools.joinToString { it.toolName }}) awaits user approval.",
                )
                _snapshot.value = paused
                return@withOrderedLock paused
            }

            // Gate 3: Per-Cause 3-Attempt Circuit Breaker (TC-21)
            val priorFailedAttempts = countAttemptsForCause(projectUuid, causeSha, interruptedLedger, transcript)
            if (priorFailedAttempts >= MAX_AUTO_RECOVERY_ATTEMPTS_PER_CAUSE) {
                updateLedgerStatus(interruptedLedger, causeSha, TurnLifecycleStatus.FAILED_CRASH_LOOP, incrementAttempt = false)
                recordCrashForensics(effectiveForensics, effectiveTurnUuid, causeSha, CrashRecoveryOutcome.CRASH_LOOP_HALTED)
                val poison = firstInFlight?.targetRelativePaths?.firstOrNull()
                    ?: firstInFlight?.toolName
                    ?: "step ${transcript?.steps?.lastOrNull()?.stepIndex ?: 0}"
                val halted = LmkdRecoverySnapshot(
                    state = LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP,
                    projectUuid = projectUuid,
                    turnUuid = effectiveTurnUuid,
                    forensics = effectiveForensics,
                    auditResult = audit,
                    dbReport = dbReport,
                    attemptsForCause = priorFailedAttempts,
                    poisonCauseDescription = poison,
                    haltedReason = "Crash-loop circuit breaker halted after $priorFailedAttempts retries on $poison.",
                )
                _snapshot.value = halted
                return@withOrderedLock halted
            }

            if (!autoResumeIdempotentTurns) {
                updateLedgerStatus(interruptedLedger, causeSha, TurnLifecycleStatus.RECOVERING_LMKD, incrementAttempt = false)
                recordCrashForensics(effectiveForensics, effectiveTurnUuid, causeSha, CrashRecoveryOutcome.MANUAL_PROMPTED)
                val manual = LmkdRecoverySnapshot(
                    state = LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP,
                    projectUuid = projectUuid,
                    turnUuid = effectiveTurnUuid,
                    forensics = effectiveForensics,
                    auditResult = audit,
                    dbReport = dbReport,
                    haltedReason = "Auto-resume disabled for interrupted idempotent turns.",
                )
                _snapshot.value = manual
                return@withOrderedLock manual
            }

            // Auto-resume eligible path (attempt 1..3): step down Bun/Node memory by 20% per attempt
            val nextAttempt = priorFailedAttempts + 1
            val factor = stepDownFactorForAttempt(nextAttempt)
            onStepDownGuestMemoryFactor(factor)
            updateLedgerStatus(interruptedLedger, causeSha, TurnLifecycleStatus.RECOVERING_LMKD, incrementAttempt = true)

            val res = rebootSettleAndContinue(
                projectUuid = projectUuid,
                turnUuid = effectiveTurnUuid,
                sessionId = effectiveSessionId,
                transcript = transcript,
                forensics = effectiveForensics,
                audit = audit,
                dbReport = dbReport,
                nextAttempt = nextAttempt,
                factor = factor,
                outcome = CrashRecoveryOutcome.AUTO_RESUMED,
            )
            _snapshot.value = res
            res
        }
    }

    /** User approved resuming an interrupted `shell` / `subagent` / unknown tool (`TC-20`). */
    suspend fun approveShellRecoveryAndResume(projectUuid: String): LmkdRecoverySnapshot =
        resumePendingGateInternal(projectUuid, LmkdRecoveryState.AWAITING_USER_SHELL_RECOVERY_APPROVAL)

    /** User inspected oversized/secret file changes and confirmed continuation (`TC-19`). */
    suspend fun confirmFileReviewAndResume(projectUuid: String): LmkdRecoverySnapshot =
        resumePendingGateInternal(projectUuid, LmkdRecoveryState.NEEDS_USER_FILE_REVIEW)

    /** User manually requested recovery after a Force-Stop or 3-crash loop halt. */
    suspend fun manualResumeHaltedRecovery(projectUuid: String): LmkdRecoverySnapshot =
        resumePendingGateInternal(projectUuid, LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP)

    /** User discards recovery and releases the workspace lock. */
    suspend fun dismissRecoveryAndUnlock(projectUuid: String): LmkdRecoverySnapshot = LockOrderTracker.withOrderedLock(
        LockLevel.LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE,
        orchestrationGateMutex,
    ) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_1_ORCHESTRATOR_MUTEX, recoveryMutex) {
            val activeTurn = turnLedgerDao.listForProject(projectUuid)
                .firstOrNull { !it.turnLifecycleStatus.isTerminalForRetention }
            if (activeTurn != null) {
                turnLedgerDao.upsert(
                    activeTurn.copy(
                        turnLifecycleStatus = TurnLifecycleStatus.HALTED_BY_USER,
                        completedAtEpochMs = clock.currentTimeMillis(),
                    ),
                )
            }
            snapshotStore.clearActiveWal(projectUuid)
            onUnlockWorkspace(projectUuid)
            val healthy = LmkdRecoverySnapshot(state = LmkdRecoveryState.MONITORING_HEALTHY)
            _snapshot.value = healthy
            healthy
        }
    }

    private suspend fun resumePendingGateInternal(
        projectUuid: String,
        expectedState: LmkdRecoveryState,
    ): LmkdRecoverySnapshot = LockOrderTracker.withOrderedLock(
        LockLevel.LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE,
        orchestrationGateMutex,
    ) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_1_ORCHESTRATOR_MUTEX, recoveryMutex) {
            val current = _snapshot.value
            if (current.state != expectedState || current.projectUuid != projectUuid) {
                return@withOrderedLock current
            }
            val ledger = turnLedgerDao.listForProject(projectUuid)
                .firstOrNull { !it.turnLifecycleStatus.isTerminalForRetention }
            val transcript = snapshotStore.readAndSanitizeActiveWal(projectUuid, current.turnUuid ?: ledger?.turnUuid)
            val forensics = current.forensics ?: forensicsCollector.classifyChildProcessKill(
                LmkdForensicsCollector.SIGKILL_EXIT_STATUS,
            )
            val audit = current.auditResult ?: workspaceAuditor.auditAndScrub(projectUuid, transcript)
            val sessionId = transcript?.turnInitiated?.opencodeSessionId ?: ledger?.opencodeSessionId
            val nextAttempt = (ledger?.recoveryAttempts ?: 0) + 1
            val factor = stepDownFactorForAttempt(nextAttempt)
            onStepDownGuestMemoryFactor(factor)
            updateLedgerStatus(ledger, ledger?.causeSignatureSha256, TurnLifecycleStatus.RECOVERING_LMKD, incrementAttempt = true)

            val res = rebootSettleAndContinue(
                projectUuid = projectUuid,
                turnUuid = current.turnUuid ?: ledger?.turnUuid,
                sessionId = sessionId,
                transcript = transcript,
                forensics = forensics,
                audit = audit,
                dbReport = current.dbReport,
                nextAttempt = nextAttempt,
                factor = factor,
                outcome = CrashRecoveryOutcome.MANUAL_PROMPTED,
            )
            _snapshot.value = res
            res
        }
    }

    private suspend fun rebootSettleAndContinue(
        projectUuid: String,
        turnUuid: String?,
        sessionId: String?,
        transcript: ValidatedWalTranscript?,
        forensics: ExitForensicsReport,
        audit: CrashAuditResult,
        dbReport: DbIntegrityReport?,
        nextAttempt: Int,
        factor: Double,
        outcome: CrashRecoveryOutcome,
    ): LmkdRecoverySnapshot {
        _snapshot.value = LmkdRecoverySnapshot(
            state = LmkdRecoveryState.REBOOTING_DAEMON_AND_RESUMING,
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            forensics = forensics,
            auditResult = audit,
            dbReport = dbReport,
            attemptsForCause = nextAttempt,
            ramStepDownFactor = factor,
        )

        val handleResult = onEnsureDaemonReady(projectUuid)
        val handle = handleResult.getOrElse { err ->
            recordCrashForensics(
                forensics = forensics,
                turnUuid = turnUuid,
                causeSha = transcript?.turnInitiated?.causeSignatureSha256,
                outcome = CrashRecoveryOutcome.MANUAL_PROMPTED,
            )
            return LmkdRecoverySnapshot(
                state = LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP,
                projectUuid = projectUuid,
                turnUuid = turnUuid,
                forensics = forensics,
                auditResult = audit,
                dbReport = dbReport,
                attemptsForCause = nextAttempt,
                ramStepDownFactor = factor,
                haltedReason = "Daemon reboot failed during recovery: ${err.message}",
            )
        }

        if (!sessionId.isNullOrBlank()) {
            // Merge WAL orphans with any read-only DB running parts for exact settlement
            val orphansToSettle = buildMergedOrphanList(audit.allOrphanedTools, dbReport)
            if (orphansToSettle.isNotEmpty()) {
                val settleRes = sqliteInspector.settleOrphanedToolsViaApi(
                    transport = handle.transport,
                    server = handle.server,
                    sessionId = sessionId,
                    turnUuid = turnUuid.orEmpty(),
                    orphans = orphansToSettle,
                )
                settleRes.exceptionOrNull()?.let { err ->
                    recordCrashForensics(
                        forensics = forensics,
                        turnUuid = turnUuid,
                        causeSha = transcript?.turnInitiated?.causeSignatureSha256,
                        outcome = CrashRecoveryOutcome.MANUAL_PROMPTED,
                    )
                    return LmkdRecoverySnapshot(
                        state = LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP,
                        projectUuid = projectUuid,
                        turnUuid = turnUuid,
                        forensics = forensics,
                        auditResult = audit,
                        dbReport = dbReport,
                        attemptsForCause = nextAttempt,
                        ramStepDownFactor = factor,
                        haltedReason = "Synthetic orphan settlement failed: ${err.message}",
                    )
                }
            }
            if (transcript != null) {
                val continuationPrompt = promptBuilder.buildFiveClauseEnvelope(
                    transcript = transcript,
                    forensics = forensics,
                    audit = audit,
                    dbReport = dbReport,
                )
                val contRes = sqliteInspector.sendSyntheticContinuation(
                    transport = handle.transport,
                    server = handle.server,
                    sessionId = sessionId,
                    promptText = continuationPrompt,
                )
                contRes.exceptionOrNull()?.let { err ->
                    recordCrashForensics(
                        forensics = forensics,
                        turnUuid = turnUuid,
                        causeSha = transcript.turnInitiated?.causeSignatureSha256,
                        outcome = CrashRecoveryOutcome.MANUAL_PROMPTED,
                    )
                    return LmkdRecoverySnapshot(
                        state = LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP,
                        projectUuid = projectUuid,
                        turnUuid = turnUuid,
                        forensics = forensics,
                        auditResult = audit,
                        dbReport = dbReport,
                        attemptsForCause = nextAttempt,
                        ramStepDownFactor = factor,
                        haltedReason = "Synthetic continuation dispatch failed: ${err.message}",
                    )
                }
            }
        }

        recordCrashForensics(
            forensics = forensics,
            turnUuid = turnUuid,
            causeSha = transcript?.turnInitiated?.causeSignatureSha256,
            outcome = outcome,
        )
        return LmkdRecoverySnapshot(
            state = LmkdRecoveryState.MONITORING_HEALTHY,
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            forensics = forensics,
            auditResult = audit,
            dbReport = dbReport,
            attemptsForCause = nextAttempt,
            ramStepDownFactor = factor,
        )
    }

    private fun buildMergedOrphanList(
        walOrphans: List<OrphanedToolSettlementItem>,
        dbReport: DbIntegrityReport?,
    ): List<OrphanedToolSettlementItem> {
        val byId = LinkedHashMap<String, OrphanedToolSettlementItem>()
        for (item in walOrphans) byId[item.toolCallId] = item
        for (part in dbReport?.orphanedRunningParts.orEmpty()) {
            if (part.callId !in byId) {
                byId[part.callId] = OrphanedToolSettlementItem(
                    toolCallId = part.callId,
                    toolName = part.toolName,
                    idempotencyClass = ai.openvibe.android.network.proxy.SseToolCallParser.classifyTool(part.toolName, "{}"),
                    targetRelativePaths = emptyList(),
                    restoredFiles = emptyList(),
                    reviewRequiredFiles = emptyList(),
                    sanitizedArgumentsJson = "{}",
                )
            }
        }
        return byId.values.toList()
    }

    private suspend fun countAttemptsForCause(
        projectUuid: String,
        causeSha: String,
        interruptedLedger: AgentTurnLedgerEntity?,
        transcript: ValidatedWalTranscript?,
    ): Int {
        val dbCrashLoopCount = turnLedgerDao.countCrashLoopFailuresForCause(projectUuid, causeSha)
        val sameCauseActiveAttempts = if (interruptedLedger != null && interruptedLedger.causeSignatureSha256 == causeSha) {
            interruptedLedger.recoveryAttempts
        } else {
            0
        }
        val walCounter = transcript?.turnInitiated?.recoveryAttemptCounter ?: 0
        return maxOf(dbCrashLoopCount, sameCauseActiveAttempts, walCounter)
    }

    private suspend fun updateLedgerStatus(
        ledger: AgentTurnLedgerEntity?,
        causeSha: String?,
        status: TurnLifecycleStatus,
        incrementAttempt: Boolean,
    ) {
        if (ledger == null) return
        val nextAttempts = if (incrementAttempt) ledger.recoveryAttempts + 1 else ledger.recoveryAttempts
        turnLedgerDao.upsert(
            ledger.copy(
                causeSignatureSha256 = causeSha ?: ledger.causeSignatureSha256,
                turnLifecycleStatus = status,
                recoveryAttempts = nextAttempts,
                completedAtEpochMs = if (status.isTerminalForRetention || status == TurnLifecycleStatus.FAILED_CRASH_LOOP) {
                    clock.currentTimeMillis()
                } else {
                    ledger.completedAtEpochMs
                },
            ),
        )
    }

    private suspend fun recordCrashForensics(
        forensics: ExitForensicsReport,
        turnUuid: String?,
        causeSha: String?,
        outcome: CrashRecoveryOutcome,
    ) {
        crashForensicsDao.insert(
            CrashForensicsEntity(
                occurredAtEpochMs = forensics.occurredAtEpochMs,
                exitSource = forensics.exitSource,
                exitCode = forensics.exitStatus,
                processPssKb = forensics.pssKb,
                processRssKb = forensics.rssKb,
                lastTrimMemoryLevel = forensics.lastTrimMemoryLevel,
                interruptedTurnUuid = turnUuid,
                causeSignatureSha256 = causeSha,
                recoveryOutcome = outcome,
            ),
        )
    }

    companion object Key : DependencyKey<LmkdRecoveryCoordinator> {
        override val liveValue: LmkdRecoveryCoordinator by lazy {
            val ctx = dependency(AppContext)
            val appFilesRoot = File(ctx.filesDir, "openvibe")
            val db = dependency(OpenVibeCoreDatabase)
            val prefs = dependency(OpenVibePreferencesRepository)
            val clock = dependency(MonotonicClock)
            LmkdRecoveryCoordinator(
                filesDir = appFilesRoot,
                forensicsCollector = LmkdForensicsCollector(ctx, prefs, clock),
                snapshotStore = ContextSnapshotStore(appFilesRoot),
                workspaceAuditor = CrashWorkspaceAuditor(appFilesRoot),
                sqliteInspector = OpenCodeSqliteSessionInspector(clock),
                turnLedgerDao = db.agentTurnLedgerDao(),
                crashForensicsDao = db.crashForensicsDao(),
                clock = clock,
            )
        }

        const val MAX_AUTO_RECOVERY_ATTEMPTS_PER_CAUSE = 3

        /** Steps down memory ceiling by 20% per retry attempt (`0.8 -> 0.6 -> 0.4`, Section 5.4). */
        fun stepDownFactorForAttempt(attemptNumber: Int): Double {
            val raw = 1.0 - (0.20 * attemptNumber.coerceAtLeast(1))
            return ((raw.coerceAtLeast(0.40) * 100.0).roundToLong()) / 100.0
        }
    }
}
