// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class OpenChamberModelVisibilitySyncTests {
    private class PreferenceStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test
    fun enablingPaidModelsWhileStoppedRetriesOnStartupUntilSuccessful() = runBlocking {
        val store = PreferenceStore()
        val prefs = OpenVibePreferencesRepository(store) { 0L }
        assertTrue(prefs.current().zenModelVisibilityPending)
        prefs.markZenModelVisibilitySynced(showPaid = false)
        prefs.setShowPaidZenModels(true)

        MockWebServer().use { server ->
            server.start()
            suspend fun syncOnStartup() = OpenChamberModelVisibilitySync.applyPendingZenModelVisibility(
                prefsRepo = OpenVibePreferencesRepository(store) { 0L },
                baseUrl = server.url("/").toString(),
                uiPassword = "pw",
                guestWorkDir = "/root",
            )
            suspend fun tryUpdate(status: Int): Result<Int> {
                server.enqueue(MockResponse().addHeader("Set-Cookie", "oc_session=abc"))
                server.enqueue(MockResponse().setResponseCode(status))
                val result = syncOnStartup()
                assertEquals("/auth/session", server.takeRequest(1, TimeUnit.SECONDS)?.path)
                val put = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("PUT", put.method)
                assertEquals("/api/config/model-visibility", put.path)
                val payload = Json.parseToJsonElement(put.body.readUtf8()).jsonObject
                assertTrue(payload.getValue("modelIDs").jsonArray.isEmpty())
                return result
            }

            assertTrue(tryUpdate(503).isFailure)
            assertTrue(prefs.current().zenModelVisibilityPending)
            tryUpdate(200).getOrThrow()
            assertFalse(prefs.current().zenModelVisibilityPending)
            syncOnStartup().getOrThrow()
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun previouslyConfiguredInstallsKeepManualChoicesUntilNextToggle() = runBlocking {
        val seeded = booleanPreferencesKey("pref_free_zen_models_seeded")
        val showPaid = booleanPreferencesKey("pref_show_paid_zen_models")
        for (initial in listOf(preferencesOf(seeded to true), preferencesOf(showPaid to true, seeded to false))) {
            val prefs = OpenVibePreferencesRepository(PreferenceStore(initial)) { 0L }
            assertFalse(prefs.current().zenModelVisibilityPending)
            prefs.setShowPaidZenModels(false)
            assertTrue(prefs.current().zenModelVisibilityPending)
            prefs.markZenModelVisibilitySynced(showPaid = true)
            assertTrue(prefs.current().zenModelVisibilityPending)
            prefs.markZenModelVisibilitySynced(showPaid = false)
            assertFalse(prefs.current().zenModelVisibilityPending)
        }
    }

    @Test
    fun acknowledgementFailureIsReturnedAsResultFailureAndCancellationIsRethrown() = runBlocking {
        class FailingAckStore(
            initial: Preferences,
            private val failOnWrite: () -> Throwable,
        ) : DataStore<Preferences> {
            override val data = MutableStateFlow(initial)
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw failOnWrite()
        }

        val pendingPaid = preferencesOf(
            booleanPreferencesKey("pref_show_paid_zen_models") to true,
            booleanPreferencesKey("pref_zen_model_visibility_pending") to true,
        )
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().addHeader("Set-Cookie", "oc_session=abc"))
            server.enqueue(MockResponse().setResponseCode(200))
            val ioFailure = OpenChamberModelVisibilitySync.applyPendingZenModelVisibility(
                prefsRepo = OpenVibePreferencesRepository(FailingAckStore(pendingPaid) { IOException("disk full") }) { 0L },
                baseUrl = server.url("/").toString(),
                uiPassword = "pw",
                guestWorkDir = "/root",
            )
            assertTrue(ioFailure.isFailure)
            assertTrue(ioFailure.exceptionOrNull() is IOException)

            server.enqueue(MockResponse().addHeader("Set-Cookie", "oc_session=abc"))
            server.enqueue(MockResponse().setResponseCode(200))
            val cancelled = try {
                OpenChamberModelVisibilitySync.applyPendingZenModelVisibility(
                    prefsRepo = OpenVibePreferencesRepository(FailingAckStore(pendingPaid) { CancellationException("cancelled") }) { 0L },
                    baseUrl = server.url("/").toString(),
                    uiPassword = "pw",
                    guestWorkDir = "/root",
                )
                false
            } catch (_: CancellationException) {
                true
            }
            assertTrue("CancellationException must be rethrown", cancelled)
        }
    }

    @Test
    fun interveningOpenChamberEditAndAlreadyClearedListSkipDestructiveReplace() = runBlocking {
        val tempDir = Files.createTempDirectory("zen-vis-settings").toFile()
        try {
            val settingsFile = tempDir.resolve("settings.json")
            settingsFile.writeText(
                """{"hiddenModels":[{"providerID":"opencode","modelID":"paid-b"},{"providerID":"opencode","modelID":"paid-a"},{"providerID":"openai","modelID":"gpt-5"}]}""",
            )
            val baselineHash = checkNotNull(OpenChamberModelVisibilitySync.readOpencodeHiddenModelsHash(settingsFile))
            val reorderedHash = OpenChamberModelVisibilitySync.computeOpencodeHiddenModelsHash(
                Json.parseToJsonElement("""[{"providerID":"opencode","modelID":"paid-a"},{"providerID":"opencode","modelID":"paid-b"}]"""),
            )
            assertEquals("Hash must ignore ordering and non-opencode providers", baselineHash, reorderedHash)

            val store = PreferenceStore()
            val prefs = OpenVibePreferencesRepository(store) { 0L }
            MockWebServer().use { server ->
                server.start()
                // 1) User toggled paid=true, then manually hid only paid-a in OpenChamber before retry.
                prefs.setShowPaidZenModels(true, hiddenBaselineHash = baselineHash)
                settingsFile.writeText("""{"hiddenModels":[{"providerID":"opencode","modelID":"paid-a"}]}""")
                assertNotEquals(baselineHash, OpenChamberModelVisibilitySync.readOpencodeHiddenModelsHash(settingsFile))
                val skippedEdit = OpenChamberModelVisibilitySync.applyPendingZenModelVisibility(
                    prefsRepo = prefs,
                    baseUrl = server.url("/").toString(),
                    uiPassword = "pw",
                    guestWorkDir = "/root",
                    settingsFile = settingsFile,
                )
                assertEquals(0, skippedEdit.getOrThrow())
                assertFalse(prefs.current().zenModelVisibilityPending)
                assertEquals("Must not overwrite manual OpenChamber edit", 0, server.requestCount)

                // 2) Already-empty list (e.g. lost HTTP 200 response) marks synced without redundant PUT.
                prefs.setShowPaidZenModels(true, hiddenBaselineHash = baselineHash)
                settingsFile.writeText("""{"hiddenModels":[{"providerID":"openai","modelID":"gpt-5"}]}""")
                val skippedEmpty = OpenChamberModelVisibilitySync.applyPendingZenModelVisibility(
                    prefsRepo = prefs,
                    baseUrl = server.url("/").toString(),
                    uiPassword = "pw",
                    guestWorkDir = "/root",
                    settingsFile = settingsFile,
                )
                assertEquals(0, skippedEmpty.getOrThrow())
                assertFalse(prefs.current().zenModelVisibilityPending)
                assertEquals("Must not send redundant PUT when opencode hiddenModels is already empty", 0, server.requestCount)

                // 3) Unchanged baseline list still sends PUT to unhide paid models.
                prefs.setShowPaidZenModels(true, hiddenBaselineHash = baselineHash)
                settingsFile.writeText("""{"hiddenModels":[{"providerID":"opencode","modelID":"paid-a"},{"providerID":"opencode","modelID":"paid-b"}]}""")
                server.enqueue(MockResponse().addHeader("Set-Cookie", "oc_session=abc"))
                server.enqueue(MockResponse().setResponseCode(200))
                val applied = OpenChamberModelVisibilitySync.applyPendingZenModelVisibility(
                    prefsRepo = prefs,
                    baseUrl = server.url("/").toString(),
                    uiPassword = "pw",
                    guestWorkDir = "/root",
                    settingsFile = settingsFile,
                )
                assertEquals(0, applied.getOrThrow())
                assertFalse(prefs.current().zenModelVisibilityPending)
                assertEquals(2, server.requestCount)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun downgradeToLegacyBuildReenablesPendingSyncOnReUpgrade() = runBlocking {
        val pendingKey = booleanPreferencesKey("pref_zen_model_visibility_pending")
        val seededKey = booleanPreferencesKey("pref_free_zen_models_seeded")
        val showPaidKey = booleanPreferencesKey("pref_show_paid_zen_models")

        // New build synced paid=false -> writes BOTH pending=false and legacy seeded=true.
        val store = PreferenceStore(preferencesOf(pendingKey to true, showPaidKey to false))
        val prefs = OpenVibePreferencesRepository(store) { 0L }
        prefs.markZenModelVisibilitySynced(showPaid = false)
        assertFalse(prefs.current().zenModelVisibilityPending)
        assertEquals(true, store.data.value[seededKey])

        // Simulate downgrade where old build saved showPaid=false, seeded=false while leaving pending=false.
        val downgraded = OpenVibePreferencesRepository(
            PreferenceStore(preferencesOf(pendingKey to false, showPaidKey to false, seededKey to false)),
        ) { 0L }
        assertTrue(downgraded.current().zenModelVisibilityPending)
    }

    @Test
    fun extractPaidOpencodeModelIdsFiltersStrictlyByCostAndFallbackSuffix() {
        val catalog = """
            {
              "location": {"directory": "/root/projects-private"},
              "data": [
                {"id":"big-pickle","modelID":"big-pickle","providerID":"opencode","cost":[{"input":0,"output":0}]},
                {"id":"deepseek-v4.1-flash-free","modelID":"deepseek-v4.1-flash-free","providerID":"opencode","cost":[{"input":0,"output":0}]},
                {"id":"claude-sonnet-4-5","modelID":"claude-sonnet-4-5","providerID":"opencode","cost":[{"input":3.0,"output":15.0}]},
                {"id":"weird-output-paid","modelID":"weird-output-paid","providerID":"opencode","cost":[{"input":0,"output":1.2}]},
                {"id":"mystery-free","modelID":"mystery-free","providerID":"opencode"},
                {"id":"mystery-paid","modelID":"mystery-paid","providerID":"opencode"},
                {"id":"grok-code","modelID":"grok-code","providerID":"opencode"},
                {"id":"gpt-5","modelID":"gpt-5","providerID":"openai","cost":[{"input":5.0,"output":15.0}]}
              ]
            }
        """.trimIndent()

        val (total, paid) = OpenChamberModelVisibilitySync.extractPaidOpencodeModelIds(catalog)
        assertEquals(7, total)
        assertEquals(listOf("claude-sonnet-4-5", "weird-output-paid", "mystery-paid"), paid)
    }

    @Test
    fun applyZenModelVisibilityHidesPaidModelsAndClearsWhenShown() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val catalogBody = """
                {
                  "location": {"directory": "/root/projects-private"},
                  "data": [
                    {"id":"big-pickle","modelID":"big-pickle","providerID":"opencode","cost":[{"input":0,"output":0}]},
                    {"id":"claude-sonnet-4-5","modelID":"claude-sonnet-4-5","providerID":"opencode","cost":[{"input":3.0,"output":15.0}]},
                    {"id":"gpt-5","modelID":"gpt-5","providerID":"opencode","cost":[{"input":5.0,"output":15.0}]}
                  ]
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(catalogBody))
            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

            val hideRes = OpenChamberModelVisibilitySync.applyZenModelVisibility(
                baseUrl = baseUrl,
                uiPassword = "pw",
                guestWorkDir = "/root/projects-private",
                showPaidModels = false,
                cookieOverride = "oc_session=abc",
            )
            assertEquals(2, hideRes.getOrThrow())

            val getReq = server.takeRequest()
            assertTrue(getReq.path!!.startsWith("/api/openchamber/settings/catalog/model?directory="))
            assertEquals("oc_session=abc", getReq.getHeader("Cookie"))

            val putReq = server.takeRequest()
            assertEquals("PUT", putReq.method)
            assertEquals("/api/config/model-visibility", putReq.path)
            val putJson = Json.parseToJsonElement(putReq.body.readUtf8()).jsonObject
            assertEquals("opencode", putJson["providerID"]!!.jsonPrimitive.content)
            assertEquals("replace", putJson["action"]!!.jsonPrimitive.content)
            assertEquals(
                listOf("claude-sonnet-4-5", "gpt-5"),
                putJson["modelIDs"]!!.jsonArray.map { it.jsonPrimitive.content },
            )

            // Now show all paid models again
            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            val showRes = OpenChamberModelVisibilitySync.applyZenModelVisibility(
                baseUrl = baseUrl,
                uiPassword = "pw",
                guestWorkDir = "/root/projects-private",
                showPaidModels = true,
                cookieOverride = "oc_session=abc",
            )
            assertEquals(0, showRes.getOrThrow())
            val showPut = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals("replace", showPut["action"]!!.jsonPrimitive.content)
            assertTrue(showPut["modelIDs"]!!.jsonArray.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun applyZenModelVisibilityFailsWhenCatalogHasZeroOpencodeModels() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"location":{"directory":"/root"},"data":[]}"""))
            val res = OpenChamberModelVisibilitySync.applyZenModelVisibility(
                baseUrl = server.url("/").toString().trimEnd('/'),
                uiPassword = "pw",
                guestWorkDir = "/root",
                showPaidModels = false,
                cookieOverride = "oc_session=abc",
            )
            assertTrue(res.isFailure)
        } finally {
            server.shutdown()
        }
    }
}
