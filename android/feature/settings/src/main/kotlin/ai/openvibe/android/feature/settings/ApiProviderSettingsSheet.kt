// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.settings

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.engine.runtime.SynthesizedGuestConfig
import ai.openvibe.android.network.proxy.CustomEndpointSsrfGuard
import ai.openvibe.android.ui.state.ApiProviderRoutingUiModel
import ai.openvibe.android.ui.state.ConnectionTestUiStatus
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Coordinates Zone-1 [ApiProfile] switching, SSRF validation for `CUSTOM_OPENAI_BYOK`,
 * Vault key persistence (`EncryptedCredentialsVault`), `opencode.json` regeneration
 * (`GuestConfigSynthesizer`), and live endpoint test calls through the interceptor (`§4.5.1`, `M21`).
 */
class ApiProviderSettingsController(
    private val preferencesRepository: OpenVibePreferencesRepository,
    private val credentialsVault: EncryptedCredentialsVault,
    private val configSynthesizer: GuestConfigSynthesizer,
    private val ssrfGuard: CustomEndpointSsrfGuard = CustomEndpointSsrfGuard(),
) {
    suspend fun validateCustomUrl(rawUrl: String, allowLanOptIn: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val trimmed = rawUrl.trim()
        val httpUrl = trimmed.toHttpUrlOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid HTTPS URL"))
        ssrfGuard.validateUrlAndResolvedIps(httpUrl, allowLanOptIn)
            .map { httpUrl.toString() }
    }

    suspend fun saveProfileAndSynthesizeConfig(
        profile: ApiProfile,
        modelId: String,
        rawApiKey: String?,
        customEndpointUrl: String?,
        allowLanOptIn: Boolean,
        enableExperimentalLsp: Boolean,
        interceptorPort: Int,
        proxyToken: String = ProotCommandSpecificationBuilder.generate256BitBase64UrlSecret(),
        guestConfigDir: File,
    ): Result<SynthesizedGuestConfig> = runCatching {
        if (profile == ApiProfile.CUSTOM_OPENAI_BYOK) {
            val urlToValidate = customEndpointUrl.orEmpty().trim()
            val validated = validateCustomUrl(urlToValidate, allowLanOptIn).getOrThrow()
            preferencesRepository.setCustomByokConfig(validated, allowLanOptIn)
        }
        val keySlot = vaultSlotForProfile(profile)
        val trimmedKey = rawApiKey?.trim().orEmpty()
        if (keySlot != null && trimmedKey.isNotEmpty()) {
            credentialsVault.putSecret(keySlot, trimmedKey)
        }
        preferencesRepository.setApiProfile(profile)
        preferencesRepository.setActiveModelId(modelId)
        preferencesRepository.setExperimentalLspHighRam(enableExperimentalLsp)

        val totalRam = preferencesRepository.isHighRamDevice.let { high ->
            if (high) 12L * 1024L * 1024L * 1024L else 6L * 1024L * 1024L * 1024L
        }
        configSynthesizer.synthesizeOpenCodeV2Config(
            interceptorPort = interceptorPort,
            proxyToken = proxyToken,
            activeProfile = profile,
            activeModelId = modelId,
            enableExperimentalLsp = enableExperimentalLsp,
            totalRamBytes = totalRam,
            guestConfigDir = guestConfigDir,
        )
    }

    suspend fun hasKeyStoredForProfile(profile: ApiProfile): Boolean {
        if (profile == ApiProfile.ZEN_FREE_TIER) return true
        val slot = vaultSlotForProfile(profile) ?: return false
        return slot in credentialsVault.listSlots()
    }

    /**
     * Exercises live connectivity through the SSRF-guarded / Zone-1 interceptor HTTP client.
     */
    suspend fun testConnectionThroughInterceptor(
        profile: ApiProfile,
        interceptorBaseUrl: String,
        proxyToken: String,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val providerSlug = when (profile) {
                ApiProfile.ZEN_FREE_TIER, ApiProfile.ZEN_PRO_BYOK -> "zen-openai"
                ApiProfile.ANTHROPIC_BYOK -> "anthropic"
                ApiProfile.OPENAI_BYOK -> "openai"
                ApiProfile.GEMINI_BYOK -> "gemini"
                ApiProfile.OPENROUTER_BYOK -> "openrouter"
                ApiProfile.CUSTOM_OPENAI_BYOK -> "custom"
            }
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
                .build()
            val req = Request.Builder()
                .url("${interceptorBaseUrl.trimEnd('/')}/v1/proxy/$providerSlug/models")
                .header("x-openvibe-proxy-token", proxyToken)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Test connection HTTP ${resp.code}")
                }
                resp.code
            }
        }
    }

    companion object {
        fun vaultSlotForProfile(profile: ApiProfile): String? = when (profile) {
            ApiProfile.ZEN_FREE_TIER -> null
            ApiProfile.ZEN_PRO_BYOK -> EncryptedCredentialsVault.SLOT_ZEN_PRO_KEY
            ApiProfile.ANTHROPIC_BYOK -> EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY
            ApiProfile.OPENAI_BYOK -> EncryptedCredentialsVault.SLOT_OPENAI_KEY
            ApiProfile.GEMINI_BYOK -> EncryptedCredentialsVault.SLOT_GEMINI_KEY
            ApiProfile.OPENROUTER_BYOK -> EncryptedCredentialsVault.SLOT_OPENROUTER_KEY
            ApiProfile.CUSTOM_OPENAI_BYOK -> EncryptedCredentialsVault.SLOT_CUSTOM_OPENAI_KEY
        }
    }
}

/**
 * SSRF-guarded API provider & model routing settings sheet (`§4.5.1`, `M21`):
 * - Uses `BasicSecureTextField` with `autoCorrectEnabled = false`, clearing its `TextFieldState`
 *   buffer immediately on Save, Cancel, or `DisposableEffect` dispose.
 * - Exposes zero raw secret strings in [ApiProviderRoutingUiModel].
 * - Conditionally renders `Experimental LSP (High-RAM > 8 GiB)` ONLY when `totalRamBytes > 8 GiB`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApiProviderSettingsSheet(
    uiState: ApiProviderRoutingUiModel,
    initialCustomUrl: String = "",
    initialAllowLanOptIn: Boolean = false,
    initialExperimentalLsp: Boolean = false,
    totalRamBytes: Long,
    customEndpointSsrfGuard: CustomEndpointSsrfGuard = CustomEndpointSsrfGuard(),
    hasStoredKeyProvider: (ApiProfile) -> Boolean = { it == uiState.activeProfile && uiState.hasStoredKeyInVault },
    onTestConnection: suspend (ApiProfile, String?) -> Result<Int>,
    onSave: suspend (
        profile: ApiProfile,
        modelId: String,
        newApiKeyOrNull: String?,
        customUrlOrNull: String?,
        allowLanOptIn: Boolean,
        enableExperimentalLsp: Boolean,
    ) -> Result<Unit>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val scope = rememberCoroutineScope()
    val apiKeyFieldState = rememberTextFieldState()

    var selectedProfile by remember(uiState.activeProfile) { mutableStateOf(uiState.activeProfile) }
    var modelIdInput by remember(uiState.activeModelId) { mutableStateOf(uiState.activeModelId) }
    var customUrlInput by remember(initialCustomUrl) { mutableStateOf(initialCustomUrl) }
    var allowLanOptIn by remember(initialAllowLanOptIn) { mutableStateOf(initialAllowLanOptIn) }
    var experimentalLsp by remember(initialExperimentalLsp) { mutableStateOf(initialExperimentalLsp) }
    var testStatus by remember(uiState.connectionTestStatus) { mutableStateOf(uiState.connectionTestStatus) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val supportsHighRamLsp = totalRamBytes > OpenVibePreferencesRepository.EIGHT_GIB_BYTES

    fun wipeSecretBuffer() {
        apiKeyFieldState.clearText()
    }

    DisposableEffect(Unit) {
        onDispose { wipeSecretBuffer() }
    }

    ModalBottomSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = {
            wipeSecretBuffer()
            onDismiss()
        },
        containerColor = colors.groupedCanvas,
        modifier = modifier.testTag("openvibe_api_provider_settings_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Model & API Provider Routing",
                style = OpenCodeTextStyles.title3.copy(fontWeight = FontWeight.SemiBold),
                color = colors.strongText,
            )

            // Provider Profile Radio Group (`>= 48.dp` rows)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.groupedCard,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    ApiProfile.entries.forEach { profile ->
                        val selectProfile = {
                            if (modelIdInput.isBlank() || modelIdInput == GuestConfigSynthesizer.defaultModelFor(selectedProfile)) {
                                modelIdInput = GuestConfigSynthesizer.defaultModelFor(profile)
                            }
                            selectedProfile = profile
                            validationError = null
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                .clickable(onClick = selectProfile)
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                                .testTag("openvibe_profile_option_${profile.name}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selectedProfile == profile,
                                onClick = selectProfile,
                            )
                            Column(modifier = Modifier.padding(start = 8.dp)) {
                                Text(
                                    text = profile.displayTitle(),
                                    style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                                    color = colors.strongText,
                                )
                                if (profile == ApiProfile.ZEN_FREE_TIER) {
                                    Text(
                                        text = "Uses public Zen free-tier key automatically",
                                        style = OpenCodeTextStyles.caption2,
                                        color = colors.secondaryText,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            LtrCodeSubtree {
                OutlinedTextField(
                    value = modelIdInput,
                    onValueChange = { modelIdInput = it },
                    singleLine = true,
                    label = { Text("Active Model ID", style = OpenCodeTextStyles.caption1) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("openvibe_model_id_input"),
                )
            }

            if (selectedProfile == ApiProfile.CUSTOM_OPENAI_BYOK) {
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = customUrlInput,
                        onValueChange = {
                            customUrlInput = it
                            validationError = null
                        },
                        singleLine = true,
                        label = { Text("Custom OpenAI HTTPS Endpoint", style = OpenCodeTextStyles.caption1) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("openvibe_custom_url_input"),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Allow LAN / Private IP Custom Endpoint",
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = allowLanOptIn,
                        onCheckedChange = { allowLanOptIn = it },
                        modifier = Modifier.testTag("openvibe_allow_lan_switch"),
                    )
                }
            }

            if (selectedProfile != ApiProfile.ZEN_FREE_TIER) {
                val hasKeyForSelected = hasStoredKeyProvider(selectedProfile)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (hasKeyForSelected) {
                            "API Key (Key stored in Zone-1 Keystore — enter new key to rotate)"
                        } else {
                            "API Key (Encrypted in Zone-1 Keystore)"
                        },
                        style = OpenCodeTextStyles.caption1,
                        color = colors.secondaryText,
                    )
                    LtrCodeSubtree {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = colors.groupedCard,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            BasicSecureTextField(
                                state = apiKeyFieldState,
                                textObfuscationMode = TextObfuscationMode.RevealLastTyped,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false,
                                ),
                                textStyle = TextStyle(
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    color = colors.strongText,
                                ),
                                cursorBrush = SolidColor(colors.accent),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                    .padding(horizontal = 12.dp, vertical = 12.dp)
                                    .testTag("openvibe_api_key_secure_input"),
                            )
                        }
                    }
                }
            }

            if (supportsHighRamLsp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_experimental_lsp_row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Experimental LSP (High-RAM > 8 GiB)",
                            style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                            color = colors.strongText,
                        )
                        Text(
                            text = "Enables background language server diagnostics on > 8 GiB devices",
                            style = OpenCodeTextStyles.caption2,
                            color = colors.secondaryText,
                        )
                    }
                    Switch(
                        checked = experimentalLsp,
                        onCheckedChange = { experimentalLsp = it },
                        modifier = Modifier.testTag("openvibe_experimental_lsp_switch"),
                    )
                }
            }

            if (!validationError.isNullOrBlank()) {
                Text(
                    text = validationError.orEmpty(),
                    style = OpenCodeTextStyles.caption1,
                    color = colors.destructive,
                    modifier = Modifier.testTag("openvibe_api_settings_error"),
                )
            }

            // Action bar: Test Connection + Save & Apply + Cancel
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = testStatus != ConnectionTestUiStatus.TESTING,
                    onClick = {
                        scope.launch {
                            if (selectedProfile == ApiProfile.CUSTOM_OPENAI_BYOK) {
                                val parsed = customUrlInput.trim().toHttpUrlOrNull()
                                val ssrfOk = if (parsed != null) {
                                    withContext(Dispatchers.IO) {
                                        customEndpointSsrfGuard.validateUrlAndResolvedIps(parsed, allowLanOptIn)
                                    }
                                } else {
                                    Result.failure(IllegalArgumentException("Invalid custom URL"))
                                }
                                if (ssrfOk.isFailure) {
                                    testStatus = ConnectionTestUiStatus.FAILED
                                    validationError = ssrfOk.exceptionOrNull()?.message
                                    return@launch
                                }
                            }
                            testStatus = ConnectionTestUiStatus.TESTING
                            val res = onTestConnection(
                                selectedProfile,
                                customUrlInput.trim().ifBlank { null },
                            )
                            testStatus = if (res.isSuccess) {
                                validationError = null
                                ConnectionTestUiStatus.SUCCEEDED
                            } else {
                                validationError = res.exceptionOrNull()?.message ?: "Connection test failed"
                                ConnectionTestUiStatus.FAILED
                            }
                        }
                    },
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_test_connection_btn"),
                ) {
                    val label = when (testStatus) {
                        ConnectionTestUiStatus.IDLE -> "Test Connection"
                        ConnectionTestUiStatus.TESTING -> "Testing..."
                        ConnectionTestUiStatus.SUCCEEDED -> "Connected"
                        ConnectionTestUiStatus.FAILED -> "Retry Test"
                    }
                    Text(label, style = OpenCodeTextStyles.caption1)
                }

                Button(
                    onClick = {
                        scope.launch {
                            if (selectedProfile == ApiProfile.CUSTOM_OPENAI_BYOK) {
                                val parsed = customUrlInput.trim().toHttpUrlOrNull()
                                val ssrfOk = if (parsed != null) {
                                    withContext(Dispatchers.IO) {
                                        customEndpointSsrfGuard.validateUrlAndResolvedIps(parsed, allowLanOptIn)
                                    }
                                } else {
                                    Result.failure(IllegalArgumentException("Enter a valid HTTPS URL"))
                                }
                                if (ssrfOk.isFailure) {
                                    validationError = ssrfOk.exceptionOrNull()?.message
                                    return@launch
                                }
                            }
                            val capturedKey = apiKeyFieldState.text.toString().ifBlank { null }
                            wipeSecretBuffer()
                            val res = onSave(
                                selectedProfile,
                                modelIdInput.trim(),
                                capturedKey,
                                customUrlInput.trim().ifBlank { null },
                                allowLanOptIn,
                                experimentalLsp && supportsHighRamLsp,
                            )
                            res.onSuccess {
                                validationError = null
                                onDismiss()
                            }.onFailure { err ->
                                validationError = err.message ?: "Failed saving API configuration"
                            }
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_save_api_profile_btn"),
                ) {
                    Text("Save & Apply", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold))
                }
            }

            TextButton(
                onClick = {
                    wipeSecretBuffer()
                    onDismiss()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                    .testTag("openvibe_api_settings_cancel_btn"),
            ) {
                Text("Cancel", style = OpenCodeTextStyles.subheadline)
            }
            Spacer(Modifier.heightIn(min = 12.dp))
        }
    }
}

private fun ApiProfile.displayTitle(): String = when (this) {
    ApiProfile.ZEN_FREE_TIER -> "Zen Free Tier (Default)"
    ApiProfile.ZEN_PRO_BYOK -> "Zen Pro (BYOK)"
    ApiProfile.ANTHROPIC_BYOK -> "Anthropic Claude (BYOK)"
    ApiProfile.OPENAI_BYOK -> "OpenAI (BYOK)"
    ApiProfile.GEMINI_BYOK -> "Google Gemini (BYOK)"
    ApiProfile.OPENROUTER_BYOK -> "OpenRouter (BYOK)"
    ApiProfile.CUSTOM_OPENAI_BYOK -> "Custom OpenAI-Compatible (HTTPS)"
}
