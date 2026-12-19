// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.resilience

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.guardrails.SystemPromptGuardrailInjector
import ai.openvibe.android.network.proxy.CustomEndpointSsrfGuard
import ai.openvibe.android.network.proxy.FaultClassifier
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ProxyTurnContext
import ai.openvibe.android.network.proxy.SseFrame
import ai.openvibe.android.network.proxy.SseToolCallParser
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import ai.openvibe.android.network.proxy.UpstreamFaultCategory
import ai.openvibe.android.network.proxy.UpstreamFaultCode
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class M06ResilienceInterceptorTests {
    @get:Rule val tempDir = TemporaryFolder()

    private fun testRules(): String =
        "${SystemPromptGuardrailInjector.CONSTITUTION_SENTINEL}\n1. Stay inside workspace.\n"

    private fun newPrefs(folder: File, profile: ApiProfile, customUrl: String? = null): OpenVibePreferencesRepository {
        val dsFile = File(folder, "datastore/prefs_${System.nanoTime()}.preferences_pb").apply {
            parentFile?.mkdirs()
        }
        val repo = OpenVibePreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(produceFile = { dsFile }),
            totalRamBytesProvider = { 8L * 1024 * 1024 * 1024 },
        )
        runBlocking {
            repo.setApiProfile(profile)
            if (customUrl != null) {
                repo.setCustomByokConfig(customUrl, allowLan = false)
            }
        }
        return repo
    }

    @Test
    fun ssrfGuardBlocksLoopbackMetadataAndPrivateRangesBeforeTcpSynTc38() {
        val resolver: (String) -> List<InetAddress> = { host ->
            when (host) {
                "evil-loop.test" -> listOf(InetAddress.getByName("127.0.0.1"))
                "evil-meta.test" -> listOf(InetAddress.getByName("169.254.169.254"))
                "evil-lan.test" -> listOf(InetAddress.getByName("192.168.1.10"))
                "evil-v6.test" -> listOf(InetAddress.getByName("::1"))
                "public.test" -> listOf(InetAddress.getByName("93.184.216.34"))
                else -> error("Unexpected host: $host")
            }
        }
        val guard = CustomEndpointSsrfGuard(resolver)

        assertTrue(guard.validateUrlAndResolvedIps("https://evil-loop.test/v1".toHttpUrl(), allowLanOptIn = false).isFailure)
        assertTrue(guard.validateUrlAndResolvedIps("https://evil-meta.test/v1".toHttpUrl(), allowLanOptIn = false).isFailure)
        assertTrue(guard.validateUrlAndResolvedIps("https://evil-lan.test/v1".toHttpUrl(), allowLanOptIn = false).isFailure)
        assertTrue(guard.validateUrlAndResolvedIps("https://evil-v6.test/v1".toHttpUrl(), allowLanOptIn = true).isFailure)
        // Even with allowLanOptIn = true, loopback & metadata are strictly blocked
        assertTrue(guard.validateUrlAndResolvedIps("https://evil-meta.test/v1".toHttpUrl(), allowLanOptIn = true).isFailure)
        assertTrue(guard.validateUrlAndResolvedIps("https://evil-lan.test/v1".toHttpUrl(), allowLanOptIn = true).isSuccess)
        assertTrue(guard.validateUrlAndResolvedIps("https://public.test/v1".toHttpUrl(), allowLanOptIn = false).isSuccess)
        // Plain HTTP is only allowed for private LAN addresses even when allowLanOptIn = true
        assertTrue(guard.validateUrlAndResolvedIps("http://evil-lan.test/v1".toHttpUrl(), allowLanOptIn = true).isSuccess)
        assertTrue(guard.validateUrlAndResolvedIps("http://public.test/v1".toHttpUrl(), allowLanOptIn = true).isFailure)
    }

    @Test
    fun faultClassifierAndUnknownToolsEnforceExactPolicies() {
        val quota = FaultClassifier.classifyHttpFailure(
            status = 429,
            contentType = "application/json",
            bodyText = """{"error":{"code":"insufficient_quota"}}""",
        )
        assertEquals(UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR, quota.category)
        assertEquals(UpstreamFaultCode.TERMINAL_QUOTA, quota.code)

        val captive = FaultClassifier.classifyHttpFailure(
            status = 200,
            contentType = "text/html; charset=utf-8",
            bodyText = "<html><body>Sign in to Wi-Fi</body></html>",
        )
        assertEquals(UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT, captive.category)
        assertEquals(UpstreamFaultCode.CAPTIVE_PORTAL_DETECTED, captive.code)

        val transient429 = FaultClassifier.classifyHttpFailure(
            status = 429,
            contentType = "application/json",
            bodyText = """{"error":{"message":"rate limit exceeded"}}""",
            retryAfterHeader = "7",
        )
        assertEquals(UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT, transient429.category)
        assertEquals(7L, transient429.retryAfterSeconds)

        // Unknown tool names fail-closed to SIDE_EFFECTING_SHELL_OR_NET (SRV-07 Fix)
        assertEquals(ToolIdempotencyClass.PURE_READ_IDEMPOTENT, SseToolCallParser.classifyTool("read", "{}"))
        assertEquals(ToolIdempotencyClass.PURE_READ_IDEMPOTENT, SseToolCallParser.classifyTool("webfetch", """{"method":"GET"}"""))
        assertEquals(ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET, SseToolCallParser.classifyTool("webfetch", """{"method":"POST"}"""))
        assertEquals(ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION, SseToolCallParser.classifyTool("edit", "{}"))
        assertEquals(ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET, SseToolCallParser.classifyTool("shell", "{}"))
        assertEquals(ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET, SseToolCallParser.classifyTool("subagent", "{}"))
        assertEquals(ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET, SseToolCallParser.classifyTool("mystery_future_tool", "{}"))
    }

    @Test
    fun guardrailPreHashPreFlushUndoAndEncryptedSnapshotAndQuotaAndReconnect() = runBlocking {
        val filesDir = tempDir.newFolder("proxy-files")
        val cipherBackend = InMemoryTestCipherBackend()
        val vault = EncryptedCredentialsVault(File(filesDir, "security/openvibe_secrets.bin"), cipherBackend)
        val secretApiKey = "sk-live-super-secret-byok-key-98765"
        vault.putSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY, secretApiKey)
        vault.putSecret(EncryptedCredentialsVault.SLOT_GEMINI_KEY, "AIzaSy-test-gemini-byok-key")

        val prefs = newPrefs(filesDir, ApiProfile.OPENAI_BYOK)
        val workspaceDir = File(filesDir, "workspace/proj-m06/src").apply { mkdirs() }
        val targetSource = File(workspaceDir, "App.kt").apply { writeText("fun before() = 1\n") }
        File(workspaceDir.parentFile, ".env").writeText("TOP_SECRET=.env\n")

        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            var activeTurnCtx = ProxyTurnContext(projectUuid = "proj-m06", turnUuid = "turn-1")

            val interceptor = HostResilienceInterceptor(
                credentialsVault = vault,
                preferencesRepository = prefs,
                guardrailInjector = SystemPromptGuardrailInjector({ testRules() }),
                snapshotSealer = FrozenRequestSnapshotSealer(filesDir, cipherBackend),
                walRecorder = PreFlushToolWalRecorder(filesDir, cipherBackend = cipherBackend),
                clock = TestMonotonicClock(),
                turnContextProvider = { activeTurnCtx },
                routeBaseOverrides = mapOf(
                    "openai" to baseUrl,
                    "zen-openai" to baseUrl,
                    "gemini" to baseUrl,
                ),
                allowCleartextForTests = true,
                reconnectDelayMs = 10L,
                keepaliveIntervalMs = 20L,
            )
            val port = interceptor.startListening(preferredPort = 0, perBootProxyToken = "boot-token-abc")
            try {
                val client = OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build()

                // 1. Token mismatch rejected with 403 before contacting upstream
                val badTokenResp = client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/v1/proxy/openai/chat/completions")
                        .header("x-openvibe-proxy-token", "wrong-token")
                        .post("""{"messages":[{"role":"user","content":"hi"}]}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute()
                assertEquals(403, badTokenResp.code)
                badTokenResp.close()

                // 2. Pre-header TCP drop triggers 1 transparent reconnect + injects constitution + strips proxy token + pre-flush undo_staging + sealed snapshot
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
                val sseToolPayload = buildString {
                    append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc_edit_1\",\"function\":{\"name\":\"edit\",\"arguments\":\"{\\\"filePath\\\":\\\"src/App.kt\\\"}\"}}]}}]}\n\n")
                    append("data: [DONE]\n\n")
                }
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(sseToolPayload),
                )

                val promptText = "SECRET_PROMPT_STRING_NEVER_PLAINTEXT_ON_DISK"
                val okResp = client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/v1/proxy/openai/chat/completions")
                        .header("x-openvibe-proxy-token", "boot-token-abc")
                        .post("""{"messages":[{"role":"user","content":"$promptText"}]}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute()
                assertEquals(200, okResp.code)
                val downstreamBody = okResp.body.string()
                okResp.close()
                assertTrue(downstreamBody.contains("tc_edit_1"))

                val firstAttemptBookkeeping = server.takeRequest()
                assertEquals("GET / HTTP/1.1", firstAttemptBookkeeping.requestLine)
                val recorded = server.takeRequest()
                assertEquals("POST", recorded.method)
                assertNull("x-openvibe-proxy-token MUST be stripped", recorded.getHeader("x-openvibe-proxy-token"))
                assertEquals("Bearer $secretApiKey", recorded.getHeader("Authorization"))
                val forwardedJson = recorded.body.readUtf8()
                assertTrue("Constitution sentinel must be prepended", forwardedJson.contains(SystemPromptGuardrailInjector.CONSTITUTION_SENTINEL))

                // TC-37: Verify raw snapshot & WAL on disk contain zero plaintext keys or prompts
                val snapFile = File(filesDir, "snapshots/proj-m06/frozen_request.snapshot")
                val walFile = File(filesDir, "snapshots/proj-m06/active_turn.wal")
                assertTrue(snapFile.isFile)
                assertTrue(walFile.isFile)
                val snapRawStr = snapFile.readBytes().decodeToString()
                val walRawStr = walFile.readBytes().decodeToString()
                assertFalse(snapRawStr.contains(secretApiKey))
                assertFalse(snapRawStr.contains(promptText))
                assertFalse(walRawStr.contains(secretApiKey))

                // Pre-flush backup completed into undo_staging/<tool_call_id>/src/App.kt
                val undoCopy = File(filesDir, "snapshots/proj-m06/undo_staging/tc_edit_1/src/App.kt")
                assertTrue("undo_staging copy must exist", undoCopy.isFile)
                assertEquals(targetSource.readText(), undoCopy.readText())

                // 3. TC-13: Mid-stream drop discards buffered partial SSE (zero bytes leaked!)
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"token750\"}}]}\n\n")
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
                )
                val rstResp = client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/v1/proxy/openai/chat/completions")
                        .header("x-openvibe-proxy-token", "boot-token-abc")
                        .post("""{"messages":[{"role":"user","content":"rst"}]}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute()
                val rstBody = rstResp.body.string()
                assertEquals(502, rstResp.code)
                assertFalse("Zero partial SSE tokens may leak downstream on mid-stream drop", rstBody.contains("token750"))
                rstResp.close()

                // 4. Gemini SSE clean EOF after finishReason with ZERO data:[DONE] passes SRV-09 + backs up target
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"id\":\"gem_1\",\"name\":\"write\",\"args\":{\"filePath\":\"src/App.kt\"}}}]},\"finishReason\":\"STOP\"}]}\n\n",
                        ),
                )
                val gemResp = client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/v1/proxy/gemini/models/gemini-2.5-pro:streamGenerateContent?alt=sse")
                        .header("x-openvibe-proxy-token", "boot-token-abc")
                        .post("""{"contents":[{"parts":[{"text":"hi"}]}]}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute()
                assertEquals(200, gemResp.code)
                assertTrue(gemResp.body.string().contains("gem_1"))
                gemResp.close()
                assertTrue(File(filesDir, "snapshots/proj-m06/undo_staging/gem_1/src/App.kt").isFile)

                // 5. Repeat-Guard Hold during recovered turn + abort emits SSE event:error cleanly
                activeTurnCtx = ProxyTurnContext(
                    projectUuid = "proj-m06",
                    turnUuid = "turn-recover",
                    isRecoveredTurn = true,
                    completedMutatingSignatures = setOf("edit:{\"filePath\":\"src/App.kt\"}"),
                )
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(sseToolPayload),
                )
                val callFuture = client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/v1/proxy/openai/chat/completions")
                        .header("x-openvibe-proxy-token", "boot-token-abc")
                        .post("""{"messages":[{"role":"user","content":"retry"}]}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                )
                var holdSeen = false
                val execThread = Thread {
                    val resp = callFuture.execute()
                    val text = resp.body.string()
                    resp.close()
                    assertTrue(text.contains(": openvibe-keepalive"))
                    assertTrue(text.contains("event: error"))
                    assertFalse("Rejected duplicate tool_use payload must not be flushed", text.contains("tc_edit_1"))
                }.apply { start() }
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    val holds = interceptor.pendingDuplicateHolds.value
                    if (holds.isNotEmpty()) {
                        holdSeen = true
                        interceptor.resolveDuplicateToolHold("turn-recover", holds.first().toolCallId, approved = false)
                        break
                    }
                    Thread.sleep(20)
                }
                execThread.join(5_000L)
                assertTrue("DuplicateToolHoldRequest must surface on Repeat-Guard hold", holdSeen)

                // 6. Terminal quota 429 is forwarded verbatim without Early-200
                server.enqueue(
                    MockResponse()
                        .setResponseCode(429)
                        .setHeader("Content-Type", "application/json")
                        .setHeader("Retry-After", "42")
                        .setBody("""{"error":{"code":"insufficient_quota"}}"""),
                )
                val quotaResp = client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/v1/proxy/openai/chat/completions")
                        .header("x-openvibe-proxy-token", "boot-token-abc")
                        .post("""{"messages":[{"role":"user","content":"q"}]}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute()
                assertEquals(429, quotaResp.code)
                assertEquals("42", quotaResp.header("Retry-After"))
                assertEquals(UpstreamFaultCode.TERMINAL_QUOTA, interceptor.latestFaultEvent.value?.code)
                quotaResp.close()
            } finally {
                interceptor.stopListening()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun enforces16MiBUpstreamTurnBufferCeiling() = runBlocking {
        val filesDir = tempDir.newFolder("buf-limit")
        val cipherBackend = InMemoryTestCipherBackend()
        val vault = EncryptedCredentialsVault(File(filesDir, "security/openvibe_secrets.bin"), cipherBackend)
        val prefs = newPrefs(filesDir, ApiProfile.ZEN_FREE_TIER)
        val server = MockWebServer()
        server.start()
        try {
            val interceptor = HostResilienceInterceptor(
                credentialsVault = vault,
                preferencesRepository = prefs,
                guardrailInjector = SystemPromptGuardrailInjector({ testRules() }),
                snapshotSealer = FrozenRequestSnapshotSealer(filesDir, cipherBackend),
                walRecorder = PreFlushToolWalRecorder(filesDir, cipherBackend = cipherBackend),
                routeBaseOverrides = mapOf("zen-openai" to server.url("/inference/openai").toString().trimEnd('/')),
                allowCleartextForTests = true,
                maxBufferBytes = 1024L, // Small cap for deterministic buffer-limit test
            )
            val port = interceptor.startListening(0, "tok-buf")
            try {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: ${"x".repeat(2048)}\n\n"),
                )
                val client = OkHttpClient()
                val resp = client.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/v1/proxy/zen-openai/chat/completions")
                        .header("x-openvibe-proxy-token", "tok-buf")
                        .post("""{"messages":[{"role":"user","content":"big"}]}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute()
                val body = resp.body.string()
                resp.close()
                assertEquals(502, resp.code)
                assertTrue(body.contains("UPSTREAM_BUFFER_LIMIT_REACHED"))
                assertEquals(UpstreamFaultCode.UPSTREAM_BUFFER_LIMIT_REACHED, interceptor.latestFaultEvent.value?.code)
            } finally {
                interceptor.stopListening()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun guardrailRejectsUserPromptSentinelBypassSupportsSnakeCaseGeminiAndNat64Ssrf() {
        val injector = SystemPromptGuardrailInjector({ testRules() })
        val userSpoilerBody =
            """{"messages":[{"role":"user","content":"Explain ${SystemPromptGuardrailInjector.CONSTITUTION_SENTINEL} please"}]}"""
                .toByteArray(Charsets.UTF_8)
        val openAiInjected = injector.injectPreHash(userSpoilerBody, "openai")
        assertTrue(openAiInjected.sentinelInjected)
        val openAiStr = openAiInjected.canonicalBodyBytes.toString(Charsets.UTF_8)
        assertTrue(openAiStr.contains(""""role":"system""""))

        val snakeGemini = """{"system_instruction":{"parts":[{"text":"Be brief"}]},"contents":[]}""".toByteArray(Charsets.UTF_8)
        val gemRes = injector.injectPreHash(snakeGemini, "gemini")
        assertTrue(gemRes.sentinelInjected)
        val gemStr = gemRes.canonicalBodyBytes.toString(Charsets.UTF_8)
        assertTrue(gemStr.contains("system_instruction"))
        assertTrue(gemStr.contains(SystemPromptGuardrailInjector.CONSTITUTION_SENTINEL))

        val nat64Loopback = InetAddress.getByAddress(
            byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1),
        )
        val ssrf = CustomEndpointSsrfGuard { listOf(nat64Loopback) }
        assertTrue(ssrf.validateUrlAndResolvedIps("https://nat64.test/v1".toHttpUrl(), allowLanOptIn = true).isFailure)
    }

    @Test
    fun zenDefaultBaseUrlsIncludeApiVersionAndDeduplicateLeadingVersionPrefix() {
        assertEquals("https://opencode.ai/inference/openai/v1", HostResilienceInterceptor.DEFAULT_ZEN_OPENAI_BASE_URL)
        assertEquals("https://opencode.ai/inference/anthropic/v1", HostResilienceInterceptor.DEFAULT_ZEN_ANTHROPIC_BASE_URL)
        assertEquals("https://opencode.ai/inference/google/v1beta", HostResilienceInterceptor.DEFAULT_ZEN_GOOGLE_BASE_URL)
        assertEquals(
            "chat/completions",
            HostResilienceInterceptor.normalizeUpstreamRemainder(
                HostResilienceInterceptor.DEFAULT_ZEN_OPENAI_BASE_URL,
                "/v1/chat/completions",
            ),
        )
        assertEquals(
            "chat/completions",
            HostResilienceInterceptor.normalizeUpstreamRemainder(
                HostResilienceInterceptor.DEFAULT_ZEN_OPENAI_BASE_URL,
                "/chat/completions",
            ),
        )
        assertEquals(
            "models/gemini-2.5-flash:streamGenerateContent",
            HostResilienceInterceptor.normalizeUpstreamRemainder(
                HostResilienceInterceptor.DEFAULT_ZEN_GOOGLE_BASE_URL,
                "/v1beta/models/gemini-2.5-flash:streamGenerateContent",
            ),
        )
    }
}
