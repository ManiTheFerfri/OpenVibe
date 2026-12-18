// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.resilience.preview

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cookie-gated loopback HTTP + WebSocket HMR preview proxy (`§4.5.2`, `M18`):
 * - Enforces `__ov_preview=<256-bit secret>` `HttpOnly; SameSite=Strict` cookie at the HTTP
 *   request-header parser BEFORE opening any upstream socket (`403 Forbidden` otherwise).
 * - Blocks internal engine ports (`opencodePort`, `interceptorPort`, `previewProxyPort`,
 *   `gitProxyPort`) on both bootstrap parameters and upstream redirects.
 * - Rewrites outbound `Host`, `Origin`, and `Referer` headers so Vite 5/6+ / Next.js DNS-rebinding
 *   checks and HMR WebSockets pass cleanly over IPv4 `127.0.0.1` and IPv6 `[::1]`.
 */
class PreviewLoopbackProxy(
    private val bindPort: Int = 0,
    private val blockedInternalPortsProvider: () -> Set<Int> = { DEFAULT_INTERNAL_PORTS },
    private val random: SecureRandom = SecureRandom(),
    private val upstreamProbeTargetsProvider: (Int) -> List<Pair<String, Int>> = ::defaultUpstreamTargets,
) : Closeable {
    private val sessionCookieValue: String = randomHex(32)
    private val validNonces = ConcurrentHashMap<String, Int>()
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    @Volatile
    private var activeTargetPort: Int = -1
    @Volatile
    private var activePrefersIpv6: Boolean = false

    val listeningPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.compareAndSet(false, true)) {
            val sock = ServerSocket(bindPort, 64, InetAddress.getByName("127.0.0.1"))
            sock.reuseAddress = true
            serverSocket = sock
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "OpenVibePreviewProxy").apply { isDaemon = true }
            }
            executor = pool
            pool.execute { acceptLoop(sock, pool) }
        }
        return listeningPort
    }

    fun stop() {
        if (running.compareAndSet(true, false)) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            activeSockets.forEach { sock -> runCatching { sock.close() } }
            activeSockets.clear()
            executor?.shutdownNow()
            executor = null
            validNonces.clear()
        }
    }

    override fun close() = stop()

    /**
     * Contract matching §4.7 (`createPreviewBootstrapUrl`): returns the nonce-authenticated
     * `http://127.0.0.1:<previewProxyPort>/__openvibe_preview_init?...` URL for `LocalWebPreviewSheet`.
     */
    fun createPreviewBootstrapUrl(
        port: Int,
        initialPath: String = "/",
        prefersIpv6: Boolean = false,
    ): String {
        val actualListenPort = if (listeningPort > 0) listeningPort else start()
        require(port in 1024..65535) { "Invalid dev server port: $port" }
        val blocked = blockedInternalPortsProvider() + actualListenPort
        require(port !in blocked) { "Blocked internal OpenVibe port: $port" }
        if (validNonces.size >= MAX_PENDING_NONCES) {
            validNonces.clear()
        }
        val nonce = randomHex(8) // 64-bit single-use nonce
        validNonces[nonce] = port
        activePrefersIpv6 = prefersIpv6
        val normalizedPath = sanitizeRelativePath(initialPath)
        val encodedPath = URLEncoder.encode(normalizedPath, StandardCharsets.UTF_8.name())
        return "http://127.0.0.1:$actualListenPort$BOOTSTRAP_PATH?nonce=$nonce&port=$port&redirect=$encodedPath"
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (running.get() && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            pool.execute {
                activeSockets.add(client)
                try {
                    client.use {
                        runCatching { handleClient(it) }
                    }
                } finally {
                    activeSockets.remove(client)
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.soTimeout = 15_000
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()

        val requestHead = readHeaderBlock(input) ?: return
        val lines = requestHead.split("\r\n")
        if (lines.isEmpty()) return
        val requestLineParts = lines.first().split(' ')
        if (requestLineParts.size < 3) {
            writeSimpleResponse(output, 400, "Bad Request", "Malformed HTTP request line")
            return
        }
        val method = requestLineParts[0].uppercase(Locale.ROOT)
        val rawTarget = requestLineParts[1]
        val version = requestLineParts[2]

        val headers = linkedMapOf<String, String>()
        for (idx in 1 until lines.size) {
            val line = lines[idx]
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                headers[name] = value
            }
        }

        val (pathOnly, queryString) = splitPathAndQuery(rawTarget)
        val blocked = blockedInternalPortsProvider() + listeningPort

        // Gate 1: Bootstrap endpoint issues HttpOnly; SameSite=Strict session cookie from single-use nonce
        if (pathOnly == BOOTSTRAP_PATH && method == "GET") {
            val params = parseQuery(queryString)
            val nonce = params["nonce"].orEmpty()
            val noncePort = if (nonce.isNotEmpty()) validNonces.remove(nonce) else null
            val requestedPort = params["port"]?.toIntOrNull()
            if (noncePort == null || requestedPort == null || requestedPort != noncePort ||
                requestedPort !in 1024..65535 || requestedPort in blocked
            ) {
                writeSimpleResponse(output, 403, "Forbidden", "Invalid or expired preview bootstrap nonce")
                return
            }
            activeTargetPort = requestedPort
            val redirectTarget = sanitizeRelativePath(params["redirect"] ?: "/")
            val response = buildString {
                append("HTTP/1.1 302 Found\r\n")
                append("Location: ").append(redirectTarget).append("\r\n")
                append("Set-Cookie: ").append(COOKIE_NAME).append('=').append(sessionCookieValue)
                append("; HttpOnly; SameSite=Strict; Path=/\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(response.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            return
        }

        // Gate 2: Require valid __ov_preview cookie BEFORE opening any upstream socket
        val cookieHeader = findHeaderIgnoreCase(headers, "Cookie")
        if (!hasValidSessionCookie(cookieHeader)) {
            writeSimpleResponse(output, 403, "Forbidden", "Missing or invalid preview cookie")
            return
        }

        val targetPort = parseQuery(queryString)["_ov_port"]?.toIntOrNull() ?: activeTargetPort
        if (targetPort !in 1024..65535 || targetPort in blocked) {
            writeSimpleResponse(output, 403, "Forbidden", "Target port $targetPort is blocked")
            return
        }

        // Connect upstream over preferred family with dual-stack fallback
        val upstreamSocket = connectUpstream(targetPort)
        if (upstreamSocket == null) {
            writeSimpleResponse(output, 502, "Bad Gateway", "Upstream dev server on port $targetPort unavailable")
            return
        }

        activeSockets.add(upstreamSocket)
        try {
            upstreamSocket.use { upstream ->
                upstream.soTimeout = 15_000
                val upstreamOut = upstream.getOutputStream()
                val upstreamIn = BufferedInputStream(upstream.getInputStream())

                val rewrittenHeaders = rewriteRequestHeaders(
                    headers = headers,
                    proxyPort = listeningPort,
                    devPort = targetPort,
                    upstreamAddressHost = formatHostForHeader(upstream.inetAddress, targetPort),
                )
                val outboundHead = buildString {
                    append(method).append(' ').append(rawTarget).append(' ').append(version).append("\r\n")
                    for ((k, v) in rewrittenHeaders) {
                        append(k).append(": ").append(v).append("\r\n")
                    }
                    append("\r\n")
                }
                upstreamOut.write(outboundHead.toByteArray(StandardCharsets.US_ASCII))

                val reqChunked = findHeaderIgnoreCase(headers, "Transfer-Encoding")
                    ?.contains("chunked", ignoreCase = true) == true
                val contentLength = findHeaderIgnoreCase(headers, "Content-Length")?.toLongOrNull() ?: 0L
                if (reqChunked) {
                    copyChunkedBody(input, upstreamOut)
                } else if (contentLength > 0L) {
                    copyFixedBytes(input, upstreamOut, contentLength)
                }
                upstreamOut.flush()

                val upstreamResponseHead = readHeaderBlock(upstreamIn)
                if (upstreamResponseHead == null) {
                    writeSimpleResponse(output, 502, "Bad Gateway", "Empty response from dev server")
                    return
                }

                val respLines = upstreamResponseHead.split("\r\n")
                val statusLine = respLines.firstOrNull().orEmpty()
                val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 502

                val outHeaderLines = ArrayList<String>(respLines.size)
                outHeaderLines += statusLine
                for (i in 1 until respLines.size) {
                    val hLine = respLines[i]
                    val colon = hLine.indexOf(':')
                    if (colon > 0 && hLine.substring(0, colon).equals("Location", ignoreCase = true)) {
                        val rawLoc = hLine.substring(colon + 1).trim()
                        val rewrittenLoc = checkAndRewriteLocation(rawLoc, targetPort, blocked)
                        if (rewrittenLoc == null) {
                            writeSimpleResponse(output, 403, "Forbidden", "Blocked redirect target in upstream response")
                            return
                        }
                        outHeaderLines += "Location: $rewrittenLoc"
                    } else {
                        outHeaderLines += hLine
                    }
                }

                val serializedRespHead = outHeaderLines.joinToString("\r\n") + "\r\n\r\n"
                output.write(serializedRespHead.toByteArray(StandardCharsets.US_ASCII))
                output.flush()

                if (statusCode == 101) {
                    // Full-duplex WebSocket tunnel for Vite/Next HMR; closing either side shuts the other down cleanly.
                    client.soTimeout = 0
                    upstream.soTimeout = 0
                    val upstreamToClient = Thread({
                        try {
                            runCatching { copyStream(upstreamIn, output) }
                        } finally {
                            runCatching { client.close() }
                        }
                    }, "PreviewWsDownstream").apply {
                        isDaemon = true
                        start()
                    }
                    try {
                        runCatching { copyStream(input, upstreamOut) }
                    } finally {
                        runCatching { upstream.close() }
                        runCatching { upstreamToClient.join(1_000L) }
                    }
                    return
                }

                val respContentLen = respLines.firstOrNull { line ->
                    val c = line.indexOf(':')
                    c > 0 && line.substring(0, c).equals("Content-Length", ignoreCase = true)
                }?.substringAfter(':')?.trim()?.toLongOrNull()
                val isChunked = respLines.any { line ->
                    val c = line.indexOf(':')
                    c > 0 && line.substring(0, c).equals("Transfer-Encoding", ignoreCase = true) &&
                        line.contains("chunked", ignoreCase = true)
                }

                if (method == "HEAD" || statusCode == 204 || statusCode == 304) {
                    // No body
                } else if (isChunked) {
                    copyChunkedBody(upstreamIn, output)
                } else if (respContentLen != null) {
                    copyFixedBytes(upstreamIn, output, respContentLen)
                } else {
                    copyStream(upstreamIn, output)
                }
                output.flush()
            }
        } finally {
            activeSockets.remove(upstreamSocket)
        }
    }

    private fun connectUpstream(devPort: Int): Socket? {
        val candidates = if (activePrefersIpv6) {
            listOf("::1" to devPort, "127.0.0.1" to devPort)
        } else {
            upstreamProbeTargetsProvider(devPort)
        }
        for ((host, port) in candidates) {
            val sock = runCatching {
                Socket().apply {
                    connect(InetSocketAddress(InetAddress.getByName(host), port), 500)
                }
            }.getOrNull()
            if (sock != null) return sock
        }
        return null
    }

    private fun hasValidSessionCookie(cookieHeader: String?): Boolean {
        if (cookieHeader.isNullOrBlank()) return false
        val parts = cookieHeader.split(';')
        val expected = sessionCookieValue.toByteArray(StandardCharsets.US_ASCII)
        for (part in parts) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim()
            if (name == COOKIE_NAME &&
                MessageDigest.isEqual(value.toByteArray(StandardCharsets.US_ASCII), expected)
            ) {
                return true
            }
        }
        return false
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        val sb = StringBuilder(byteCount * 2)
        for (b in bytes) {
            sb.append(Character.forDigit((b.toInt() ushr 4) and 0xF, 16))
            sb.append(Character.forDigit(b.toInt() and 0xF, 16))
        }
        return sb.toString()
    }

    companion object {
        const val BOOTSTRAP_PATH = "/__openvibe_preview_init"
        const val COOKIE_NAME = "__ov_preview"
        const val MAX_PENDING_NONCES = 64
        val DEFAULT_INTERNAL_PORTS = setOf(4096, 4097, 4098, 4099)

        fun defaultUpstreamTargets(port: Int): List<Pair<String, Int>> =
            listOf("127.0.0.1" to port, "::1" to port)

        fun sanitizeRelativePath(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith('/')) return "/"
            if (trimmed.startsWith("//") || trimmed.startsWith("/\\")) return "/"
            if (trimmed.any { it == '\r' || it == '\n' || it == '\u0000' || it == '\\' }) return "/"
            return trimmed
        }

        fun rewriteRequestHeaders(
            headers: Map<String, String>,
            proxyPort: Int,
            devPort: Int,
            upstreamAddressHost: String = "localhost:$devPort",
        ): Map<String, String> {
            val out = linkedMapOf<String, String>()
            val isWebSocketUpgrade = headers.any {
                it.key.equals("Upgrade", ignoreCase = true) &&
                    it.value.equals("websocket", ignoreCase = true)
            }
            for ((k, v) in headers) {
                when {
                    k.equals("Host", ignoreCase = true) -> out["Host"] = "localhost:$devPort"
                    k.equals("Origin", ignoreCase = true) ->
                        out["Origin"] = rewriteOriginOrReferer(v, proxyPort, devPort)
                    k.equals("Referer", ignoreCase = true) ->
                        out["Referer"] = rewriteOriginOrReferer(v, proxyPort, devPort)
                    k.equals("Connection", ignoreCase = true) && !isWebSocketUpgrade ->
                        out["Connection"] = "close"
                    else -> out[k] = v
                }
            }
            if (!isWebSocketUpgrade && out.keys.none { it.equals("Connection", ignoreCase = true) }) {
                out["Connection"] = "close"
            }
            if (out.keys.none { it.equals("Host", ignoreCase = true) }) {
                out["Host"] = upstreamAddressHost
            }
            return out
        }

        private fun rewriteOriginOrReferer(value: String, proxyPort: Int, devPort: Int): String {
            return value
                .replace("127.0.0.1:$proxyPort", "localhost:$devPort")
                .replace("localhost:$proxyPort", "localhost:$devPort")
                .replace("[::1]:$proxyPort", "localhost:$devPort")
        }

        private fun checkAndRewriteLocation(
            location: String,
            devPort: Int,
            blockedPorts: Set<Int>,
        ): String? {
            if (location.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
            val uri = runCatching { java.net.URI(location) }.getOrNull() ?: return null
            val port = uri.port.takeIf { it > 0 }
            if (port != null && port in blockedPorts) return null
            val normalizedHost = uri.host?.trim('[', ']')?.lowercase(Locale.ROOT)
            val isLoopback = normalizedHost == "127.0.0.1" || normalizedHost == "localhost" ||
                normalizedHost == "::1" || normalizedHost == "0.0.0.0" ||
                normalizedHost == "::ffff:127.0.0.1"
            if (port != null && port != devPort && isLoopback) {
                return null
            }
            if (uri.scheme != null && isLoopback) {
                val path = uri.rawPath?.ifEmpty { "/" } ?: "/"
                val q = uri.rawQuery?.let { "?$it" } ?: ""
                return "$path$q"
            }
            return location
        }

        private fun formatHostForHeader(addr: InetAddress, port: Int): String =
            if (addr.hostAddress?.contains(':') == true) "[::1]:$port" else "127.0.0.1:$port"

        private fun findHeaderIgnoreCase(headers: Map<String, String>, key: String): String? =
            headers.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

        private fun splitPathAndQuery(target: String): Pair<String, String> {
            val q = target.indexOf('?')
            return if (q == -1) target to "" else target.substring(0, q) to target.substring(q + 1)
        }

        private fun parseQuery(query: String): Map<String, String> {
            if (query.isEmpty()) return emptyMap()
            val out = linkedMapOf<String, String>()
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8.name())
                    val v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                    out[k] = v
                }
            }
            return out
        }

        private fun readHeaderBlock(input: InputStream): String? {
            val buf = ByteArrayOutputStream(1024)
            var state = 0
            while (buf.size() < 32_768) {
                val b = input.read()
                if (b == -1) {
                    return if (buf.size() == 0) null else buf.toString(StandardCharsets.US_ASCII.name())
                }
                buf.write(b)
                state = when (state) {
                    0 -> if (b == '\r'.code) 1 else 0
                    1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                    2 -> if (b == '\r'.code) 3 else 0
                    3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                    else -> 4
                }
                if (state == 4) {
                    val raw = buf.toString(StandardCharsets.US_ASCII.name())
                    return raw.removeSuffix("\r\n\r\n")
                }
            }
            return null
        }

        private fun writeSimpleResponse(output: OutputStream, code: Int, reason: String, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            val head = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            output.write(head.toByteArray(StandardCharsets.US_ASCII))
            output.write(bytes)
            output.flush()
        }

        private fun copyFixedBytes(input: InputStream, output: OutputStream, total: Long) {
            val buf = ByteArray(8192)
            var remaining = total
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = input.read(buf, 0, toRead)
                if (read == -1) break
                output.write(buf, 0, read)
                remaining -= read
            }
        }

        private fun copyChunkedBody(input: InputStream, output: OutputStream) {
            val buf = ByteArray(8192)
            while (true) {
                val sizeLine = readLineCrlf(input) ?: break
                output.write(sizeLine.toByteArray(StandardCharsets.US_ASCII))
                output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                val chunkLen = sizeLine.substringBefore(';').trim().toLongOrNull(16) ?: break
                if (chunkLen == 0L) {
                    // Copy trailing CRLF / trailers
                    while (true) {
                        val trailer = readLineCrlf(input) ?: break
                        output.write(trailer.toByteArray(StandardCharsets.US_ASCII))
                        output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                copyFixedBytes(input, output, chunkLen)
                // Copy CRLF after chunk payload
                val cr = input.read()
                val lf = input.read()
                if (cr != -1) output.write(cr)
                if (lf != -1) output.write(lf)
            }
        }

        private fun readLineCrlf(input: InputStream): String? {
            val out = ByteArrayOutputStream(64)
            while (out.size() < 4096) {
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.US_ASCII.name())
                if (b == '\n'.code) {
                    val raw = out.toByteArray()
                    val end = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                    return String(raw, 0, end, StandardCharsets.US_ASCII)
                }
                out.write(b)
            }
            return out.toString(StandardCharsets.US_ASCII.name())
        }

        private fun copyStream(input: InputStream, output: OutputStream) {
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                output.write(buf, 0, read)
                output.flush()
            }
        }
    }
}
