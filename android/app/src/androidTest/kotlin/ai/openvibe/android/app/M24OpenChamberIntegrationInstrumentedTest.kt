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
import ai.openvibe.android.ui.HomeScreen
import ai.openvibe.android.web.WebAuthOutcome
import ai.openvibe.android.web.WebSessionAuthenticator
import ai.openvibe.android.workspace.direct.DirectPhoneStorageManager
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
}
