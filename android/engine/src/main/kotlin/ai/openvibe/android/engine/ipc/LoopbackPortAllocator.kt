// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.ipc

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

data class AllocatedZone1Ports(
    val interceptorPort: Int,
    val previewProxyPort: Int,
    val gitProxyPort: Int,
)

/**
 * Allocates Zone-1 loopback ports (`127.0.0.1`) prior to `PRoot` launch (Section 1.1 & 1.9.1)
 * using direct bind probes instead of reading SELinux-restricted `/proc/net/tcp*`.
 */
object LoopbackPortAllocator {
    const val PREFERRED_INTERCEPTOR_PORT = 4097
    const val PREFERRED_PREVIEW_PROXY_PORT = 4098
    const val PREFERRED_GIT_PROXY_PORT = 4099
    val FALLBACK_PORT_RANGE: IntRange = 14096..14296

    fun allocateZone1Ports(): AllocatedZone1Ports {
        val used = LinkedHashSet<Int>(3)
        val interceptor = reserveAvailablePort(PREFERRED_INTERCEPTOR_PORT, used)
        used.add(interceptor)
        val preview = reserveAvailablePort(PREFERRED_PREVIEW_PROXY_PORT, used)
        used.add(preview)
        val git = reserveAvailablePort(PREFERRED_GIT_PROXY_PORT, used)
        used.add(git)
        return AllocatedZone1Ports(
            interceptorPort = interceptor,
            previewProxyPort = preview,
            gitProxyPort = git,
        )
    }

    fun reserveAvailablePort(
        preferredPort: Int,
        excludedPorts: Set<Int> = emptySet(),
    ): Int {
        bindPortOrFallback(preferredPort, excludedPorts).use { sock ->
            return sock.localPort
        }
    }

    fun bindPortOrFallback(
        preferredPort: Int,
        excludedPorts: Set<Int> = emptySet(),
    ): ServerSocket {
        val loopback = InetAddress.getByName("127.0.0.1")
        if (preferredPort !in excludedPorts) {
            tryBind(loopback, preferredPort)?.let { return it }
        }
        for (candidate in FALLBACK_PORT_RANGE) {
            if (candidate in excludedPorts) continue
            tryBind(loopback, candidate)?.let { return it }
        }
        // Final emergency fallback: kernel-assigned ephemeral loopback port
        for (attempt in 0 until 16) {
            val socket = tryBind(loopback, 0) ?: continue
            if (socket.localPort !in excludedPorts) {
                return socket
            }
            socket.close()
        }
        throw IOException("Unable to bind any Zone-1 loopback port (preferred=$preferredPort, excluded=$excludedPorts)")
    }

    private fun tryBind(loopback: InetAddress, port: Int): ServerSocket? = try {
        ServerSocket(port, 50, loopback).apply {
            reuseAddress = true
        }
    } catch (_: IOException) {
        null
    }
}
