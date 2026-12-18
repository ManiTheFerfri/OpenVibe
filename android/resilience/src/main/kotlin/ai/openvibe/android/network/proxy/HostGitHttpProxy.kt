// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.network.proxy

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import ai.openvibe.android.credentials.HostCredentialHelperServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionSpec
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.BufferedSink
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zone-1 Git Smart-HTTP Reverse Proxy (`127.0.0.1:<gitProxyPort>/https/<allowedHost>/<repoPath>`).
 *
 * Validates `ovgit_<64Hex>` short-lived proxy tokens issued by [HostCredentialHelperServer],
 * checks `allowedHosts` + [CustomEndpointSsrfGuard], injects the real Zone-1 PAT from
 * [EncryptedCredentialsVault], and streams Smart-HTTP packfile requests/responses with
 * zero full-body buffering over HTTP/2 TLS 1.3 (`ConnectionSpec.MODERN_TLS`, `Section 14.4`, `TC-40`).
 */
class HostGitHttpProxy(
    private val credentialHelperServer: HostCredentialHelperServer,
    private val catalogStore: CredentialVaultCatalogStore,
    private val credentialsVault: EncryptedCredentialsVault,
    private val ssrfGuard: CustomEndpointSsrfGuard = CustomEndpointSsrfGuard(),
    private val routeBaseOverrides: Map<String, String> = emptyMap(),
    private val allowCleartextForTests: Boolean = false,
    private val bypassSsrfForTests: Boolean = false,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    private val _listeningPort = MutableStateFlow<Int?>(null)
    val listeningPort: StateFlow<Int?> = _listeningPort.asStateFlow()

    @Volatile
    private var upstreamClientRef: OkHttpClient? = null

    private fun getOrCreateUpstreamClient(): OkHttpClient {
        upstreamClientRef?.let { return it }
        return synchronized(this) {
            upstreamClientRef?.let { return@synchronized it }
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .followRedirects(false)
            if (!allowCleartextForTests) {
                builder.connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            }
            if (!bypassSsrfForTests) {
                builder.dns(ssrfGuard.asOkHttpDns(allowLanOptIn = false))
            }
            builder.build().also { upstreamClientRef = it }
        }
    }

    fun startListening(preferredPort: Int = DEFAULT_GIT_PROXY_PORT): Int {
        synchronized(this) {
            if (running.get()) {
                return _listeningPort.value ?: error("Git proxy running without port")
            }
            val loopback = InetAddress.getByName("127.0.0.1")
            val bound = runCatching { ServerSocket(preferredPort, 50, loopback) }
                .getOrElse { ServerSocket(0, 50, loopback) }
            serverSocket = bound
            val port = bound.localPort
            _listeningPort.value = port
            running.set(true)

            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "openvibe-git-proxy-worker").apply { isDaemon = true }
            }
            workerPool = pool
            acceptThread = Thread({
                while (running.get() && !bound.isClosed) {
                    try {
                        val client = bound.accept()
                        pool.submit { handleClientSocket(client) }
                    } catch (_: IOException) {
                        if (!running.get()) break
                    } catch (_: Throwable) {
                        if (!running.get()) break
                    }
                }
            }, "openvibe-git-proxy-accept").apply {
                isDaemon = true
                start()
            }
            return port
        }
    }

    fun stop() {
        synchronized(this) {
            if (!running.getAndSet(false)) return
            _listeningPort.value = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            acceptThread?.interrupt()
            acceptThread = null
            workerPool?.shutdownNow()
            workerPool = null
            upstreamClientRef?.let { client ->
                runCatching { client.dispatcher.executorService.shutdown() }
                runCatching { client.connectionPool.evictAll() }
            }
            upstreamClientRef = null
        }
    }

    private fun handleClientSocket(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 120_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())
            try {
                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 3) {
                    writeSimpleError(output, 400, "Bad Request", "Invalid HTTP request line")
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                val rawTarget = parts[1]

                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase(Locale.US)
                        val v = line.substring(idx + 1).trim()
                        headers[k] = v
                    }
                }

                val parsedRoute = parseProxyPath(rawTarget)
                if (parsedRoute == null) {
                    writeSimpleError(output, 400, "Bad Request", "Expected /https/<allowedHost>/<repoPath>")
                    return
                }
                val (allowedHost, upstreamPathAndQuery) = parsedRoute

                val proxyToken = extractBasicPassword(headers["authorization"])
                if (proxyToken == null) {
                    writeUnauthorized(output, "Missing Basic proxy token")
                    return
                }

                val grant = credentialHelperServer.validateProxyToken(proxyToken, allowedHost)
                if (grant == null) {
                    writeUnauthorized(output, "Proxy grant missing, expired, or revoked")
                    return
                }

                val credRecord = catalogStore.findGitCredentialById(grant.credId)
                if (credRecord == null || allowedHost !in credRecord.allowedHosts) {
                    writeUnauthorized(output, "Host not allowed for credential")
                    return
                }

                val overrideBase = routeBaseOverrides[allowedHost]?.trimEnd('/')
                val upstreamUrlStr = if (overrideBase != null) {
                    "$overrideBase/$upstreamPathAndQuery"
                } else {
                    "https://$allowedHost/$upstreamPathAndQuery"
                }
                val upstreamUrl = upstreamUrlStr.toHttpUrlOrNull()
                if (upstreamUrl == null) {
                    writeSimpleError(output, 400, "Bad Request", "Malformed upstream Git URL")
                    return
                }
                if (overrideBase == null && !bypassSsrfForTests) {
                    val ssrfRes = ssrfGuard.validateUrlAndResolvedIps(upstreamUrl, allowLanOptIn = false)
                    if (ssrfRes.isFailure) {
                        writeSimpleError(output, 403, "Forbidden", "SSRF guard blocked upstream Git host")
                        return
                    }
                }

                val realPat = runBlocking {
                    credentialsVault.getSecret(
                        slotId = EncryptedCredentialsVault.credGitHttpsSlot(credRecord.credId),
                        requireUserAuth = credRecord.requireUserAuth,
                    )
                }
                if (realPat.isNullOrEmpty()) {
                    writeUnauthorized(output, "Credential missing from Zone-1 vault")
                    return
                }

                val isChunkedRequest = headers["transfer-encoding"]
                    ?.lowercase(Locale.US)
                    ?.contains("chunked") == true
                val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
                val requestMediaType = headers["content-type"]?.toMediaTypeOrNull()
                val streamingBody = if (isChunkedRequest || contentLength > 0L) {
                    StreamingClientRequestBody(
                        input = input,
                        isChunked = isChunkedRequest,
                        declaredContentLength = contentLength,
                        mediaType = requestMediaType,
                    )
                } else if (method == "POST" || method == "PUT" || method == "PATCH") {
                    ByteArray(0).toRequestBody(requestMediaType)
                } else {
                    null
                }

                val realBasicHeader = "Basic " + Base64.getEncoder().encodeToString(
                    "${credRecord.username}:$realPat".toByteArray(Charsets.UTF_8),
                )
                val reqBuilder = Request.Builder()
                    .url(upstreamUrl)
                    .method(method, streamingBody)
                    .header("Authorization", realBasicHeader)

                for ((k, v) in headers) {
                    if (k in STRIPPED_REQUEST_HEADERS) continue
                    reqBuilder.header(k, v)
                }

                getOrCreateUpstreamClient().newCall(reqBuilder.build()).execute().use { resp ->
                    val statusCode = resp.code
                    val statusMsg = resp.message.ifBlank { "OK" }
                    val respHeaders = StringBuilder()
                    respHeaders.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusMsg).append("\r\n")

                    val upstreamBody = resp.body
                    val respContentLen = upstreamBody?.contentLength() ?: -1L
                    for ((name, value) in resp.headers) {
                        val lower = name.lowercase(Locale.US)
                        if (lower in STRIPPED_RESPONSE_HEADERS) continue
                        respHeaders.append(name).append(": ").append(value).append("\r\n")
                    }
                    val useChunkedResponse = respContentLen < 0L && method != "HEAD" && upstreamBody != null
                    if (useChunkedResponse) {
                        respHeaders.append("Transfer-Encoding: chunked\r\n")
                    } else if (respContentLen >= 0L) {
                        respHeaders.append("Content-Length: ").append(respContentLen).append("\r\n")
                    }
                    respHeaders.append("Connection: close\r\n\r\n")
                    output.write(respHeaders.toString().toByteArray(Charsets.ISO_8859_1))

                    if (method != "HEAD" && upstreamBody != null) {
                        val buf = ByteArray(STREAM_CHUNK_BYTES)
                        upstreamBody.byteStream().use { bodyIn ->
                            while (true) {
                                val n = bodyIn.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                if (useChunkedResponse) {
                                    output.write(Integer.toHexString(n).toByteArray(Charsets.ISO_8859_1))
                                    output.write(CRLF)
                                    output.write(buf, 0, n)
                                    output.write(CRLF)
                                } else {
                                    output.write(buf, 0, n)
                                }
                            }
                        }
                        if (useChunkedResponse) {
                            output.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        }
                    }
                    output.flush()
                }
            } catch (_: Throwable) {
                runCatching {
                    writeSimpleError(output, 502, "Bad Gateway", "Upstream Git proxy failure")
                }
            }
        }
    }

    private class StreamingClientRequestBody(
        private val input: InputStream,
        private val isChunked: Boolean,
        private val declaredContentLength: Long,
        private val mediaType: MediaType?,
    ) : RequestBody() {
        override fun contentType(): MediaType? = mediaType

        override fun contentLength(): Long = if (!isChunked && declaredContentLength >= 0L) declaredContentLength else -1L

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            if (isChunked) {
                while (true) {
                    val sizeLine = readAsciiLine(input) ?: throw EOFException("Unexpected EOF in chunked request body")
                    val hexSize = sizeLine.substringBefore(';').trim()
                    val chunkSize = hexSize.toIntOrNull(16)
                        ?: throw IOException("Malformed chunk size: '$sizeLine'")
                    if (chunkSize == 0) {
                        // Drain optional chunk trailers until blank line
                        while (true) {
                            val trailer = readAsciiLine(input) ?: break
                            if (trailer.isEmpty()) break
                        }
                        break
                    }
                    var remaining = chunkSize
                    while (remaining > 0) {
                        val read = input.read(buf, 0, minOf(buf.size, remaining))
                        if (read < 0) throw EOFException("Truncated HTTP chunk")
                        sink.write(buf, 0, read)
                        remaining -= read
                    }
                    // Consume trailing CRLF after chunk payload
                    val crlf = readAsciiLine(input) ?: throw EOFException("Missing CRLF after chunk")
                    if (crlf.isNotEmpty()) {
                        throw IOException("Expected empty CRLF line after chunk")
                    }
                }
                sink.flush()
            } else if (declaredContentLength > 0L) {
                var remaining = declaredContentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read < 0) throw EOFException("Truncated fixed-length request body")
                    sink.write(buf, 0, read)
                    remaining -= read
                }
                sink.flush()
            }
        }
    }

    private fun writeUnauthorized(output: OutputStream, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 401 Unauthorized\r\n")
            append("WWW-Authenticate: Basic realm=\"OpenVibe Git Proxy\"\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        output.write(headers)
        output.write(body)
        output.flush()
    }

    private fun writeSimpleError(output: OutputStream, code: Int, reason: String, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        output.write(headers)
        output.write(body)
        output.flush()
    }

    companion object Key : DependencyKey<HostGitHttpProxy> {
        override val liveValue: HostGitHttpProxy by lazy {
            HostGitHttpProxy(
                credentialHelperServer = dependency(HostCredentialHelperServer),
                catalogStore = dependency(CredentialVaultCatalogStore),
                credentialsVault = dependency(EncryptedCredentialsVault),
            )
        }
        override val testValue: HostGitHttpProxy by lazy {
            HostGitHttpProxy(
                credentialHelperServer = dependency(HostCredentialHelperServer),
                catalogStore = dependency(CredentialVaultCatalogStore),
                credentialsVault = dependency(EncryptedCredentialsVault),
            )
        }

        const val DEFAULT_GIT_PROXY_PORT: Int = 4099
        private const val STREAM_CHUNK_BYTES: Int = 16 * 1024
        private val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())

        private val STRIPPED_REQUEST_HEADERS = setOf(
            "authorization",
            "host",
            "connection",
            "proxy-connection",
            "transfer-encoding",
            "content-length",
        )

        private val STRIPPED_RESPONSE_HEADERS = setOf(
            "connection",
            "transfer-encoding",
            "content-length",
            "keep-alive",
        )

        internal fun parseProxyPath(rawTarget: String): Pair<String, String>? {
            val cleaned = if (rawTarget.startsWith("http://", ignoreCase = true) ||
                rawTarget.startsWith("https://", ignoreCase = true)
            ) {
                val afterScheme = rawTarget.substringAfter("://")
                "/" + afterScheme.substringAfter('/', missingDelimiterValue = "")
            } else {
                rawTarget
            }
            if (!cleaned.startsWith("/https/")) return null
            val rest = cleaned.removePrefix("/https/")
            val slash = rest.indexOf('/')
            if (slash <= 0) return null
            val rawHost = rest.substring(0, slash)
            val normalizedHost = CredentialVaultCatalogStore.normalizeHost(rawHost)
            if (normalizedHost.isEmpty()) return null
            val pathAndQuery = rest.substring(slash + 1)
            return normalizedHost to pathAndQuery
        }

        internal fun extractBasicPassword(authHeader: String?): String? {
            val raw = authHeader?.trim() ?: return null
            if (!raw.startsWith("Basic ", ignoreCase = true)) return null
            val b64 = raw.substring(6).trim()
            val decoded = runCatching {
                String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
            }.getOrNull() ?: return null
            val colon = decoded.indexOf(':')
            if (colon < 0) return null
            return decoded.substring(colon + 1)
        }

        private fun readAsciiLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            var sawAny = false
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (!sawAny) null else out.toString(Charsets.ISO_8859_1.name())
                }
                sawAny = true
                if (b == '\n'.code) {
                    val bytes = out.toByteArray()
                    val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                        bytes.size - 1
                    } else {
                        bytes.size
                    }
                    return String(bytes, 0, len, Charsets.ISO_8859_1)
                }
                out.write(b)
                if (out.size() > 64 * 1024) {
                    throw IOException("HTTP line exceeded 64 KiB")
                }
            }
        }
    }
}
