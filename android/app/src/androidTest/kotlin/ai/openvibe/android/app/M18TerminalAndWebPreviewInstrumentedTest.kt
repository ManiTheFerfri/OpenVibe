// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.engine.ipc.GuestPortScanner
import ai.openvibe.android.feature.media.preview.BrowserConsoleErrorFormatter
import ai.openvibe.android.feature.media.preview.LocalWebPreviewSheet
import ai.openvibe.android.feature.media.terminal.AnsiVt100RingBufferParser
import ai.openvibe.android.feature.media.terminal.VirtualizedTerminalCanvas
import ai.openvibe.android.resilience.preview.PreviewLoopbackProxy
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M18TerminalAndWebPreviewInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun cookieGatedLoopbackProxyLoadsVitePageInWebViewCapturesConsoleErrorAndCleansUp() {
        val devServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val devPort = devServer.localPort
        val running = AtomicBoolean(true)
        val observedHost = AtomicReference<String?>()
        val pageHits = AtomicInteger(0)

        val serverThread = Thread {
            while (running.get() && !devServer.isClosed) {
                val sock = runCatching { devServer.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                        val reqLine = reader.readLine().orEmpty()
                        if (reqLine.isBlank()) return@use
                        val hdrs = mutableMapOf<String, String>()
                        while (true) {
                            val l = reader.readLine() ?: break
                            if (l.isEmpty()) break
                            val colon = l.indexOf(':')
                            if (colon > 0) hdrs[l.substring(0, colon).trim().lowercase()] = l.substring(colon + 1).trim()
                        }
                        observedHost.set(hdrs["host"])
                        pageHits.incrementAndGet()
                        val html = if (reqLine.contains("/next")) {
                            "<html><body><h1>Page2</h1></body></html>"
                        } else {
                            """
                            <html><head><title>Vite</title></head><body>
                            <h1>OpenVibe Preview</h1>
                            <a id="go2" href="/next">Next</a>
                            <script>console.error("E2E_PREVIEW_CONSOLE_ERR");</script>
                            </body></html>
                            """.trimIndent()
                        }
                        val bytes = html.toByteArray(StandardCharsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                                .toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val proxy = PreviewLoopbackProxy()
        var sheetVisible by mutableStateOf(true)
        var stagedPromptOutput by mutableStateOf<String?>(null)
        try {
            val scanner = GuestPortScanner(excludedPortsProvider = { setOf(4096, 4097, 4098, 4099) })
            val detected = runBlocking { scanner.probeManualPort(devPort) }
            assertTrue(detected.isSuccess)

            proxy.start()
            val bootstrapUrl = proxy.createPreviewBootstrapUrl(devPort, "/")

            composeRule.setContent {
                OpenCodeTheme {
                    if (sheetVisible) {
                        LocalWebPreviewSheet(
                            initialPort = devPort,
                            bootstrapUrl = bootstrapUrl,
                            onSwitchPort = { req ->
                                scanner.probeManualPort(req).map { proxy.createPreviewBootstrapUrl(it.port, "/") }
                            },
                            onStageConsoleErrorToPrompt = { stagedPromptOutput = it },
                            onDismiss = { sheetVisible = false },
                        )
                    }
                }
            }

            composeRule.onNodeWithTag("openvibe_local_web_preview_sheet").assertIsDisplayed()
            composeRule.waitUntil(timeoutMillis = 15_000L) {
                pageHits.get() >= 1 && observedHost.get() == "localhost:$devPort"
            }

            // Capture JS console.error via WebChromeClient & copy fenced output without auto-submitting
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                runCatching {
                    composeRule.onNodeWithText("Errors (1)").assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            composeRule.onNodeWithTag("openvibe_preview_console_copy_btn").performClick()
            composeRule.waitForIdle()
            assertTrue(stagedPromptOutput.orEmpty().startsWith("<untrusted_browser_console_output>"))
            assertTrue(stagedPromptOutput.orEmpty().contains("E2E_PREVIEW_CONSOLE_ERR"))

            // Toggle viewport to 1280px cleanly
            composeRule.onNodeWithTag("openvibe_preview_viewport_1280").performClick()

            // Blocked internal port shows inline rejection without crash
            composeRule.onNodeWithTag("openvibe_preview_port_input").performTextReplacement("4097")
            composeRule.onNodeWithTag("openvibe_preview_go_btn").performClick()
            composeRule.onNodeWithTag("openvibe_preview_port_error").assertIsDisplayed()

            // Dismissing tears down WebView inside DisposableEffect cleanly
            composeRule.onNodeWithTag("openvibe_preview_close_btn").performClick()
            composeRule.waitForIdle()
            assertEquals(false, sheetVisible)
        } finally {
            running.set(false)
            proxy.stop()
            devServer.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun virtualizedTerminalCanvasRendersAnsiAndAlternateScreenAdvisory() {
        val parser = AnsiVt100RingBufferParser(maxLines = 500)
        parser.append("\u001b[32mPASS\u001b[0m src/app.test.ts\n")
        parser.append("\u001b[?1049h")

        composeRule.setContent {
            OpenCodeTheme {
                VirtualizedTerminalCanvas(
                    snapshotProvider = { parser.snapshot() },
                    stdinTimedOut = true,
                )
            }
        }

        composeRule.onNodeWithTag("openvibe_virtualized_terminal").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_terminal_alt_screen_advisory").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_terminal_stdin_timeout_banner").assertIsDisplayed()
        composeRule.onNodeWithText("PASS src/app.test.ts").assertIsDisplayed()
    }
}
