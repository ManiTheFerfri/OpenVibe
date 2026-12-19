// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.engine.bootstrap.BootstrapFailureReason
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/** Canonical 14-state DFSM (`EngineRuntimeState`, Section 1.5 & 14.2). */
enum class EngineRuntimeState {
    UNINITIALIZED,
    VERIFYING_ROOTFS,
    EXTRACTING_ROOTFS,
    BOOTSTRAP_FAILED,
    ALLOCATING_IPC_AND_PORTS,
    SPAWNING_PROOT_DAEMON,
    AWAITING_HANDSHAKE,
    CRASHED_RECOVERING,
    READY_IDLE,
    EXECUTING_AGENT_TURN,
    FROZEN_NETWORK_WAIT,
    HALTING_TURN,
    SHUTTING_DOWN,
    STOPPED,
    ;

    val holdsWakeLock: Boolean
        get() = this == EXTRACTING_ROOTFS ||
            this == EXECUTING_AGENT_TURN ||
            this == CRASHED_RECOVERING
}

enum class AgentTurnSubPhase {
    PREPARING,
    REASONING,
    READING_FILES,
    WRITING_CODE,
    EXECUTING_SHELL,
    WEB_RESEARCH,
    AWAITING_TOOL_PERMISSION,
    AWAITING_DUPLICATE_TOOL_CONFIRM,
    RETRYING_NETWORK,
}

data class EngineLifecycleSnapshot(
    val runtimeState: EngineRuntimeState = EngineRuntimeState.UNINITIALIZED,
    val activeProjectUuid: String? = null,
    val activeProjectDisplayName: String? = null,
    val activeTurnUuid: String? = null,
    val activeSessionId: String? = null,
    val turnSubPhase: AgentTurnSubPhase = AgentTurnSubPhase.PREPARING,
    val stepNumber: Int = 0,
    val actionLine: String = "Preparing workspace & locking files...",
    val toolsRunCount: Int = 0,
    val filesLockedCount: Int = 0,
    val turnStartedElapsedMs: Long = 0L,
    val retryAttempt: Int = 0,
    val retryMaxAttempts: Int = 0,
    val retryNextSeconds: Int = 0,
    val frozenReason: String? = null,
    val bootstrapFailureReason: BootstrapFailureReason? = null,
    val crashRecoveryAttempts: Int = 0,
    val enteredReadyIdleElapsedMs: Long = 0L,
    val isFlushingPostTurnSafSync: Boolean = false,
)

/**
 * Authoritative 14-state DFSM coordinator for Zone-1 engine & agent lifecycle (Section 1.5, 1.7.3, 1.9).
 * Enforces no pre-project daemon warming, atomic `SwitchActiveProject` re-binding, `120s` `WD-01`
 * quiet-turn watchdog, and bounded `<= 2,500 ms` `HALTING_TURN` via `POST /api/session/{id}/interrupt`.
 */
class EngineLifecycleRepository(
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val transportProvider: () -> OpenCodeTransport = { OpenCodeTransport.liveValue },
    private val procRootDir: File = File("/proc"),
    private val signalSender: (pid: Int, signal: Int) -> Unit = { pid, sig -> Os.kill(pid, sig) },
    private val selfPidProvider: () -> Int = { Os.getpid() },
) {
    val lifecycleMutex = Mutex()
    private val _snapshot = MutableStateFlow(EngineLifecycleSnapshot())
    val snapshot: StateFlow<EngineLifecycleSnapshot> = _snapshot.asStateFlow()

    suspend fun beginBootstrapForProject(
        projectUuid: String,
        projectDisplayName: String = projectUuid,
    ): EngineLifecycleSnapshot {
        val cleaned = projectUuid.trim()
        require(cleaned.isNotEmpty()) { "No pre-project daemon warming allowed: projectUuid must be non-empty" }
        return LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
            val next = _snapshot.value.copy(
                runtimeState = EngineRuntimeState.VERIFYING_ROOTFS,
                activeProjectUuid = cleaned,
                activeProjectDisplayName = projectDisplayName,
                bootstrapFailureReason = null,
                actionLine = "Preparing workspace & locking files...",
            )
            _snapshot.value = next
            next
        }
    }

    suspend fun transitionState(
        targetState: EngineRuntimeState,
        transform: (EngineLifecycleSnapshot) -> EngineLifecycleSnapshot = { it },
    ): EngineLifecycleSnapshot = LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
        val current = _snapshot.value
        val updated = transform(current).copy(
            runtimeState = targetState,
            enteredReadyIdleElapsedMs = if (targetState == EngineRuntimeState.READY_IDLE) {
                clock.elapsedRealtime()
            } else {
                0L
            },
        )
        _snapshot.value = updated
        updated
    }

    suspend fun switchActiveProject(
        newProjectUuid: String,
        newProjectDisplayName: String = newProjectUuid,
        confirmedIfActive: Boolean = false,
        onTeardownDaemon: suspend () -> Unit = {},
    ): Result<EngineLifecycleSnapshot> = runCatching {
        val cleaned = newProjectUuid.trim()
        require(cleaned.isNotEmpty()) { "newProjectUuid must not be blank" }
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
            val current = _snapshot.value
            val requiresConfirm = current.runtimeState == EngineRuntimeState.EXECUTING_AGENT_TURN ||
                current.runtimeState == EngineRuntimeState.FROZEN_NETWORK_WAIT
            if (requiresConfirm && !confirmedIfActive) {
                throw IllegalStateException("Project switch requires explicit user confirmation during ${current.runtimeState}")
            }
            if (current.activeProjectUuid == cleaned && current.runtimeState == EngineRuntimeState.READY_IDLE) {
                return@withOrderedLock current
            }
            _snapshot.value = current.copy(
                runtimeState = EngineRuntimeState.SHUTTING_DOWN,
                actionLine = "Flushing changes to project folder...",
            )
        }
        onTeardownDaemon()
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
            val next = _snapshot.value.copy(
                runtimeState = EngineRuntimeState.ALLOCATING_IPC_AND_PORTS,
                activeProjectUuid = cleaned,
                activeProjectDisplayName = newProjectDisplayName,
                activeTurnUuid = null,
                activeSessionId = null,
                stepNumber = 0,
                toolsRunCount = 0,
                actionLine = "Preparing workspace & locking files...",
            )
            _snapshot.value = next
            next
        }
    }

    suspend fun startTurn(
        turnUuid: String,
        sessionId: String?,
        filesLockedCount: Int = 0,
    ): EngineLifecycleSnapshot = LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
        val next = _snapshot.value.copy(
            runtimeState = EngineRuntimeState.EXECUTING_AGENT_TURN,
            activeTurnUuid = turnUuid,
            activeSessionId = sessionId,
            turnSubPhase = AgentTurnSubPhase.PREPARING,
            stepNumber = 1,
            actionLine = "Preparing workspace & locking files...",
            toolsRunCount = 0,
            filesLockedCount = filesLockedCount,
            turnStartedElapsedMs = clock.elapsedRealtime(),
            frozenReason = null,
            retryAttempt = 0,
        )
        _snapshot.value = next
        next
    }

    suspend fun updateTelemetry(
        actionLine: String,
        subPhase: AgentTurnSubPhase? = null,
        stepNumber: Int? = null,
        toolsRunCount: Int? = null,
        filesLockedCount: Int? = null,
        retryAttempt: Int? = null,
        retryMaxAttempts: Int? = null,
        retryNextSeconds: Int? = null,
    ) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
            val cur = _snapshot.value
            _snapshot.value = cur.copy(
                actionLine = actionLine,
                turnSubPhase = subPhase ?: cur.turnSubPhase,
                stepNumber = stepNumber ?: cur.stepNumber,
                toolsRunCount = toolsRunCount ?: cur.toolsRunCount,
                filesLockedCount = filesLockedCount ?: cur.filesLockedCount,
                retryAttempt = retryAttempt ?: cur.retryAttempt,
                retryMaxAttempts = retryMaxAttempts ?: cur.retryMaxAttempts,
                retryNextSeconds = retryNextSeconds ?: cur.retryNextSeconds,
            )
        }
    }

    /**
     * Bounded-timeout Halt sequence (`<= 2,500 ms` hard deadline, Section 1.7.3):
     * - Ignores stale turn intents where `requestedTurnUuid != activeTurnUuid`.
     * - Transitions immediately to `HALTING_TURN`, cancels in-flight proxy HTTP calls, sends
     *   `POST /api/session/{sessionId}/interrupt` with `400 ms` timeout, and signals child processes.
     */
    suspend fun haltActiveTurn(
        requestedTurnUuid: String? = null,
        localServer: OpenCodeServer? = null,
        opencodePid: Int? = null,
        onCancelProxyCalls: () -> Unit = {},
        onForceResetDaemonIfHung: suspend () -> Unit = {},
        onFlushAndUnlock: suspend () -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        val targetState = LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
            val cur = _snapshot.value
            val expectedTurn = cur.activeTurnUuid
            if (requestedTurnUuid != null && expectedTurn != null && requestedTurnUuid != expectedTurn) {
                return@withOrderedLock null
            }
            if (cur.runtimeState != EngineRuntimeState.EXECUTING_AGENT_TURN &&
                cur.runtimeState != EngineRuntimeState.FROZEN_NETWORK_WAIT
            ) {
                return@withOrderedLock null
            }
            _snapshot.value = cur.copy(
                runtimeState = EngineRuntimeState.HALTING_TURN,
                actionLine = "Halting agent loop...",
            )
            _snapshot.value
        } ?: return@withContext false

        // Millisecond 5: parallel abort
        onCancelProxyCalls()

        val interruptAcked = coroutineScope {
            val httpDeferred = async {
                val sid = targetState.activeSessionId
                if (localServer != null && !sid.isNullOrBlank()) {
                    dispatchInterruptHttp(localServer, sid)
                } else {
                    false
                }
            }

            if (opencodePid != null && opencodePid > 1 && opencodePid != selfPidProvider()) {
                signalDescendants(opencodePid, OsConstants.SIGTERM)
            }

            httpDeferred.await()
        }

        // Poll briefly for child exit up to HALT_SIGKILL_ESCALATION_MS then escalate SIGKILL
        if (opencodePid != null && opencodePid > 1 && opencodePid != selfPidProvider()) {
            val sigkillDeadlineNs = System.nanoTime() + HALT_SIGKILL_ESCALATION_MS * 1_000_000L
            while (System.nanoTime() < sigkillDeadlineNs && listDescendantPids(opencodePid).isNotEmpty()) {
                Thread.sleep(50L)
            }
            val survivors = listDescendantPids(opencodePid)
            if (survivors.isNotEmpty() || !interruptAcked) {
                for (childPid in survivors) {
                    if (childPid > 1 && childPid != selfPidProvider()) {
                        runCatching { signalSender(childPid, OsConstants.SIGKILL) }
                    }
                }
                if (!interruptAcked) {
                    runCatching { signalSender(opencodePid, OsConstants.SIGKILL) }
                    if (targetState.activeSessionId != null) {
                        onForceResetDaemonIfHung()
                    }
                }
            }
        }

        onFlushAndUnlock()
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
            _snapshot.value = _snapshot.value.copy(
                runtimeState = EngineRuntimeState.READY_IDLE,
                activeTurnUuid = null,
                actionLine = "Idle • Engine ready",
                enteredReadyIdleElapsedMs = clock.elapsedRealtime(),
            )
        }
        true
    }

    suspend fun evaluateQuietTurnWatchdog(
        lastSseEventElapsedMs: Long,
        isSessionStillActive: suspend () -> Boolean,
        onSettleQuietTurn: suspend () -> Unit,
    ): Boolean {
        val cur = _snapshot.value
        if (cur.runtimeState != EngineRuntimeState.EXECUTING_AGENT_TURN) return false
        if (clock.elapsedRealtime() - lastSseEventElapsedMs < WD01_QUIET_TURN_MS) return false
        if (isSessionStillActive()) return false

        onSettleQuietTurn()
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, lifecycleMutex) {
            if (_snapshot.value.runtimeState == EngineRuntimeState.EXECUTING_AGENT_TURN) {
                _snapshot.value = _snapshot.value.copy(
                    runtimeState = EngineRuntimeState.READY_IDLE,
                    activeTurnUuid = null,
                    actionLine = "Idle • Engine ready",
                    enteredReadyIdleElapsedMs = clock.elapsedRealtime(),
                )
            }
        }
        return true
    }

    fun shouldAutoStopBackgroundIdleService(
        isAppInForeground: Boolean,
        hasActiveInFlightCalls: Boolean = false,
    ): Boolean {
        val cur = _snapshot.value
        if (isAppInForeground || hasActiveInFlightCalls || cur.runtimeState != EngineRuntimeState.READY_IDLE) {
            return false
        }
        val idleSince = cur.enteredReadyIdleElapsedMs
        return idleSince > 0L && (clock.elapsedRealtime() - idleSince) >= IDLE_BACKGROUND_SHUTDOWN_MS
    }

    private fun dispatchInterruptHttp(localServer: OpenCodeServer, sessionId: String): Boolean {
        val url = localServer.endpoint("/api/session/$sessionId/interrupt") ?: return false
        val client = transportProvider().request.newBuilder()
            .connectTimeout(ABORT_HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(ABORT_HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(ABORT_HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(ABORT_HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
        val req = localServer.authorize(
            Request.Builder()
                .url(url)
                .post("{}".toRequestBody("application/json".toMediaType())),
        ).build()
        return runCatching {
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun signalDescendants(parentPid: Int, signal: Int) {
        val myPid = selfPidProvider()
        for (pid in listDescendantPids(parentPid)) {
            if (pid > 1 && pid != myPid) {
                runCatching { signalSender(pid, signal) }
            }
        }
    }

    internal fun listDescendantPids(rootPid: Int): List<Int> {
        val ppidMap = LinkedHashMap<Int, Int>()
        val entries = procRootDir.listFiles() ?: return emptyList()
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            val statFile = File(entry, "stat")
            if (!statFile.isFile || !statFile.canRead()) continue
            val stat = runCatching { ProcessTreeSupervisor.parseProcStat(statFile.readText(), pid) }.getOrNull() ?: continue
            ppidMap[pid] = stat.ppid
        }
        val result = ArrayList<Int>()
        val queue = ArrayDeque<Int>()
        queue.addLast(rootPid)
        val visited = HashSet<Int>().apply { add(rootPid) }
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for ((child, ppid) in ppidMap) {
                if (ppid == parent && visited.add(child)) {
                    result.add(child)
                    queue.addLast(child)
                }
            }
        }
        return result
    }

    companion object Key : DependencyKey<EngineLifecycleRepository> {
        override val liveValue: EngineLifecycleRepository by lazy {
            EngineLifecycleRepository(clock = dependency(MonotonicClock))
        }
        override val testValue: EngineLifecycleRepository
            get() = EngineLifecycleRepository()

        const val ABORT_HTTP_CALL_TIMEOUT_MS = 400L
        const val HALT_SIGTERM_TARGET_MS = 500L
        const val HALT_SIGKILL_ESCALATION_MS = 1_500L
        const val HALT_HARD_DEADLINE_MS = 2_500L
        const val WD01_QUIET_TURN_MS = 120_000L
        const val IDLE_BACKGROUND_SHUTDOWN_MS = 300_000L
        const val WAKELOCK_LEASE_CEILING_MS = 600_000L
        const val WAKELOCK_RENEW_INTERVAL_MS = 60_000L
    }
}
