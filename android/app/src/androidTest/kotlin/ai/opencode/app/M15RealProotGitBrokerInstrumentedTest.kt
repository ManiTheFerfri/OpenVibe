package ai.opencode.app

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import ai.openvibe.android.credentials.HostCredentialHelperServer
import ai.openvibe.android.credentials.SshAgentBridgeServer
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.network.proxy.HostGitHttpProxy
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class M15RealProotGitBrokerInstrumentedTest {

    @Test
    fun prootGuestGitCredentialHelperUsesBrokerSockZeroPatLeakAndRevokeAllBlocksInstantlyTc40() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m15p").apply {
            deleteRecursively()
            mkdirs()
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val rawPat = "ghp_ProotGuestNeverSeesThisPat999"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val extractor = AssetRootfsVerifyAndExtractor(context = context, filesDir = testRoot)
        extractor.verifyOrExtractIfNeeded {}.getOrThrow()

        val prefs = ai.openvibe.android.core.preferences.OpenVibePreferencesRepository(
            context = context,
            file = File(testRoot, "ds/prefs.preferences_pb"),
        )
        val selfTester = ProotSeccompSelfTester(context = context, preferencesRepository = prefs, filesDir = testRoot)
        val kernelReport = selfTester.verifyKernelAndGuestRuntimes(
            rootfsDir = extractor.rootfsDir,
            stageATimeoutMs = 10_000L,
            stageBTimeoutMs = 25_000L,
        ).getOrThrow()

        val vault = EncryptedCredentialsVault(
            vaultFile = File(testRoot, "security/openvibe_secrets.bin"),
            cipherBackend = AndroidKeyStoreCipherBackend(),
        )
        val catalog = CredentialVaultCatalogStore(
            catalogFile = File(testRoot, "security/cred_catalog.json"),
            vault = vault,
        )
        catalog.saveGitHttpsCredential(
            label = "PRoot GitHub",
            username = "x-access-token",
            rawPat = rawPat.toCharArray(),
            allowedHosts = setOf("github.com"),
        )

        val fakeUpstream = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val observedUpstreamAuth = java.util.concurrent.atomic.AtomicReference<String?>()
        val upstreamThread = Thread {
            while (!fakeUpstream.isClosed) {
                try {
                    fakeUpstream.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            if (line!!.isEmpty()) break
                            if (line!!.startsWith("Authorization:", ignoreCase = true)) {
                                observedUpstreamAuth.set(line!!.substringAfter(':').trim())
                            }
                        }
                        val resp = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nPROOT-G200"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                        sock.getOutputStream().flush()
                    }
                } catch (_: Throwable) {
                    if (fakeUpstream.isClosed) break
                }
            }
        }.apply { isDaemon = true; start() }

        val broker = HostCredentialHelperServer(filesDir = testRoot, catalogStore = catalog)
        val sshAgent = SshAgentBridgeServer(filesDir = testRoot, catalogStore = catalog, credentialHelperServer = broker)
        val gitProxy = HostGitHttpProxy(
            credentialHelperServer = broker,
            catalogStore = catalog,
            credentialsVault = vault,
            routeBaseOverrides = mapOf("github.com" to "http://127.0.0.1:${fakeUpstream.localPort}"),
            allowCleartextForTests = true,
            bypassSsrfForTests = true,
        )

        try {
            broker.start()
            sshAgent.start()
            val ports = LoopbackPortAllocator.allocateZone1Ports()
            val gitPort = gitProxy.startListening(preferredPort = ports.gitProxyPort)

            val rulesText = context.assets.open("guardrails/OPENVIBE_RUNTIME_RULES.md").bufferedReader().use { it.readText() }
            val synthCfg = GuestConfigSynthesizer { rulesText }.synthesizeOpenCodeV2Config(
                interceptorPort = ports.interceptorPort,
                proxyToken = "proxy-m15",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(testRoot, "runtime/guest_config"),
            )
            val spec = ProotCommandSpecificationBuilder(filesDir = testRoot, nativeLibraryDir = nativeDir).buildLaunchSpec(
                activeProjectUuid = "proj-m15",
                synthesizedConfig = synthCfg,
                totalRamBytes = 6L * 1024 * 1024 * 1024,
                disableSeccompCompat = kernelReport.prootNoSeccompCompat,
                useLifelineStdinDup = false,
            )

            // Replace final command with guest helper + curl probe inside PRoot
            val prootPrefix = spec.args.take(spec.args.indexOf("/usr/bin/env") + 2)
            val guestScript = """
                set -e
                CREDS=$(printf 'protocol=http\nhost=127.0.0.1:$gitPort\npath=https/github.com/ManiTheFerfri/OpenVibe.git\n\n' | /opt/openvibe-shims/git-credential-openvibe get)
                echo "HELPER_OUT:${'$'}CREDS"
                PASS=$(printf '%s\n' "${'$'}CREDS" | sed -n 's/^password=//p')
                USER=$(printf '%s\n' "${'$'}CREDS" | sed -n 's/^username=//p')
                CODE=$(curl -s -o /tmp/proxy_resp -w "%{http_code}" -u "${'$'}USER:${'$'}PASS" "http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs?service=git-upload-pack")
                echo "FIRST_HTTP:${'$'}CODE:$(cat /tmp/proxy_resp)"
                echo "TOKEN:${'$'}PASS"
            """.trimIndent()

            val cmdArgs = prootPrefix + listOf(
                "HOME=/root",
                "PATH=/opt/openvibe-shims/bin:/opt/opencode/bin:/usr/local/bin:/usr/bin:/bin",
                "/bin/sh",
                "-c",
                guestScript,
            )

            val guestOutput = CompletableDeferred<Pair<Int, String>>()
            scope.launch {
                try {
                    val pb = ProcessBuilder(cmdArgs)
                    pb.environment().clear()
                    pb.environment().putAll(spec.hostEnv)
                    pb.redirectErrorStream(true)
                    val proc = pb.start()
                    val out = proc.inputStream.bufferedReader().readText()
                    val exited = proc.waitFor(20, TimeUnit.SECONDS)
                    if (!exited) {
                        proc.destroyForcibly()
                        guestOutput.complete(-99 to "TIMED_OUT: $out")
                    } else {
                        guestOutput.complete(proc.exitValue() to out)
                    }
                } catch (t: Throwable) {
                    guestOutput.completeExceptionally(t)
                }
            }

            // Approve Zone-1 prompt when guest git-credential-openvibe queries broker.sock
            var pending = broker.pendingApprovals.value.firstOrNull()
            repeat(150) {
                if (pending != null) return@repeat
                delay(50)
                pending = broker.pendingApprovals.value.firstOrNull()
            }
            assertTrue("Expected pending broker approval from PRoot guest", pending != null)
            broker.resolveApproval(pending!!.requestId, true)

            val (exitCode, outText) = withTimeout(30_000) { guestOutput.await() }
            assertEquals("PRoot guest script failed: $outText", 0, exitCode)
            assertTrue("Expected ovgit_ token in guest output: $outText", outText.contains("ovgit_"))
            assertTrue("Expected FIRST_HTTP:200:PROOT-G200 in: $outText", outText.contains("FIRST_HTTP:200:PROOT-G200"))
            assertFalse("TC-40: Raw PAT must NEVER appear in Zone-2 PRoot output", outText.contains(rawPat))

            val token = Regex("""ovgit_[0-9a-f]{64}""").find(outText)!!.value
            // Instant Revoke All blocks next guest probe with 401
            broker.revokeAllGrants()
            val afterRevokePb = ProcessBuilder(
                prootPrefix + listOf(
                    "HOME=/root",
                    "PATH=/usr/local/bin:/usr/bin:/bin",
                    "/bin/sh",
                    "-c",
                    "curl -s -o /dev/null -w '%{http_code}' -u x-openvibe-git:$token 'http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs'",
                ),
            ).apply {
                environment().clear()
                environment().putAll(spec.hostEnv)
                redirectErrorStream(true)
            }
            val p2 = afterRevokePb.start()
            val p2Out = p2.inputStream.bufferedReader().readText().trim()
            p2.waitFor(10, TimeUnit.SECONDS)
            assertEquals("401", p2Out)
        } finally {
            gitProxy.stop()
            sshAgent.stop()
            broker.stop()
            runCatching { fakeUpstream.close() }
            upstreamThread.interrupt()
            scope.cancel()
        }
    }
}
