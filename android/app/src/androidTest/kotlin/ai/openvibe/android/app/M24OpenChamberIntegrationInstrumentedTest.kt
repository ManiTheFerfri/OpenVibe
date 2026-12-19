// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferences
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.BootstrapUiState
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.OpenChamberLaunchSpecBuilder
import ai.openvibe.android.engine.runtime.OpenChamberPorts
import ai.openvibe.android.engine.runtime.OpenChamberServerManager
import ai.openvibe.android.engine.runtime.OpenChamberStartConfig
import ai.openvibe.android.core.net.AllowedOrigin
import ai.openvibe.android.ui.HomeScreen
import ai.openvibe.android.web.OpenChamberWebView
import ai.openvibe.android.web.WebAuthOutcome
import ai.openvibe.android.web.WebSessionAuthenticator
import ai.openvibe.android.workspace.direct.DirectPhoneStorageManager
import android.os.Environment
import android.util.Base64
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

@RunWith(AndroidJUnit4::class)
class M24OpenChamberIntegrationInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun realProotOpenChamberBootAuthMobileHtmlAndControlRoomUi(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m24").apply {
            deleteRecursively()
            mkdirs()
        }
        val extractor = AssetRootfsVerifyAndExtractor(context = context, filesDir = testRoot)
        val manifest = extractor.verifyOrExtractIfNeeded().getOrThrow()
        assertEquals(2, manifest.rootfsSchemaVersion)
        assertTrue(File(extractor.rootfsDir, "opt/openvibe/android-shim.cjs").isFile)
        assertTrue(File(extractor.rootfsDir, "usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js").isFile)
        assertTrue(File(extractor.rootfsDir, "usr/local/lib/node_modules/@openchamber/web/dist/mobile.html").isFile)

        val prefsRepo = OpenVibePreferencesRepository(
            context,
            file = File(testRoot, "datastore/prefs.preferences_pb"),
        )
        val selfTester = ProotSeccompSelfTester(
            context = context,
            preferencesRepository = prefsRepo,
            filesDir = testRoot,
        )
        val selfTest = selfTester.verifyKernelAndGuestRuntimes(
            rootfsDir = extractor.rootfsDir,
            expectedOpencodeVersion = manifest.opencodeBundledVersion,
            rootfsSha256Hex = manifest.compressedSha256Hex,
        ).getOrThrow()

        val guestHome = File(testRoot, "runtime/guest_home").apply { mkdirs() }
        val storageMgr = DirectPhoneStorageManager(context = context, allFilesAccessChecker = { false })
        val workspace = storageMgr.resolveWorkspaceBinding("/root/projects-private", guestHome)

        val cfg = GuestConfigSynthesizer { "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n" }
            .synthesizeOpenCodeV2Config(
                interceptorPort = LoopbackPortAllocator.reserveAvailablePort(4097),
                proxyToken = "m24-token",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(testRoot, "runtime/guest_config"),
                projectWorkspaceDir = File(workspace.hostPath),
                includeWorkspaceAgentsMd = false,
            )

        val manager = OpenChamberServerManager(
            filesDir = testRoot,
            specBuilder = OpenChamberLaunchSpecBuilder(
                filesDir = testRoot,
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            ),
            preferencesRepository = prefsRepo,
            lifecycleRepository = EngineLifecycleRepository(),
            portAllocator = { OpenChamberPorts.reserveOpenChamberPort() },
        )

        try {
            val running = manager.startOrReuse(
                OpenChamberStartConfig(
                    synthesizedConfig = cfg,
                    workspaceGuestDir = workspace.guestWorkDir,
                    workspaceHostDir = workspace.hostPath,
                ),
            ).getOrThrow()

            assertTrue(running.port > 0)
            assertTrue(selfTest.nodeCheckPassed)

            // Authenticate via /auth/session into CookieManager and fetch /mobile.html
            val cm = CookieManager.getInstance().apply { setAcceptCookie(true) }
            val auth = WebSessionAuthenticator.authenticateSession(
                baseUrl = running.baseUrl,
                password = running.uiPassword,
                cookieManager = cm,
                allowInsecureHttp = true,
            )
            assertEquals(WebAuthOutcome.Authenticated, auth)

            val conn = (URL("${running.baseUrl}/mobile.html").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                cm.getCookie(running.baseUrl)?.let { setRequestProperty("Cookie", it) }
            }
            val statusCode = conn.responseCode
            val html = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            assertEquals(200, statusCode)
            assertTrue("Expected /mobile.html content, got len=${html.length}", html.contains("<html", ignoreCase = true))

            // Verify OpenVibeBridge origin isolation & download validation in a real WebView on API 33+
            verifyOpenVibeBridgeAndOriginIsolation(
                context = context,
                localBaseUrl = running.baseUrl,
            )

            // Verify Control Room Compose UI renders core cards & buttons cleanly
            composeRule.setContent {
                OpenCodeTheme {
                    HomeScreen(
                        bootstrapState = BootstrapUiState.Ready(manifest, selfTest),
                        serverState = running,
                        prefs = OpenVibePreferences(),
                        hasAllFilesAccess = false,
                        activeWorkspace = workspace,
                        recentWorkspaces = emptyList(),
                        remoteChambers = emptyList(),
                        recentLogs = emptyList(),
                        noticeBanner = null,
                        onDismissNotice = {},
                        onRequestAllFilesAccess = {},
                        onPickPhoneFolder = {},
                        onSelectWorkspacePath = {},
                        onOpenLocalChamber = {},
                        onOpenRemoteChamber = {},
                        onRestartEngine = {},
                        onStopEngine = {},
                        onRepairRuntime = {},
                        onOpenSettings = {},
                    )
                }
            }
            composeRule.onNodeWithTag("openvibe_embedded_bootstrap_root").assertIsDisplayed()
            composeRule.onNodeWithTag("openvibe_bootstrap_status_card").assertIsDisplayed()
            composeRule.onNodeWithTag("openvibe_saf_picker_btn").assertIsDisplayed()
            composeRule.onNodeWithTag("openvibe_grant_all_files_btn").assertIsDisplayed()
        } finally {
            manager.stop()
            testRoot.deleteRecursively()
        }
    }

    private suspend fun verifyOpenVibeBridgeAndOriginIsolation(
        context: android.content.Context,
        localBaseUrl: String,
    ) {
        val localOrigin = requireNotNull(AllowedOrigin.parse(localBaseUrl)) {
            "Expected valid local origin for $localBaseUrl"
        }
        val remoteOrigin = requireNotNull(AllowedOrigin.parse("https://example.invalid"))
        val dlDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val savedNameProbe = "m24_probe.txt"
        val preExisting = File(dlDir, savedNameProbe).apply { delete() }

        // Direct validation: oversized payload and path-traversal filename rejected/sanitized.
        val oversized = OpenChamberWebView.decodeAndSaveBase64Download(
            base64Data = "A".repeat(OpenChamberWebView.MAX_BASE64_DOWNLOAD_CHARS + 1),
            requestedFileName = "../../escape.txt",
            targetDir = dlDir,
        )
        assertTrue("Oversized base64 download must fail", oversized.isFailure)
        val sanitizedSaved = OpenChamberWebView.decodeAndSaveBase64Download(
            base64Data = Base64.encodeToString("m24-ok".toByteArray(Charsets.UTF_8), Base64.NO_WRAP),
            requestedFileName = "../../$savedNameProbe",
            targetDir = dlDir,
        ).getOrThrow()
        assertEquals(savedNameProbe, sanitizedSaved.name)
        assertEquals(dlDir.canonicalPath, sanitizedSaved.parentFile?.canonicalPath)
        sanitizedSaved.delete()
        preExisting.delete()

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var localWv: OpenChamberWebView? = null
        var remoteWv: OpenChamberWebView? = null
        try {
            val localReady = CompletableDeferred<Boolean>()
            val emptyRejectNotice = CompletableDeferred<String>()
            val savedNotice = CompletableDeferred<String>()
            instrumentation.runOnMainSync {
                localWv = OpenChamberWebView(
                    context = context,
                    targetKey = "local",
                    allowedOrigin = localOrigin,
                    onRequestFileChooser = { cb, _ -> cb.onReceiveValue(null) },
                    onPageReadyChanged = { ready -> if (ready && !localReady.isCompleted) localReady.complete(true) },
                    onLoadFailure = { err -> if (!localReady.isCompleted) localReady.completeExceptionally(AssertionError(err)) },
                    onRenderGone = { if (!localReady.isCompleted) localReady.completeExceptionally(AssertionError("WebView renderer gone")) },
                    onNotice = { msg ->
                        if (msg.startsWith("Export rejected:") && !emptyRejectNotice.isCompleted) {
                            emptyRejectNotice.complete(msg)
                        } else if (msg.startsWith("Saved download:") && !savedNotice.isCompleted) {
                            savedNotice.complete(msg)
                        }
                    },
                ).also { it.loadUrl("$localBaseUrl/mobile.html") }
            }
            assertTrue(withTimeout(20_000L) { localReady.await() })

            val localBridgeCheck = evalJs(
                instrumentation,
                checkNotNull(localWv),
                "(function(){return String(typeof window.OpenVibeBridge==='object'&&typeof window.OpenVibeBridge.openControlRoom==='function'&&typeof window.OpenVibeBridge.saveBase64Download==='function'&&Object.isFrozen(window.OpenVibeBridge));})()",
            )
            assertEquals("OpenVibeBridge must be present and frozen on local origin", "true", localBridgeCheck)

            // Live bridge call: empty payload must be rejected cleanly.
            evalJs(
                instrumentation,
                checkNotNull(localWv),
                "(function(){window.OpenVibeBridge.saveBase64Download('','../../evil.txt');return 'called';})()",
            )
            assertTrue(
                "Timed out waiting for empty payload rejection notice",
                withTimeout(5_000L) { emptyRejectNotice.await() }.contains("rejected", ignoreCase = true),
            )

            // Live bridge call: traversal filename must be sanitized inside downloads dir.
            val liveProbe = "m24_live.txt"
            val liveB64 = Base64.encodeToString("hello-m24".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            evalJs(
                instrumentation,
                checkNotNull(localWv),
                "(function(){window.OpenVibeBridge.saveBase64Download('$liveB64','../../$liveProbe');return 'called';})()",
            )
            val savedMsg = withTimeout(10_000L) { savedNotice.await() }
            assertTrue("Expected sanitized filename in notice, got: $savedMsg", savedMsg.contains("m24_live"))
            File(dlDir, liveProbe).delete()
            dlDir.listFiles()?.filter { it.name.startsWith("m24_live") }?.forEach { it.delete() }

            // Local WebView loaded with non-local origin must NOT expose OpenVibeBridge.
            val foreignPageReady = CompletableDeferred<Boolean>()
            instrumentation.runOnMainSync {
                val wv = checkNotNull(localWv)
                wv.onPageReadyChanged = { ready -> if (ready && !foreignPageReady.isCompleted) foreignPageReady.complete(true) }
                wv.loadDataWithBaseURL(
                    "https://example.invalid/",
                    "<html><body>foreign</body></html>",
                    "text/html",
                    "utf-8",
                    null,
                )
            }
            assertTrue(withTimeout(10_000L) { foreignPageReady.await() })
            val foreignBridgeCheck = evalJs(
                instrumentation,
                checkNotNull(localWv),
                "(function(){return String(typeof window.OpenVibeBridge!=='undefined'||typeof window.__openvibeHostBridge!=='undefined');})()",
            )
            assertEquals("OpenVibeBridge must NOT be injected on non-local origin", "false", foreignBridgeCheck)

            // Remote WebView must NOT expose OpenVibeBridge on its own origin either.
            val remoteReady = CompletableDeferred<Boolean>()
            instrumentation.runOnMainSync {
                remoteWv = OpenChamberWebView(
                    context = context,
                    targetKey = "remote:m24",
                    allowedOrigin = remoteOrigin,
                    onRequestFileChooser = { cb, _ -> cb.onReceiveValue(null) },
                    onPageReadyChanged = { ready -> if (ready && !remoteReady.isCompleted) remoteReady.complete(true) },
                    onLoadFailure = { err -> if (!remoteReady.isCompleted) remoteReady.completeExceptionally(AssertionError(err)) },
                    onRenderGone = { if (!remoteReady.isCompleted) remoteReady.completeExceptionally(AssertionError("Remote WebView renderer gone")) },
                ).also {
                    it.loadDataWithBaseURL(
                        "https://example.invalid/",
                        "<html><body>remote</body></html>",
                        "text/html",
                        "utf-8",
                        null,
                    )
                }
            }
            assertTrue(withTimeout(10_000L) { remoteReady.await() })
            val remoteBridgeCheck = evalJs(
                instrumentation,
                checkNotNull(remoteWv),
                "(function(){return String(typeof window.OpenVibeBridge!=='undefined'||typeof window.__openvibeHostBridge!=='undefined');})()",
            )
            assertFalse("Remote WebView must NOT expose OpenVibeBridge", remoteBridgeCheck.toBoolean())
        } finally {
            instrumentation.runOnMainSync {
                localWv?.destroy()
                remoteWv?.destroy()
            }
        }
    }

    private suspend fun evalJs(
        instrumentation: android.app.Instrumentation,
        webView: OpenChamberWebView,
        script: String,
    ): String {
        val result = CompletableDeferred<String>()
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(script) { value ->
                result.complete(value?.trim()?.trim('"').orEmpty())
            }
        }
        return withTimeout(10_000L) { result.await() }
    }
}
