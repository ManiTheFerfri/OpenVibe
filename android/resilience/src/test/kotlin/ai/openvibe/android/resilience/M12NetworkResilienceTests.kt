// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.resilience

import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.network.proxy.ClassifiedFault
import ai.openvibe.android.network.proxy.ContextHandoverSource
import ai.openvibe.android.network.proxy.CrossProviderFamilyResumeException
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotPayload
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.LiveReasoningPreviewRepository
import ai.openvibe.android.network.proxy.NetworkResilienceCoordinator
import ai.openvibe.android.network.proxy.NetworkTurnResilienceState
import ai.openvibe.android.network.proxy.UpstreamFaultCategory
import ai.openvibe.android.network.proxy.UpstreamFaultCode
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class M12NetworkResilienceTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private fun newPrefs(@Suppress("UNUSED_PARAMETER") folder: File, profile: ApiProfile): OpenVibePreferencesRepository {
        val state = MutableStateFlow(emptyPreferences())
        val lock = Mutex()
        val inMemoryStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = state
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                lock.withLock {
                    val next = transform(state.value)
                    state.value = next
                    next
                }
        }
        val repo = OpenVibePreferencesRepository(
            dataStore = inMemoryStore,
            totalRamBytesProvider = { 8L * 1024 * 1024 * 1024 },
        )
        runBlocking { repo.setApiProfile(profile) }
        return repo
    }

    @Test
    fun reasoningPreviewThrottles32MsAndCapsAt4000Chars() {
        val clock = TestMonotonicClock()
        val repo = LiveReasoningPreviewRepository(clock = clock)
        assertTrue(repo.appendReasoningDelta("t1", 1, "step1 "))
        clock.advanceBy(10L)
        assertFalse("Delta within 32ms must coalesce cleanly", repo.appendReasoningDelta("t1", 1, "step2 "))
        assertEquals(1, repo.uiEmissionCount)

        clock.advanceBy(25L) // total 35ms >= 32ms
        assertTrue(repo.appendReasoningDelta("t1", 1, "step3"))
        assertEquals(2, repo.uiEmissionCount)
        assertEquals("step1 step2 step3", repo.preview.value.previewText)

        assertTrue(repo.appendReasoningDelta("t1", 1, "X".repeat(5_000), forceFlush = true))
        assertEquals(LiveReasoningPreviewRepository.MAX_PREVIEW_CHARS, repo.preview.value.previewText.length)
    }

    @Test
    fun backoffFlappingFreezeProfileFamilyAndSummarizeHandoverWork(): Unit = runBlocking {
        assertEquals(6, NetworkTurnResilienceState.entries.size)
        val filesDir = tempDir.newFolder("m12_files")
        val clock = TestMonotonicClock()
        val sealer = FrozenRequestSnapshotSealer(filesDir, InMemoryTestCipherBackend())
        val prefs = newPrefs(filesDir, ApiProfile.ZEN_FREE_TIER)

        var createdSessionDir: String? = null
        var sentSessionId: String? = null
        var sentHandoverText: String? = null

        val fakeClient = OpenCodeClient.testValue.copy(
            createSession = { _, dir, _ ->
                createdSessionDir = dir
                OpenCodeSession(
                    id = "sess-new-42",
                    serverTitle = "Continued",
                    projectID = "proj-12",
                    directory = dir,
                    updatedAt = java.time.Instant.now(),
                )
            },
            sendDeliveredPrompt = { _, sid, text, _ ->
                sentSessionId = sid
                sentHandoverText = text
                "msg-1"
            },
        )

        val coord = NetworkResilienceCoordinator(
            filesDir = filesDir,
            snapshotSealer = sealer,
            preferencesRepository = prefs,
            openCodeClient = fakeClient,
            localServerProvider = { OpenCodeServer.embeddedLocalServer("pw123") },
            clock = clock,
        )

        // 1. 10-stage monotonic backoff + max 1 fast-forward per stage under flapping (TC-12)
        coord.beginDispatchingTurn("proj-12", "turn-1")
        val transient = ClassifiedFault(UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT, UpstreamFaultCode.TRANSIENT_HTTP_OR_IO, 503, "503 unavailable")
        val stage1 = coord.onRetryScheduledOrFault("proj-12", "turn-1", transient, attemptIndex = 1)
        assertEquals(NetworkTurnResilienceState.WAITING_BACKOFF_TIMER, stage1.state)
        assertFalse(coord.canDispatchWaitingAttemptNow())

        assertTrue("First network restore in stage 1 fast-forwards once", coord.onNetworkRestored())
        assertEquals(NetworkTurnResilienceState.DISPATCHING_ATTEMPT, coord.uiState.value.state)

        // Flapping again within stage 1 must NOT fast-forward a second time
        coord.onRetryScheduledOrFault("proj-12", "turn-1", transient, attemptIndex = 1)
        assertFalse("Second fast-forward in same stage must be blocked", coord.onNetworkRestored())
        clock.advanceBy(3_000L)
        assertTrue("Monotonic Doze deadline permits dispatch after 3s", coord.canDispatchWaitingAttemptNow())

        // 2. Retry-After: 1800 (> 600s) freezes immediately with server countdown (TC-12)
        val long429 = ClassifiedFault(
            UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT,
            UpstreamFaultCode.TRANSIENT_HTTP_OR_IO,
            429,
            "rate limit",
            retryAfterSeconds = 1800L,
        )
        val frozen = coord.onRetryScheduledOrFault("proj-12", "turn-1", long429)
        assertEquals(NetworkTurnResilienceState.FROZEN_CONNECTION_LOST, frozen.state)
        assertNotNull(frozen.retryNotBeforeEpochMs)
        assertFalse("Auto-resume blocked before Retry-After expires", coord.onNetworkRestored())

        // 3. Frozen snapshot resume allowed ZEN_FREE_TIER -> ZEN_PRO_BYOK ("opencode" slug), rejected across OpenAI family
        sealer.sealSnapshot(
            FrozenRequestSnapshotPayload(
                turnUuid = "turn-1",
                projectUuid = "proj-12",
                providerProxySlug = "opencode",
                method = "POST",
                relativePath = "chat/completions",
                canonicalRequestBodySha256 = "abc",
                redactedHeaders = emptyMap(),
                canonicalBodyBase64 = "e30=",
            ),
        )
        prefs.setApiProfile(ApiProfile.ZEN_PRO_BYOK)
        assertTrue(coord.retryFrozenTurnNow("proj-12", "turn-1").isSuccess)

        prefs.setApiProfile(ApiProfile.OPENAI_BYOK)
        val crossFamilyRes = coord.retryFrozenTurnNow("proj-12", "turn-1")
        assertTrue(crossFamilyRes.exceptionOrNull() is CrossProviderFamilyResumeException)

        // 4. Summarize & Continue handover creates new session via POST /api/session + sends bounded prompt <= 8000 chars (TC-32)
        val handoverRes = coord.summarizeAndContinueContext(
            projectUuid = "proj-12",
            saturatedSessionId = "sess-old-99",
            handoverSource = ContextHandoverSource(
                originalUserPrompt = "Implement auth filter",
                reasoningSummary = "Wrote AuthFilter.kt",
                completedToolsDigest = listOf("edit src/AuthFilter.kt -> completed"),
            ),
        )
        assertEquals("sess-new-42", handoverRes.getOrThrow())
        assertEquals("/workspace/proj-12", createdSessionDir)
        assertEquals("sess-new-42", sentSessionId)
        assertTrue(sentHandoverText!!.length <= NetworkResilienceCoordinator.CONTEXT_HANDOVER_MAX_CHARS)
        assertTrue(sentHandoverText!!.contains("sess-old-99"))
        assertTrue(sentHandoverText!!.contains("Implement auth filter"))
    }

    @Test
    fun flappingNetworkAllowsAtMostOneFastForwardPerStageAndReasoningCapsHugeChunks() {
        val root = tempDir.newFolder("m12_flap")
        val clock = TestMonotonicClock()
        val repo = LiveReasoningPreviewRepository(clock = clock)
        assertTrue(repo.appendReasoningDelta("t1", 0, "X".repeat(12_000)))
        assertEquals(LiveReasoningPreviewRepository.MAX_PREVIEW_CHARS, repo.preview.value.previewText.length)

        val sealer = FrozenRequestSnapshotSealer(root, InMemoryTestCipherBackend())
        val coord = NetworkResilienceCoordinator(root, sealer, newPrefs(root, ApiProfile.ZEN_FREE_TIER), clock = clock)
        val fault = ClassifiedFault(
            category = UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT,
            code = UpstreamFaultCode.TRANSIENT_HTTP_OR_IO,
            httpStatus = 429,
            message = "429 rate limited",
        )
        coord.onRetryScheduledOrFault("p1", "t1", fault, attemptIndex = 1)
        assertTrue("First connectivity regain in stage 1 fast-forwards", coord.onNetworkRestored())
        coord.onRetryScheduledOrFault("p1", "t1", fault, attemptIndex = 1)
        assertFalse("Second flapping regain in stage 1 must NOT amplify", coord.onNetworkRestored())
        coord.onRetryScheduledOrFault("p1", "t1", fault, attemptIndex = 2)
        assertTrue("Stage 2 resets hysteresis and permits 1 fast-forward", coord.onNetworkRestored())
    }
}
