// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import ai.openvibe.android.core.net.AllowedOrigin
import android.webkit.CookieManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface WebAuthOutcome {
    data object Authenticated : WebAuthOutcome
    data class NeedsCredentials(val message: String) : WebAuthOutcome
    data class Error(val message: String) : WebAuthOutcome
}

data class ConnectionTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val httpStatus: Int? = null,
    val requiresAuth: Boolean = false,
    val isHttps: Boolean = false,
    val isLoopback: Boolean = false,
    val message: String,
)

/**
 * Authenticates the target WebView CookieManager against OpenChamber's `POST /auth/session`
 * before loading `<baseUrl>/mobile.html`, so both the per-boot password-protected local engine
 * and password-protected remote chambers skip the web login prompt seamlessly.
 */
object WebSessionAuthenticator {
    private val httpExecutor = ThreadPoolExecutor(
        4,
        4,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(32),
        { runnable ->
            Thread(runnable, "OpenVibe-WebAuth").apply { isDaemon = true }
        },
    ).apply { allowCoreThreadTimeOut(true) }
    private val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun authenticateSession(
        baseUrl: String,
        password: String?,
        username: String = "",
        cookieManager: CookieManager,
        allowInsecureHttp: Boolean = false,
    ): WebAuthOutcome {
        val cleanBase = baseUrl.trim().trimEnd('/')
        return authenticateSessionWithCookies(
            baseUrl = cleanBase,
            password = password,
            username = username,
            existingCookieHeader = runCatching { cookieManager.getCookie(cleanBase) }.getOrNull(),
            onSetCookies = { cookies ->
                for (cookie in cookies) {
                    cookieManager.setCookie(cleanBase, cookie)
                }
                cookieManager.flush()
            },
            allowInsecureHttp = allowInsecureHttp,
        )
    }

    /**
     * Performs a lightweight, cancellable reachability & optional authentication probe for the
     * Remote Chamber editor's inline "Test Connection" button without mutating WebView cookies.
     */
    suspend fun testConnection(
        baseUrl: String,
        password: String?,
        username: String = "",
        allowInsecureHttp: Boolean = false,
    ): ConnectionTestResult = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val redactedBase = AllowedOrigin.redactUrlForError(cleanBase)
        val uri = runCatching { URI(cleanBase) }.getOrNull()
            ?: return@withContext ConnectionTestResult(
                ok = false,
                latencyMs = 0L,
                message = "Invalid server URL: $redactedBase",
            )
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            return@withContext ConnectionTestResult(
                ok = false,
                latencyMs = 0L,
                message = "Unsupported scheme '${scheme.ifEmpty { "none" }}'. Use https:// or http://.",
            )
        }
        if (uri.rawUserInfo != null) {
            return@withContext ConnectionTestResult(
                ok = false,
                latencyMs = 0L,
                message = "Remove embedded credentials from URL.",
            )
        }
        val origin = AllowedOrigin.parse(cleanBase)
            ?: return@withContext ConnectionTestResult(
                ok = false,
                latencyMs = 0L,
                message = "Invalid server URL: $redactedBase",
            )
        val host = origin.normalizedHost
        val isHttps = scheme == "https"
        val isLoopback = AllowedOrigin.isLoopbackHost(host)
        if (AllowedOrigin.isBlockedMetadataOrUnspecifiedHost(host)) {
            return@withContext ConnectionTestResult(
                ok = false,
                latencyMs = 0L,
                isHttps = isHttps,
                isLoopback = isLoopback,
                message = "Server host '$host' is blocked for security reasons.",
            )
        }
        if (isLoopback && origin.effectivePort in AllowedOrigin.OPENVIBE_RESERVED_LOCAL_PORTS) {
            return@withContext ConnectionTestResult(
                ok = false,
                latencyMs = 0L,
                isHttps = isHttps,
                isLoopback = true,
                message = "Loopback port ${origin.effectivePort} is reserved for OpenVibe's local engine and proxies.",
            )
        }
        if (!isHttps && !isLoopback && !allowInsecureHttp) {
            return@withContext ConnectionTestResult(
                ok = false,
                latencyMs = 0L,
                isHttps = false,
                isLoopback = false,
                message = "Plain HTTP to '$host' is blocked. Use HTTPS or SSH loopback forward.",
            )
        }

        val startNanos = System.nanoTime()
        val elapsedMs = { ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L) }

        try {
            val probe = executeCancellableHttp(
                openConnection = {
                    val urlObj = URL("$cleanBase/api/config/settings")
                    val rawConn = if (isLoopback) urlObj.openConnection(Proxy.NO_PROXY) else urlObj.openConnection()
                    (rawConn as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5_000
                        readTimeout = 6_000
                        instanceFollowRedirects = false
                    }
                },
            ) { conn ->
                conn.responseCode
            }

            if (probe in 200..299) {
                return@withContext ConnectionTestResult(
                    ok = true,
                    latencyMs = elapsedMs(),
                    httpStatus = probe,
                    isHttps = isHttps,
                    isLoopback = isLoopback,
                    message = "Connected (HTTP $probe, ${elapsedMs()} ms)",
                )
            }
            if (probe in setOf(301, 302, 303, 307, 308)) {
                return@withContext ConnectionTestResult(
                    ok = true,
                    latencyMs = elapsedMs(),
                    httpStatus = probe,
                    requiresAuth = true,
                    isHttps = isHttps,
                    isLoopback = isLoopback,
                    message = "Reachable — SSO/proxy sign-in required (HTTP $probe, ${elapsedMs()} ms)",
                )
            }
            if ((probe == 401 || probe == 403) && !password.isNullOrBlank()) {
                val authOutcome = authenticateSessionWithCookies(
                    baseUrl = cleanBase,
                    password = password,
                    username = username,
                    onSetCookies = {},
                    allowInsecureHttp = allowInsecureHttp,
                )
                return@withContext when (authOutcome) {
                    WebAuthOutcome.Authenticated -> ConnectionTestResult(
                        ok = true,
                        latencyMs = elapsedMs(),
                        httpStatus = 200,
                        isHttps = isHttps,
                        isLoopback = isLoopback,
                        message = "Authenticated successfully (${elapsedMs()} ms)",
                    )
                    is WebAuthOutcome.NeedsCredentials -> ConnectionTestResult(
                        ok = false,
                        latencyMs = elapsedMs(),
                        httpStatus = probe,
                        requiresAuth = true,
                        isHttps = isHttps,
                        isLoopback = isLoopback,
                        message = authOutcome.message,
                    )
                    is WebAuthOutcome.Error -> ConnectionTestResult(
                        ok = false,
                        latencyMs = elapsedMs(),
                        httpStatus = probe,
                        isHttps = isHttps,
                        isLoopback = isLoopback,
                        message = authOutcome.message,
                    )
                }
            }
            if (probe == 401 || probe == 403) {
                return@withContext ConnectionTestResult(
                    ok = false,
                    latencyMs = elapsedMs(),
                    httpStatus = probe,
                    requiresAuth = true,
                    isHttps = isHttps,
                    isLoopback = isLoopback,
                    message = "Reachable, auth required (HTTP $probe, ${elapsedMs()} ms). Enter password or sign in via SSO.",
                )
            }
            ConnectionTestResult(
                ok = false,
                latencyMs = elapsedMs(),
                httpStatus = probe,
                isHttps = isHttps,
                isLoopback = isLoopback,
                message = "Server responded with HTTP $probe (${elapsedMs()} ms)",
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            val msg = err.message.orEmpty()
            val detail = if (msg.contains("CLEARTEXT", ignoreCase = true)) {
                "Android blocked plain HTTP to non-loopback host '$host'. Use HTTPS or SSH loopback forward."
            } else {
                "Connection failed (${err.javaClass.simpleName}) for $redactedBase"
            }
            ConnectionTestResult(
                ok = false,
                latencyMs = elapsedMs(),
                isHttps = isHttps,
                isLoopback = isLoopback,
                message = detail,
            )
        }
    }

    internal suspend fun authenticateSessionWithCookies(
        baseUrl: String,
        password: String?,
        username: String = "",
        existingCookieHeader: String? = null,
        onSetCookies: (List<String>) -> Unit = {},
        allowInsecureHttp: Boolean = false,
    ): WebAuthOutcome = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val redactedBase = AllowedOrigin.redactUrlForError(cleanBase)
        val uri = runCatching { URI(cleanBase) }.getOrNull()
            ?: return@withContext WebAuthOutcome.Error("Invalid server URL: $redactedBase")
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            return@withContext WebAuthOutcome.Error(
                "Unsupported server URL scheme '${scheme.ifEmpty { "none" }}'. Use https:// or http://.",
            )
        }
        if (uri.rawUserInfo != null) {
            return@withContext WebAuthOutcome.Error(
                "Do not embed credentials directly in the server URL: $redactedBase",
            )
        }
        val origin = AllowedOrigin.parse(cleanBase)
            ?: return@withContext WebAuthOutcome.Error("Invalid server URL: $redactedBase")
        val host = origin.normalizedHost
        val isLoopback = AllowedOrigin.isLoopbackHost(host)

        if (scheme == "http" && !isLoopback && !allowInsecureHttp) {
            return@withContext WebAuthOutcome.Error(
                "Refusing plain HTTP to '$host'. Enable HTTPS or opt in to Allow Insecure HTTP in Settings.",
            )
        }

        val pw = password?.trim().orEmpty()
        if (pw.isEmpty()) {
            return@withContext probeUnauthenticated(
                cleanBase = cleanBase,
                redactedBase = redactedBase,
                isLoopback = isLoopback,
                existingCookieHeader = existingCookieHeader,
            )
        }

        val payload = buildAuthJsonPayload(password = pw, username = username.trim())
        val originHeader = origin.toOriginRule()

        try {
            executeCancellableHttp(
                openConnection = {
                    val urlObj = URL("$cleanBase/auth/session")
                    val rawConn = if (isLoopback) {
                        urlObj.openConnection(Proxy.NO_PROXY)
                    } else {
                        urlObj.openConnection()
                    }
                    (rawConn as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5_000
                        readTimeout = 8_000
                        instanceFollowRedirects = false
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("Origin", originHeader)
                        if (!existingCookieHeader.isNullOrBlank()) {
                            setRequestProperty("Cookie", existingCookieHeader)
                        }
                    }
                },
            ) { conn ->
                conn.outputStream.use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                val code = conn.responseCode
                val setCookies = conn.headerFields.entries
                    .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                    .flatMap { it.value.orEmpty() }
                val location = conn.headerFields.entries
                    .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                    ?.value?.firstOrNull()

                val outcome = mapPostAuthResponse(
                    code = code,
                    setCookies = setCookies,
                    location = location,
                    expectedOrigin = origin,
                )
                if (outcome == WebAuthOutcome.Authenticated && setCookies.isNotEmpty()) {
                    onSetCookies(setCookies)
                }

                outcome
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            val msg = err.message.orEmpty()
            if (msg.contains("CLEARTEXT", ignoreCase = true)) {
                WebAuthOutcome.Error(
                    "Android blocked plain HTTP to non-loopback host '$host'. Use HTTPS (Tailscale/Cloudflare/TLS) or SSH local port forward (http://127.0.0.1:<port>).",
                )
            } else {
                WebAuthOutcome.Error("Auth request failed (${err.javaClass.simpleName}) for $redactedBase")
            }
        }
    }

    private suspend fun probeUnauthenticated(
        cleanBase: String,
        redactedBase: String,
        isLoopback: Boolean,
        existingCookieHeader: String?,
    ): WebAuthOutcome = try {
        executeCancellableHttp(
            openConnection = {
                val urlObj = URL("$cleanBase/api/config/settings")
                val rawConn = if (isLoopback) urlObj.openConnection(Proxy.NO_PROXY) else urlObj.openConnection()
                (rawConn as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    instanceFollowRedirects = false
                    if (!existingCookieHeader.isNullOrBlank()) {
                        setRequestProperty("Cookie", existingCookieHeader)
                    }
                }
            },
        ) { conn ->
            mapProbeResponse(conn.responseCode)
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (err: Throwable) {
        val msg = err.message.orEmpty()
        if (msg.contains("CLEARTEXT", ignoreCase = true)) {
            WebAuthOutcome.Error(
                "Android blocked plain HTTP traffic. Use https:// or forward the port to http://127.0.0.1:<port>.",
            )
        } else {
            WebAuthOutcome.Error("Unable to reach $redactedBase (${err.javaClass.simpleName})")
        }
    }

    private suspend fun <T> executeCancellableHttp(
        openConnection: () -> HttpURLConnection,
        block: (HttpURLConnection) -> T,
    ): T = suspendCancellableCoroutine { cont ->
        val connRef = AtomicReference<HttpURLConnection?>()
        val task = httpExecutor.submit {
            var conn: HttpURLConnection? = null
            try {
                if (!cont.isActive) return@submit
                conn = openConnection()
                connRef.set(conn)
                if (!cont.isActive) {
                    conn.disconnect()
                    return@submit
                }
                val result = block(conn)
                if (cont.isActive) cont.resume(result)
            } catch (err: Throwable) {
                if (cont.isActive) cont.resumeWithException(err)
            } finally {
                connRef.set(null)
                runCatching { conn?.inputStream?.close() }
                runCatching { conn?.errorStream?.close() }
                runCatching { conn?.disconnect() }
            }
        }
        cont.invokeOnCancellation {
            task.cancel(true)
            val activeConn = connRef.getAndSet(null)
            if (activeConn != null) {
                cancelScope.launch { runCatching { activeConn.disconnect() } }
            }
        }
    }

    private val MAX_AGE_REGEX = Regex("(?i)(?:^|;)\\s*max-age\\s*=\\s*(-?\\d+)")

    internal fun mapPostAuthResponse(
        code: Int,
        setCookies: List<String>,
        location: String?,
        expectedOrigin: AllowedOrigin? = null,
    ): WebAuthOutcome = when (code) {
        in 200..299 -> WebAuthOutcome.Authenticated
        302, 303 -> {
            val hasCookie = setCookies.any { header ->
                val pair = header.substringBefore(';').trim()
                val eq = pair.indexOf('=')
                if (eq <= 0 || eq >= pair.length - 1) return@any false
                val maxAge = MAX_AGE_REGEX.find(header)?.groupValues?.get(1)?.toLongOrNull()
                if (maxAge != null && maxAge <= 0L) return@any false
                true
            }
            val rawLoc = location.orEmpty().trim()
            val locLower = rawLoc.lowercase()
            val redirectsToLoginOrError =
                locLower.contains("/login") ||
                    locLower.contains("/signin") ||
                    locLower.contains("?error=") ||
                    locLower.contains("&error=")
            val isCrossOriginRedirect = expectedOrigin != null && rawLoc.isNotEmpty() && run {
                when {
                    rawLoc.startsWith("//") -> {
                        val abs = AllowedOrigin.parse("${expectedOrigin.scheme}:$rawLoc")
                        abs == null || abs != expectedOrigin
                    }
                    locLower.startsWith("http://") || locLower.startsWith("https://") -> {
                        val abs = AllowedOrigin.parse(rawLoc)
                        abs == null || abs != expectedOrigin
                    }
                    rawLoc.contains("://") -> true
                    else -> false
                }
            }
            if (hasCookie && !redirectsToLoginOrError && !isCrossOriginRedirect) {
                WebAuthOutcome.Authenticated
            } else {
                WebAuthOutcome.NeedsCredentials(
                    "Authentication redirect ($code) did not establish a valid session. Check server password in Settings.",
                )
            }
        }
        401, 403 -> WebAuthOutcome.NeedsCredentials(
            "Authentication rejected ($code). Check server password in Settings.",
        )
        404 -> WebAuthOutcome.Error(
            "Server does not expose /auth/session (HTTP 404). Verify the server URL or clear the password for SSO servers.",
        )
        else -> WebAuthOutcome.Error("Unexpected /auth/session status $code")
    }

    internal fun mapProbeResponse(code: Int): WebAuthOutcome = when (code) {
        in 200..299 -> WebAuthOutcome.Authenticated
        301, 302, 303, 307, 308 -> WebAuthOutcome.Authenticated // Let WebView render SSO/Cloudflare login flow
        401 -> WebAuthOutcome.NeedsCredentials("This OpenChamber server requires a UI password.")
        403 -> WebAuthOutcome.NeedsCredentials("Access forbidden (403). Sign in via SSO/proxy or check credentials.")
        else -> WebAuthOutcome.Error("Server check returned HTTP $code")
    }

    internal fun buildAuthJsonPayload(password: String, username: String): String {
        val sb = StringBuilder(64 + password.length + username.length)
        sb.append("{\"password\":\"")
        appendJsonEscaped(sb, password)
        sb.append('"')
        if (username.isNotBlank()) {
            sb.append(",\"username\":\"")
            appendJsonEscaped(sb, username)
            sb.append('"')
        }
        sb.append('}')
        return sb.toString()
    }

    private fun appendJsonEscaped(out: StringBuilder, value: String) {
        for (ch in value) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append("\\u%04x".format(ch.code))
                } else {
                    out.append(ch)
                }
            }
        }
    }
}
