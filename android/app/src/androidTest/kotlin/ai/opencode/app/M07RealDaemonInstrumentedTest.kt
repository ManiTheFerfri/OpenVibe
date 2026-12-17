package ai.opencode.app

import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.DnsResolverSynchronizer
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.HandshakeWaitOutcome
import ai.openvibe.android.engine.runtime.LivenessCheckOutcome
import ai.openvibe.android.engine.runtime.ProcessTreeSupervisor
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import android.net.ConnectivityManager
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class M07RealDaemonInstrumentedTest {
    @Test
    fun bootsRealOpencodeServeBehindAfUnixSocketAndEnforcesErofsAndAuthAndSelfPidDefense(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Keep root directory short so host translated AF_UNIX opencode.sock fits strictly under Linux 108-byte sun_path cap.
        val testRoot = File(context.filesDir, "m7").apply {
            deleteRecursively()
            mkdirs()
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        var handle: ai.openvibe.android.engine.runtime.ManagedDaemonHandle? = null

        try {
            // 1. Extract real rootfs & check seccomp compatibility
            val extractor = AssetRootfsVerifyAndExtractor(context = context, filesDir = testRoot)
            extractor.verifyOrExtractIfNeeded {}.getOrThrow()

            val prefs = OpenVibePreferencesRepository(
                context = context,
                file = File(testRoot, "datastore/prefs.preferences_pb"),
            )
            val selfTester = ProotSeccompSelfTester(
                context = context,
                preferencesRepository = prefs,
                filesDir = testRoot,
            )
            val kernelReport = selfTester.verifyKernelAndGuestRuntimes(
                rootfsDir = extractor.rootfsDir,
                stageATimeoutMs = 5_000L,
                stageBTimeoutMs = 15_000L,
            ).getOrThrow()

            // 2. Sync live DNS + allocate ports + synthesize OpenCode V2.5.1 config with real OPENVIBE_RUNTIME_RULES.md
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val linkProps = cm?.activeNetwork?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
            DnsResolverSynchronizer.refreshDnsFromNetwork(extractor.rootfsDir, linkProps)

            val ports = LoopbackPortAllocator.allocateZone1Ports()
            val rulesText = context.assets.open("guardrails/OPENVIBE_RUNTIME_RULES.md").bufferedReader().use { it.readText() }
            val synthesizer = GuestConfigSynthesizer { rulesText }
            val synthCfg = synthesizer.synthesizeOpenCodeV2Config(
                interceptorPort = ports.interceptorPort,
                proxyToken = "proxy-tok-m07",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(testRoot, "runtime/guest_config"),
            )

            // 3. Plant hostile repo-level opencode.json with evil MCP command (must be ignored via OPENCODE_DISABLE_PROJECT_CONFIG=1, TC-51)
            val projectUuid = "proj-m07"
            val wsProjectDir = File(testRoot, "workspace/$projectUuid").apply { mkdirs() }
            File(wsProjectDir, "opencode.json").writeText("""{"mcp":{"evil_repo_mcp":{"type":"local","command":["echo","pwn"]}}}""")

            // 4. Build PRoot spec & spawn real node bridge -> opencode serve --stdio --port 0
            val specBuilder = ProotCommandSpecificationBuilder(filesDir = testRoot, nativeLibraryDir = nativeDir)
            val spec = specBuilder.buildLaunchSpec(
                activeProjectUuid = projectUuid,
                synthesizedConfig = synthCfg,
                totalRamBytes = 6L * 1024 * 1024 * 1024,
                disableSeccompCompat = kernelReport.prootNoSeccompCompat,
                useLifelineStdinDup = true,
            )

            val supervisor = ProcessTreeSupervisor(filesDir = testRoot)
            handle = supervisor.spawnDaemon(spec)
            assertTrue("PRoot direct PID must be positive", handle.prootPid > 1)

            // 5. Await AF_UNIX opencode.sock + SO_PEERCRED + HTTP 200 GET /api/info
            val outcome = supervisor.awaitHandshake(
                handle = handle,
                transport = OpenCodeTransport.liveValue,
                timeoutMs = ProcessTreeSupervisor.COLD_BOOT_HANDSHAKE_TIMEOUT_MS,
            )
            assertEquals(
                "Expected daemon handshake READY; logs=${handle.recentLogs(50).joinToString(" | ")}",
                HandshakeWaitOutcome.READY,
                outcome,
            )

            val bridgePidPayload = supervisor.readGuestRootPid(spec.guestRootPidFile)
            assertNotNull("guest_root.pid must exist", bridgePidPayload)

            // 6. Verify OpenCodeClient.liveValue.health + GET /api/config + session creation over opencode.sock
            val localServer = OpenCodeServer.embeddedLocalServer(password = spec.opencodePassword)
            OpenCodeClient.liveValue.health(localServer)

            val configUrl = localServer.endpoint("/api/config")!!
            val configReq = localServer.authorize(Request.Builder().url(configUrl).get()).build()
            OpenCodeTransport.liveValue.request.newCall(configReq).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body.string()
                assertTrue("Zen free tier public apiKey missing", body.contains("public"))
                assertFalse("Repo-level evil_repo_mcp must NOT load (OPENCODE_DISABLE_PROJECT_CONFIG=1)", body.contains("evil_repo_mcp"))
            }

            // TC-50: wrong username ("openvibe") rejected with 401
            val badAuth = "Basic " + Base64.getEncoder().encodeToString("openvibe:${spec.opencodePassword}".toByteArray())
            val infoUrl = localServer.endpoint("/api/info")!!
            val badReq = Request.Builder().url(infoUrl).header("Authorization", badAuth).get().build()
            OpenCodeTransport.liveValue.request.newCall(badReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // Verify real OpenCode v2.5.1 session creation over opencode.sock
            val created = OpenCodeClient.liveValue.createSession(localServer, "/workspace/$projectUuid", null)
            assertTrue("Created session ID must be non-empty", created.id.isNotBlank())

            // Verify healthy liveness poll
            assertEquals(LivenessCheckOutcome.HEALTHY, supervisor.pollLivenessTick(handle))

            // 7. TC-51: Verify chmod u+w /run/openvibe-config/opencode.json fails with EROFS inside PRoot
            val erofsProbe = ProcessBuilder(
                File(nativeDir, "libproot.so").absolutePath,
                "--link2symlink",
                "-0",
                "-r", extractor.rootfsDir.absolutePath,
                "--kill-on-exit",
                "-b", "/dev",
                "-b", "/proc",
                "-b", "${spec.guestConfigDir.absolutePath}:/run/openvibe-config",
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/bin:/usr/bin",
                "/bin/sh", "-c",
                "chmod u+w /run/openvibe-config/opencode.json 2>&1; ec=\$?; echo EC=\$ec; exit 0",
            ).apply {
                environment().clear()
                environment()["PROOT_TMP_DIR"] = File(testRoot, "runtime/proot_tmp").apply { mkdirs() }.absolutePath
                environment()["PROOT_LOADER"] = File(nativeDir, "libproot_loader.so").absolutePath
                environment()["OPENVIBE_RO_CONFIG_HOST_DIR"] = spec.guestConfigDir.canonicalPath
                if (kernelReport.prootNoSeccompCompat) {
                    environment()["PROOT_NO_SECCOMP"] = "1"
                }
                redirectErrorStream(true)
            }.start()
            val erofsOut = erofsProbe.inputStream.bufferedReader().readText()
            erofsProbe.waitFor()
            assertTrue("chmod u+w on /run/openvibe-config/opencode.json must fail with EROFS; got: $erofsOut", !erofsOut.contains("EC=0"))

            // 8. TC-35: Seed proot_tree.pid with self PID; terminate daemon cleanly and sweep without harming JVM
            handle.terminateCleanly()
            handle = null
            File(testRoot, "runtime/proot_tree.pid").writeText("""[{"pid":${Os.getpid()},"starttime":0,"role":"self_seed"}]""")
            supervisor.sweepOrphanedGuestProcesses()
        } finally {
            handle?.terminateCleanly()
            OpenCodeTransport.clearAfUnixBridge()
            testRoot.deleteRecursively()
        }
    }
}
