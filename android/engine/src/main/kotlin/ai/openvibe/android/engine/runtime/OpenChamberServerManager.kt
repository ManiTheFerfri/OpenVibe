// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.engine.bootstrap.BootstrapFailureReason
import ai.openvibe.android.engine.bootstrap.GitProxyRule
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit

data class OpenChamberHealthStatus(
    val statusOk: Boolean,
    val isOpenCodeReady: Boolean,
    val openchamberVersion: String = "",
    val serverId: String = "",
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
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var lastDiag: String? = null

    override fun lastDiagnostic(): String? = lastDiag

    override fun probeHealth(port: Int): OpenChamberHealthStatus? = try {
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
                lastDiag = "HTTP $code"
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = json.parseToJsonElement(body).jsonObject
            val status = obj["status"]?.jsonPrimitive?.content ?: ""
            val ready = obj["isOpenCodeReady"]?.jsonPrimitive?.booleanOrNull ?: false
            val ver = obj["openchamberVersion"]?.jsonPrimitive?.content ?: ""
            val serverId = obj["serverId"]?.jsonPrimitive?.content ?: ""
            lastDiag = if (status.equals("ok", ignoreCase = true)) null else "status='$status'"
            OpenChamberHealthStatus(
                statusOk = status.equals("ok", ignoreCase = true),
                isOpenCodeReady = ready,
                openchamberVersion = ver,
                serverId = serverId,
            )
        } finally {
            conn.disconnect()
        }
    } catch (err: Throwable) {
        lastDiag = "${err.javaClass.simpleName}: ${err.message?.take(100).orEmpty()}"
        null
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
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<OpenChamberServerState>(OpenChamberServerState.Stopped)
    val state: StateFlow<OpenChamberServerState> = _state.asStateFlow()

    private val recentLogs = ArrayDeque<String>(MAX_LOG_LINES)
    private var activeProcess: ManagedProcess? = null
    private var readerThread: Thread? = null
    private var monitorJob: Job? = null
    private var oomOrCrashCount = 0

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
                    val liveHealth = healthProber.probeHealth(cur.port)
                    if (liveHealth?.statusOk == true) {
                        return@withLock Result.success(cur.copy(opencodeReady = liveHealth.isOpenCodeReady))
                    }
                }
                startLocked(config)
            }
        }

    suspend fun restart(config: OpenChamberStartConfig): Result<OpenChamberServerState.Running> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                startLocked(config)
            }
        }

    suspend fun stop() = withContext(Dispatchers.IO) {
        mutex.withLock {
            stopLocked()
            _state.value = OpenChamberServerState.Stopped
            lifecycleRepository?.transitionState(EngineRuntimeState.STOPPED) {
                it.copy(actionLine = "Engine stopped")
            }
        }
    }

    private suspend fun startLocked(config: OpenChamberStartConfig): Result<OpenChamberServerState.Running> {
        stopLocked()
        synchronized(recentLogs) { recentLogs.clear() }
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

        // Reap any leftover orphan PRoot/OpenChamber processes from an ungraceful previous kill
        runCatching { processScanner.reapOrphanedDaemons(waitMs = 500L) }

        val prefs = preferencesRepository.current()
        var seccompCompat = prefs.prootDisableSeccompCompat
        var lastError: Throwable? = null

        for (attempt in 0..1) {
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
                oomKillCount = oomOrCrashCount,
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

            // Poll /health every 180ms for snappy UI open
            val deadlineMs = System.currentTimeMillis() + STARTUP_HEALTH_TIMEOUT_MS
            var hitSigsys = false
            var healthyStatus: OpenChamberHealthStatus? = null

            while (System.currentTimeMillis() < deadlineMs) {
                if (!process.isAlive) {
                    val ec = process.exitCodeOrNull
                    val logs = logsSnapshot(40).joinToString("\n")
                    hitSigsys = ec == 159 || logs.contains("SIGSYS", ignoreCase = true)
                    if (!hitSigsys) {
                        lastError = IllegalStateException(
                            "OpenChamber exited early (code=$ec): ${logs.takeLast(320)}",
                        )
                    }
                    break
                }
                val probed = healthProber.probeHealth(port)
                if (probed != null && probed.statusOk) {
                    healthyStatus = probed
                    break
                }
                delay(HEALTH_POLL_INTERVAL_MS)
            }

            if (healthyStatus != null) {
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
                )
                _state.value = running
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
                launchBackgroundMonitor(process, spec, config)
                return Result.success(running)
            }

            stopLocked()
            if (hitSigsys && !seccompCompat && attempt == 0) {
                seccompCompat = true
                preferencesRepository.setSeccompState(
                    disableSeccompCompat = true,
                    buildFingerprint = android.os.Build.FINGERPRINT ?: "",
                    rootfsSha256Hex = prefs.verifiedRootfsSha256Hex,
                )
                runCatching { Log.w("OpenChamberServer", "Runtime hit SIGSYS; retrying with PROOT_NO_SECCOMP=1") }
                continue
            }
            if (lastError == null) {
                val tail = logsSnapshot(25).joinToString(" | ").takeLast(360)
                val probeNote = healthProber.lastDiagnostic()?.let { " (last probe: $it)" }.orEmpty()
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
    }

    private fun launchBackgroundMonitor(
        watchedProcess: ManagedProcess,
        spec: OpenChamberLaunchSpec,
        config: OpenChamberStartConfig,
    ) {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var lastOpenCodeReady = (_state.value as? OpenChamberServerState.Running)?.opencodeReady == true
            while (isActive && activeProcess === watchedProcess) {
                delay(if (lastOpenCodeReady) BACKGROUND_HEALTH_INTERVAL_MS else 350L)
                if (!watchedProcess.isAlive) {
                    if (!explicitStopRequested && activeProcess === watchedProcess) {
                        val exitCode = watchedProcess.exitCodeOrNull
                        oomOrCrashCount = (oomOrCrashCount + 1).coerceAtMost(4)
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
                val health = healthProber.probeHealth(spec.port)
                if (health != null && health.isOpenCodeReady != lastOpenCodeReady) {
                    lastOpenCodeReady = health.isOpenCodeReady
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
                }
            }
        }
    }

    private fun stopLocked() {
        explicitStopRequested = true
        monitorJob?.cancel()
        monitorJob = null
        activeProcess?.let { proc ->
            proc.destroyTree(processScanner)
        }
        activeProcess = null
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
        val existing = parseExistingGitUser(gitConfigFile)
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
        SafeGuestFileIo.writeRegularFileAtomicNoFollow(gitConfigFile, text.toByteArray(Charsets.UTF_8), mode = 420) // 0644
    }

    private fun parseExistingGitUser(gitConfig: File): Pair<String?, String?> {
        val lines = runCatching { SafeGuestFileIo.readRegularFileLinesNoFollow(gitConfig) }.getOrNull()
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
        private const val HEALTH_POLL_INTERVAL_MS = 180L
        private const val BACKGROUND_HEALTH_INTERVAL_MS = 2_500L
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
