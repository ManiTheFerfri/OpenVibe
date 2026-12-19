// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.engine.bootstrap.BootstrapFailureReason
import ai.openvibe.android.engine.bootstrap.GitProxyRule
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.service.EngineControlBridge
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class OpenChamberHealthStatus(
    val statusOk: Boolean,
    val isOpenCodeReady: Boolean,
    val openchamberVersion: String = "",
    val serverId: String = "",
)

data class OpenChamberHealthProbeResult(
    val status: OpenChamberHealthStatus?,
    val diagnostic: String? = null,
)

data class OpenChamberNotificationEvent(
    val title: String,
    val body: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

sealed interface OpenChamberServerState {
    data object Stopped : OpenChamberServerState
    data class Starting(val stage: String, val workspaceGuestDir: String) : OpenChamberServerState
    data class Running(
        val baseUrl: String,
        val port: Int,
        val uiPassword: String,
        val workspaceGuestDir: String,
        val workspaceHostDir: String,
        val opencodeReady: Boolean,
        val openchamberVersion: String = "2.10.2",
        val serverId: String = "",
        val prootPid: Int = -1,
        val instanceId: String = "",
    ) : OpenChamberServerState

    data class Failed(
        val message: String,
        val allowRetry: Boolean = true,
    ) : OpenChamberServerState
}

interface ManagedProcess {
    val pidCompat: Int
    val isAlive: Boolean
    val exitCodeOrNull: Int?
    fun readOutputLines(onLine: (String) -> Unit): Thread
    fun destroyTree(scanner: ProotProcessScanner?)
}

private class JvmManagedProcess(
    private val process: Process,
) : ManagedProcess {
    override val pidCompat: Int = OpenChamberServerManager.discoverPidCompat(process)
    override val isAlive: Boolean get() = process.isAlive
    override val exitCodeOrNull: Int?
        get() = if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()

    override fun readOutputLines(onLine: (String) -> Unit): Thread =
        Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { onLine(it) }
                }
            } catch (_: Throwable) {
            }
        }, "OpenVibe-OpenChamber-Log").apply {
            isDaemon = true
            start()
        }

    override fun destroyTree(scanner: ProotProcessScanner?) {
        runCatching { process.outputStream.close() }
        runCatching { process.destroy() }
        if (!runCatching { process.waitFor(700L, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(500L, TimeUnit.MILLISECONDS) }
        }
        runCatching { scanner?.reapOrphanedDaemons(waitMs = 300L) }
    }
}

fun interface OpenChamberProcessStarter {
    fun start(spec: OpenChamberLaunchSpec): ManagedProcess
}

fun interface OpenChamberHealthProber {
    fun probeHealth(port: Int): OpenChamberHealthStatus?
    fun lastDiagnostic(): String? = null
    fun probeHealthWithDiagnostic(port: Int): OpenChamberHealthProbeResult {
        val status = probeHealth(port)
        return OpenChamberHealthProbeResult(status = status, diagnostic = if (status?.statusOk == true) null else lastDiagnostic())
    }
}

object DefaultOpenChamberProcessStarter : OpenChamberProcessStarter {
    override fun start(spec: OpenChamberLaunchSpec): ManagedProcess {
        val pb = ProcessBuilder(spec.args).apply {
            redirectErrorStream(true)
            environment().clear()
            environment().putAll(spec.hostEnv)
        }
        return JvmManagedProcess(pb.start())
    }
}

object LoopbackOpenChamberHealthProber : OpenChamberHealthProber {
    private const val MAX_HEALTH_BODY_BYTES = 16_384
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var lastDiag: String? = null

    override fun lastDiagnostic(): String? = lastDiag

    override fun probeHealth(port: Int): OpenChamberHealthStatus? =
        probeHealthWithDiagnostic(port).status

    override fun probeHealthWithDiagnostic(port: Int): OpenChamberHealthProbeResult = try {
        val conn = (URL("http://127.0.0.1:$port/health").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2_000
            readTimeout = 5_000
            instanceFollowRedirects = false
            useCaches = false
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val diag = "HTTP $code"
                lastDiag = diag
                return OpenChamberHealthProbeResult(status = null, diagnostic = diag)
            }
            val body = readBoundedUtf8(conn.inputStream, MAX_HEALTH_BODY_BYTES)
                ?: return OpenChamberHealthProbeResult(
                    status = null,
                    diagnostic = "Health response exceeded $MAX_HEALTH_BODY_BYTES bytes",
                ).also { lastDiag = it.diagnostic }
            val obj = json.parseToJsonElement(body).jsonObject
            val status = obj["status"]?.jsonPrimitive?.content ?: ""
            val ready = obj["isOpenCodeReady"]?.jsonPrimitive?.booleanOrNull ?: false
            val ver = obj["openchamberVersion"]?.jsonPrimitive?.content ?: ""
            val serverId = obj["serverId"]?.jsonPrimitive?.content ?: ""
            val statusOk = status.equals("ok", ignoreCase = true)
            val diag = if (statusOk) null else "status='$status'"
            lastDiag = diag
            OpenChamberHealthProbeResult(
                status = OpenChamberHealthStatus(
                    statusOk = statusOk,
                    isOpenCodeReady = ready,
                    openchamberVersion = ver,
                    serverId = serverId,
                ),
                diagnostic = diag,
            )
        } finally {
            conn.disconnect()
        }
    } catch (err: Throwable) {
        val diag = "${err.javaClass.simpleName}: ${err.message?.take(100).orEmpty()}"
        lastDiag = diag
        OpenChamberHealthProbeResult(status = null, diagnostic = diag)
    }

    private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(2048)
        var total = 0
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

data class OpenChamberStartConfig(
    val synthesizedConfig: SynthesizedGuestConfig,
    val workspaceGuestDir: String,
    val workspaceHostDir: String,
    val extraBindMounts: List<Pair<String, String>> = emptyList(),
    val gitProxyRules: List<GitProxyRule> = emptyList(),
    val totalRamBytes: Long = GuestConfigSynthesizer.DEFAULT_ASSUMED_RAM_BYTES,
    val userName: String = "OpenVibe Developer",
    val userEmail: String = "openvibe@localhost",
)

/**
 * Supervises OpenVibe's single local PRoot `@openchamber/web` daemon.
 */
class OpenChamberServerManager(
    private val filesDir: File,
    private val specBuilder: OpenChamberLaunchSpecBuilder,
    private val preferencesRepository: OpenVibePreferencesRepository,
    private val lifecycleRepository: EngineLifecycleRepository? = null,
    private val processScanner: ProotProcessScanner = ProotProcessScanner(filesDir),
    private val processStarter: OpenChamberProcessStarter = DefaultOpenChamberProcessStarter,
    private val healthProber: OpenChamberHealthProber = LoopbackOpenChamberHealthProber,
    private val portAllocator: () -> Int = { OpenChamberPorts.reserveOpenChamberPort() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onDesktopNotification: (OpenChamberNotificationEvent) -> Unit = {},
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<OpenChamberServerState>(OpenChamberServerState.Stopped)
    val state: StateFlow<OpenChamberServerState> = _state.asStateFlow()

    private val recentLogs = ArrayDeque<String>(MAX_LOG_LINES)
    @Volatile
    private var activeProcess: ManagedProcess? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var monitorJob: Job? = null
    private val oomOrCrashCount = AtomicInteger(0)
    private val activeStartJob = AtomicReference<Job?>(null)
    private val startGeneration = AtomicLong(0L)
    private val openCodeUnhealthySinceElapsedMs = AtomicLong(0L)

    @Volatile
    private var explicitStopRequested = false

    fun logsSnapshot(limit: Int = 200): List<String> = synchronized(recentLogs) {
        val dropCount = (recentLogs.size - limit).coerceAtLeast(0)
        recentLogs.drop(dropCount)
    }

    suspend fun startOrReuse(config: OpenChamberStartConfig): Result<OpenChamberServerState.Running> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val cur = _state.value
                val proc = activeProcess
                if (cur is OpenChamberServerState.Running &&
                    proc != null &&
                    proc.isAlive &&
                    cur.workspaceGuestDir == config.workspaceGuestDir
                ) {
                    val liveHealth = healthProber.probeHealthWithDiagnostic(cur.port).status
                    if (liveHealth?.statusOk == true &&
                        (cur.serverId.isEmpty() || liveHealth.serverId.isEmpty() || cur.serverId == liveHealth.serverId)
                    ) {
                        val nowElapsedMs = clock.elapsedRealtime()
                        if (liveHealth.isOpenCodeReady) {
                            openCodeUnhealthySinceElapsedMs.set(0L)
                            return@withLock Result.success(cur.copy(opencodeReady = true))
                        }
                        val unhealthySince = openCodeUnhealthySinceElapsedMs.get()
                        val stuckTooLong = unhealthySince > 0L && (nowElapsedMs - unhealthySince) >= OPENCODE_STUCK_REUSE_THRESHOLD_MS
                        if (!stuckTooLong) {
                            return@withLock Result.success(cur.copy(opencodeReady = false))
                        }
                        appendLogLine("[OpenVibe] OpenCode remained unresponsive; restarting local engine...")
                    }
                }
                startLocked(config)
            }
        }

    suspend fun restart(config: OpenChamberStartConfig): Result<OpenChamberServerState.Running> =
        withContext(Dispatchers.IO) {
            startGeneration.incrementAndGet()
            activeStartJob.getAndSet(null)?.cancel()
            mutex.withLock {
                startLocked(config)
            }
        }

    suspend fun stop() = withContext(Dispatchers.IO) {
        explicitStopRequested = true
        startGeneration.incrementAndGet()
        activeStartJob.getAndSet(null)?.cancel()
        mutex.withLock {
            stopLocked(reapOrphans = true)
            _state.value = OpenChamberServerState.Stopped
            lifecycleRepository?.transitionState(EngineRuntimeState.STOPPED) {
                it.copy(actionLine = "Engine stopped")
            }
        }
    }

    private suspend fun startLocked(config: OpenChamberStartConfig): Result<OpenChamberServerState.Running> {
        val myGen = startGeneration.incrementAndGet()
        val myJob = currentCoroutineContext()[Job]
        activeStartJob.set(myJob)
        try {
            stopLocked(reapOrphans = false)
            synchronized(recentLogs) { recentLogs.clear() }
            openCodeUnhealthySinceElapsedMs.set(0L)
            explicitStopRequested = false
            _state.value = OpenChamberServerState.Starting(
                stage = "Starting OpenChamber & OpenCode engine...",
                workspaceGuestDir = config.workspaceGuestDir,
            )
            lifecycleRepository?.transitionState(EngineRuntimeState.SPAWNING_PROOT_DAEMON) {
                it.copy(
                    activeProjectUuid = config.workspaceGuestDir,
                    activeProjectDisplayName = config.workspaceGuestDir.substringAfterLast('/'),
                    actionLine = "Starting OpenChamber engine...",
                )
            }

            // Reap any leftover orphan PRoot/OpenChamber processes from an ungraceful previous kill (single scan)
            runCatching { processScanner.reapOrphanedDaemons(waitMs = 500L) }
            // Clear stale OpenChamber managed-opencode PID registry files after reaping owned daemons
            // so Android PID reuse across UIDs cannot make recoverOrphanedProcess() fail with EPERM/EACCES.
            val staleRegistryDir = File(filesDir, "runtime/guest_home")
            if (!SafeGuestFileIo.isSymbolicLink(staleRegistryDir)) {
                val cleared = clearStaleOpenChamberManagedRegistry(staleRegistryDir)
                if (cleared > 0) {
                    appendLogLine("[OpenVibe] Cleared $cleared stale OpenChamber managed-opencode registry record(s)")
                }
            }

            val prefs = preferencesRepository.current()
            var seccompCompat = prefs.prootDisableSeccompCompat
            var lastError: Throwable? = null
            var lastProbeDiag: String? = null

            for (attempt in 0..1) {
                currentCoroutineContext().ensureActive()
                if (startGeneration.get() != myGen) {
                    throw CancellationException("OpenChamber start superseded")
                }

                val port = portAllocator()
                val guestHomeDir = File(filesDir, "runtime/guest_home")
                if (SafeGuestFileIo.isSymbolicLink(guestHomeDir)) {
                    lastError = SecurityException("Refusing to use symlinked guest home directory: ${guestHomeDir.path}")
                    break
                }
                guestHomeDir.mkdirs()
                try {
                    writeGuestHomeGitConfig(
                        guestHomeDir = guestHomeDir,
                        workspaceGuestDir = config.workspaceGuestDir,
                        userName = config.userName,
                        userEmail = config.userEmail,
                        gitProxyRules = config.gitProxyRules,
                    )
                } catch (err: SecurityException) {
                    lastError = err
                    break
                }

                val spec = specBuilder.buildLaunchSpec(
                    port = port,
                    synthesizedConfig = config.synthesizedConfig,
                    workspaceGuestDir = config.workspaceGuestDir,
                    workspaceHostDir = config.workspaceHostDir,
                    extraBindMounts = config.extraBindMounts,
                    totalRamBytes = config.totalRamBytes,
                    oomKillCount = oomOrCrashCount.get(),
                    disableSeccompCompat = seccompCompat,
                )

                val process = try {
                    processStarter.start(spec)
                } catch (err: Throwable) {
                    lastError = err
                    break
                }
                activeProcess = process
                readerThread = process.readOutputLines { line ->
                    synchronized(recentLogs) {
                        if (recentLogs.size >= MAX_LOG_LINES) recentLogs.removeFirst()
                        recentLogs.addLast(line)
                    }
                    parseDesktopNotify(line)?.let { ev ->
                        onDesktopNotification(ev)
                    }
                }

                // Poll /health with monotonic clock and adaptive backoff (120ms -> 250ms -> 500ms)
                val startElapsedMs = clock.elapsedRealtime()
                val deadlineElapsedMs = startElapsedMs + STARTUP_HEALTH_TIMEOUT_MS
                var hitSigsys = false
                var healthyStatus: OpenChamberHealthStatus? = null

                while (clock.elapsedRealtime() < deadlineElapsedMs) {
                    currentCoroutineContext().ensureActive()
                    if (startGeneration.get() != myGen) {
                        stopLocked(reapOrphans = true)
                        throw CancellationException("OpenChamber start superseded")
                    }
                    if (!process.isAlive) {
                        val ec = process.exitCodeOrNull
                        val logs = logsSnapshot(40).joinToString("\n")
                        hitSigsys = ProotSeccompSelfTester.isSigsysExit(ec ?: -1, logs)
                        if (!hitSigsys) {
                            lastError = IllegalStateException(
                                "OpenChamber exited early (code=$ec): ${logs.takeLast(320)}",
                            )
                        }
                        break
                    }
                    val probeResult = healthProber.probeHealthWithDiagnostic(port)
                    val probed = probeResult.status
                    if (probeResult.diagnostic != null) {
                        lastProbeDiag = probeResult.diagnostic
                    }
                    if (probed != null && probed.statusOk) {
                        healthyStatus = probed
                        break
                    }
                    val elapsedMs = clock.elapsedRealtime() - startElapsedMs
                    val pollDelayMs = when {
                        elapsedMs < 3_000L -> HEALTH_POLL_FAST_MS
                        elapsedMs < 15_000L -> HEALTH_POLL_MID_MS
                        else -> HEALTH_POLL_SLOW_MS
                    }
                    delay(pollDelayMs)
                }

                if (healthyStatus != null) {
                    currentCoroutineContext().ensureActive()
                    if (startGeneration.get() != myGen) {
                        stopLocked(reapOrphans = true)
                        throw CancellationException("OpenChamber start superseded")
                    }
                    if (seccompCompat && !prefs.prootDisableSeccompCompat) {
                        preferencesRepository.setSeccompState(
                            disableSeccompCompat = true,
                            buildFingerprint = android.os.Build.FINGERPRINT ?: "",
                            rootfsSha256Hex = prefs.verifiedRootfsSha256Hex,
                        )
                    }
                    val running = OpenChamberServerState.Running(
                        baseUrl = spec.baseUrl,
                        port = spec.port,
                        uiPassword = spec.uiPassword,
                        workspaceGuestDir = spec.guestWorkDir,
                        workspaceHostDir = spec.hostWorkDir,
                        opencodeReady = healthyStatus.isOpenCodeReady,
                        openchamberVersion = healthyStatus.openchamberVersion.ifEmpty { "2.10.2" },
                        serverId = healthyStatus.serverId,
                        prootPid = process.pidCompat,
                        instanceId = UUID.randomUUID().toString(),
                    )
                    _state.value = running
                    if (running.opencodeReady) {
                        openCodeUnhealthySinceElapsedMs.set(0L)
                    } else {
                        openCodeUnhealthySinceElapsedMs.compareAndSet(0L, clock.elapsedRealtime())
                    }
                    lifecycleRepository?.transitionState(EngineRuntimeState.READY_IDLE) {
                        it.copy(
                            activeProjectUuid = spec.guestWorkDir,
                            activeProjectDisplayName = spec.guestWorkDir.substringAfterLast('/').ifEmpty { "OpenVibe" },
                            bootstrapFailureReason = null,
                            actionLine = if (running.opencodeReady) {
                                "OpenChamber ready on 127.0.0.1:${spec.port}"
                            } else {
                                "OpenChamber UI live • Warming OpenCode..."
                            },
                        )
                    }
                    launchBackgroundMonitor(process, spec, config, healthyStatus.serverId)
                    return Result.success(running)
                }

                stopLocked(reapOrphans = true)
                if (hitSigsys && !seccompCompat && attempt == 0) {
                    seccompCompat = true
                    runCatching { Log.w("OpenChamberServer", "Runtime hit SIGSYS; retrying with PROOT_NO_SECCOMP=1") }
                    continue
                }
                if (lastError == null) {
                    val tail = logsSnapshot(25).joinToString(" | ").takeLast(360)
                    val probeNote = lastProbeDiag?.let { " (last probe: $it)" }.orEmpty()
                    lastError = IllegalStateException(
                        "Timed out waiting for OpenChamber /health on 127.0.0.1:$port$probeNote. Logs: $tail",
                    )
                }
                break
            }

            val errMsg = lastError?.message ?: "Failed to start OpenChamber engine"
            _state.value = OpenChamberServerState.Failed(message = errMsg, allowRetry = true)
            lifecycleRepository?.transitionState(EngineRuntimeState.BOOTSTRAP_FAILED) {
                it.copy(
                    bootstrapFailureReason = BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                    actionLine = "OpenChamber failed to start: $errMsg",
                )
            }
            return Result.failure(lastError ?: IllegalStateException(errMsg))
        } catch (cancel: CancellationException) {
            stopLocked(reapOrphans = true)
            throw cancel
        } finally {
            activeStartJob.compareAndSet(myJob, null)
        }
    }

    private fun launchBackgroundMonitor(
        watchedProcess: ManagedProcess,
        spec: OpenChamberLaunchSpec,
        config: OpenChamberStartConfig,
        initialServerId: String,
    ) {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var lastOpenCodeReady = (_state.value as? OpenChamberServerState.Running)?.opencodeReady == true
            var consecutiveHealthFailures = 0
            val healthySinceElapsedMs = clock.elapsedRealtime()
            var crashCountResetDone = false
            while (isActive && activeProcess === watchedProcess) {
                val intervalMs = when {
                    !EngineControlBridge.isAppInForeground -> BACKGROUND_HEALTH_PAUSED_INTERVAL_MS
                    lastOpenCodeReady -> BACKGROUND_HEALTH_INTERVAL_MS
                    else -> 350L
                }
                delay(intervalMs)
                if (!watchedProcess.isAlive) {
                    if (!explicitStopRequested && activeProcess === watchedProcess) {
                        val exitCode = watchedProcess.exitCodeOrNull
                        oomOrCrashCount.updateAndGet { (it + 1).coerceAtMost(4) }
                        val curState = _state.value
                        if (curState is OpenChamberServerState.Running) {
                            _state.value = OpenChamberServerState.Failed(
                                message = "Local OpenChamber process stopped (exit=$exitCode). Tap Restart to recover.",
                                allowRetry = true,
                            )
                            lifecycleRepository?.transitionState(EngineRuntimeState.CRASHED_RECOVERING) {
                                it.copy(
                                    actionLine = "Local engine exited (exit=$exitCode)",
                                    crashRecoveryAttempts = it.crashRecoveryAttempts + 1,
                                )
                            }
                        }
                    }
                    break
                }
                val probeResult = healthProber.probeHealthWithDiagnostic(spec.port)
                val health = probeResult.status
                if (health == null || !health.statusOk) {
                    consecutiveHealthFailures++
                    if (consecutiveHealthFailures >= MAX_CONSECUTIVE_HEALTH_FAILURES && !explicitStopRequested) {
                        val diag = probeResult.diagnostic ?: "unresponsive /health"
                        oomOrCrashCount.updateAndGet { (it + 1).coerceAtMost(4) }
                        _state.value = OpenChamberServerState.Failed(
                            message = "Local OpenChamber engine appears unresponsive ($diag). Tap Restart to recover.",
                            allowRetry = true,
                        )
                        lifecycleRepository?.transitionState(EngineRuntimeState.CRASHED_RECOVERING) {
                            it.copy(
                                actionLine = "Local engine unresponsive ($diag)",
                                crashRecoveryAttempts = it.crashRecoveryAttempts + 1,
                            )
                        }
                        break
                    }
                    continue
                }
                if (initialServerId.isNotEmpty() && health.serverId.isNotEmpty() && health.serverId != initialServerId) {
                    if (!explicitStopRequested) {
                        _state.value = OpenChamberServerState.Failed(
                            message = "Local OpenChamber server identity changed unexpectedly. Tap Restart to recover.",
                            allowRetry = true,
                        )
                        lifecycleRepository?.transitionState(EngineRuntimeState.CRASHED_RECOVERING) {
                            it.copy(
                                actionLine = "Local engine serverId mismatch",
                                crashRecoveryAttempts = it.crashRecoveryAttempts + 1,
                            )
                        }
                    }
                    break
                }
                consecutiveHealthFailures = 0
                if (!crashCountResetDone && (clock.elapsedRealtime() - healthySinceElapsedMs) >= HEALTHY_UPTIME_RESET_MS) {
                    crashCountResetDone = true
                    oomOrCrashCount.set(0)
                }
                if (health.isOpenCodeReady != lastOpenCodeReady) {
                    lastOpenCodeReady = health.isOpenCodeReady
                    if (health.isOpenCodeReady) {
                        openCodeUnhealthySinceElapsedMs.set(0L)
                        appendLogLine("[OpenVibe] OpenCode is responding again.")
                    } else {
                        openCodeUnhealthySinceElapsedMs.compareAndSet(0L, clock.elapsedRealtime())
                        appendLogLine("[OpenVibe] OpenCode stopped responding; OpenChamber is attempting recovery...")
                    }
                    val cur = _state.value
                    if (cur is OpenChamberServerState.Running && cur.port == spec.port) {
                        _state.value = cur.copy(
                            opencodeReady = health.isOpenCodeReady,
                            serverId = health.serverId.ifEmpty { cur.serverId },
                        )
                        if (health.isOpenCodeReady) {
                            lifecycleRepository?.transitionState(EngineRuntimeState.READY_IDLE) {
                                it.copy(
                                    actionLine = "OpenChamber & OpenCode ready • ${config.workspaceGuestDir.substringAfterLast('/')}",
                                )
                            }
                        }
                    }
                } else if (!health.isOpenCodeReady) {
                    openCodeUnhealthySinceElapsedMs.compareAndSet(0L, clock.elapsedRealtime())
                }
            }
        }
    }

    private fun appendLogLine(line: String) {
        synchronized(recentLogs) {
            if (recentLogs.size >= MAX_LOG_LINES) recentLogs.removeFirst()
            recentLogs.addLast(line)
        }
    }

    internal fun clearStaleOpenChamberManagedRegistry(guestHomeDir: File): Int {
        val managedRoot = File(guestHomeDir, ".config/openchamber/managed-opencode")
        if (!managedRoot.exists()) return 0
        // Refuse symlinked ancestors anywhere between guestHomeDir and managed-opencode.
        var cursor: File? = managedRoot
        while (cursor != null && cursor != guestHomeDir) {
            if (SafeGuestFileIo.isSymbolicLink(cursor)) return 0
            cursor = cursor.parentFile
        }
        if (SafeGuestFileIo.isSymbolicLink(guestHomeDir) || !managedRoot.isDirectory) return 0

        var removed = 0
        val stack = ArrayDeque<File>()
        stack.addLast(managedRoot)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (SafeGuestFileIo.isSymbolicLink(child)) continue
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile && (child.name.endsWith(".json") || child.name.contains(".json.tmp-"))) {
                    if (runCatching { child.delete() }.getOrDefault(false)) {
                        removed++
                    }
                }
            }
        }
        return removed
    }

    private fun stopLocked(reapOrphans: Boolean = true) {
        explicitStopRequested = true
        monitorJob?.cancel()
        monitorJob = null
        val proc = activeProcess
        activeProcess = null
        if (proc != null) {
            proc.destroyTree(if (reapOrphans) processScanner else null)
        } else if (reapOrphans) {
            runCatching { processScanner.reapOrphanedDaemons(waitMs = 300L) }
        }
        runCatching { readerThread?.join(300L) }
        readerThread = null
    }

    internal fun writeGuestHomeGitConfig(
        guestHomeDir: File,
        workspaceGuestDir: String,
        userName: String,
        userEmail: String,
        gitProxyRules: List<GitProxyRule>,
    ) {
        val gitConfigFile = File(guestHomeDir, ".gitconfig")
        if (SafeGuestFileIo.isSymbolicLink(guestHomeDir)) {
            throw SecurityException("Refusing to write .gitconfig inside symlinked directory: ${guestHomeDir.path}")
        }
        if (SafeGuestFileIo.isSymbolicLink(gitConfigFile)) {
            throw SecurityException("Refusing to write .gitconfig through symlink: ${gitConfigFile.path}")
        }
        val existing = parseExistingGitUser(gitConfigFile, guestHomeDir)
        val resolvedName = SafeGuestFileIo.sanitizeGitUserField(existing.first, userName)
        val resolvedEmail = SafeGuestFileIo.sanitizeGitUserField(existing.second, userEmail)
        val safeDirs = linkedSetOf(
            "/storage/emulated/0/OpenVibe/projects",
            "/root/projects-private",
        ).apply {
            val trimmed = workspaceGuestDir.trim()
            if (SafeGuestFileIo.isValidGitSafeDirectory(workspaceGuestDir) && trimmed.isNotEmpty()) {
                add(trimmed)
            }
        }
        val text = buildString {
            appendLine("[user]")
            appendLine("\tname = $resolvedName")
            appendLine("\temail = $resolvedEmail")
            appendLine("[init]")
            appendLine("\tdefaultBranch = main")
            appendLine("[core]")
            appendLine("\tautocrlf = input")
            appendLine("\tfileMode = false")
            appendLine("\tsymlinks = false")
            appendLine("\tcreateObject = rename")
            appendLine("[credential]")
            appendLine("\thelper = /opt/openvibe-shims/git-credential-openvibe")
            appendLine("[safe]")
            for (dir in safeDirs) {
                appendLine("\tdirectory = $dir")
            }
            for (rule in gitProxyRules) {
                if (rule.gitProxyPort in 1..65535 && SafeGuestFileIo.isValidGitProxyHost(rule.allowedHost)) {
                    appendLine("[url \"http://127.0.0.1:${rule.gitProxyPort}/https/${rule.allowedHost}/\"]")
                    appendLine("\tinsteadOf = https://${rule.allowedHost}/")
                }
            }
        }
        SafeGuestFileIo.writeRegularFileAtomicNoFollow(
            gitConfigFile,
            text.toByteArray(Charsets.UTF_8),
            mode = 420, // 0644
            stopAtRoot = guestHomeDir,
        )
    }

    private fun parseExistingGitUser(gitConfig: File, stopAtRoot: File): Pair<String?, String?> {
        val lines = runCatching { SafeGuestFileIo.readRegularFileLinesNoFollow(gitConfig, stopAtRoot = stopAtRoot) }.getOrNull()
            ?: return null to null
        var inUser = false
        var name: String? = null
        var email: String? = null
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.startsWith("[")) {
                inUser = line.equals("[user]", ignoreCase = true)
                continue
            }
            if (!inUser || !line.contains("=")) continue
            val (k, v) = line.split("=", limit = 2).map { it.trim() }
            when (k.lowercase()) {
                "name" -> if (v.isNotEmpty()) name = v
                "email" -> if (v.isNotEmpty()) email = v
            }
        }
        return name to email
    }

    companion object {
        private const val STARTUP_HEALTH_TIMEOUT_MS = 90_000L
        private const val HEALTH_POLL_FAST_MS = 120L
        private const val HEALTH_POLL_MID_MS = 250L
        private const val HEALTH_POLL_SLOW_MS = 500L
        private const val BACKGROUND_HEALTH_INTERVAL_MS = 2_500L
        private const val BACKGROUND_HEALTH_PAUSED_INTERVAL_MS = 15_000L
        private const val HEALTHY_UPTIME_RESET_MS = 60_000L
        private const val OPENCODE_STUCK_REUSE_THRESHOLD_MS = 90_000L
        private const val MAX_CONSECUTIVE_HEALTH_FAILURES = 6
        private const val MAX_LOG_LINES = 300
        private const val DESKTOP_NOTIFY_MARKER = "[OpenChamberDesktopNotify]"

        internal fun discoverPidCompat(process: Process): Int {
            val viaMethod = runCatching {
                (Process::class.java.getMethod("pid").invoke(process) as Number).toInt()
            }.getOrNull()
            if (viaMethod != null && viaMethod > 0) return viaMethod
            return runCatching {
                var cls: Class<*>? = process.javaClass
                while (cls != null) {
                    val field = cls.declaredFields.firstOrNull { it.name == "pid" }
                    if (field != null) {
                        field.isAccessible = true
                        return@runCatching (field.get(process) as Number).toInt()
                    }
                    cls = cls.superclass
                }
                -1
            }.getOrDefault(-1)
        }

        internal fun parseDesktopNotify(line: String): OpenChamberNotificationEvent? {
            val idx = line.indexOf(DESKTOP_NOTIFY_MARKER)
            if (idx < 0) return null
            val payload = line.substring(idx + DESKTOP_NOTIFY_MARKER.length).trim()
            if (payload.isEmpty()) return null
            val parts = payload.split('|', limit = 2).map { it.trim() }
            return if (parts.size == 2 && parts[0].isNotEmpty()) {
                OpenChamberNotificationEvent(title = parts[0], body = parts[1])
            } else {
                OpenChamberNotificationEvent(title = "OpenVibe Agent", body = payload)
            }
        }
    }
}
