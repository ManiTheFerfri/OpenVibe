// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.network.proxy

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.WorkspaceProjectDao
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/** Canonical 6-state `NetworkTurnResilienceState` DFSM (`Section 14.2`). */
enum class NetworkTurnResilienceState {
    NOMINAL_CONNECTED,
    DISPATCHING_ATTEMPT,
    WAITING_BACKOFF_TIMER,
    FROZEN_CONNECTION_LOST,
    RESUMING_FROM_FREEZE,
    ABORTED_BY_USER,
}

data class NetworkResilienceUiSnapshot(
    val state: NetworkTurnResilienceState = NetworkTurnResilienceState.NOMINAL_CONNECTED,
    val activeTurnUuid: String? = null,
    val activeProjectUuid: String? = null,
    val retryAttempt: Int = 0,
    val maxRetryAttempts: Int = NetworkResilienceCoordinator.RETRY_DELAYS_SECONDS.size,
    val nextRetryElapsedMs: Long = 0L,
    val retryNotBeforeEpochMs: Long? = null,
    val frozenSinceEpochMs: Long? = null,
    val frozenSnapshotBytes: Long = 0L,
    val lastErrorSummary: String? = null,
    val isCaptivePortal: Boolean = false,
    val cumulativeFrozenBytesWarning: Boolean = false,
    val contextExhaustedSessionId: String? = null,
    val contextExhaustedModelId: String? = null,
)

data class ContextHandoverSource(
    val originalUserPrompt: String,
    val reasoningSummary: String,
    val completedToolsDigest: List<String>,
)

class CrossProviderFamilyResumeException(
    val snapshotProxySlug: String,
    val activeProfileProxySlug: String,
) : IllegalStateException(
    "Frozen snapshot belongs to '$snapshotProxySlug', incompatible with current '$activeProfileProxySlug'; restart turn cleanly.",
)

/**
 * Coordinates the 6-state `NetworkTurnResilienceState` DFSM, `11`-dispatch (`10`-stage) monotonic
 * `elapsedRealtime()` Doze deadlines, max `1` fast-forward retry per stage under flapping,
 * immediate freeze on `Retry-After > 600 s`, encrypted snapshot replay validation across profiles,
 * and OpenCode V2 `"Summarize & Continue"` handover over `POST /api/session` +
 * `POST /api/session/{id}/prompt` (`TC-12..TC-15`, `TC-32`, Section 3.2–3.7).
 */
class NetworkResilienceCoordinator(
    private val filesDir: File,
    private val snapshotSealer: FrozenRequestSnapshotSealer,
    private val preferencesRepository: OpenVibePreferencesRepository,
    private val projectDao: WorkspaceProjectDao? = null,
    private val openCodeClient: OpenCodeClient = OpenCodeClient.liveValue,
    private val localServerProvider: () -> OpenCodeServer? = { null },
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    private val stateLock = Any()
    private val _uiState = MutableStateFlow(NetworkResilienceUiSnapshot())
    val uiState: StateFlow<NetworkResilienceUiSnapshot> = _uiState.asStateFlow()

    @Volatile
    private var lastFastForwardStage: Int = -1

    @Volatile
    private var networkAvailable: Boolean = true

    fun beginDispatchingTurn(projectUuid: String, turnUuid: String) {
        synchronized(stateLock) {
            lastFastForwardStage = -1
            _uiState.value = NetworkResilienceUiSnapshot(
                state = NetworkTurnResilienceState.DISPATCHING_ATTEMPT,
                activeProjectUuid = projectUuid,
                activeTurnUuid = turnUuid,
                retryAttempt = 0,
            )
        }
    }

    fun markTurnSucceeded() {
        synchronized(stateLock) {
            lastFastForwardStage = -1
            _uiState.value = NetworkResilienceUiSnapshot(
                state = NetworkTurnResilienceState.NOMINAL_CONNECTED,
            )
        }
    }

    /**
     * Incorporates OpenCode's native `session.retry.scheduled` SSE event or proxy `ClassifiedFault`
     * into monotonic Doze-safe deadlines and `FROZEN_CONNECTION_LOST` transitions (`TC-12`).
     */
    fun onRetryScheduledOrFault(
        projectUuid: String,
        turnUuid: String,
        fault: ClassifiedFault,
        attemptIndex: Int = _uiState.value.retryAttempt + 1,
        nextRetryAtMsFromServer: Long? = null,
    ): NetworkResilienceUiSnapshot {
        val snapFile = snapshotSealer.snapshotFile(projectUuid)
        val snapBytes = if (snapFile.isFile) snapFile.length() else 0L
        val warnLargeFreeze = snapshotSealer.isCumulativeStorageOverWarnThreshold()

        synchronized(stateLock) {
            if (fault.code == UpstreamFaultCode.CONTEXT_EXHAUSTED_DETECTED) {
                val cur = _uiState.value
                val updated = cur.copy(
                    state = NetworkTurnResilienceState.FROZEN_CONNECTION_LOST,
                    activeProjectUuid = projectUuid,
                    activeTurnUuid = turnUuid,
                    frozenSinceEpochMs = clock.currentTimeMillis(),
                    frozenSnapshotBytes = snapBytes,
                    lastErrorSummary = fault.message,
                    cumulativeFrozenBytesWarning = warnLargeFreeze,
                    contextExhaustedSessionId = cur.contextExhaustedSessionId ?: turnUuid,
                )
                _uiState.value = updated
                return updated
            }

            if (fault.category == UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR) {
                val updated = _uiState.value.copy(
                    state = NetworkTurnResilienceState.ABORTED_BY_USER,
                    activeProjectUuid = projectUuid,
                    activeTurnUuid = turnUuid,
                    lastErrorSummary = fault.message,
                )
                _uiState.value = updated
                return updated
            }

            val retryAfterSec = fault.retryAfterSeconds
            if (retryAfterSec != null && retryAfterSec > FREEZE_RETRY_AFTER_THRESHOLD_SECONDS) {
                val nowEpoch = clock.currentTimeMillis()
                val updated = NetworkResilienceUiSnapshot(
                    state = NetworkTurnResilienceState.FROZEN_CONNECTION_LOST,
                    activeProjectUuid = projectUuid,
                    activeTurnUuid = turnUuid,
                    retryAttempt = attemptIndex,
                    nextRetryElapsedMs = 0L,
                    retryNotBeforeEpochMs = nowEpoch + retryAfterSec * 1_000L,
                    frozenSinceEpochMs = nowEpoch,
                    frozenSnapshotBytes = snapBytes,
                    lastErrorSummary = fault.message,
                    isCaptivePortal = fault.code == UpstreamFaultCode.CAPTIVE_PORTAL_DETECTED,
                    cumulativeFrozenBytesWarning = warnLargeFreeze,
                )
                _uiState.value = updated
                return updated
            }

            if (attemptIndex > RETRY_DELAYS_SECONDS.size) {
                val updated = NetworkResilienceUiSnapshot(
                    state = NetworkTurnResilienceState.FROZEN_CONNECTION_LOST,
                    activeProjectUuid = projectUuid,
                    activeTurnUuid = turnUuid,
                    retryAttempt = attemptIndex,
                    frozenSinceEpochMs = clock.currentTimeMillis(),
                    frozenSnapshotBytes = snapBytes,
                    lastErrorSummary = fault.message,
                    isCaptivePortal = fault.code == UpstreamFaultCode.CAPTIVE_PORTAL_DETECTED,
                    cumulativeFrozenBytesWarning = warnLargeFreeze,
                )
                _uiState.value = updated
                return updated
            }

            val serverDelayMs = if (nextRetryAtMsFromServer != null) {
                (nextRetryAtMsFromServer - clock.currentTimeMillis()).coerceAtLeast(1_000L)
            } else {
                delaySecondsForStage(attemptIndex) * 1_000L
            }
            val deadlineElapsed = clock.elapsedRealtime() + serverDelayMs
            val updated = NetworkResilienceUiSnapshot(
                state = NetworkTurnResilienceState.WAITING_BACKOFF_TIMER,
                activeProjectUuid = projectUuid,
                activeTurnUuid = turnUuid,
                retryAttempt = attemptIndex,
                nextRetryElapsedMs = deadlineElapsed,
                lastErrorSummary = fault.message,
                isCaptivePortal = fault.code == UpstreamFaultCode.CAPTIVE_PORTAL_DETECTED,
                cumulativeFrozenBytesWarning = warnLargeFreeze,
            )
            _uiState.value = updated
            return updated
        }
    }

    /**
     * Evaluates whether a network availability restoration should fast-forward the current backoff
     * stage (`max 1 fast-forward retry per stage`, preventing flapping amplification `TC-12`) or
     * resume a frozen turn.
     */
    fun onNetworkRestored(): Boolean {
        synchronized(stateLock) {
            networkAvailable = true
            val cur = _uiState.value
            when (cur.state) {
                NetworkTurnResilienceState.WAITING_BACKOFF_TIMER -> {
                    if (lastFastForwardStage == cur.retryAttempt) {
                        // Already fast-forwarded once in this backoff stage; wait out monotonic deadline
                        return false
                    }
                    lastFastForwardStage = cur.retryAttempt
                    _uiState.value = cur.copy(
                        state = NetworkTurnResilienceState.DISPATCHING_ATTEMPT,
                        nextRetryElapsedMs = clock.elapsedRealtime(),
                    )
                    return true
                }
                NetworkTurnResilienceState.FROZEN_CONNECTION_LOST -> {
                    val notBefore = cur.retryNotBeforeEpochMs
                    if (notBefore != null && clock.currentTimeMillis() < notBefore) {
                        return false
                    }
                    _uiState.value = cur.copy(state = NetworkTurnResilienceState.RESUMING_FROM_FREEZE)
                    return true
                }
                else -> return false
            }
        }
    }

    fun onNetworkLost() {
        networkAvailable = false
    }

    fun canDispatchWaitingAttemptNow(): Boolean {
        val cur = _uiState.value
        return cur.state == NetworkTurnResilienceState.WAITING_BACKOFF_TIMER &&
            clock.elapsedRealtime() >= cur.nextRetryElapsedMs
    }

    /**
     * Phase 3 collaborator (`Section 3.7.2`): verifies encrypted snapshot + same provider proxy
     * family compatibility (`ZEN_FREE_TIER <-> ZEN_PRO_BYOK` permitted; cross-family blocked).
     */
    suspend fun retryFrozenTurnNow(
        projectUuid: String,
        turnUuid: String,
    ): Result<FrozenRequestSnapshotPayload> = runCatching {
        val payload = snapshotSealer.unsealSnapshot(projectUuid, turnUuid)
            ?: throw IllegalStateException("No matching frozen_request.snapshot found for project=$projectUuid turn=$turnUuid")

        val prefs = preferencesRepository.current()
        val expectedProxySlug = proxySlugForProfile(prefs.apiProfile)
        if (payload.providerProxySlug != expectedProxySlug) {
            throw CrossProviderFamilyResumeException(payload.providerProxySlug, expectedProxySlug)
        }

        synchronized(stateLock) {
            _uiState.value = _uiState.value.copy(
                state = NetworkTurnResilienceState.RESUMING_FROM_FREEZE,
                activeProjectUuid = projectUuid,
                activeTurnUuid = turnUuid,
                retryNotBeforeEpochMs = null,
            )
        }
        payload
    }

    fun abortTurnByUser() {
        synchronized(stateLock) {
            lastFastForwardStage = -1
            _uiState.value = NetworkResilienceUiSnapshot(
                state = NetworkTurnResilienceState.ABORTED_BY_USER,
            )
        }
    }

    /**
     * `"Summarize & Continue"` handover (`Section 3.6`, `TC-32`): builds a `<= 8,000`-char
     * summary from `active_turn.wal`/handover source + `git status`/`diff`, creates a fresh
     * OpenCode session via `POST /api/session`, updates `cached_opencode_session_id`, and submits
     * via `POST /api/session/{newSessionID}/prompt`.
     */
    suspend fun summarizeAndContinueContext(
        projectUuid: String,
        saturatedSessionId: String,
        handoverSource: ContextHandoverSource = ContextHandoverSource("", "", emptyList()),
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val server = requireNotNull(localServerProvider()) {
                "OpenCode local server handle unavailable for Summarize & Continue"
            }
            val projectDir = "/workspace/$projectUuid"
            val internalWsDir = File(File(filesDir, "workspace"), projectUuid)
            val summaryText = buildBoundedHandoverSummary(
                saturatedSessionId = saturatedSessionId,
                source = handoverSource,
                workspaceDir = internalWsDir,
            )

            val newSession = openCodeClient.createSession(server, projectDir, null)
            projectDao?.setCachedSessionId(projectUuid, newSession.id)
            openCodeClient.sendDeliveredPrompt(server, newSession.id, summaryText, null)

            synchronized(stateLock) {
                _uiState.value = _uiState.value.copy(
                    state = NetworkTurnResilienceState.NOMINAL_CONNECTED,
                    contextExhaustedSessionId = null,
                    contextExhaustedModelId = null,
                )
            }
            newSession.id
        }
    }

    fun registerNetworkCallback(connectivityManager: ConnectivityManager): ConnectivityManager.NetworkCallback {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val hasNet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (hasNet) {
                    onNetworkRestored()
                }
            }

            override fun onLost(network: Network) {
                onNetworkLost()
            }
        }
        connectivityManager.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            callback,
        )
        return callback
    }

    fun computeTotalFrozenSnapshotBytes(): Long =
        snapshotSealer.totalSnapshotsBytes()

    companion object Key : DependencyKey<NetworkResilienceCoordinator> {
        override val liveValue: NetworkResilienceCoordinator by lazy {
            val ctx = dependency(AppContext)
            val appFilesRoot = File(ctx.filesDir, "openvibe")
            NetworkResilienceCoordinator(
                filesDir = appFilesRoot,
                snapshotSealer = FrozenRequestSnapshotSealer(appFilesRoot),
                preferencesRepository = dependency(OpenVibePreferencesRepository),
                projectDao = dependency(OpenVibeCoreDatabase).workspaceProjectDao(),
                openCodeClient = dependency(OpenCodeClient),
                clock = dependency(MonotonicClock),
            )
        }

        val RETRY_DELAYS_SECONDS = listOf(3L, 6L, 15L, 30L, 60L, 120L, 240L, 360L, 480L, 600L)
        const val FREEZE_RETRY_AFTER_THRESHOLD_SECONDS = 600L
        const val FROZEN_SNAPSHOT_WARN_CEILING_BYTES = 524_288_000L // 500 MiB
        const val CONTEXT_HANDOVER_MAX_CHARS = 8_000

        fun delaySecondsForStage(attemptIndex: Int): Long {
            val idx = (attemptIndex - 1).coerceIn(0, RETRY_DELAYS_SECONDS.lastIndex)
            return RETRY_DELAYS_SECONDS[idx]
        }

        fun proxySlugForProfile(profile: ApiProfile): String = when (profile) {
            ApiProfile.ZEN_FREE_TIER, ApiProfile.ZEN_PRO_BYOK -> "opencode"
            ApiProfile.ANTHROPIC_BYOK -> "anthropic"
            ApiProfile.OPENAI_BYOK -> "openai"
            ApiProfile.GEMINI_BYOK -> "gemini"
            ApiProfile.OPENROUTER_BYOK -> "openrouter"
            ApiProfile.CUSTOM_OPENAI_BYOK -> "custom"
        }

        fun buildBoundedHandoverSummary(
            saturatedSessionId: String,
            source: ContextHandoverSource,
            workspaceDir: File,
        ): String {
            val gitStatus = runGitBounded(workspaceDir, "status", "--short")
            val gitDiff = runGitBounded(workspaceDir, "diff", "--stat")
            val full = buildString {
                append("[CONTEXT HANDOVER FROM SESSION ").append(saturatedSessionId).append("]\n")
                if (source.originalUserPrompt.isNotBlank()) {
                    append("## Original Task\n").append(source.originalUserPrompt.take(2_500)).append("\n\n")
                }
                if (source.reasoningSummary.isNotBlank()) {
                    append("## Latest Progress & Reasoning\n").append(source.reasoningSummary.take(2_000)).append("\n\n")
                }
                if (source.completedToolsDigest.isNotEmpty()) {
                    append("## Completed Tool Calls\n")
                    source.completedToolsDigest.takeLast(12).forEach { line ->
                        append("- ").append(line.take(220)).append('\n')
                    }
                    append('\n')
                }
                if (gitStatus.isNotBlank()) {
                    append("## git status --short\n").append(gitStatus.take(1_200)).append("\n\n")
                }
                if (gitDiff.isNotBlank()) {
                    append("## git diff --stat\n").append(gitDiff.take(1_200)).append("\n\n")
                }
                append("Continue completing the remaining work concisely without repeating completed edits.")
            }
            return if (full.length <= CONTEXT_HANDOVER_MAX_CHARS) {
                full
            } else {
                full.take(CONTEXT_HANDOVER_MAX_CHARS - 16) + "\n...[TRUNCATED]"
            }
        }

        private fun runGitBounded(dir: File, vararg args: String): String {
            if (!File(dir, ".git").exists()) return ""
            return runCatching {
                val proc = ProcessBuilder(listOf("git") + args)
                    .directory(dir)
                    .redirectErrorStream(true)
                    .start()
                runCatching { proc.outputStream.close() }
                val sb = StringBuilder()
                val readerThread = Thread(
                    {
                        runCatching {
                            proc.inputStream.bufferedReader().use { reader ->
                                val buf = CharArray(1024)
                                while (sb.length < 4_096) {
                                    val n = reader.read(buf)
                                    if (n < 0) break
                                    val room = (4_096 - sb.length).coerceAtMost(n)
                                    if (room > 0) sb.append(buf, 0, room)
                                }
                            }
                        }
                    },
                    "openvibe-git-handover-reader",
                ).apply {
                    isDaemon = true
                    start()
                }
                val finished = proc.waitFor(2, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                }
                readerThread.join(500L)
                if (finished && proc.exitValue() == 0) sb.toString().trim() else ""
            }.getOrDefault("")
        }
    }
}
