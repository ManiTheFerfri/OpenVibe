// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.resilience.preview

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M18PreviewLoopbackProxyTests {
    @Test
    fun enforcesHttpOnlyCookieAtParserBeforeUpstreamAndRewritesViteHeaders() {
        val upstreamConnections = AtomicInteger(0)
        val observedHost = AtomicReference<String?>()
        val observedOrigin = AtomicReference<String?>()
        val upstreamServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)

        val upstreamThread = Thread {
            while (running.get() && !upstreamServer.isClosed) {
                val sock = runCatching { upstreamServer.accept() }.getOrNull() ?: break
                upstreamConnections.incrementAndGet()
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    val reqLine = reader.readLine().orEmpty()
                    val hdrs = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            hdrs[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                        }
                    }
                    observedHost.set(hdrs["host"])
                    observedOrigin.set(hdrs["origin"])

                    if (hdrs["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                        val out = s.getOutputStream()
                        out.write(
                            ("HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n")
                                .toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.flush()
                        Thread.sleep(150)
                    } else {
                        val body = "VITE_OK:$reqLine".toByteArray(StandardCharsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                                .toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.write(body)
                        out.flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val proxy = PreviewLoopbackProxy(
            blockedInternalPortsProvider = { setOf(4096, 4097, 4098, 4099) },
        )
        try {
            val proxyPort = proxy.start()
            val client = OkHttpClient.Builder().followRedirects(false).build()

            // 1. Cookie-less GET must fail with 403 BEFORE touching upstream socket
            client.newCall(
                Request.Builder().url("http://127.0.0.1:$proxyPort/index.html").build(),
            ).execute().use { resp ->
                assertEquals(403, resp.code)
            }
            assertEquals(0, upstreamConnections.get())

            // 2. Internal engine port must be rejected at createPreviewBootstrapUrl
            var blockedRejected = false
            try {
                proxy.createPreviewBootstrapUrl(4097)
            } catch (_: IllegalArgumentException) {
                blockedRejected = true
            }
            assertTrue(blockedRejected)

            // 3. Valid bootstrap URL issues HttpOnly; SameSite=Strict cookie + 302 to /
            val bootstrapUrl = proxy.createPreviewBootstrapUrl(upstreamServer.localPort, "/app")
            val cookieHeader = client.newCall(Request.Builder().url(bootstrapUrl).build()).execute().use { resp ->
                assertEquals(302, resp.code)
                assertEquals("/app", resp.header("Location"))
                val setCookie = resp.header("Set-Cookie").orEmpty()
                assertTrue(setCookie.contains("${PreviewLoopbackProxy.COOKIE_NAME}="))
                assertTrue(setCookie.contains("HttpOnly"))
                assertTrue(setCookie.contains("SameSite=Strict"))
                setCookie.substringBefore(';')
            }

            // Replay of same bootstrap nonce fails with 403
            client.newCall(Request.Builder().url(bootstrapUrl).build()).execute().use { replay ->
                assertEquals(403, replay.code)
            }

            // 4. Proxied GET with cookie forwards Vite Host/Origin cleanly
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$proxyPort/app")
                    .header("Cookie", cookieHeader)
                    .header("Origin", "http://127.0.0.1:$proxyPort")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.string().contains("VITE_OK:GET /app"))
            }
            assertEquals("localhost:${upstreamServer.localPort}", observedHost.get())
            assertEquals("http://localhost:${upstreamServer.localPort}", observedOrigin.get())
            assertEquals(1, upstreamConnections.get())

            // 5. Attempting _ov_port pivot to blocked internal port returns 403 immediately
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$proxyPort/api?_ov_port=4096")
                    .header("Cookie", cookieHeader)
                    .build(),
            ).execute().use { pivot ->
                assertEquals(403, pivot.code)
            }
            assertEquals(1, upstreamConnections.get())
        } finally {
            running.set(false)
            proxy.stop()
            upstreamServer.close()
            upstreamThread.join(1_000)
        }
    }

    @Test
    fun forwardsDualStackIpv6ServerWhenIpv4Unavailable() {
        val ipv6Server = runCatching {
            ServerSocket(0, 8, InetAddress.getByName("::1"))
        }.getOrNull() ?: return // Skip gracefully if host OS disables IPv6 loopback
        val devPort = ipv6Server.localPort
        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get() && !ipv6Server.isClosed) {
                val sock = runCatching { ipv6Server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    val body = "IPV6_VITE_OK".toByteArray(StandardCharsets.UTF_8)
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray(StandardCharsets.US_ASCII),
                    )
                    out.write(body)
                    out.flush()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val proxy = PreviewLoopbackProxy()
        try {
            val proxyPort = proxy.start()
            val client = OkHttpClient.Builder().followRedirects(false).build()
            val bootstrapUrl = proxy.createPreviewBootstrapUrl(devPort, prefersIpv6 = true)
            val cookie = client.newCall(Request.Builder().url(bootstrapUrl).build()).execute().use { r ->
                assertEquals(302, r.code)
                r.header("Set-Cookie").orEmpty().substringBefore(';')
            }
            client.newCall(
                Request.Builder().url("http://127.0.0.1:$proxyPort/").header("Cookie", cookie).build(),
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("IPV6_VITE_OK", r.body.string())
            }
        } finally {
            running.set(false)
            proxy.stop()
            ipv6Server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun rejectsUnauthenticatedWebSocketUpgradeWith403() {
        val proxy = PreviewLoopbackProxy()
        try {
            val proxyPort = proxy.start()
            val wsClient = OkHttpClient()
            val done = CountDownLatch(1)
            val responseCode = AtomicInteger(-1)
            val ws = wsClient.newWebSocket(
                Request.Builder().url("http://127.0.0.1:$proxyPort/hmr").build(),
                object : WebSocketListener() {
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        responseCode.set(response?.code ?: -1)
                        done.countDown()
                    }
                },
            )
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(403, responseCode.get())
            ws.cancel()
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun blocksCrlfInRedirectPathBlocksIpv6PivotRedirectsAndClosesActiveWsOnStop() {
        assertEquals("/", PreviewLoopbackProxy.sanitizeRelativePath("/foo\r\nSet-Cookie: evil=1"))
        assertEquals("/", PreviewLoopbackProxy.sanitizeRelativePath("/\\evil.com"))
        assertEquals("/app?x=1", PreviewLoopbackProxy.sanitizeRelativePath("/app?x=1"))

        val upstreamServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get() && !upstreamServer.isClosed) {
                val sock = runCatching { upstreamServer.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    val reqLine = reader.readLine().orEmpty()
                    val hdrs = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) hdrs[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                    val out = s.getOutputStream()
                    if (reqLine.contains("/pivot6")) {
                        out.write(
                            ("HTTP/1.1 302 Found\r\nLocation: http://[::1]:4097/secret\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                .toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.flush()
                    } else if (hdrs["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                        val key = hdrs["sec-websocket-key"].orEmpty()
                        val sha1 = MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(StandardCharsets.US_ASCII))
                        val accept = Base64.getEncoder().encodeToString(sha1)
                        out.write(
                            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
                                .toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.flush()
                        Thread.sleep(5_000)
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val proxy = PreviewLoopbackProxy()
        try {
            val proxyPort = proxy.start()
            val client = OkHttpClient.Builder().followRedirects(false).build()
            val bootstrap = proxy.createPreviewBootstrapUrl(upstreamServer.localPort, "/app\r\nX-Injected: 1")
            val cookie = client.newCall(Request.Builder().url(bootstrap).build()).execute().use { r ->
                assertEquals(302, r.code)
                assertEquals("/", r.header("Location"))
                r.header("Set-Cookie").orEmpty().substringBefore(';')
            }
            client.newCall(
                Request.Builder().url("http://127.0.0.1:$proxyPort/pivot6").header("Cookie", cookie).build(),
            ).execute().use { pivot ->
                assertEquals(403, pivot.code)
            }

            // Open an authenticated WebSocket tunnel and verify proxy.stop() unblocks and closes cleanly
            val wsOpened = CountDownLatch(1)
            val wsClosed = CountDownLatch(1)
            val ws = client.newWebSocket(
                Request.Builder().url("http://127.0.0.1:$proxyPort/hmr").header("Cookie", cookie).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        wsOpened.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        wsClosed.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        wsClosed.countDown()
                    }
                },
            )
            assertTrue(wsOpened.await(5, TimeUnit.SECONDS))
            proxy.stop()
            assertTrue(wsClosed.await(3, TimeUnit.SECONDS))
            ws.cancel()
        } finally {
            running.set(false)
            proxy.stop()
            upstreamServer.close()
            serverThread.join(1_000)
        }
    }
}
