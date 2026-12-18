// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.UnixBridgeTarget
import android.os.Process as AndroidProcess
import android.system.Os
import android.system.OsConstants
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Serializable
data class TrackedPidRecord(
    val pid: Int,
    val starttime: Long,
    val role: String,
)

@Serializable
data class GuestRootPidFilePayload(
    val pid: Int,
    val starttime: String,
)

data class ProcStatInfo(
    val pid: Int,
    val ppid: Int,
    val utime: Long,
    val stime: Long,
    val starttime: Long,
) {
    val totalCpuTicks: Long get() = utime + stime
}

enum class HandshakeWaitOutcome {
    READY,
    TIMED_OUT,
    PROCESS_EXITED_EARLY,
}

enum class LivenessCheckOutcome {
    HEALTHY,
    STRIKE_TRANSIENT,
    WEDGED_RESTART_NEEDED,
}

class ManagedDaemonHandle internal constructor(
    val process: Process,
    val prootPid: Int,
    val spec: ProotLaunchSpec,
    private val lifelineOutputStream: OutputStream,
    private val outputRingBuffer: ArrayDeque<String>,
    private val readerThread: Thread,
) {
    fun recentLogs(limit: Int = 200): List<String> = synchronized(outputRingBuffer) {
        val start = (outputRingBuffer.size - limit).coerceAtLeast(0)
        outputRingBuffer.drop(start)
    }

    fun terminateCleanly(waitTimeoutMs: Long = 1_500L) {
        runCatching { lifelineOutputStream.close() }
        if (!process.waitFor(waitTimeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            process.waitFor(500L, TimeUnit.MILLISECONDS)
        }
        runCatching { readerThread.join(500L) }
    }
}

/**
 * Supervises `libproot.so` + `openvibe-opencode-bridge.mjs` + `opencode serve --stdio --port 0`
 * (Section 1.1, 1.5, 5.2, `TC-35`). Uses API 33 `process.pid()`, `guest_root.pid`, and
 * `/proc/<pid>/stat` start-time checks — strictly refusing any signal to `Os.getpid()`.
 */
class ProcessTreeSupervisor(
    private val filesDir: File,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val procRootDir: File = File("/proc"),
    private val selfPidProvider: () -> Int = { Os.getpid() },
    private val selfUidProvider: () -> Int = { AndroidProcess.myUid() },
    private val signalSender: (pid: Int, signal: Int) -> Unit = { pid, sig -> Os.kill(pid, sig) },
) {
    private val consecutiveStrikes = AtomicInteger(0)

    @Volatile
    private var lastObservedCpuTicks: Long = -1L

    fun discoverDirectProotPid(process: Process): Int {
        val viaMethod = runCatching {
            (Process::class.java.getMethod("pid").invoke(process) as Number).toInt()
        }.getOrNull()
        if (viaMethod != null && viaMethod > 0) return viaMethod

        val viaField = runCatching {
            var cls: Class<*>? = process.javaClass
            while (cls != null) {
                val field = cls.declaredFields.firstOrNull { it.name == "pid" }
                if (field != null) {
                    field.isAccessible = true
                    return@runCatching (field.get(process) as Number).toInt()
                }
                cls = cls.superclass
            }
            null
        }.getOrNull()
        return viaField ?: -1
    }

    fun spawnDaemon(spec: ProotLaunchSpec): ManagedDaemonHandle {
        sweepOrphanedGuestProcesses()

        val pb = ProcessBuilder(spec.args)
        pb.environment().clear()
        pb.environment().putAll(spec.hostEnv)
        pb.redirectErrorStream(true)
        val process = pb.start()
        val prootPid = discoverDirectProotPid(process)
        val stat = readProcStat(prootPid)
        val record = TrackedPidRecord(
            pid = prootPid,
            starttime = stat?.starttime ?: 0L,
            role = "proot_root",
        )
        writeProotTreeRecords(spec.prootTreePidFile, listOf(record))

        val ringBuffer = ArrayDeque<String>(MAX_LOG_LINES)
        val readerThread = Thread {
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val scrubbed = scrubSecrets(line, spec)
                    synchronized(ringBuffer) {
                        if (ringBuffer.size >= MAX_LOG_LINES) {
                            ringBuffer.removeFirst()
                        }
                        ringBuffer.addLast(scrubbed)
                    }
                }
            }
        }.apply {
            name = "openvibe-proot-stdout"
            isDaemon = true
            start()
        }

        return ManagedDaemonHandle(
            process = process,
            prootPid = prootPid,
            spec = spec,
            lifelineOutputStream = process.outputStream,
            outputRingBuffer = ringBuffer,
            readerThread = readerThread,
        )
    }

    /**
     * Polls every `150 ms` until `opencode.sock` (`SO_PEERCRED` verified via [OpenCodeTransport])
     * serves HTTP 200 on `GET /api/info` matching `OPENCODE_BUNDLED_VERSION` (`2.5.1`).
     * `HTTP 503` during OpenCode internal SQLite migrations is treated as healthy progress.
     */
    fun awaitHandshake(
        handle: ManagedDaemonHandle,
        transport: OpenCodeTransport = OpenCodeTransport.liveValue,
        expectedVersion: String = ProotSeccompSelfTester.BUNDLED_OPENCODE_VERSION,
        timeoutMs: Long = COLD_BOOT_HANDSHAKE_TIMEOUT_MS,
        pollIntervalMs: Long = HANDSHAKE_POLL_INTERVAL_MS,
    ): HandshakeWaitOutcome {
        val spec = handle.spec
        OpenCodeTransport.bindAfUnixBridge(
            socketFile = spec.socketFile,
            targetHost = UnixBridgeTarget.DEFAULT_BRIDGE_HOST,
            targetPort = UnixBridgeTarget.DEFAULT_BRIDGE_PORT,
            expectedUid = selfUidProvider(),
        )
        val localServer = OpenCodeServer.embeddedLocalServer(password = spec.opencodePassword)
        val infoUrl = localServer.endpoint("/api/info")!!
        val deadline = clock.elapsedRealtime() + timeoutMs

        while (clock.elapsedRealtime() < deadline) {
            if (!handle.process.isAlive) {
                return HandshakeWaitOutcome.PROCESS_EXITED_EARLY
            }
            if (spec.socketFile.exists()) {
                recordGuestRootIfPresent(spec)
                val probeOk = runCatching {
                    val reqBuilder = Request.Builder().url(infoUrl).get()
                    localServer.authorize(reqBuilder)
                    transport.request.newCall(reqBuilder.build()).execute().use { resp ->
                        when {
                            resp.code == 200 -> {
                                val bodyText = resp.body.string()
                                val parsed = json.parseToJsonElement(bodyText).jsonObject
                                val version = parsed["version"]?.jsonPrimitive?.content
                                version == expectedVersion
                            }
                            resp.code == 503 -> {
                                // HTTP 503 with Retry-After indicates OpenCode SQLite schema migration progress
                                false
                            }
                            else -> false
                        }
                    }
                }.getOrDefault(false)

                if (probeOk) {
                    consecutiveStrikes.set(0)
                    lastObservedCpuTicks = -1L
                    return HandshakeWaitOutcome.READY
                }
            }
            Thread.sleep(pollIntervalMs)
        }
        return if (!handle.process.isAlive) {
            HandshakeWaitOutcome.PROCESS_EXITED_EARLY
        } else {
            HandshakeWaitOutcome.TIMED_OUT
        }
    }

    /**
     * False-positive-resistant 3-strike watchdog (`2,000 ms x 3 = 6,000 ms`, Section 5.2).
     * Never declares wedged if `/proc/<opencodePid>/stat` CPU ticks advanced or child tools run.
     */
    fun pollLivenessTick(
        handle: ManagedDaemonHandle,
        transport: OpenCodeTransport = OpenCodeTransport.liveValue,
        guestOpencodePid: Int? = readGuestRootPid(handle.spec.guestRootPidFile)?.pid,
    ): LivenessCheckOutcome {
        val localServer = OpenCodeServer.embeddedLocalServer(password = handle.spec.opencodePassword)
        val infoUrl = localServer.endpoint("/api/info")!!
        val healthyHttp = runCatching {
            val req = localServer.authorize(Request.Builder().url(infoUrl).get()).build()
            transport.request.newCall(req).execute().use { it.code == 200 || it.code == 503 }
        }.getOrDefault(false)

        if (healthyHttp) {
            consecutiveStrikes.set(0)
            if (guestOpencodePid != null) {
                lastObservedCpuTicks = readProcStat(guestOpencodePid)?.totalCpuTicks ?: lastObservedCpuTicks
            }
            return LivenessCheckOutcome.HEALTHY
        }

        val strikes = consecutiveStrikes.incrementAndGet()
        if (strikes < 3) {
            return LivenessCheckOutcome.STRIKE_TRANSIENT
        }

        // Strike >= 3: check CPU tick delta or active descendants before declaring wedged
        if (guestOpencodePid != null && guestOpencodePid != selfPidProvider()) {
            val stat = readProcStat(guestOpencodePid)
            val prevTicks = lastObservedCpuTicks
            if (stat != null) {
                lastObservedCpuTicks = stat.totalCpuTicks
                if (prevTicks >= 0L && stat.totalCpuTicks > prevTicks) {
                    return LivenessCheckOutcome.STRIKE_TRANSIENT
                }
            }
            if (hasActiveChildProcesses(guestOpencodePid)) {
                return LivenessCheckOutcome.STRIKE_TRANSIENT
            }
        }
        return LivenessCheckOutcome.WEDGED_RESTART_NEEDED
    }

    /**
     * Sweeps orphaned `libproot.so` / `bridge` processes recorded on prior boots.
     * Strictly refuses signaling `Os.getpid()` or `pid <= 1` (`TC-35`).
     */
    fun sweepOrphanedGuestProcesses() {
        val myPid = selfPidProvider()
        val records = LinkedHashMap<Int, TrackedPidRecord>()

        val treeFile = File(filesDir, "runtime/proot_tree.pid")
        readProotTreeRecords(treeFile).forEach { records[it.pid] = it }

        val guestPidFile = File(filesDir, "runtime/opencode_bridge/guest_root.pid")
        readGuestRootPid(guestPidFile)?.let { payload ->
            val start = payload.starttime.toLongOrNull() ?: 0L
            records.putIfAbsent(payload.pid, TrackedPidRecord(payload.pid, start, "guest_root"))
        }

        val signaled = ArrayList<Pair<Int, Long>>()
        for ((pid, rec) in records) {
            if (pid <= 1 || pid == myPid) {
                // Hard TC-35 invariant: never signal self PID or init
                continue
            }
            val currentStat = readProcStat(pid) ?: continue
            val startMatches = rec.starttime > 0L && currentStat.starttime == rec.starttime
            val ppidMatches = currentStat.ppid == myPid
            if (!startMatches && !ppidMatches) {
                continue
            }
            if (!isGuestCommandLine(pid)) {
                continue
            }
            runCatching {
                signalSender(pid, OsConstants.SIGTERM)
                signaled += pid to currentStat.starttime
            }
        }
        if (signaled.isNotEmpty()) {
            for (attempt in 0 until 8) {
                val stillAlive = signaled.any { (pid, start) ->
                    val st = readProcStat(pid)
                    st != null && st.starttime == start && isGuestCommandLine(pid)
                }
                if (!stillAlive) break
                Thread.sleep(50L)
            }
            for ((pid, start) in signaled) {
                if (pid <= 1 || pid == myPid) continue
                val st = readProcStat(pid) ?: continue
                if (st.starttime == start && isGuestCommandLine(pid)) {
                    runCatching { signalSender(pid, OsConstants.SIGKILL) }
                }
            }
        }
        treeFile.delete()
        guestPidFile.delete()
    }

    fun readProcStat(pid: Int): ProcStatInfo? {
        if (pid <= 0) return null
        val statFile = File(procRootDir, "$pid/stat")
        if (!statFile.isFile || !statFile.canRead()) return null
        val raw = runCatching { statFile.readText() }.getOrNull() ?: return null
        return parseProcStat(raw, pid)
    }

    private fun hasActiveChildProcesses(parentPid: Int): Boolean {
        val entries = procRootDir.listFiles() ?: return false
        for (entry in entries) {
            val childPid = entry.name.toIntOrNull() ?: continue
            if (childPid <= 1 || childPid == parentPid) continue
            val stat = readProcStat(childPid) ?: continue
            if (stat.ppid == parentPid) return true
        }
        return false
    }

    private fun isGuestCommandLine(pid: Int): Boolean {
        val cmdFile = File(procRootDir, "$pid/cmdline")
        if (!cmdFile.isFile || !cmdFile.canRead()) return false
        val raw = runCatching { cmdFile.readBytes().toString(Charsets.UTF_8) }.getOrNull().orEmpty()
        if (raw.isBlank()) return false
        return raw.contains("libproot.so") ||
            raw.contains("openvibe-opencode-bridge") ||
            raw.contains("/opt/opencode/bin/opencode")
    }

    private fun recordGuestRootIfPresent(spec: ProotLaunchSpec) {
        val payload = readGuestRootPid(spec.guestRootPidFile) ?: return
        val existing = readProotTreeRecords(spec.prootTreePidFile).associateBy { it.pid }.toMutableMap()
        val start = payload.starttime.toLongOrNull() ?: 0L
        existing[payload.pid] = TrackedPidRecord(payload.pid, start, "guest_root")
        writeProotTreeRecords(spec.prootTreePidFile, existing.values.toList())
    }

    private fun writeProotTreeRecords(file: File, records: List<TrackedPidRecord>) {
        file.parentFile?.mkdirs()
        val serialized = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(TrackedPidRecord.serializer()), records)
        AtomicFilePersistence.writeBytesBlocking(file, serialized.toByteArray(Charsets.UTF_8))
    }

    fun readProotTreeRecords(file: File): List<TrackedPidRecord> {
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(TrackedPidRecord.serializer()), file.readText())
        }.getOrDefault(emptyList())
    }

    fun readGuestRootPid(file: File): GuestRootPidFilePayload? {
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(GuestRootPidFilePayload.serializer(), file.readText())
        }.getOrNull()
    }

    private fun scrubSecrets(line: String, spec: ProotLaunchSpec): String {
        var out = line
        if (spec.opencodePassword.isNotBlank()) {
            out = out.replace(spec.opencodePassword, "[REDACTED_OPENCODE_PW]")
        }
        if (spec.proxyToken.isNotBlank()) {
            out = out.replace(spec.proxyToken, "[REDACTED_PROXY_TOKEN]")
        }
        return out
    }

    companion object {
        const val MAX_LOG_LINES = 2_000
        const val COLD_BOOT_HANDSHAKE_TIMEOUT_MS = 30_000L
        const val WARM_BOOT_HANDSHAKE_TIMEOUT_MS = 15_000L
        const val HANDSHAKE_POLL_INTERVAL_MS = 150L
        private val json = Json { ignoreUnknownKeys = true }

        fun parseProcStat(raw: String, fallbackPid: Int = 0): ProcStatInfo? {
            val rparen = raw.lastIndexOf(')')
            if (rparen <= 0) return null
            val pid = raw.substringBefore('(').trim().toIntOrNull() ?: fallbackPid
            val tail = raw.substring(rparen + 2).trim().split(Regex("""\s+"""))
            if (tail.size <= 19) return null
            // Index 0 = field 3 (state); index 1 = field 4 (ppid); 11 = utime; 12 = stime; 19 = starttime
            val ppid = tail[1].toIntOrNull() ?: return null
            val utime = tail[11].toLongOrNull() ?: return null
            val stime = tail[12].toLongOrNull() ?: return null
            val starttime = tail[19].toLongOrNull() ?: return null
            return ProcStatInfo(pid = pid, ppid = ppid, utime = utime, stime = stime, starttime = starttime)
        }
    }
}
