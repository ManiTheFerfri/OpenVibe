// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.network.proxy

import okhttp3.Dns
import okhttp3.HttpUrl
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Guards custom BYOK endpoints against SSRF and DNS rebinding both at settings save time
 * and inside `OkHttpClient.dns` right before TCP `SYN` (`TC-38`).
 */
class CustomEndpointSsrfGuard(
    private val dnsResolver: (String) -> List<InetAddress> = { host ->
        InetAddress.getAllByName(host).toList()
    },
) {
    fun validateUrlAndResolvedIps(
        url: HttpUrl,
        allowLanOptIn: Boolean,
    ): Result<List<InetAddress>> = runCatching {
        if (!allowLanOptIn && url.scheme != "https") {
            throw SecurityException("Custom BYOK endpoints require HTTPS unless LAN opt-in is enabled (got ${url.scheme})")
        }
        if (url.scheme != "https" && url.scheme != "http") {
            throw SecurityException("Unsupported URL scheme: ${url.scheme}")
        }
        val host = url.host.trim()
        if (host.equals("localhost", ignoreCase = true) || host.endsWith(".localhost", ignoreCase = true)) {
            throw SecurityException("Blocked loopback host '$host'")
        }
        val resolved = dnsResolver(host)
        if (resolved.isEmpty()) {
            throw UnknownHostException("DNS returned no addresses for $host")
        }
        val requirePrivateForPlainHttp = url.scheme == "http"
        for (addr in resolved) {
            validateAddress(addr, allowLanOptIn, requirePrivateForPlainHttp)
        }
        resolved
    }

    fun asOkHttpDns(allowLanOptIn: Boolean): Dns = Dns { hostname ->
        if (hostname.equals("localhost", ignoreCase = true) || hostname.endsWith(".localhost", ignoreCase = true)) {
            throw UnknownHostException("SSRF blocked loopback hostname: $hostname")
        }
        val resolved = dnsResolver(hostname)
        if (resolved.isEmpty()) {
            throw UnknownHostException("DNS returned no addresses for $hostname")
        }
        for (addr in resolved) {
            try {
                validateAddress(addr, allowLanOptIn, requirePrivateForPlainHttp = false)
            } catch (sec: SecurityException) {
                throw UnknownHostException("SSRF blocked ${addr.hostAddress}: ${sec.message}")
            }
        }
        resolved
    }

    private fun validateAddress(
        address: InetAddress,
        allowLanOptIn: Boolean,
        requirePrivateForPlainHttp: Boolean,
    ) {
        if (address.isLoopbackAddress ||
            address.isAnyLocalAddress ||
            address.isLinkLocalAddress ||
            address.isMulticastAddress
        ) {
            throw SecurityException("Blocked non-routable/loopback/link-local IP: ${address.hostAddress}")
        }
        val raw = address.address
        // Inspect IPv4, IPv4-mapped IPv6 (::ffff:a.b.c.d), IPv4-compatible IPv6 (::a.b.c.d), or NAT64 (64:ff9b::/96)
        val ipv4Bytes: ByteArray? = when {
            address is Inet4Address -> raw
            address is Inet6Address && isEmbeddedIpv4Address(raw) -> raw.copyOfRange(12, 16)
            else -> null
        }
        if (ipv4Bytes != null) {
            val b0 = ipv4Bytes[0].toInt() and 0xFF
            val b1 = ipv4Bytes[1].toInt() and 0xFF
            val isLoopback = b0 == 127
            val isZeroNet = b0 == 0
            val isLinkLocalMetadata = b0 == 169 && b1 == 254
            val isMulticastOrReserved = b0 >= 224
            if (isLoopback || isZeroNet || isLinkLocalMetadata || isMulticastOrReserved) {
                throw SecurityException("Blocked restricted IPv4 address: ${ipv4Bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }}")
            }
            val isRfc1918 = (b0 == 10) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168)
            val isCgnat = (b0 == 100 && b1 in 64..127)
            val isLan = isRfc1918 || isCgnat
            if (isLan && !allowLanOptIn) {
                throw SecurityException("Blocked private LAN/CGNAT IPv4 address without pref_allow_lan_custom_byok")
            }
            if (requirePrivateForPlainHttp && !isLan) {
                throw SecurityException("Plain HTTP is only permitted for private LAN/CGNAT addresses, not public host ${address.hostAddress}")
            }
            return
        }

        // Native IPv6 ranges (::1, fe80::/10 already caught above; enforce ULA fc00::/7 & unspecified)
        val firstByte = raw[0].toInt() and 0xFF
        val secondByte = raw[1].toInt() and 0xFF
        val isLinkLocalManual = firstByte == 0xFE && (secondByte and 0xC0) == 0x80
        val isUla = (firstByte and 0xFE) == 0xFC
        if (isLinkLocalManual) {
            throw SecurityException("Blocked IPv6 link-local address: ${address.hostAddress}")
        }
        val isLanV6 = address.isSiteLocalAddress || isUla
        if (isLanV6 && !allowLanOptIn) {
            throw SecurityException("Blocked IPv6 ULA/site-local address without pref_allow_lan_custom_byok")
        }
        if (requirePrivateForPlainHttp && !isLanV6) {
            throw SecurityException("Plain HTTP is only permitted for private LAN/ULA addresses, not public IPv6 ${address.hostAddress}")
        }
    }

    private fun isEmbeddedIpv4Address(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val isAllZeroPrefix = (0 until 10).all { bytes[it] == 0.toByte() }
        if (isAllZeroPrefix) {
            val isMapped = bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            val isCompat = bytes[10] == 0.toByte() && bytes[11] == 0.toByte()
            if (isMapped || isCompat) return true
        }
        // NAT64 well-known prefix 64:ff9b::/96 (00 64 FF 9B followed by 8 zero bytes)
        return bytes[0] == 0x00.toByte() &&
            bytes[1] == 0x64.toByte() &&
            bytes[2] == 0xFF.toByte() &&
            bytes[3] == 0x9B.toByte() &&
            (4 until 12).all { bytes[it] == 0.toByte() }
    }
}
