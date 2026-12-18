// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.credentials

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Connected peer over an `AF_UNIX` stream socket with verified kernel `SO_PEERCRED` UID.
 */
interface UnixAcceptedPeer {
    val peerUid: Int
    val inputStream: InputStream
    val outputStream: OutputStream
    fun setSoTimeout(timeoutMs: Int)
    fun close()
}

interface UnixSocketServerBinding {
    fun accept(): UnixAcceptedPeer
    fun close()
}

fun interface UnixSocketServerFactory {
    fun bind(socketFile: File, expectedUid: Int): UnixSocketServerBinding
}

/**
 * Production Android `AF_UNIX` filesystem server factory enforcing `0700` parent directory,
 * `<= 107`-byte `sun_path`, `0600` socket file permissions, and strict `SO_PEERCRED`
 * (`peerUid == expectedUid`) verification before a single byte is read (`Section 9.2`).
 */
object AndroidLocalUnixSocketServerFactory : UnixSocketServerFactory {
    override fun bind(socketFile: File, expectedUid: Int): UnixSocketServerBinding {
        val parent = socketFile.parentFile
            ?: throw IOException("Socket file must have a parent directory: ${socketFile.absolutePath}")
        if (!parent.exists()) {
            parent.mkdirs()
        }
        runCatching { Os.chmod(parent.absolutePath, 448) } // 0700

        val canonParent = parent.canonicalPath
        val fullPathBytes = canonParent.toByteArray(Charsets.UTF_8).size +
            1 +
            socketFile.name.toByteArray(Charsets.UTF_8).size
        require(fullPathBytes <= 107) {
            "AF_UNIX socket path ($fullPathBytes bytes) exceeds POSIX 107-byte sun_path limit: $canonParent/${socketFile.name}"
        }

        if (socketFile.exists()) {
            socketFile.delete()
        }

        val boundSocket = LocalSocket(LocalSocket.SOCKET_STREAM)
        var serverSocket: LocalServerSocket? = null
        return try {
            boundSocket.bind(
                LocalSocketAddress(
                    "$canonParent/${socketFile.name}",
                    LocalSocketAddress.Namespace.FILESYSTEM,
                ),
            )
            runCatching { Os.chmod("$canonParent/${socketFile.name}", 384) } // 0600
            serverSocket = LocalServerSocket(boundSocket.fileDescriptor)
            object : UnixSocketServerBinding {
                override fun accept(): UnixAcceptedPeer {
                    while (true) {
                        val client = serverSocket.accept()
                        val peerUid = runCatching { client.peerCredentials.uid }.getOrDefault(-1)
                        if (peerUid != expectedUid) {
                            runCatching { client.close() }
                            continue
                        }
                        return object : UnixAcceptedPeer {
                            override val peerUid: Int = peerUid
                            override val inputStream: InputStream get() = client.inputStream
                            override val outputStream: OutputStream get() = client.outputStream
                            override fun setSoTimeout(timeoutMs: Int) {
                                client.soTimeout = timeoutMs
                            }

                            override fun close() {
                                runCatching { client.close() }
                            }
                        }
                    }
                }

                override fun close() {
                    runCatching { serverSocket.close() }
                    runCatching { boundSocket.close() }
                    runCatching { File(canonParent, socketFile.name).delete() }
                }
            }
        } catch (err: Throwable) {
            runCatching { serverSocket?.close() }
            runCatching { boundSocket.close() }
            runCatching { File(canonParent, socketFile.name).delete() }
            throw if (err is IOException) err else IOException("Failed binding AF_UNIX socket ${socketFile.absolutePath}", err)
        }
    }

    fun defaultUid(): Int = Process.myUid()
}
