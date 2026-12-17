package ai.opencode.server

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

data class UnixBridgeTarget(
    val socketFile: File,
    val targetHost: String = DEFAULT_BRIDGE_HOST,
    val targetPort: Int = DEFAULT_BRIDGE_PORT,
    val expectedUid: Int = Process.myUid(),
) {
    fun matches(host: String?, port: Int): Boolean {
        if (port != targetPort || host.isNullOrBlank()) return false
        val normalized = host.lowercase()
        val expected = targetHost.lowercase()
        return normalized == expected || (
            expected == DEFAULT_BRIDGE_HOST &&
                (normalized == "localhost" || normalized == "::1" || normalized == "0:0:0:0:0:0:0:1")
            )
    }

    companion object {
        const val DEFAULT_BRIDGE_HOST = "127.0.0.1"
        const val DEFAULT_BRIDGE_PORT = 4096
    }
}

interface UnixPeerConnection {
    val peerUid: Int
    val inputStream: InputStream
    val outputStream: OutputStream
    fun setSoTimeout(timeoutMs: Int)
    fun getSoTimeout(): Int
    fun shutdownInput()
    fun shutdownOutput()
    fun close()
}

fun interface UnixPeerConnector {
    fun connect(socketFile: File): UnixPeerConnection
}

object AndroidLocalSocketConnector : UnixPeerConnector {
    override fun connect(socketFile: File): UnixPeerConnection {
        if (!socketFile.exists()) {
            throw IOException("AF_UNIX bridge socket not present: ${socketFile.absolutePath}")
        }
        val localSocket = LocalSocket(LocalSocket.SOCKET_STREAM)
        try {
            localSocket.connect(
                LocalSocketAddress(
                    socketFile.absolutePath,
                    LocalSocketAddress.Namespace.FILESYSTEM,
                ),
            )
            val peerUid = localSocket.peerCredentials.uid
            return object : UnixPeerConnection {
                override val peerUid: Int = peerUid
                override val inputStream: InputStream get() = localSocket.inputStream
                override val outputStream: OutputStream get() = localSocket.outputStream
                override fun setSoTimeout(timeoutMs: Int) {
                    localSocket.soTimeout = timeoutMs
                }

                override fun getSoTimeout(): Int = localSocket.soTimeout
                override fun shutdownInput() = localSocket.shutdownInput()
                override fun shutdownOutput() = localSocket.shutdownOutput()
                override fun close() = localSocket.close()
            }
        } catch (err: Throwable) {
            runCatching { localSocket.close() }
            throw if (err is IOException) err else IOException("Failed connecting AF_UNIX socket ${socketFile.absolutePath}", err)
        }
    }
}

/**
 * Zone-1 [SocketFactory] bridging synthetic `http://127.0.0.1:4096` traffic cleanly onto
 * `<filesDir>/runtime/opencode_bridge/opencode.sock` (`AF_UNIX` `SOCK_STREAM`) with strict
 * `SO_PEERCRED` UID verification (`expectedUid == Process.myUid()`) and zero `/proc/net/tcp` reads.
 */
class EmbeddedRoutingSocketFactory(
    private val peerConnector: UnixPeerConnector = AndroidLocalSocketConnector,
) : SocketFactory() {
    private val activeBridge = AtomicReference<UnixBridgeTarget?>(null)

    fun bindLocalBridge(
        socketFile: File,
        targetHost: String = UnixBridgeTarget.DEFAULT_BRIDGE_HOST,
        targetPort: Int = UnixBridgeTarget.DEFAULT_BRIDGE_PORT,
        expectedUid: Int = Process.myUid(),
    ) {
        activeBridge.set(
            UnixBridgeTarget(
                socketFile = socketFile,
                targetHost = targetHost,
                targetPort = targetPort,
                expectedUid = expectedUid,
            ),
        )
    }

    fun clearLocalBridge() {
        activeBridge.set(null)
    }

    fun currentBridgeTarget(): UnixBridgeTarget? = activeBridge.get()

    override fun createSocket(): Socket = RoutingBridgeSocket(activeBridge, peerConnector)

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            if (activeBridge.get()?.matches(host, port) != true) {
                bind(InetSocketAddress(localHost, localPort))
            }
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(address: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(address, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            if (activeBridge.get()?.matches(address.hostAddress, port) != true) {
                bind(InetSocketAddress(localAddress, localPort))
            }
            connect(InetSocketAddress(address, port))
        }
}

typealias AfUnixBridgeSocketFactory = EmbeddedRoutingSocketFactory

internal class RoutingBridgeSocket(
    private val activeBridge: AtomicReference<UnixBridgeTarget?>,
    private val peerConnector: UnixPeerConnector,
) : Socket() {
    private val stateLock = Any()
    private val fallbackTcpSocket = Socket()

    @Volatile
    private var unixPeer: UnixPeerConnection? = null

    @Volatile
    private var remoteSocketAddr: SocketAddress? = null

    @Volatile
    private var remoteHostAddr: InetAddress? = null

    @Volatile
    private var remotePortNumber: Int = 0

    @Volatile
    private var pendingSoTimeoutMs: Int = 0

    @Volatile
    private var inputShut = false

    @Volatile
    private var outputShut = false

    @Volatile
    private var socketClosed = false

    override fun connect(endpoint: SocketAddress?) {
        connect(endpoint, 0)
    }

    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        if (socketClosed) throw IOException("Socket is closed")
        val inetEndpoint = endpoint as? InetSocketAddress
        val bridgeTarget = activeBridge.get()
        val hostCandidate = inetEndpoint?.address?.hostAddress ?: inetEndpoint?.hostString
        if (inetEndpoint != null && bridgeTarget != null && bridgeTarget.matches(hostCandidate, inetEndpoint.port)) {
            val conn = peerConnector.connect(bridgeTarget.socketFile)
            if (conn.peerUid != bridgeTarget.expectedUid) {
                runCatching { conn.close() }
                throw SecurityException(
                    "AF_UNIX SO_PEERCRED UID mismatch on ${bridgeTarget.socketFile.name}: " +
                        "expected=${bridgeTarget.expectedUid}, actual=${conn.peerUid}",
                )
            }
            synchronized(stateLock) {
                if (socketClosed) {
                    runCatching { conn.close() }
                    throw IOException("Socket closed during connect")
                }
                if (pendingSoTimeoutMs > 0) {
                    conn.setSoTimeout(pendingSoTimeoutMs)
                }
                unixPeer = conn
                remoteSocketAddr = inetEndpoint
                remoteHostAddr = inetEndpoint.address ?: runCatching { InetAddress.getByName(bridgeTarget.targetHost) }.getOrNull()
                remotePortNumber = inetEndpoint.port
            }
            return
        }
        fallbackTcpSocket.connect(endpoint, timeout)
    }

    override fun bind(bindpoint: SocketAddress?) {
        if (unixPeer == null) {
            fallbackTcpSocket.bind(bindpoint)
        }
    }

    override fun getInputStream(): InputStream = unixPeer?.inputStream ?: fallbackTcpSocket.getInputStream()

    override fun getOutputStream(): OutputStream = unixPeer?.outputStream ?: fallbackTcpSocket.getOutputStream()

    override fun shutdownInput() {
        val peer = unixPeer
        if (peer != null) {
            inputShut = true
            peer.shutdownInput()
        } else {
            fallbackTcpSocket.shutdownInput()
        }
    }

    override fun shutdownOutput() {
        val peer = unixPeer
        if (peer != null) {
            outputShut = true
            peer.shutdownOutput()
        } else {
            fallbackTcpSocket.shutdownOutput()
        }
    }

    override fun close() {
        val peerToClose: UnixPeerConnection?
        synchronized(stateLock) {
            if (socketClosed) return
            socketClosed = true
            peerToClose = unixPeer
            unixPeer = null
        }
        if (peerToClose != null) {
            runCatching { peerToClose.close() }
            runCatching { fallbackTcpSocket.close() }
        } else {
            fallbackTcpSocket.close()
        }
    }

    override fun isConnected(): Boolean = unixPeer != null || fallbackTcpSocket.isConnected

    override fun isBound(): Boolean = unixPeer != null || fallbackTcpSocket.isBound

    override fun isClosed(): Boolean = if (remoteSocketAddr != null || socketClosed) socketClosed else fallbackTcpSocket.isClosed

    override fun isInputShutdown(): Boolean = if (unixPeer != null) inputShut else fallbackTcpSocket.isInputShutdown

    override fun isOutputShutdown(): Boolean = if (unixPeer != null) outputShut else fallbackTcpSocket.isOutputShutdown

    override fun setSoTimeout(timeout: Int) {
        pendingSoTimeoutMs = timeout
        val peer = unixPeer
        if (peer != null) {
            peer.setSoTimeout(timeout)
        } else if (!fallbackTcpSocket.isClosed) {
            fallbackTcpSocket.soTimeout = timeout
        }
    }

    override fun getSoTimeout(): Int = unixPeer?.getSoTimeout() ?: pendingSoTimeoutMs.takeIf { fallbackTcpSocket.isClosed } ?: fallbackTcpSocket.soTimeout

    override fun setTcpNoDelay(on: Boolean) {
        if (unixPeer == null && !fallbackTcpSocket.isClosed) {
            fallbackTcpSocket.tcpNoDelay = on
        }
    }

    override fun getTcpNoDelay(): Boolean = if (unixPeer != null) true else fallbackTcpSocket.tcpNoDelay

    override fun setKeepAlive(on: Boolean) {
        if (unixPeer == null && !fallbackTcpSocket.isClosed) {
            fallbackTcpSocket.keepAlive = on
        }
    }

    override fun getKeepAlive(): Boolean = if (unixPeer != null) false else fallbackTcpSocket.keepAlive

    override fun setSendBufferSize(size: Int) {
        if (unixPeer == null && !fallbackTcpSocket.isClosed) {
            fallbackTcpSocket.sendBufferSize = size
        }
    }

    override fun getSendBufferSize(): Int = if (unixPeer != null) 65_536 else fallbackTcpSocket.sendBufferSize

    override fun setReceiveBufferSize(size: Int) {
        if (unixPeer == null && !fallbackTcpSocket.isClosed) {
            fallbackTcpSocket.receiveBufferSize = size
        }
    }

    override fun getReceiveBufferSize(): Int = if (unixPeer != null) 65_536 else fallbackTcpSocket.receiveBufferSize

    override fun getInetAddress(): InetAddress? = remoteHostAddr ?: fallbackTcpSocket.inetAddress

    override fun getPort(): Int = if (remoteSocketAddr != null) remotePortNumber else fallbackTcpSocket.port

    override fun getLocalAddress(): InetAddress =
        if (unixPeer != null) InetAddress.getLoopbackAddress() else fallbackTcpSocket.localAddress

    override fun getLocalPort(): Int = if (unixPeer != null) 0 else fallbackTcpSocket.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = remoteSocketAddr ?: fallbackTcpSocket.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? =
        if (unixPeer != null) InetSocketAddress(InetAddress.getLoopbackAddress(), 0) else fallbackTcpSocket.localSocketAddress
}
