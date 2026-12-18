// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.net

import android.net.Uri
import java.net.URI

/**
 * Normalized `(scheme, host, effectivePort)` triple for strict same-origin checks across
 * `RemoteChamberStore`, `WebSessionAuthenticator`, `OpenChamberWebView`, and
 * `OpenChamberWebViewPool`.
 *
 * - `scheme` is always lowercase `"http"` or `"https"`.
 * - `normalizedHost` is lowercase with IPv6 brackets stripped.
 * - `effectivePort` resolves default ports (`80` for `http`, `443` for `https`).
 */
data class AllowedOrigin(
    val scheme: String,
    val normalizedHost: String,
    val effectivePort: Int,
) {
    /**
     * Exact Chromium origin rule for `WebViewCompat.addWebMessageListener` /
     * `addDocumentStartJavaScript`. Default ports are omitted as Chromium expects
     * `"https://example.com"` and `"http://127.0.0.1:4197"`.
     */
    fun toOriginRule(): String {
        val hostPart = if (':' in normalizedHost) "[$normalizedHost]" else normalizedHost
        val isDefault = (scheme == "http" && effectivePort == 80) ||
            (scheme == "https" && effectivePort == 443)
        return if (isDefault) "$scheme://$hostPart" else "$scheme://$hostPart:$effectivePort"
    }

    fun matches(rawScheme: String?, rawHost: String?, rawPort: Int): Boolean {
        val s = rawScheme?.lowercase() ?: return false
        if (s != scheme) return false
        val h = normalizeHost(rawHost) ?: return false
        if (h != normalizedHost) return false
        val p = effectivePortFor(s, rawPort) ?: return false
        return p == effectivePort
    }

    fun matches(uri: URI): Boolean = matches(uri.scheme, uri.host, uri.port)

    fun matches(uri: Uri): Boolean = matches(uri.scheme, uri.host, uri.port)

    fun matches(rawUrl: String): Boolean {
        val other = parse(rawUrl) ?: return false
        return other == this
    }

    companion object {
        /**
         * OpenVibe's own Zone-1 loopback proxy and local OpenChamber engine ports.
         * Remote chambers must never target these loopback ports to avoid SSRF / self-looping.
         */
        val OPENVIBE_RESERVED_LOCAL_PORTS: Set<Int> = setOf(4097, 4098, 4099, 4197)

        fun parse(rawUrl: String): AllowedOrigin? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = normalizeHost(uri.host) ?: return null
            val port = effectivePortFor(scheme, uri.port) ?: return null
            return AllowedOrigin(scheme = scheme, normalizedHost = host, effectivePort = port)
        }

        fun normalizeHost(rawHost: String?): String? {
            val cleaned = rawHost?.trim()?.lowercase()?.trim('[', ']') ?: return null
            if (cleaned.isEmpty()) return null
            return when {
                cleaned == "0:0:0:0:0:0:0:1" -> "::1"
                cleaned == "0:0:0:0:0:0:0:0" -> "::"
                else -> cleaned
            }
        }

        fun effectivePortFor(scheme: String, rawPort: Int): Int? = when {
            rawPort == -1 -> if (scheme == "https") 443 else if (scheme == "http") 80 else null
            rawPort in 1..65535 -> rawPort
            else -> null
        }

        /**
         * Returns true for `localhost`, `127.0.0.0/8`, `::1`, and IPv4-mapped loopback literals.
         */
        fun isLoopbackHost(rawHost: String): Boolean {
            val host = normalizeHost(rawHost) ?: return false
            if (host == "localhost" || host == "::1") return true
            if (isLoopbackIpv4(host)) return true
            if (host.startsWith("::ffff:")) {
                val tail = host.removePrefix("::ffff:")
                if (isLoopbackIpv4(tail)) return true
                // Compressed/expanded hex form for 127.x.y.z (7f00:0..7fff:ffff)
                val firstGroup = tail.substringBefore(':').toIntOrNull(16)
                if (tail.contains(':') && firstGroup != null && firstGroup in 0x7f00..0x7fff) {
                    return true
                }
            }
            return false
        }

        /**
         * Rejects cloud metadata endpoints and unspecified bind-all addresses.
         */
        fun isBlockedMetadataOrUnspecifiedHost(rawHost: String): Boolean {
            val host = normalizeHost(rawHost) ?: return true
            return when (host) {
                "0.0.0.0",
                "::",
                "169.254.169.254",
                "169.254.170.2",
                "::ffff:0.0.0.0",
                "::ffff:0:0",
                "::ffff:169.254.169.254",
                "::ffff:a9fe:a9fe",
                "::ffff:169.254.170.2",
                "::ffff:a9fe:aa02",
                "metadata.google.internal",
                "metadata.goog",
                -> true
                else -> false
            }
        }

        fun isCloudflareAccessHost(rawHost: String?): Boolean {
            val host = normalizeHost(rawHost) ?: return false
            val suffix = ".cloudflareaccess.com"
            return host.endsWith(suffix) && host.length > suffix.length && !host.contains(' ')
        }

        /**
         * Strips userInfo, query parameters, and fragments so tokens/credentials never leak
         * into user-facing error strings or logs.
         */
        fun redactUrlForError(rawUrl: String): String {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return "<invalid-url>"
            val scheme = uri.scheme?.lowercase()?.takeIf { it.isNotBlank() } ?: return "<invalid-url>"
            val host = normalizeHost(uri.host) ?: return "$scheme://<unknown-host>"
            val hostPart = if (':' in host) "[$host]" else host
            val portPart = if (uri.port in 1..65535) ":${uri.port}" else ""
            val pathPart = uri.rawPath?.takeIf { it.isNotEmpty() }.orEmpty()
            return "$scheme://$hostPart$portPart$pathPart"
        }

        private fun isLoopbackIpv4(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { it.toIntOrNull() ?: return false }
            return octets[0] == 127 && octets.all { it in 0..255 }
        }
    }
}
