package ai.opencode.server

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.charset.StandardCharsets

class M07EmbeddedRoutingSocketFactoryTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun afUnixSocketFactoryEnforcesPeerUidCheckAndBridgesStreams() {
        val sockFile = tempDir.newFile("opencode.sock")
        val responseBytes = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(StandardCharsets.UTF_8)
        var capturedOut = ByteArrayOutputStream()

        // 1. Peer UID mismatch throws SecurityException before reading/writing any stream bytes (TC-35)
        val mismatchFactory = EmbeddedRoutingSocketFactory { _ ->
            object : UnixPeerConnection {
                override val peerUid: Int = 99999
                override val inputStream: InputStream = ByteArrayInputStream(responseBytes)
                override val outputStream: OutputStream = capturedOut
                override fun setSoTimeout(timeoutMs: Int) {}
                override fun getSoTimeout(): Int = 0
                override fun shutdownInput() {}
                override fun shutdownOutput() {}
                override fun close() {}
            }
        }
        mismatchFactory.bindLocalBridge(socketFile = sockFile, targetHost = "127.0.0.1", targetPort = 4096, expectedUid = 10123)

        val mismatchSocket = mismatchFactory.createSocket()
        try {
            mismatchSocket.connect(InetSocketAddress("127.0.0.1", 4096), 1_000)
            fail("Expected SecurityException on mismatched SO_PEERCRED UID")
        } catch (expected: SecurityException) {
            assertTrue(expected.message!!.contains("UID mismatch"))
        } finally {
            runCatching { mismatchSocket.close() }
        }

        // 2. Matching peer UID connects cleanly and forwards streams
        val matchingFactory = EmbeddedRoutingSocketFactory { _ ->
            capturedOut = ByteArrayOutputStream()
            object : UnixPeerConnection {
                override val peerUid: Int = 10123
                override val inputStream: InputStream = ByteArrayInputStream(responseBytes)
                override val outputStream: OutputStream = capturedOut
                override fun setSoTimeout(timeoutMs: Int) {}
                override fun getSoTimeout(): Int = 0
                override fun shutdownInput() {}
                override fun shutdownOutput() {}
                override fun close() {}
            }
        }
        matchingFactory.bindLocalBridge(socketFile = sockFile, targetHost = "127.0.0.1", targetPort = 4096, expectedUid = 10123)

        matchingFactory.createSocket().use { sock ->
            sock.connect(InetSocketAddress("localhost", 4096), 1_000)
            assertTrue(sock.isConnected)
            sock.getOutputStream().write("GET /api/info HTTP/1.1\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            val read = sock.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(read.contains("200 OK"))
            assertTrue(capturedOut.toString(StandardCharsets.UTF_8.name()).contains("/api/info"))
        }

        // Also match IPv6 ::1 loopback cleanly for default bridge host
        assertTrue(matchingFactory.currentBridgeTarget()!!.matches("::1", 4096))
        assertTrue(matchingFactory.currentBridgeTarget()!!.matches("0:0:0:0:0:0:0:1", 4096))
    }

    @Test
    fun embeddedServerUsesHardcodedOpencodeUsernameAndNoProxyPool() = runBlocking {
        val srv = OpenCodeServer.embeddedLocalServer(password = "secret-pw-123")
        assertEquals("http://127.0.0.1:4096", srv.url)
        assertEquals("opencode", srv.username)
        assertNotNull(srv.basicAuthorization)
        assertTrue(srv.basicAuthorization!!.startsWith("Basic "))

        val pools = OpenCodeTransport.liveValue
        assertEquals(Proxy.NO_PROXY, pools.request.proxy)
        assertEquals(OpenCodeTransport.embeddedSocketFactory, pools.request.socketFactory)

        // Fallback TCP still works cleanly for non-bridge loopback ports (MockWebServer)
        val mockServer = MockWebServer()
        mockServer.start()
        try {
            mockServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"version":"2.5.1","pid":42}"""))
            val url = mockServer.url("/api/info")
            val resp = pools.request.newCall(Request.Builder().url(url).build()).execute()
            assertEquals(200, resp.code)
            resp.close()
        } finally {
            mockServer.shutdown()
        }
    }
}
