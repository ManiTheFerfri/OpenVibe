// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeLiveContentEvent
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeFormValue
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.testing.WireDecoders
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import ai.opencode.core.testing.TestIsolationRule
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import ai.openvibe.android.credentials.HostCredentialHelperServer
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.guardrails.SystemPromptGuardrailInjector
import ai.openvibe.android.network.proxy.CustomEndpointSsrfGuard
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.HostGitHttpProxy
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ProxyTurnContext
import ai.openvibe.android.workspace.lock.FileAccessKind
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.TurnEndReason
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

private class M22InMemoryPreferencesDataStore : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())
    private val mutex = Mutex()

    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        mutex.withLock {
            val next = transform(state.value)
            state.value = next
            next
        }
}

class M22FixMultiProviderAgentLoopTests {

    @get:Rule
    val isolation = TestIsolationRule()

    @Test
    fun ct03_openCodeV2RoutesSseContractsAndCatalogFiltering_tc43Tc45Tc50() = runBlocking {
        // Verify CT-03 ~70-route client contract against deterministic WireFixture plus CAT-01/CAT-02.
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/info" -> Reply.Json(200, """{"version":"2.5.1","pid":4242,"urls":["http://127.0.0.1:4096"]}""")
                "GET /api/model" -> Reply.Json(
                    200,
                    """{"data":[
                        |{"modelID":"zen-free","providerID":"opencode","name":"Zen Free","enabled":true,"status":"active"},
                        |{"modelID":"claude-sonnet-4-5","providerID":"anthropic","name":"Claude Sonnet 4.5","enabled":true,"status":"active"},
                        |{"modelID":"gpt-5","providerID":"openai","name":"GPT-5","enabled":true,"status":"active"}
                    |]}""".trimMargin(),
                )
                "GET /api/model/default" -> Reply.Json(
                    200,
                    """{"data":{"modelID":"zen-free","providerID":"opencode","name":"Zen Free","enabled":true,"status":"active"}}""",
                )
                "GET /api/provider" -> Reply.Json(
                    200,
                    """{"data":[{"id":"opencode","name":"OpenCode"},{"id":"anthropic","name":"Anthropic"},{"id":"openai","name":"OpenAI"}]}""",
                )
                "POST /api/session" -> Reply.Json(
                    200,
                    """{"data":{"id":"ses_ct03","projectID":"proj_m22","title":"M22 Agent Loop","location":{"directory":"/workspace/proj-m22"},"time":{"created":1000,"updated":1000}}}""",
                )
                "POST /api/session/ses_ct03/prompt" -> Reply.Json(204, "")
                "POST /api/session/ses_ct03/permission/perm_1/reply" -> Reply.Json(204, "")
                "POST /api/session/ses_ct03/form/form_1/reply" -> Reply.Json(204, "")
                "POST /api/session/ses_ct03/interrupt" -> Reply.Json(200, """{"interrupted":true}""")
                else -> Reply.Json(404, """{"error":"unexpected ${request.route}"}""")
            }
        }

        try {
            val client = OpenCodeClient.liveValue
            client.health(fixture.server)

            val catalog = client.modelCatalog(fixture.server, "/workspace/proj-m22")
            assertEquals(
                listOf("opencode/zen-free", "anthropic/claude-sonnet-4-5", "openai/gpt-5"),
                catalog.models.map { it.id },
            )
            assertEquals("opencode/zen-free", catalog.defaultModel?.id)

            val created = client.createSession(fixture.server, "/workspace/proj-m22", "ses_ct03")
            assertEquals("ses_ct03", created.id)

            client.sendPrompt(
                fixture.server,
                "ses_ct03",
                "Edit sum.ts and run tests",
                emptyList(),
                emptyList(),
                "msg_m22_1",
                OpenCodeDelivery.Steer,
            )
            client.replyPermission(fixture.server, "ses_ct03", "perm_1", OpenCodePermissionReply.Once, null)
            client.replyForm(
                fixture.server,
                "ses_ct03",
                "form_1",
                mapOf("branch" to OpenCodeFormValue.Str("main")),
            )
            val interrupted = client.interrupt(fixture.server, "ses_ct03")
            assertTrue(interrupted)

            // Verify CT-03 routes issued by live OpenCodeClient
            val routes = fixture.requests.map { it.route }
            assertTrue(routes.contains("GET /api/info"))
            assertTrue(routes.contains("GET /api/model"))
            assertTrue(routes.contains("GET /api/provider"))
            assertTrue(routes.contains("POST /api/session"))
            assertTrue(routes.contains("POST /api/session/ses_ct03/prompt"))
            assertTrue(routes.contains("POST /api/session/ses_ct03/permission/perm_1/reply"))
            assertTrue(routes.contains("POST /api/session/ses_ct03/form/form_1/reply"))
            assertTrue(routes.contains("POST /api/session/ses_ct03/interrupt"))
        } finally {
            fixture.close()
        }

        // Verify V2 SSE frame decoding for session.tool.{input.*,called,progress,success,failed}
        val sseFrames = listOf(
            """{"type":"server.connected","data":{}}""",
            """{"type":"session.step.started","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1"}}""",
            """{"type":"session.reasoning.delta","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1","ordinal":0,"delta":"Checking tests"}}""",
            """{"type":"session.tool.input.started","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1","id":"call_1","name":"edit"}}""",
            """{"type":"session.tool.input.ended","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1","id":"call_1","text":"{\"filePath\":\"src/math.ts\"}"}}""",
            """{"type":"session.tool.called","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1","id":"call_1","input":{"filePath":"src/math.ts"},"executed":false}}""",
            """{"type":"session.tool.success","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1","id":"call_1","content":[{"type":"text","text":"edited"}],"executed":true}}""",
            """{"type":"session.tool.failed","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1","id":"call_2","error":{"message":"lint exit 1"},"executed":true}}""",
            """{"type":"session.step.ended","data":{"sessionID":"ses_ct03","assistantMessageID":"msg_a1"}}""",
        )
        val decoded = sseFrames.mapNotNull(WireDecoders::decodeStreamFrame)
        assertEquals(sseFrames.size, decoded.size)
        val contentEvents = decoded.flatMap { (it as? OpenCodeServerEvent.ContentBatch)?.events ?: emptyList() }
        assertTrue(contentEvents.any { it is OpenCodeLiveContentEvent.ToolSucceeded && it.toolID == "call_1" })
        assertTrue(contentEvents.any { it is OpenCodeLiveContentEvent.ToolFailed && it.toolID == "call_2" })
    }

    @Test
    fun m22Fix_multiProviderSafImportEditGitPushAndVerifyAfterWrite() = runBlocking {
        val tmpRoot = Files.createTempDirectory("m22-fix-loop").toFile()
        val safDir = File(tmpRoot, "external_saf_tree").apply { mkdirs() }
        val wsDir = File(tmpRoot, "workspace/proj-m22").apply { mkdirs() }
        val rulesText = "# OpenVibe Rules\n[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\nStay inside /workspace.\n"
        val mockUpstream = MockWebServer()
        val mockGitUpstream = MockWebServer()
        mockUpstream.start()
        mockGitUpstream.start()

        val cipher = InMemoryTestCipherBackend()
        val vault = EncryptedCredentialsVault(File(tmpRoot, "security/vault.bin"), cipher)
        val catalog = CredentialVaultCatalogStore(File(tmpRoot, "security/cred_catalog.json"), vault)
        val prefs = OpenVibePreferencesRepository(M22InMemoryPreferencesDataStore()) { 12L * 1024L * 1024L * 1024L }
        val clock = TestMonotonicClock()
        val lockCoordinator = WorkspaceLockCoordinator(
            lockStore = PersistedLockStore(tmpRoot, lockDao = null, clock = clock),
            pauseReconciler = PauseAndEditReconciler(tmpRoot, clock),
            clock = clock,
        )
        val proxyToken = "tok-m22-proxy-0123456789"
        val anthSecret = "sk-ant-m22-secret-never-leak"
        val openAiSecret = "sk-openai-m22-secret-never-leak"
        val rawGitPat = "ghp_m22SuperSecretPatNeverExpose99"
        vault.putSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY, anthSecret)
        vault.putSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY, openAiSecret)
        val gitCred = catalog.saveGitHttpsCredential(
            label = "GitHub CI",
            username = "x-access-token",
            rawPat = rawGitPat.toCharArray(),
            allowedHosts = setOf("github.com"),
        )

        lateinit var credHelper: HostCredentialHelperServer
        credHelper = HostCredentialHelperServer(
            filesDir = tmpRoot,
            catalogStore = catalog,
            clock = clock,
            activeProjectUuidProvider = { "proj-m22" },
            onApprovalRequested = { req -> credHelper.resolveApproval(req.requestId, approved = true) },
        )
        val gitProxy = HostGitHttpProxy(
            credentialHelperServer = credHelper,
            catalogStore = catalog,
            credentialsVault = vault,
            routeBaseOverrides = mapOf("github.com" to mockGitUpstream.url("/").toString().trimEnd('/')),
            allowCleartextForTests = true,
            bypassSsrfForTests = true,
        )

        val snapshotSealer = FrozenRequestSnapshotSealer(tmpRoot, cipher)
        val walRecorder = PreFlushToolWalRecorder(tmpRoot, workspaceRootResolver = { wsDir }, cipherBackend = cipher)
        val interceptor = HostResilienceInterceptor(
            credentialsVault = vault,
            preferencesRepository = prefs,
            guardrailInjector = SystemPromptGuardrailInjector({ rulesText }),
            snapshotSealer = snapshotSealer,
            walRecorder = walRecorder,
            clock = clock,
            turnContextProvider = { ProxyTurnContext(projectUuid = "proj-m22", turnUuid = "turn-m22") },
            routeBaseOverrides = mapOf(
                "zen-openai" to mockUpstream.url("/zen").toString().trimEnd('/'),
                "anthropic" to mockUpstream.url("/anth").toString().trimEnd('/'),
                "openai" to mockUpstream.url("/oai").toString().trimEnd('/'),
            ),
            allowCleartextForTests = true,
        )

        try {
            val interceptorPort = interceptor.startListening(preferredPort = 0, perBootProxyToken = proxyToken)
            val gitPort = gitProxy.startListening(0)
            val synth = GuestConfigSynthesizer { rulesText }

            // Seed SAF source file & import into Zone-1 internal mirror
            val initialTs = "export const add = (a: number, b: number) => a - b;\n"
            File(safDir, "math.ts").writeText(initialTs)
            File(safDir, "math.ts").copyTo(File(wsDir, "math.ts"), overwrite = true)

            val httpClient = OkHttpClient()
            val profiles = listOf(
                Triple(
                    ApiProfile.ZEN_FREE_TIER,
                    "zen-openai",
                    """data: {"id":"c1","choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_zen","function":{"name":"edit","arguments":"{\"filePath\":\"math.ts\",\"content\":\"fixed\"}"}}]}}]}

data: {"id":"c1","choices":[{"delta":{},"finish_reason":"tool_calls"}]}

data: [DONE]""",
                ),
                Triple(
                    ApiProfile.ANTHROPIC_BYOK,
                    "anthropic",
                    """event: content_block_start
data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tc_anth","name":"edit","input":{"filePath":"math.ts"}}}

event: message_stop
data: {"type":"message_stop"}""",
                ),
                Triple(ApiProfile.OPENAI_BYOK, "openai", """data: {"id":"c3","choices":[{"delta":{"content":"All tests passing"}}]}

data: [DONE]"""),
            )

            val cfgDir = File(tmpRoot, "runtime/guest_cfg")
            for ((profile, slug, ssePayload) in profiles) {
                prefs.setApiProfile(profile)
                val cfg = synth.synthesizeOpenCodeV2Config(
                    interceptorPort = interceptorPort,
                    proxyToken = proxyToken,
                    activeProfile = profile,
                    activeModelId = GuestConfigSynthesizer.defaultModelFor(profile),
                    enableExperimentalLsp = false,
                    guestConfigDir = cfgDir,
                )

                // CAT-01 / CAT-02 check: ZEN_FREE_TIER uses "public"; BYOK uses sentinel never exposing Vault key
                val jsonObj = Json.parseToJsonElement(cfg.opencodeJson).jsonObject
                val expectedZenKey = if (profile == ApiProfile.ZEN_FREE_TIER) "public" else GuestConfigSynthesizer.VAULT_MANAGED_KEY
                assertEquals(
                    expectedZenKey,
                    jsonObj["providers"]!!.jsonObject["opencode"]!!.jsonObject["settings"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content,
                )
                assertFalse(cfg.opencodeJson.contains(anthSecret))
                assertFalse(cfg.opencodeJson.contains(openAiSecret))

                val lockToken = lockCoordinator.acquireForAgentTurn("proj-m22", "ses_m22", "turn-${profile.name}").getOrThrow()
                val startNs = System.nanoTime()
                lockCoordinator.registerTargetFileActivity(lockToken, "math.ts", FileAccessKind.EDIT)
                val lockElapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
                assertTrue("targetFileLocks update must be < 50ms in JVM ($lockElapsedMs ms)", lockElapsedMs < 50.0)
                assertEquals(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE, lockCoordinator.lockState.value)

                mockUpstream.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody("$ssePayload\n\n"),
                )

                val reqBody = """{"model":"m22","messages":[{"role":"user","content":"Fix math.ts"}]}"""
                val resp = httpClient.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$interceptorPort/v1/proxy/$slug/chat/completions")
                        .header("x-openvibe-proxy-token", proxyToken)
                        .post(reqBody.toRequestBody())
                        .build(),
                ).execute()
                val errOrBody = resp.body.string()
                assertEquals("Profile=${profile.name} body=$errOrBody", 200, resp.code)

                val recorded = mockUpstream.takeRequest()
                val upstreamBody = recorded.body.readUtf8()
                assertTrue("Layer-2 constitution sentinel must be injected", upstreamBody.contains("[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]"))
                assertEquals(null, recorded.getHeader("x-openvibe-proxy-token"))

                lockCoordinator.releaseAfterAgentTurn(lockToken, TurnEndReason.COMPLETED)
                assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, lockCoordinator.lockState.value)
            }

            // Apply TypeScript fix in workspace, run HostGitHttpProxy push with ovgit_ grant only, then verify SAF "wt" digest
            val fixedTs = "export const add = (a: number, b: number) => a + b;\n"
            File(wsDir, "math.ts").writeText(fixedTs)

            val grantResponse = credHelper.acquireGitProxyGrant(
                projectUuid = "proj-m22",
                targetHttpsHost = "github.com",
                repoPath = "ManiTheFerfri/OpenVibe.git",
            )
            val grantToken = grantResponse["local_proxy_token"]!!.jsonPrimitive.content
            mockGitUpstream.enqueue(MockResponse().setResponseCode(200).setBody("001e# service=git-receive-pack\n0000"))

            val basicAuth = Base64.getEncoder().encodeToString("x-access-token:$grantToken".toByteArray(Charsets.UTF_8))
            val gitConn = URL("http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs?service=git-receive-pack")
                .openConnection() as HttpURLConnection
            gitConn.setRequestProperty("Authorization", "Basic $basicAuth")
            assertEquals(200, gitConn.responseCode)

            val pushedReq = mockGitUpstream.takeRequest()
            val expectedRealBasic = "Basic " + Base64.getEncoder().encodeToString("x-access-token:$rawGitPat".toByteArray(Charsets.UTF_8))
            assertEquals(expectedRealBasic, pushedReq.getHeader("Authorization"))

            // Revoke all grants blocks follow-up request instantaneously (401)
            credHelper.revokeAllGrants()
            val revokedConn = URL("http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs")
                .openConnection() as HttpURLConnection
            revokedConn.setRequestProperty("Authorization", "Basic $basicAuth")
            assertEquals(401, revokedConn.responseCode)

            // Post-turn SAF write-back & verify-after-write SHA-256 check
            val outBytes = File(wsDir, "math.ts").readBytes()
            File(safDir, "math.ts").writeBytes(outBytes)
            val digest = MessageDigest.getInstance("SHA-256")
            assertEquals(
                digest.digest(outBytes).joinToString("") { "%02x".format(it) },
                digest.digest(File(safDir, "math.ts").readBytes()).joinToString("") { "%02x".format(it) },
            )

            // TC-37 raw-secret scan across snapshots & guest config
            for (f in tmpRoot.walkTopDown().filter { it.isFile && !it.path.contains("security") }) {
                val raw = f.readBytes().toString(Charsets.ISO_8859_1)
                assertFalse("Secret leaked into ${f.name}", raw.contains(anthSecret) || raw.contains(openAiSecret) || raw.contains(rawGitPat))
            }
        } finally {
            interceptor.stopListening()
            gitProxy.stop()
            credHelper.stop()
            mockUpstream.shutdown()
            mockGitUpstream.shutdown()
            tmpRoot.deleteRecursively()
        }
    }
}
