// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.core.io.AtomicFilePersistence
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Synchronizes Android `LinkProperties.dnsServers` into guest `<rootfsDir>/etc/resolv.conf`
 * atomically on spawn and live `NetworkCallback` updates.
 */
object DnsResolverSynchronizer {
    private val fallbackDnsServers = listOf("1.1.1.1", "8.8.8.8")

    fun refreshDnsFromNetwork(
        rootfsDir: File,
        linkProperties: LinkProperties? = null,
    ): File {
        val addresses = linkProperties?.dnsServers.orEmpty()
        return writeResolvConf(rootfsDir, addresses)
    }

    fun writeResolvConf(
        rootfsDir: File,
        dnsAddresses: List<InetAddress>,
    ): File {
        val resolvedHosts = dnsAddresses
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .mapNotNull { it.hostAddress?.substringBefore('%')?.takeIf(String::isNotBlank) }
            .distinct()
            .ifEmpty { fallbackDnsServers }

        val content = buildString {
            append("# Managed dynamically by OpenVibe DnsResolverSynchronizer\n")
            for (server in resolvedHosts) {
                append("nameserver ").append(server).append('\n')
            }
            append("options ndots:1 attempts:2 timeout:2\n")
        }

        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        val resolvFile = File(etcDir, "resolv.conf")
        AtomicFilePersistence.writeBytesBlocking(resolvFile, content.toByteArray(Charsets.UTF_8))
        return resolvFile
    }

    fun registerNetworkCallback(
        connectivityManager: ConnectivityManager,
        rootfsDir: File,
    ): ConnectivityManager.NetworkCallback {
        val currentProps = runCatching {
            connectivityManager.activeNetwork?.let(connectivityManager::getLinkProperties)
        }.getOrNull()
        refreshDnsFromNetwork(rootfsDir, currentProps)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                refreshDnsFromNetwork(rootfsDir, linkProperties)
            }

            override fun onAvailable(network: Network) {
                val props = runCatching { connectivityManager.getLinkProperties(network) }.getOrNull()
                refreshDnsFromNetwork(rootfsDir, props)
            }
        }
        connectivityManager.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        return callback
    }
}
