// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL

sealed interface WebAuthOutcome {
    data object Authenticated : WebAuthOutcome
    data class NeedsCredentials(val message: String) : WebAuthOutcome
    data class Error(val message: String) : WebAuthOutcome
}

/**
 * Authenticates the target WebView CookieManager against OpenChamber's `POST /auth/session`
 * before loading `<baseUrl>/mobile.html`, so both the per-boot password-protected local engine
 * and password-protected remote chambers skip the web login prompt seamlessly.
 */
object WebSessionAuthenticator {

    suspend fun authenticateSession(
        baseUrl: String,
        password: String?,
        username: String = "",
        cookieManager: CookieManager,
        allowInsecureHttp: Boolean = false,
    ): WebAuthOutcome = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val uri = runCatching { URI(cleanBase) }.getOrNull()
            ?: return@withContext WebAuthOutcome.Error("Invalid server URL: $cleanBase")
        val scheme = uri.scheme?.lowercase() ?: ""
        val host = uri.host?.lowercase()?.trim('[', ']') ?: ""
        val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1"

        if (scheme == "http" && !isLoopback && !allowInsecureHttp) {
            return@withContext WebAuthOutcome.Error(
                "Refusing plain HTTP to '$host'. Enable HTTPS or opt in to Allow Insecure HTTP in Settings.",
            )
        }

        // If no password supplied on remote target, probe /health or /auth/session GET cleanly first.
        val pw = password?.trim().orEmpty()
        if (pw.isEmpty()) {
            return@withContext probeUnauthenticated(cleanBase, isLoopback)
        }

        val payload = JSONObject().apply {
            put("password", pw)
            if (username.isNotBlank()) put("username", username.trim())
        }.toString()

        val authUrl = "$cleanBase/auth/session"
        val conn = try {
            val urlObj = URL(authUrl)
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
            }
        } catch (err: Throwable) {
            return@withContext WebAuthOutcome.Error("Connection failed (${err.javaClass.simpleName}): ${err.message}")
        }

        try {
            conn.outputStream.use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            val code = conn.responseCode
            val setCookies = conn.headerFields.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value.orEmpty() }

            for (cookie in setCookies) {
                cookieManager.setCookie(cleanBase, cookie)
            }
            cookieManager.flush()

            when (code) {
                in 200..299, 302, 303 -> WebAuthOutcome.Authenticated
                401, 403 -> WebAuthOutcome.NeedsCredentials("Authentication rejected ($code). Check server password in Settings.")
                404 -> {
                    // Older / proxy-gated servers without /auth/session: verify root page directly in WebView.
                    WebAuthOutcome.Authenticated
                }
                else -> WebAuthOutcome.Error("Unexpected /auth/session status $code")
            }
        } catch (err: Throwable) {
            val msg = err.message.orEmpty()
            if (msg.contains("CLEARTEXT", ignoreCase = true)) {
                WebAuthOutcome.Error(
                    "Android blocked plain HTTP to non-loopback host '$host'. Use HTTPS (Tailscale/Cloudflare/TLS) or SSH local port forward (http://127.0.0.1:<port>).",
                )
            } else {
                WebAuthOutcome.Error("Auth request failed: $msg")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun probeUnauthenticated(cleanBase: String, isLoopback: Boolean): WebAuthOutcome {
        val conn = try {
            val urlObj = URL("$cleanBase/api/config/settings")
            val rawConn = if (isLoopback) urlObj.openConnection(Proxy.NO_PROXY) else urlObj.openConnection()
            (rawConn as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 6_000
                instanceFollowRedirects = false
            }
        } catch (err: Throwable) {
            return WebAuthOutcome.Error("Unable to reach $cleanBase: ${err.message}")
        }
        return try {
            when (val code = conn.responseCode) {
                in 200..299 -> WebAuthOutcome.Authenticated
                401 -> WebAuthOutcome.NeedsCredentials("This OpenChamber server requires a UI password.")
                else -> WebAuthOutcome.Authenticated // Let WebView render login/Cloudflare/gateway flow directly
            }
        } catch (err: Throwable) {
            val msg = err.message.orEmpty()
            if (msg.contains("CLEARTEXT", ignoreCase = true)) {
                WebAuthOutcome.Error(
                    "Android blocked plain HTTP traffic. Use https:// or forward the port to http://127.0.0.1:<port>.",
                )
            } else {
                WebAuthOutcome.Error("Server check failed: ${err.message}")
            }
        } finally {
            conn.disconnect()
        }
    }
}
