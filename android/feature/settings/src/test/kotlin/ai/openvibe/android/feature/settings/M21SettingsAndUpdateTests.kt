// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.settings

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.network.proxy.CustomEndpointSsrfGuard
import ai.openvibe.android.ui.state.ApiProviderRoutingUiModel
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class InMemoryPreferencesDataStore : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())
    private val mutex = Mutex()

    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        mutex.withLock {
            val updated = transform(state.value)
            state.value = updated
            updated
        }
}

class M21SettingsAndUpdateTests {

    private fun createController(
        tmpRoot: File,
        totalRamBytes: Long = 12L * 1024L * 1024L * 1024L,
        dnsResolver: (String) -> List<InetAddress> = { host ->
            when (host) {
                "127.0.0.1", "localhost" -> listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                "10.0.0.5" -> listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5)))
                "api.example-llm.invalid" -> listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                else -> listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            }
        },
    ): Triple<ApiProviderSettingsController, OpenVibePreferencesRepository, EncryptedCredentialsVault> {
        val prefs = OpenVibePreferencesRepository(
            dataStore = InMemoryPreferencesDataStore(),
            totalRamBytesProvider = { totalRamBytes },
        )
        val vault = EncryptedCredentialsVault(
            vaultFile = File(tmpRoot, "vault/creds.vault"),
            cipherBackend = InMemoryTestCipherBackend(),
        )
        val synthesizer = GuestConfigSynthesizer(runtimeRulesLoader = { "# Runtime Rules" })
        val controller = ApiProviderSettingsController(
            preferencesRepository = prefs,
            credentialsVault = vault,
            configSynthesizer = synthesizer,
            ssrfGuard = CustomEndpointSsrfGuard(dnsResolver = dnsResolver),
        )
        return Triple(controller, prefs, vault)
    }

    @Test
    fun switchingProfilesStoresKeyInZone1VaultOnlyAndSynthesizesExpectedConfig() = runBlocking {
        val tmpRoot = Files.createTempDirectory("m21-profile-test").toFile()
        val guestConfigDir = File(tmpRoot, "guest_cfg")
        try {
            val (controller, prefs, vault) = createController(tmpRoot)

            // 1. Default ZEN_FREE_TIER preserves "apiKey": "public"
            val zenRes = controller.saveProfileAndSynthesizeConfig(
                profile = ApiProfile.ZEN_FREE_TIER,
                modelId = "opencode/zen-free",
                rawApiKey = null,
                customEndpointUrl = null,
                allowLanOptIn = false,
                enableExperimentalLsp = true,
                interceptorPort = 41234,
                guestConfigDir = guestConfigDir,
            ).getOrThrow()

            val zenObj = Json.parseToJsonElement(zenRes.opencodeJson).jsonObject
            assertEquals(
                "public",
                zenObj["providers"]!!.jsonObject["opencode"]!!.jsonObject["settings"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content,
            )
            assertTrue(zenRes.opencodeJson.contains("127.0.0.1:41234"))

            // 2. ANTHROPIC_BYOK puts secret ONLY in Vault, zero raw secret in opencode.json
            val secretKey = "sk-ant-api03-never-leak-into-guest"
            val anthRes = controller.saveProfileAndSynthesizeConfig(
                profile = ApiProfile.ANTHROPIC_BYOK,
                modelId = "claude-3-7-sonnet",
                rawApiKey = secretKey,
                customEndpointUrl = null,
                allowLanOptIn = false,
                enableExperimentalLsp = true,
                interceptorPort = 41234,
                guestConfigDir = guestConfigDir,
            ).getOrThrow()

            assertTrue(controller.hasKeyStoredForProfile(ApiProfile.ANTHROPIC_BYOK))
            val anthObj = Json.parseToJsonElement(anthRes.opencodeJson).jsonObject
            assertFalse(anthRes.opencodeJson.contains(secretKey))
            assertEquals(
                GuestConfigSynthesizer.VAULT_MANAGED_KEY,
                anthObj["providers"]!!.jsonObject["opencode"]!!.jsonObject["settings"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content,
            )
            assertEquals(
                secretKey,
                vault.getSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY),
            )
            assertEquals(ApiProfile.ANTHROPIC_BYOK, prefs.preferences.first().apiProfile)
            assertTrue(prefs.preferences.first().enableExperimentalLspHighRam)

            // 3. UI projection carries zero raw secret string
            val uiModel = ApiProviderRoutingUiModel(
                activeProfile = ApiProfile.ANTHROPIC_BYOK,
                activeModelId = "claude-3-7-sonnet",
                hasStoredKeyInVault = controller.hasKeyStoredForProfile(ApiProfile.ANTHROPIC_BYOK),
            )
            assertFalse(uiModel.toString().contains(secretKey))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun customEndpointEnforcesSsrfGuardAndLanOptInAndEmitsOpenAiCompatiblePackage() = runBlocking {
        val tmpRoot = Files.createTempDirectory("m21-ssrf-test").toFile()
        val guestConfigDir = File(tmpRoot, "guest_cfg")
        try {
            val (controller, _, _) = createController(
                tmpRoot = tmpRoot,
                totalRamBytes = 6L * 1024L * 1024L * 1024L,
            )

            // Reject loopback even if allowLanOptIn=true or false
            val loopbackRes = controller.saveProfileAndSynthesizeConfig(
                profile = ApiProfile.CUSTOM_OPENAI_BYOK,
                modelId = "qwen-coder",
                rawApiKey = "sk-local-1",
                customEndpointUrl = "https://127.0.0.1:8443/v1",
                allowLanOptIn = true,
                enableExperimentalLsp = true,
                interceptorPort = 41235,
                guestConfigDir = guestConfigDir,
            )
            assertTrue("Loopback custom endpoint must fail SSRF check", loopbackRes.isFailure)

            // Reject RFC1918 LAN IP when allowLanOptIn=false
            val lanRejected = controller.saveProfileAndSynthesizeConfig(
                profile = ApiProfile.CUSTOM_OPENAI_BYOK,
                modelId = "qwen-coder",
                rawApiKey = "sk-local-1",
                customEndpointUrl = "https://10.0.0.5:8443/v1",
                allowLanOptIn = false,
                enableExperimentalLsp = true,
                interceptorPort = 41235,
                guestConfigDir = guestConfigDir,
            )
            assertTrue("Private LAN IP without opt-in must fail", lanRejected.isFailure)

            // Accept RFC1918 LAN IP when allowLanOptIn=true and force @ai-sdk/openai-compatible
            val lanAllowed = controller.saveProfileAndSynthesizeConfig(
                profile = ApiProfile.CUSTOM_OPENAI_BYOK,
                modelId = "qwen-coder",
                rawApiKey = "sk-local-1",
                customEndpointUrl = "https://10.0.0.5:8443/v1",
                allowLanOptIn = true,
                enableExperimentalLsp = true,
                interceptorPort = 41235,
                guestConfigDir = guestConfigDir,
            ).getOrThrow()

            assertTrue(lanAllowed.opencodeJson.contains("\"@ai-sdk/openai-compatible\""))
            assertFalse(lanAllowed.opencodeJson.contains("sk-local-1"))
            val customObj = Json.parseToJsonElement(lanAllowed.opencodeJson).jsonObject
            assertEquals("false", customObj["lsp"]!!.jsonPrimitive.content)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun testConnectionExercisesInterceptorRouteWithProxyToken() = runBlocking {
        val tmpRoot = Files.createTempDirectory("m21-conn-test").toFile()
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"data\":[]}"))
            server.enqueue(MockResponse().setResponseCode(502).setBody("upstream failure"))

            val (controller, _, _) = createController(tmpRoot)
            val baseUrl = server.url("/").toString()

            val ok = controller.testConnectionThroughInterceptor(
                profile = ApiProfile.OPENAI_BYOK,
                interceptorBaseUrl = baseUrl,
                proxyToken = "tok-abc-123",
            )
            assertEquals(200, ok.getOrThrow())
            val req = server.takeRequest()
            assertEquals("/v1/proxy/openai/models", req.path)
            assertEquals("tok-abc-123", req.getHeader("x-openvibe-proxy-token"))

            val fail = controller.testConnectionThroughInterceptor(
                profile = ApiProfile.OPENAI_BYOK,
                interceptorBaseUrl = baseUrl,
                proxyToken = "tok-abc-123",
            )
            assertTrue(fail.isFailure)
        } finally {
            server.shutdown()
            tmpRoot.deleteRecursively()
        }
    }
}
