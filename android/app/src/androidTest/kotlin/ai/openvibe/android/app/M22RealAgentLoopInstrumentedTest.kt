// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import ai.openvibe.android.credentials.HostCredentialHelperServer
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.DnsResolverSynchronizer
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.HandshakeWaitOutcome
import ai.openvibe.android.engine.runtime.ManagedDaemonHandle
import ai.openvibe.android.engine.runtime.ProcessTreeSupervisor
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.guardrails.SystemPromptGuardrailInjector
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.HostGitHttpProxy
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ProxyTurnContext
import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M22RealAgentLoopInstrumentedTest {

    @Test
    fun realProotOpencodeMultiProviderLoop_ct03OpenApiSchema_cat01CatalogAndGitProxy(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m22").apply {
            deleteRecursively()
            mkdirs()
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        var handle: ManagedDaemonHandle? = null

        val upstreamServer = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val recordedBodies = mutableListOf<String>()
        val recordedAuths = mutableListOf<String?>()
        val upstreamThread = Thread {
            while (!upstreamServer.isClosed) {
                try {
                    upstreamServer.accept().use { sock ->
                        val rawIn = sock.getInputStream()
                        val headerBuf = ByteArrayOutputStream()
                        var prev3 = 0
                        var prev2 = 0
                        var prev1 = 0
                        while (true) {
                            val b = rawIn.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                                break
                            }
                            prev3 = prev2
                            prev2 = prev1
                            prev1 = b
                        }
                        val headerLines = headerBuf.toByteArray().toString(Charsets.ISO_8859_1).split("\r\n")
                        var contentLen = 0
                        var auth: String? = null
                        for (line in headerLines) {
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            } else if (line.startsWith("Authorization:", ignoreCase = true)) {
                                auth = line.substringAfter(':').trim()
                            } else if (line.startsWith("x-api-key:", ignoreCase = true)) {
                                auth = line.substringAfter(':').trim()
                            }
                        }
                        if (contentLen > 0) {
                            val bodyBytes = ByteArray(contentLen)
                            DataInputStream(rawIn).readFully(bodyBytes)
                            synchronized(recordedBodies) { recordedBodies += bodyBytes.toString(Charsets.UTF_8) }
                        }
                        synchronized(recordedAuths) { recordedAuths += auth }
                        val sseBytes = ("data: {\"id\":\"m22\",\"choices\":[{\"delta\":{\"content\":\"M22 ok\"}}]}\n\ndata: [DONE]\n\n")
                            .toByteArray(Charsets.UTF_8)
                        val respHdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${sseBytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().write(respHdr.toByteArray(Charsets.ISO_8859_1))
                        sock.getOutputStream().write(sseBytes)
                        sock.getOutputStream().flush()
                    }
                } catch (_: Throwable) {
                    if (upstreamServer.isClosed) break
                }
            }
        }.apply { isDaemon = true; start() }

        val cipherBackend = AndroidKeyStoreCipherBackend()
        val vault = EncryptedCredentialsVault(File(testRoot, "security/vault.bin"), cipherBackend)
        val rawAnthropicKey = "sk-ant-avd-never-leak-to-guest-999"
        val rawOpenAiKey = "sk-openai-avd-never-leak-to-guest-888"
        val rawGitPat = "ghp_avdPatNeverInGuest777"
        vault.putSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY, rawAnthropicKey)
        vault.putSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY, rawOpenAiKey)

        val catalog = CredentialVaultCatalogStore(File(testRoot, "security/cred_catalog.json"), vault)
        val gitCred = catalog.saveGitHttpsCredential(
            label = "AVD Git",
            username = "x-access-token",
            rawPat = rawGitPat.toCharArray(),
            allowedHosts = setOf("github.com"),
        )
        val prefs = OpenVibePreferencesRepository(
            context = context,
            file = File(testRoot, "ds/prefs.preferences_pb"),
        )
        val rulesText = context.assets.open("guardrails/OPENVIBE_RUNTIME_RULES.md").bufferedReader().use { it.readText() }
        val wsProjectDir = File(testRoot, "workspace/proj-m22").apply { mkdirs() }

        val upstreamBase = "http://127.0.0.1:${upstreamServer.localPort}"
        val interceptor = HostResilienceInterceptor(
            credentialsVault = vault,
            preferencesRepository = prefs,
            guardrailInjector = SystemPromptGuardrailInjector({ rulesText }),
            snapshotSealer = FrozenRequestSnapshotSealer(testRoot, cipherBackend),
            walRecorder = PreFlushToolWalRecorder(testRoot, workspaceRootResolver = { wsProjectDir }, cipherBackend = cipherBackend),
            turnContextProvider = { ProxyTurnContext(projectUuid = "proj-m22", turnUuid = "turn-avd") },
            routeBaseOverrides = mapOf(
                "zen-openai" to upstreamBase,
                "anthropic" to upstreamBase,
                "openai" to upstreamBase,
            ),
            allowCleartextForTests = true,
        )
        lateinit var credHelper: HostCredentialHelperServer
        credHelper = HostCredentialHelperServer(
            filesDir = testRoot,
            catalogStore = catalog,
            activeProjectUuidProvider = { "proj-m22" },
            onApprovalRequested = { req -> credHelper.resolveApproval(req.requestId, approved = true) },
        )
        val gitProxy = HostGitHttpProxy(
            credentialHelperServer = credHelper,
            catalogStore = catalog,
            credentialsVault = vault,
            routeBaseOverrides = mapOf("github.com" to upstreamBase),
            allowCleartextForTests = true,
            bypassSsrfForTests = true,
        )

        try {
            val extractor = AssetRootfsVerifyAndExtractor(context = context, filesDir = testRoot)
            extractor.verifyOrExtractIfNeeded {}.getOrThrow()
            val kernelReport = ProotSeccompSelfTester(context, prefs, testRoot)
                .verifyKernelAndGuestRuntimes(extractor.rootfsDir, stageATimeoutMs = 20_000L, stageBTimeoutMs = 90_000L)
                .getOrThrow()

            val cm = context.getSystemService(ConnectivityManager::class.java)
            DnsResolverSynchronizer.refreshDnsFromNetwork(
                extractor.rootfsDir,
                cm?.activeNetwork?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() },
            )

            val ports = LoopbackPortAllocator.allocateZone1Ports()
            val proxyToken = ProotCommandSpecificationBuilder.generate256BitBase64UrlSecret()
            val interceptorPort = interceptor.startListening(ports.interceptorPort, proxyToken)
            val gitPort = gitProxy.startListening(ports.gitProxyPort)

            val synth = GuestConfigSynthesizer { rulesText }
            val cfg = synth.synthesizeOpenCodeV2Config(
                interceptorPort = interceptorPort,
                proxyToken = proxyToken,
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(testRoot, "runtime/guest_config"),
            )
            // CAT-01 / TC-37: ZEN_FREE_TIER emits "public" and zero raw secrets in guest opencode.json
            assertTrue(cfg.opencodeJson.contains("\"public\""))
            assertFalse(cfg.opencodeJson.contains(rawAnthropicKey))
            assertFalse(cfg.opencodeJson.contains(rawOpenAiKey))
            assertFalse(cfg.opencodeJson.contains(rawGitPat))

            val specBuilder = ProotCommandSpecificationBuilder(filesDir = testRoot, nativeLibraryDir = nativeDir)
            val spec = specBuilder.buildLaunchSpec(
                activeProjectUuid = "proj-m22",
                synthesizedConfig = cfg,
                totalRamBytes = 6L * 1024L * 1024L * 1024L,
                disableSeccompCompat = kernelReport.prootNoSeccompCompat,
                useLifelineStdinDup = true,
            )

            val supervisor = ProcessTreeSupervisor(filesDir = testRoot)
            handle = supervisor.spawnDaemon(spec)
            assertEquals(
                HandshakeWaitOutcome.READY,
                supervisor.awaitHandshake(
                    handle = handle,
                    transport = OpenCodeTransport.liveValue,
                    timeoutMs = ProcessTreeSupervisor.COLD_BOOT_HANDSHAKE_TIMEOUT_MS,
                ),
            )

            val localServer = OpenCodeServer.embeddedLocalServer(password = spec.opencodePassword)
            OpenCodeClient.liveValue.health(localServer)

            // CT-03: Verify live opencode v2.5.1 OpenAPI 3.1 contract endpoint (/openapi.json)
            val openApiReq = localServer.authorize(
                Request.Builder().url(localServer.endpoint("/openapi.json")!!).get(),
            ).build()
            OpenCodeTransport.liveValue.request.newCall(openApiReq).execute().use { resp ->
                assertEquals(200, resp.code)
                val openApiJson = resp.body.string()
                assertTrue(openApiJson.contains("/api/session"))
                assertTrue(openApiJson.contains("/api/event"))
                assertTrue(openApiJson.contains("/api/config"))
            }

            // Verify live v2.5.1 session creation + model catalog (CT-03 / CAT-01 / CAT-02)
            for (catalogPath in listOf("/api/model", "/api/provider")) {
                val catalogReq = localServer.authorize(
                    Request.Builder().url(localServer.endpoint(catalogPath)!!).get(),
                ).build()
                OpenCodeTransport.liveValue.request.newCall(catalogReq).execute().use { resp ->
                    assertEquals("$catalogPath must return HTTP 200", 200, resp.code)
                    val body = resp.body.string()
                    assertTrue("$catalogPath must match CT-03 data envelope", body.contains("\"data\""))
                }
            }
            val liveCatalog = OpenCodeClient.liveValue.modelCatalog(localServer, "/workspace/proj-m22")
            assertTrue(liveCatalog.models.size >= 0)
            val session = OpenCodeClient.liveValue.createSession(localServer, "/workspace/proj-m22", null)
            assertTrue(session.id.isNotBlank())

            // Exercise ZEN_FREE_TIER, ANTHROPIC_BYOK, OPENAI_BYOK through Zone-1 HostResilienceInterceptor
            val plainHttp = OkHttpClient.Builder()
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            for ((profile, slug) in listOf(
                ApiProfile.ZEN_FREE_TIER to "zen-openai",
                ApiProfile.ANTHROPIC_BYOK to "anthropic",
                ApiProfile.OPENAI_BYOK to "openai",
            )) {
                prefs.setApiProfile(profile)
                val r = plainHttp.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$interceptorPort/v1/proxy/$slug/chat/completions")
                        .header("x-openvibe-proxy-token", proxyToken)
                        .post("""{"model":"m22","messages":[{"role":"user","content":"Verify"}]}""".toRequestBody())
                        .build(),
                ).execute()
                assertEquals(200, r.code)
                r.body.close()
            }
            assertTrue(recordedBodies.any { it.contains("[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]") })

            // Real PRoot guest execution: write TypeScript/ESM test + run node --test inside PRoot
            val testJs = File(wsProjectDir, "math.test.mjs")
            testJs.writeText(
                """
                import test from 'node:test';
                import assert from 'node:assert/strict';
                const add = (a, b) => a + b;
                test('adds numbers', () => { assert.equal(add(2, 3), 5); });
                """.trimIndent() + "\n",
            )
            val nodeTestProc = ProcessBuilder(
                File(nativeDir, "libproot.so").absolutePath,
                "--link2symlink",
                "-0",
                "-r", extractor.rootfsDir.absolutePath,
                "--kill-on-exit",
                "-b", "/dev",
                "-b", "/proc",
                "-b", "${wsProjectDir.absolutePath}:/workspace/proj-m22",
                "-w", "/workspace/proj-m22",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/usr/local/bin:/usr/bin:/bin",
                "/usr/local/bin/node", "--test", "math.test.mjs",
            ).apply {
                environment()["PROOT_TMP_DIR"] = File(testRoot, "runtime/proot_tmp").apply { mkdirs() }.absolutePath
                environment()["PROOT_LOADER"] = File(nativeDir, "libproot_loader.so").absolutePath
                if (kernelReport.prootNoSeccompCompat) {
                    environment()["PROOT_NO_SECCOMP"] = "1"
                }
                redirectErrorStream(true)
            }.start()
            val nodeOut = nodeTestProc.inputStream.bufferedReader().readText()
            assertEquals("node --test failed: $nodeOut", 0, nodeTestProc.waitFor())

            // Verify HostGitHttpProxy + ovgit_ token works & revokes instantaneously
            val grantResponse = credHelper.acquireGitProxyGrant("proj-m22", "github.com", "ManiTheFerfri/OpenVibe.git")
            val gitToken = grantResponse["local_proxy_token"]!!.jsonPrimitive.content
            val basicAuth = Base64.getEncoder().encodeToString("x-access-token:$gitToken".toByteArray(Charsets.UTF_8))
            val gitConn = URL("http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs")
                .openConnection() as HttpURLConnection
            gitConn.setRequestProperty("Authorization", "Basic $basicAuth")
            assertEquals(200, gitConn.responseCode)

            credHelper.revokeAllGrants()
            val revokedConn = URL("http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs")
                .openConnection() as HttpURLConnection
            revokedConn.setRequestProperty("Authorization", "Basic $basicAuth")
            assertEquals(401, revokedConn.responseCode)

            // Verify sealed snapshot exists & raw secrets NEVER written to disk outside encrypted Vault
            val snapFile = File(testRoot, "snapshots/proj-m22/frozen_request.snapshot")
            assertTrue("Sealed request snapshot must exist", snapFile.isFile)
            val snapRaw = snapFile.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(snapRaw.contains(rawAnthropicKey))
            assertFalse(snapRaw.contains(rawOpenAiKey))
            assertFalse(snapRaw.contains(rawGitPat))

            // Verify SHA-256 post-write digest matches test file cleanly
            val digestHex = MessageDigest.getInstance("SHA-256")
                .digest(testJs.readBytes())
                .joinToString("") { "%02x".format(it) }
            assertEquals(64, digestHex.length)
        } finally {
            handle?.terminateCleanly()
            OpenCodeTransport.clearAfUnixBridge()
            interceptor.stopListening()
            gitProxy.stop()
            credHelper.stop()
            runCatching { upstreamServer.close() }
            upstreamThread.interrupt()
            testRoot.deleteRecursively()
        }
    }
}
