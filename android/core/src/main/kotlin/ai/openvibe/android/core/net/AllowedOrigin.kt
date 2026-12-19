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
            if (uri.rawUserInfo != null) return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = normalizeHost(uri.host) ?: return null
            val port = effectivePortFor(scheme, uri.port) ?: return null
            return AllowedOrigin(scheme = scheme, normalizedHost = host, effectivePort = port)
        }

        fun normalizeHost(rawHost: String?): String? {
            val stripped = rawHost?.trim()?.lowercase()?.trim('[', ']')?.trimEnd('.') ?: return null
            if (stripped.isEmpty()) return null
            if (':' in stripped) {
                val bytes = parseIpv6Bytes(stripped) ?: return null
                return formatCanonicalIpv6(bytes)
            }
            if (isAlternateIpv4Encoding(stripped)) return null
            return stripped
        }

        fun effectivePortFor(scheme: String, rawPort: Int): Int? = when {
            rawPort == -1 -> if (scheme == "https") 443 else if (scheme == "http") 80 else null
            rawPort in 1..65535 -> rawPort
            else -> null
        }

        /**
         * Returns true for `localhost`, `127.0.0.0/8`, `::1`, and strict IPv4-mapped loopback literals.
         */
        fun isLoopbackHost(rawHost: String): Boolean {
            val host = normalizeHost(rawHost) ?: return false
            if (host == "localhost" || host == "::1") return true
            if (isLoopbackIpv4(host)) return true
            if (':' in host) {
                val bytes = parseIpv6Bytes(host) ?: return false
                if (isIpv4MappedBytes(bytes)) {
                    return (bytes[12].toInt() and 0xFF) == 127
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
                "::ffff:169.254.169.254",
                "::ffff:169.254.170.2",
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
            val octets = parseCanonicalIpv4Bytes(host) ?: return false
            return (octets[0].toInt() and 0xFF) == 127
        }

        private fun parseCanonicalIpv4Bytes(host: String): ByteArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || !p.all { it in '0'..'9' }) return null
                if (p.length > 1 && p[0] == '0') return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v.toByte()
            }
            return out
        }

        private fun isAlternateIpv4Encoding(host: String): Boolean {
            if (host.all { it in '0'..'9' }) return true
            if (host.startsWith("0x") && host.length > 2 && host.substring(2).all { it in '0'..'9' || it in 'a'..'f' }) {
                return true
            }
            val parts = host.split('.')
            if (parts.size in 2..4 && parts.all { isNumericIpv4Label(it) }) {
                if (parts.size != 4) return true
                // Reject octal/hex labels or leading zeroes such as 0177.0.0.1 or 0x7f.0.0.1
                if (parts.any { it.startsWith("0x") || (it.length > 1 && it[0] == '0') }) {
                    return true
                }
            }
            return false
        }

        private fun isNumericIpv4Label(label: String): Boolean {
            if (label.isEmpty()) return false
            if (label.startsWith("0x")) {
                return label.length > 2 && label.substring(2).all { it in '0'..'9' || it in 'a'..'f' }
            }
            return label.all { it in '0'..'9' }
        }

        private fun isIpv4MappedBytes(bytes: ByteArray): Boolean {
            if (bytes.size != 16) return false
            for (i in 0 until 10) {
                if (bytes[i] != 0.toByte()) return false
            }
            return bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
        }

        private fun parseIpv6Bytes(raw: String): ByteArray? {
            if (raw.isEmpty() || raw.contains('%')) return null
            if (!raw.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) return null
            val dblIdx = raw.indexOf("::")
            if (dblIdx >= 0 && raw.indexOf("::", dblIdx + 2) >= 0) return null

            val leftParts = if (dblIdx >= 0) {
                raw.substring(0, dblIdx).split(':').filter { it.isNotEmpty() }
            } else {
                raw.split(':')
            }
            val rightParts = if (dblIdx >= 0) {
                raw.substring(dblIdx + 2).split(':').filter { it.isNotEmpty() }
            } else {
                emptyList()
            }

            fun expandSide(parts: List<String>, allowTrailingIpv4: Boolean): List<Int>? {
                val groups = mutableListOf<Int>()
                for ((idx, part) in parts.withIndex()) {
                    if ('.' in part) {
                        if (!allowTrailingIpv4 || idx != parts.lastIndex) return null
                        val v4 = parseCanonicalIpv4Bytes(part) ?: return null
                        groups += ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
                        groups += ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
                    } else {
                        if (part.isEmpty() || part.length > 4) return null
                        val v = part.toIntOrNull(16) ?: return null
                        if (v !in 0..0xFFFF) return null
                        groups += v
                    }
                }
                return groups
            }

            val leftGroups = expandSide(leftParts, allowTrailingIpv4 = dblIdx < 0) ?: return null
            val rightGroups = expandSide(rightParts, allowTrailingIpv4 = true) ?: return null
            val fullGroups = if (dblIdx >= 0) {
                val missing = 8 - leftGroups.size - rightGroups.size
                if (missing < 1) return null
                leftGroups + List(missing) { 0 } + rightGroups
            } else {
                if (leftGroups.size != 8) return null
                leftGroups
            }

            val bytes = ByteArray(16)
            for (i in 0 until 8) {
                bytes[i * 2] = ((fullGroups[i] ushr 8) and 0xFF).toByte()
                bytes[i * 2 + 1] = (fullGroups[i] and 0xFF).toByte()
            }
            return bytes
        }

        private fun formatCanonicalIpv6(bytes: ByteArray): String {
            if (isIpv4MappedBytes(bytes)) {
                val a = bytes[12].toInt() and 0xFF
                val b = bytes[13].toInt() and 0xFF
                val c = bytes[14].toInt() and 0xFF
                val d = bytes[15].toInt() and 0xFF
                return "::ffff:$a.$b.$c.$d"
            }
            val groups = IntArray(8) { i ->
                ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
            }
            // RFC 5952 longest run of >= 2 zero groups (first tie wins)
            var bestStart = -1
            var bestLen = 0
            var curStart = -1
            var curLen = 0
            for (i in 0 until 8) {
                if (groups[i] == 0) {
                    if (curStart == -1) {
                        curStart = i
                        curLen = 1
                    } else {
                        curLen++
                    }
                    if (curLen > bestLen) {
                        bestStart = curStart
                        bestLen = curLen
                    }
                } else {
                    curStart = -1
                    curLen = 0
                }
            }
            if (bestLen < 2) {
                return groups.joinToString(":") { it.toString(16) }
            }
            val sb = StringBuilder()
            var i = 0
            while (i < 8) {
                if (i == bestStart) {
                    sb.append("::")
                    i += bestLen
                    continue
                }
                if (sb.isNotEmpty() && sb[sb.length - 1] != ':') sb.append(':')
                sb.append(groups[i].toString(16))
                i++
            }
            return sb.toString()
        }
    }
}
