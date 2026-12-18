// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.ipc

import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

enum class LoopbackFamily {
    IPV4,
    IPV6,
    DUAL_STACK,
}

data class DetectedGuestPort(
    val port: Int,
    val family: LoopbackFamily,
    val supportsIpv4: Boolean,
    val supportsIpv6: Boolean,
    val sourceLabel: String,
    val isManual: Boolean,
    val detectedAtEpochMs: Long,
)

/**
 * Zero-`/proc/net/tcp`, zero-`LD_PRELOAD` guest dev-server port detector (`§4.5.2`, `M18`):
 * - Parses ANSI-stripped `stdout`/`stderr` streams for explicit loopback URLs and framework
 *   listen banners, plus explicit manual port probes (`1024..65535`).
 * - Excludes OpenVibe internal ports (`opencode`, `interceptor`, `previewProxy`, `gitProxy`).
 * - Probes both `127.0.0.1` and `[::1]` with bounded exponential backoff up to `30,000 ms`.
 */
class GuestPortScanner(
    private val excludedPortsProvider: () -> Set<Int> = { DEFAULT_EXCLUDED_PORTS },
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val maxProbeWindowMs: Long = MAX_PROBE_WINDOW_MS,
    private val tcpProbe: suspend (host: String, port: Int, timeoutMs: Int) -> Boolean = ::defaultTcpConnectProbe,
) {
    private val _detectedPorts = MutableStateFlow<List<DetectedGuestPort>>(emptyList())

    fun observeDetectedGuestPorts(): StateFlow<List<DetectedGuestPort>> = _detectedPorts.asStateFlow()

    fun clearDetectedPorts() {
        _detectedPorts.value = emptyList()
    }

    /**
     * Parses ANSI-stripped tool output, ignoring internal OpenVibe ports and probing candidate
     * dev server ports across both IPv4 `127.0.0.1` and IPv6 `[::1]`.
     */
    suspend fun ingestToolOutput(
        rawOutput: String,
        sourceLabel: String = "shell",
    ): List<DetectedGuestPort> {
        val candidates = extractCandidatePorts(rawOutput, excludedPortsProvider())
        if (candidates.isEmpty()) return emptyList()
        val discovered = mutableListOf<DetectedGuestPort>()
        for (port in candidates) {
            val res = probeWithBackoff(
                port = port,
                sourceLabel = sourceLabel,
                isManual = false,
                windowMs = maxProbeWindowMs,
            )
            res.getOrNull()?.let { discovered += it }
        }
        return discovered
    }

    suspend fun probeManualPort(port: Int): Result<DetectedGuestPort> {
        if (port !in MIN_USER_DEV_PORT..MAX_USER_DEV_PORT) {
            return Result.failure(IllegalArgumentException("Port $port outside user range $MIN_USER_DEV_PORT..$MAX_USER_DEV_PORT"))
        }
        val excluded = excludedPortsProvider()
        if (port in excluded) {
            return Result.failure(SecurityException("Port $port is reserved by OpenVibe internal engine infrastructure"))
        }
        return probeWithBackoff(
            port = port,
            sourceLabel = "manual",
            isManual = true,
            windowMs = MANUAL_PROBE_WINDOW_MS.coerceAtMost(maxProbeWindowMs),
        )
    }

    private suspend fun probeWithBackoff(
        port: Int,
        sourceLabel: String,
        isManual: Boolean,
        windowMs: Long,
    ): Result<DetectedGuestPort> {
        val start = clock.elapsedRealtime()
        var attempt = 0
        while (true) {
            val v4 = runCatching { tcpProbe("127.0.0.1", port, CONNECT_TIMEOUT_MS) }.getOrDefault(false)
            val v6 = runCatching { tcpProbe("::1", port, CONNECT_TIMEOUT_MS) }.getOrDefault(false)
            if (v4 || v6) {
                val family = when {
                    v4 && v6 -> LoopbackFamily.DUAL_STACK
                    v6 -> LoopbackFamily.IPV6
                    else -> LoopbackFamily.IPV4
                }
                val detected = DetectedGuestPort(
                    port = port,
                    family = family,
                    supportsIpv4 = v4,
                    supportsIpv6 = v6,
                    sourceLabel = sourceLabel,
                    isManual = isManual,
                    detectedAtEpochMs = clock.currentTimeMillis(),
                )
                upsertDetectedPort(detected)
                return Result.success(detected)
            }
            val elapsed = clock.elapsedRealtime() - start
            val backoff = PROBE_BACKOFF_MS[attempt.coerceAtMost(PROBE_BACKOFF_MS.lastIndex)]
            if (elapsed + backoff > windowMs || (isManual && attempt >= 1)) {
                return Result.failure(IllegalStateException("No loopback server listening on port $port within ${elapsed}ms"))
            }
            attempt++
            delay(backoff)
        }
    }

    private fun upsertDetectedPort(detected: DetectedGuestPort) {
        _detectedPorts.update { current ->
            (current.filterNot { it.port == detected.port } + detected).sortedByDescending { it.detectedAtEpochMs }
        }
    }

    companion object {
        const val MIN_USER_DEV_PORT = 1024
        const val MAX_USER_DEV_PORT = 65535
        const val MAX_PROBE_WINDOW_MS = 30_000L
        const val MANUAL_PROBE_WINDOW_MS = 2_000L
        const val CONNECT_TIMEOUT_MS = 250
        val PROBE_BACKOFF_MS = longArrayOf(100L, 250L, 500L, 1_000L)

        val DEFAULT_EXCLUDED_PORTS = setOf(
            4096,
            LoopbackPortAllocator.PREFERRED_INTERCEPTOR_PORT,
            LoopbackPortAllocator.PREFERRED_PREVIEW_PROXY_PORT,
            LoopbackPortAllocator.PREFERRED_GIT_PROXY_PORT,
        )

        private val ANSI_CSI_OSC_REGEX = Regex("""\u001B(?:\[[0-9;?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\))""")
        private val URL_PORT_REGEX = Regex("""https?://(?:127\.0\.0\.1|localhost|\[::1\]|0\.0\.0\.0):(\d{2,5})""")
        private val BANNER_PORT_REGEX = Regex(
            """(?i)(?:listening|running|started|ready(?:\s+in\s+[^\r\n]{0,32})?\s+at|local:?)\s+(?:on\s+|at\s+)?(?:https?://)?(?:(?:127\.0\.0\.1|localhost|\[::1\]|0\.0\.0\.0):|port\s+|:)(\d{2,5})""",
        )

        fun stripAnsi(input: String): String = ANSI_CSI_OSC_REGEX.replace(input, "")

        fun extractCandidatePorts(rawOutput: String, excludedPorts: Set<Int>): List<Int> {
            val cleaned = stripAnsi(rawOutput)
            val ports = LinkedHashSet<Int>()
            URL_PORT_REGEX.findAll(cleaned).forEach { match ->
                match.groupValues[1].toIntOrNull()?.let { port ->
                    if (port in MIN_USER_DEV_PORT..MAX_USER_DEV_PORT && port !in excludedPorts) {
                        ports += port
                    }
                }
            }
            BANNER_PORT_REGEX.findAll(cleaned).forEach { match ->
                match.groupValues[1].toIntOrNull()?.let { port ->
                    if (port in MIN_USER_DEV_PORT..MAX_USER_DEV_PORT && port !in excludedPorts) {
                        ports += port
                    }
                }
            }
            return ports.toList()
        }

        suspend fun defaultTcpConnectProbe(host: String, port: Int, timeoutMs: Int): Boolean =
            withContext(Dispatchers.IO) {
                runCatching {
                    val addr = InetAddress.getByName(host)
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(addr, port), timeoutMs)
                    }
                    true
                }.getOrDefault(false)
            }
    }
}
