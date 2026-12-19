// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.app.BuildConfig
import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.openvibe.android.app.UpdaterCoordinator
import ai.openvibe.android.core.chambers.RemoteChamberProfile
import ai.openvibe.android.core.chambers.RemoteChamberStore
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.net.AllowedOrigin
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferences
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.preferences.ReleaseChannel
import ai.openvibe.android.credentials.GitHttpsCredentialRecord
import ai.openvibe.android.feature.settings.AutonomousUpdateBottomSheet
import ai.openvibe.android.network.proxy.CustomEndpointSsrfGuard
import ai.openvibe.android.web.ConnectionTestResult
import ai.openvibe.android.web.WebSessionAuthenticator
import android.system.Os
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    prefs: OpenVibePreferences,
    remoteChambers: List<RemoteChamberProfile>,
    savedGitCredentials: List<GitHttpsCredentialRecord> = emptyList(),
    apiKeyPresence: Map<ApiProfile, Boolean>,
    onBack: () -> Unit,
    onSetAutoOpen: (Boolean) -> Unit,
    onSetKeepScreenAwake: (Boolean) -> Unit,
    onSetSeccompCompat: (Boolean) -> Unit,
    onSetLockscreenRedacted: (Boolean) -> Unit,
    onSetExperimentalLsp: (Boolean) -> Unit,
    onSetEnableOtherProviders: (Boolean) -> Unit = {},
    onSetShowPaidZenModels: (Boolean) -> Unit = {},
    onUpdateProviderAndModel: suspend (ApiProfile, String, String?, Boolean) -> Unit,
    onSaveProviderSecret: suspend (ApiProfile, String) -> Unit,
    onSaveGitPat: suspend (String, String, String) -> Result<Unit>,
    onRemoveGitPat: (String) -> Unit = {},
    onUpsertRemoteChamber: suspend (
        id: String?,
        name: String,
        baseUrl: String,
        username: String,
        password: String?,
        clearPassword: Boolean,
        allowInsecureHttp: Boolean,
        defaultDirectory: String,
    ) -> Result<RemoteChamberProfile>,
    onDeleteRemoteChamber: (String) -> Unit,
    onConnectRemoteChamber: (RemoteChamberProfile) -> Unit,
    onRepairRuntime: () -> Unit,
    modifier: Modifier = Modifier,
    prefsLoaded: Boolean = true,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val colors = OpenCodeTheme.colors

    val kernelRelease = remember { runCatching { Os.uname().release }.getOrDefault("unknown") }

    var editingChamber by remember { mutableStateOf<RemoteChamberProfile?>(null) }
    var showAddRemoteDialog by remember { mutableStateOf(false) }
    var remoteDialogError by remember { mutableStateOf<String?>(null) }
    var showUpdateSheet by remember { mutableStateOf(false) }
    var pendingDeleteChamber by remember { mutableStateOf<RemoteChamberProfile?>(null) }
    var pendingDeleteGitCred by remember { mutableStateOf<GitHttpsCredentialRecord?>(null) }
    var pendingRemoveKeyProfile by remember { mutableStateOf<ApiProfile?>(null) }
    var showRepairConfirm by remember { mutableStateOf(false) }

    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    // Seed form fields once when preferences finish loading so background DataStore emits never
    // wipe in-progress edits while the user is typing.
    var formSeeded by remember { mutableStateOf(false) }
    var selectedProfile by remember { mutableStateOf(prefs.apiProfile) }
    var modelIdText by remember { mutableStateOf(prefs.activeModelId) }
    var customUrlText by remember { mutableStateOf(prefs.byokCustomBaseUrl.orEmpty()) }
    var allowLanCustomByok by remember { mutableStateOf(prefs.allowLanCustomByok) }
    var apiSecretInput by remember { mutableStateOf("") }
    var showApiSecret by remember { mutableStateOf(false) }

    LaunchedEffect(prefsLoaded) {
        if (prefsLoaded && !formSeeded) {
            selectedProfile = prefs.apiProfile
            modelIdText = prefs.activeModelId
            customUrlText = prefs.byokCustomBaseUrl.orEmpty()
            allowLanCustomByok = prefs.allowLanCustomByok
            formSeeded = true
        }
    }

    var gitHostInput by remember { mutableStateOf("github.com") }
    var gitUserInput by remember { mutableStateOf("x-access-token") }
    var gitPatInput by remember { mutableStateOf("") }
    var showGitPat by remember { mutableStateOf(false) }

    val customUrlInvalidMsg = stringResource(R.string.openvibe_settings_custom_url_invalid)
    val gitSavedMsg = stringResource(R.string.openvibe_settings_git_saved)
    val gitFailedMsg = stringResource(R.string.openvibe_settings_git_failed)
    val remoteInvalidMsg = stringResource(R.string.openvibe_settings_remote_invalid)
    val showPasswordDesc = stringResource(R.string.app_server_form_show_password_description)
    val hidePasswordDesc = stringResource(R.string.app_server_form_hide_password_description)

    val technicalTextStyle = LocalTextStyle.current.copy(
        fontFamily = OpenCodeFonts.jetbrainsMono,
        textDirection = TextDirection.Ltr,
    )

    fun showStatus(message: String, isError: Boolean) {
        statusMessage = message
        statusIsError = isError
    }

    BackHandler(onBack = onBack)

    Column(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp)
            .testTag("openvibe_settings_screen"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            modifier = Modifier.widthIn(max = 580.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.openvibe_settings_title),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.strongText,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.openvibe_action_done))
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                val bannerBg = when {
                    statusIsError && colors.isDark -> Color(0xFF3A1D1D)
                    statusIsError -> Color(0xFFFDF0F0)
                    colors.isDark -> Color(0xFF143524)
                    else -> Color(0xFFEAF7EF)
                }
                val bannerBorder = when {
                    statusIsError && colors.isDark -> Color(0xFF994040)
                    statusIsError -> Color(0xFFE09494)
                    colors.isDark -> Color(0xFF2B7A4B)
                    else -> Color(0xFF7BC899)
                }
                val bannerInk = when {
                    statusIsError -> colors.danger
                    colors.isDark -> Color(0xFF7DE0A4)
                    else -> Color(0xFF14532D)
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    shape = RoundedCornerShape(12.dp),
                    color = bannerBg,
                    border = BorderStroke(1.dp, bannerBorder),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = statusMessage.orEmpty(),
                            fontSize = 13.sp,
                            color = bannerInk,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { statusMessage = null },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.openvibe_action_ok), color = bannerInk)
                        }
                    }
                }
            }

            // Section 1: Remote Chambers
            SettingsCard(title = stringResource(R.string.openvibe_settings_remote_title)) {
                Text(
                    text = stringResource(R.string.openvibe_settings_remote_intro),
                    fontSize = 12.sp,
                    color = colors.secondaryText,
                )
                Button(
                    onClick = {
                        editingChamber = null
                        remoteDialogError = null
                        showAddRemoteDialog = true
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("openvibe_add_remote_chamber_btn"),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        stringResource(R.string.openvibe_settings_remote_add_btn),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                remoteChambers.forEach { chamber ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.canvas,
                        border = BorderStroke(1.dp, colors.border),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    chamber.name,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.strongText,
                                    modifier = Modifier.weight(1f),
                                )
                                TransportSecurityBadge(baseUrl = chamber.baseUrl)
                            }
                            LtrCodeSubtree {
                                Text(
                                    chamber.baseUrl,
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontSize = 12.sp,
                                    color = colors.secondaryText,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Button(
                                    onClick = { onConnectRemoteChamber(chamber) },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_open))
                                }
                                OutlinedButton(
                                    onClick = {
                                        editingChamber = chamber
                                        remoteDialogError = null
                                        showAddRemoteDialog = true
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_edit))
                                }
                                TextButton(
                                    onClick = { pendingDeleteChamber = chamber },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_delete), color = colors.danger)
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Local AI Providers & Keystore API Keys
            SettingsCard(title = stringResource(R.string.openvibe_settings_provider_title)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ApiProfile.entries.forEach { profile ->
                        FilterChip(
                            selected = selectedProfile == profile,
                            onClick = {
                                if (selectedProfile != profile) {
                                    selectedProfile = profile
                                    apiSecretInput = ""
                                    showApiSecret = false
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            label = { Text(labelForProfile(profile), maxLines = 1, softWrap = false) },
                        )
                    }
                }

                LtrCodeSubtree {
                    OutlinedTextField(
                        value = modelIdText,
                        onValueChange = { modelIdText = it },
                        label = { Text(stringResource(R.string.openvibe_settings_model_label)) },
                        supportingText = { Text(stringResource(R.string.openvibe_settings_model_helper)) },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (selectedProfile == ApiProfile.CUSTOM_OPENAI_BYOK) {
                    LtrCodeSubtree {
                        OutlinedTextField(
                            value = customUrlText,
                            onValueChange = { customUrlText = it },
                            label = { Text(stringResource(R.string.openvibe_settings_custom_url_label)) },
                            supportingText = { Text(stringResource(R.string.openvibe_settings_custom_url_helper)) },
                            singleLine = true,
                            textStyle = technicalTextStyle,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    SettingsSwitchRow(
                        title = stringResource(R.string.openvibe_settings_allow_lan_title),
                        subtitle = stringResource(R.string.openvibe_settings_allow_lan_subtitle),
                        checked = allowLanCustomByok,
                        onCheckedChange = { allowLanCustomByok = it },
                    )
                }

                if (selectedProfile != ApiProfile.ZEN_FREE_TIER) {
                    val hasStoredKey = apiKeyPresence[selectedProfile] == true
                    LtrCodeSubtree {
                        OutlinedTextField(
                            value = apiSecretInput,
                            onValueChange = { apiSecretInput = it },
                            label = { Text(stringResource(R.string.openvibe_settings_api_key_label)) },
                            supportingText = {
                                Text(
                                    stringResource(
                                        if (hasStoredKey) {
                                            R.string.openvibe_settings_api_key_saved_helper
                                        } else {
                                            R.string.openvibe_settings_api_key_empty_helper
                                        },
                                    ),
                                )
                            },
                            singleLine = true,
                            textStyle = technicalTextStyle,
                            visualTransformation = if (showApiSecret) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done,
                            ),
                            trailingIcon = {
                                IconButton(
                                    onClick = { showApiSecret = !showApiSecret },
                                    modifier = Modifier.size(48.dp),
                                ) {
                                    OpenCodeIcon(
                                        symbol = if (showApiSecret) SFSymbol.EyeSlash else SFSymbol.Eye,
                                        contentDescription = if (showApiSecret) hidePasswordDesc else showPasswordDesc,
                                        size = 20.dp,
                                        tint = colors.secondaryText,
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (hasStoredKey) {
                        TextButton(
                            onClick = { pendingRemoveKeyProfile = selectedProfile },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                stringResource(R.string.openvibe_settings_remove_key_btn),
                                color = colors.danger,
                            )
                        }
                    }
                }

                val savedProviderLabel = labelForProfile(selectedProfile)
                val providerSavedFmt = stringResource(R.string.openvibe_settings_provider_saved, savedProviderLabel)
                Button(
                    onClick = {
                        val trimmedUrl = customUrlText.trim()
                        scope.launch {
                            runCatching {
                                val normalizedCustomUrl = if (selectedProfile == ApiProfile.CUSTOM_OPENAI_BYOK && trimmedUrl.isNotEmpty()) {
                                    val candidate = RemoteChamberStore.normalizeAndValidateUrl(
                                        rawUrl = trimmedUrl,
                                        allowInsecureHttp = allowLanCustomByok,
                                    ).getOrThrow()
                                    val httpUrl = candidate.toHttpUrlOrNull()
                                        ?: throw IllegalArgumentException(customUrlInvalidMsg)
                                    withContext(Dispatchers.IO) {
                                        CustomEndpointSsrfGuard()
                                            .validateUrlAndResolvedIps(httpUrl, allowLanOptIn = allowLanCustomByok)
                                            .getOrThrow()
                                    }
                                    candidate
                                } else {
                                    null
                                }
                                if (selectedProfile != ApiProfile.ZEN_FREE_TIER && apiSecretInput.isNotBlank()) {
                                    onSaveProviderSecret(selectedProfile, apiSecretInput)
                                    apiSecretInput = ""
                                }
                                onUpdateProviderAndModel(
                                    selectedProfile,
                                    modelIdText,
                                    normalizedCustomUrl,
                                    selectedProfile == ApiProfile.CUSTOM_OPENAI_BYOK && allowLanCustomByok,
                                )
                            }.onSuccess {
                                showStatus(providerSavedFmt, isError = false)
                            }.onFailure { err ->
                                showStatus(err.message ?: customUrlInvalidMsg, isError = true)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        stringResource(R.string.openvibe_settings_save_provider_btn),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                SettingsSwitchRow(
                    title = stringResource(R.string.openvibe_settings_enable_other_providers_title),
                    subtitle = stringResource(R.string.openvibe_settings_enable_other_providers_subtitle),
                    checked = prefs.enableOtherProviders,
                    onCheckedChange = onSetEnableOtherProviders,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.openvibe_settings_show_paid_zen_title),
                    subtitle = stringResource(R.string.openvibe_settings_show_paid_zen_subtitle),
                    checked = prefs.showPaidZenModels,
                    onCheckedChange = onSetShowPaidZenModels,
                )
            }

            // Section 3: Git Personal Access Token (PAT)
            SettingsCard(title = stringResource(R.string.openvibe_settings_git_title)) {
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = gitHostInput,
                        onValueChange = { gitHostInput = it },
                        label = { Text(stringResource(R.string.openvibe_settings_git_host_label)) },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = gitUserInput,
                        onValueChange = { gitUserInput = it },
                        label = { Text(stringResource(R.string.openvibe_settings_git_user_label)) },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = gitPatInput,
                        onValueChange = { gitPatInput = it },
                        label = { Text(stringResource(R.string.openvibe_settings_git_pat_label)) },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        visualTransformation = if (showGitPat) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        trailingIcon = {
                            IconButton(
                                onClick = { showGitPat = !showGitPat },
                                modifier = Modifier.size(48.dp),
                            ) {
                                OpenCodeIcon(
                                    symbol = if (showGitPat) SFSymbol.EyeSlash else SFSymbol.Eye,
                                    contentDescription = if (showGitPat) hidePasswordDesc else showPasswordDesc,
                                    size = 20.dp,
                                    tint = colors.secondaryText,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            onSaveGitPat(gitHostInput, gitUserInput, gitPatInput)
                                .onSuccess {
                                    gitPatInput = ""
                                    showStatus(gitSavedMsg, isError = false)
                                }
                                .onFailure { err ->
                                    showStatus(err.message ?: gitFailedMsg, isError = true)
                                }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.openvibe_settings_git_save_btn))
                }

                if (savedGitCredentials.isNotEmpty()) {
                    savedGitCredentials.forEach { cred ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = colors.canvas,
                            border = BorderStroke(1.dp, colors.border),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = cred.label,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.strongText,
                                    )
                                    LtrCodeSubtree {
                                        Text(
                                            text = "${cred.username} @ ${cred.allowedHosts.joinToString(", ")}",
                                            fontFamily = OpenCodeFonts.jetbrainsMono,
                                            fontSize = 11.sp,
                                            color = colors.secondaryText,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { pendingDeleteGitCred = cred },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_remove), color = colors.danger)
                                }
                            }
                        }
                    }
                }
            }

            // Section 4: App & Runtime Behavior
            SettingsCard(title = stringResource(R.string.openvibe_settings_behavior_title)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.openvibe_settings_auto_open_title),
                    subtitle = stringResource(R.string.openvibe_settings_auto_open_subtitle),
                    checked = prefs.autoOpenOpenChamber,
                    onCheckedChange = onSetAutoOpen,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.openvibe_settings_keep_awake_title),
                    subtitle = stringResource(R.string.openvibe_settings_keep_awake_subtitle),
                    checked = prefs.keepScreenAwake,
                    onCheckedChange = onSetKeepScreenAwake,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.openvibe_settings_seccomp_title),
                    subtitle = stringResource(R.string.openvibe_settings_seccomp_subtitle),
                    checked = prefs.prootDisableSeccompCompat,
                    onCheckedChange = onSetSeccompCompat,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.openvibe_settings_redact_title),
                    subtitle = stringResource(R.string.openvibe_settings_redact_subtitle),
                    checked = prefs.lockscreenRedactedNotifications,
                    onCheckedChange = onSetLockscreenRedacted,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.openvibe_settings_lsp_title),
                    subtitle = stringResource(R.string.openvibe_settings_lsp_subtitle),
                    checked = prefs.enableExperimentalLspHighRam,
                    onCheckedChange = onSetExperimentalLsp,
                )
            }

            // Section 5: Updates & Maintenance
            SettingsCard(title = stringResource(R.string.openvibe_settings_updates_title)) {
                LtrCodeSubtree {
                    Text(
                        text = stringResource(
                            R.string.openvibe_settings_version_kernel,
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE,
                            kernelRelease,
                        ),
                        fontFamily = OpenCodeFonts.jetbrainsMono,
                        fontSize = 12.sp,
                        color = colors.secondaryText,
                    )
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { showUpdateSheet = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.openvibe_settings_check_updates_btn),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                    OutlinedButton(
                        onClick = { showRepairConfirm = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.openvibe_settings_repair_btn),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    if (showAddRemoteDialog) {
        RemoteChamberEditorDialog(
            initial = editingChamber,
            errorMessage = remoteDialogError,
            onDismiss = {
                remoteDialogError = null
                showAddRemoteDialog = false
            },
            onSave = { name, baseUrl, username, pw, clearPw, allowHttp, defaultDir ->
                scope.launch {
                    remoteDialogError = null
                    onUpsertRemoteChamber(
                        editingChamber?.id,
                        name,
                        baseUrl,
                        username,
                        pw,
                        clearPw,
                        allowHttp,
                        defaultDir,
                    ).onSuccess { saved ->
                        remoteDialogError = null
                        showAddRemoteDialog = false
                        showStatus(resources.getString(R.string.openvibe_settings_remote_saved, saved.name), isError = false)
                    }.onFailure { err ->
                        remoteDialogError = err.message ?: remoteInvalidMsg
                    }
                }
            },
        )
    }

    pendingDeleteChamber?.let { chamber ->
        OpenCodeAlertDialog(
            onDismissRequest = { pendingDeleteChamber = null },
            title = { Text(stringResource(R.string.openvibe_settings_remote_delete_title)) },
            text = { Text(stringResource(R.string.openvibe_settings_remote_delete_message, chamber.name)) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteChamber = null
                        onDeleteRemoteChamber(chamber.id)
                    },
                ) {
                    Text(stringResource(R.string.openvibe_action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteChamber = null }) {
                    Text(stringResource(R.string.openvibe_action_cancel))
                }
            },
        )
    }

    pendingDeleteGitCred?.let { cred ->
        OpenCodeAlertDialog(
            onDismissRequest = { pendingDeleteGitCred = null },
            title = { Text(stringResource(R.string.openvibe_settings_git_delete_title)) },
            text = { Text(stringResource(R.string.openvibe_settings_git_delete_message, cred.label)) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteGitCred = null
                        onRemoveGitPat(cred.credId)
                    },
                ) {
                    Text(stringResource(R.string.openvibe_action_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteGitCred = null }) {
                    Text(stringResource(R.string.openvibe_action_cancel))
                }
            },
        )
    }

    pendingRemoveKeyProfile?.let { profile ->
        val label = labelForProfile(profile)
        val removedMsg = stringResource(R.string.openvibe_settings_key_removed, label)
        OpenCodeAlertDialog(
            onDismissRequest = { pendingRemoveKeyProfile = null },
            title = { Text(stringResource(R.string.openvibe_settings_remove_key_title)) },
            text = { Text(stringResource(R.string.openvibe_settings_remove_key_message, label)) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRemoveKeyProfile = null
                        scope.launch {
                            onSaveProviderSecret(profile, "")
                            showStatus(removedMsg, isError = false)
                        }
                    },
                ) {
                    Text(stringResource(R.string.openvibe_action_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoveKeyProfile = null }) {
                    Text(stringResource(R.string.openvibe_action_cancel))
                }
            },
        )
    }

    if (showRepairConfirm) {
        OpenCodeAlertDialog(
            onDismissRequest = { showRepairConfirm = false },
            title = { Text(stringResource(R.string.openvibe_repair_confirm_title)) },
            text = { Text(stringResource(R.string.openvibe_repair_confirm_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        showRepairConfirm = false
                        onRepairRuntime()
                    },
                ) {
                    Text(stringResource(R.string.openvibe_repair_confirm_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRepairConfirm = false }) {
                    Text(stringResource(R.string.openvibe_action_cancel))
                }
            },
        )
    }

    if (showUpdateSheet) {
        OpenVibeUpdateSheetHost(
            prefs = prefs,
            onSetChannel = { ch ->
                scope.launch {
                    dependency(OpenVibePreferencesRepository).setUpdaterReleaseChannel(ch)
                }
            },
            onRequestInstallPermission = { coordinator ->
                coordinator.requestInstallPermission()
            },
            onDismiss = { showUpdateSheet = false },
        )
    }
}

@Composable
private fun TransportSecurityBadge(baseUrl: String) {
    val colors = OpenCodeTheme.colors
    val origin = remember(baseUrl) { AllowedOrigin.parse(baseUrl) }
    val isHttps = origin?.scheme == "https"
    val isLoopback = origin != null && AllowedOrigin.isLoopbackHost(origin.normalizedHost)
    val labelRes = when {
        isHttps -> R.string.openvibe_settings_badge_https
        isLoopback -> R.string.openvibe_settings_badge_loopback
        else -> R.string.openvibe_settings_badge_http_blocked
    }
    val icon = when {
        isHttps -> SFSymbol.LockFill
        isLoopback -> SFSymbol.LockOpenFill
        else -> SFSymbol.LockSlash
    }
    val bg = when {
        isHttps && colors.isDark -> Color(0xFF143524)
        isHttps -> Color(0xFFEAF7EF)
        isLoopback && colors.isDark -> Color(0xFF2E2311)
        isLoopback -> Color(0xFFFEF7E6)
        colors.isDark -> Color(0xFF3A1D1D)
        else -> Color(0xFFFDF0F0)
    }
    val ink = when {
        isHttps && colors.isDark -> Color(0xFF7DE0A4)
        isHttps -> Color(0xFF14532D)
        isLoopback && colors.isDark -> Color(0xFFF6D38D)
        isLoopback -> Color(0xFF6B4C0E)
        else -> colors.danger
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = BorderStroke(1.dp, ink.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OpenCodeIcon(symbol = icon, contentDescription = null, size = 12.dp, tint = ink)
            Text(
                text = stringResource(labelRes),
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = ink,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.groupedCard,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.strongText,
                modifier = Modifier.semantics { heading() },
            )
            content()
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = colors.strongText)
            Text(subtitle, fontSize = 12.sp, color = colors.secondaryText)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun RemoteChamberEditorDialog(
    initial: RemoteChamberProfile?,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        baseUrl: String,
        username: String,
        password: String?,
        clearPassword: Boolean,
        allowInsecureHttp: Boolean,
        defaultDirectory: String,
    ) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val scope = rememberCoroutineScope()
    val showPasswordDesc = stringResource(R.string.app_server_form_show_password_description)
    val hidePasswordDesc = stringResource(R.string.app_server_form_hide_password_description)
    val technicalTextStyle = LocalTextStyle.current.copy(
        fontFamily = OpenCodeFonts.jetbrainsMono,
        textDirection = TextDirection.Ltr,
    )

    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var baseUrl by remember { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var username by remember { mutableStateOf(initial?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var clearPassword by remember { mutableStateOf(false) }
    var allowInsecureHttp by remember { mutableStateOf(initial?.allowInsecureHttp ?: false) }
    var defaultDir by remember { mutableStateOf(initial?.defaultDirectory.orEmpty()) }

    var isTesting by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ConnectionTestResult?>(null) }
    var testJob by remember { mutableStateOf<Job?>(null) }

    fun cancelActiveTest() {
        testJob?.cancel()
        testJob = null
        isTesting = false
        testResult = null
    }

    DisposableEffect(Unit) {
        onDispose { testJob?.cancel() }
    }

    OpenCodeAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initial == null) R.string.openvibe_dialog_remote_add_title else R.string.openvibe_dialog_remote_edit_title,
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.openvibe_dialog_remote_name_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = {
                            baseUrl = it
                            cancelActiveTest()
                        },
                        label = { Text(stringResource(R.string.openvibe_dialog_remote_url_label)) },
                        supportingText = { Text(stringResource(R.string.openvibe_dialog_remote_url_helper)) },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = defaultDir,
                        onValueChange = { defaultDir = it },
                        label = { Text(stringResource(R.string.openvibe_dialog_remote_dir_label)) },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text(stringResource(R.string.openvibe_dialog_remote_user_label)) },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                LtrCodeSubtree {
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            if (it.isNotEmpty()) clearPassword = false
                            cancelActiveTest()
                        },
                        label = { Text(stringResource(R.string.openvibe_dialog_remote_pw_label)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    if (initial?.hasPassword == true) {
                                        R.string.openvibe_dialog_remote_pw_saved_helper
                                    } else {
                                        R.string.openvibe_dialog_remote_pw_optional_helper
                                    },
                                ),
                            )
                        },
                        singleLine = true,
                        textStyle = technicalTextStyle,
                        visualTransformation = if (showPassword) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        trailingIcon = {
                            IconButton(
                                onClick = { showPassword = !showPassword },
                                modifier = Modifier.size(48.dp),
                            ) {
                                OpenCodeIcon(
                                    symbol = if (showPassword) SFSymbol.EyeSlash else SFSymbol.Eye,
                                    contentDescription = if (showPassword) hidePasswordDesc else showPasswordDesc,
                                    size = 20.dp,
                                    tint = colors.secondaryText,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (initial?.hasPassword == true) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = clearPassword,
                                role = Role.Checkbox,
                                onValueChange = { clearPassword = it },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = clearPassword, onCheckedChange = null)
                        Text(
                            stringResource(R.string.openvibe_dialog_remote_clear_pw),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = allowInsecureHttp,
                            role = Role.Checkbox,
                            onValueChange = {
                                allowInsecureHttp = it
                                cancelActiveTest()
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = allowInsecureHttp, onCheckedChange = null)
                    Text(
                        stringResource(R.string.openvibe_dialog_remote_http_checkbox),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.openvibe_dialog_remote_http_note),
                    fontSize = 11.sp,
                    color = colors.secondaryText,
                )

                OutlinedButton(
                    onClick = {
                        if (isTesting) return@OutlinedButton
                        val normalized = RemoteChamberStore.normalizeAndValidateUrl(
                            rawUrl = baseUrl,
                            allowInsecureHttp = allowInsecureHttp,
                        )
                        val candidateUrl = normalized.getOrElse { err ->
                            testResult = ConnectionTestResult(
                                ok = false,
                                latencyMs = 0L,
                                message = err.message ?: "Invalid URL",
                            )
                            return@OutlinedButton
                        }
                        testJob?.cancel()
                        isTesting = true
                        testResult = null
                        testJob = scope.launch {
                            try {
                                val res = WebSessionAuthenticator.testConnection(
                                    baseUrl = candidateUrl,
                                    password = password.takeIf { it.isNotEmpty() },
                                    username = username,
                                    allowInsecureHttp = allowInsecureHttp,
                                )
                                testResult = res
                            } finally {
                                isTesting = false
                            }
                        }
                    },
                    enabled = !isTesting && baseUrl.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    if (isTesting) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(8.dp))
                        Text(stringResource(R.string.openvibe_dialog_remote_testing))
                    } else {
                        Text(stringResource(R.string.openvibe_dialog_remote_test_btn))
                    }
                }

                testResult?.let { res ->
                    val okInk = if (colors.isDark) Color(0xFF7DE0A4) else Color(0xFF14532D)
                    val okBg = if (colors.isDark) Color(0xFF143524) else Color(0xFFEAF7EF)
                    val errBg = if (colors.isDark) Color(0xFF3A1D1D) else Color(0xFFFDF0F0)
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (res.ok) okBg else errBg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(
                            text = res.message,
                            fontSize = 12.sp,
                            color = if (res.ok) okInk else colors.danger,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage,
                        fontSize = 12.sp,
                        color = colors.danger,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        name,
                        baseUrl,
                        username,
                        password.takeIf { it.isNotEmpty() },
                        clearPassword,
                        allowInsecureHttp,
                        defaultDir,
                    )
                },
            ) {
                Text(stringResource(R.string.openvibe_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.openvibe_action_cancel)) }
        },
    )
}

@Composable
private fun OpenVibeUpdateSheetHost(
    prefs: OpenVibePreferences,
    onSetChannel: (ReleaseChannel) -> Unit,
    onRequestInstallPermission: (UpdaterCoordinator) -> Unit,
    onDismiss: () -> Unit,
) {
    val updaterCoordinator = remember { dependency(UpdaterCoordinator) }
    val updateEntity by remember(updaterCoordinator) {
        updaterCoordinator.observeUpdateEntity()
    }.collectAsState(initial = AutonomousUpdateStateEntity())
    val uiState by updaterCoordinator.uiState.collectAsState()
    val entity = updateEntity ?: AutonomousUpdateStateEntity()

    AutonomousUpdateBottomSheet(
        updaterState = entity.updateStatus,
        selectedChannel = prefs.updaterReleaseChannel,
        manifest = uiState.verifiedManifest?.manifest,
        downloadProgressPercent = uiState.downloadProgressPercent,
        errorMessage = uiState.errorMessage,
        canInstallPackages = updaterCoordinator.canRequestPackageInstalls(),
        onSelectChannel = { ch ->
            updaterCoordinator.clearVerifiedManifest()
            onSetChannel(ch)
        },
        onCheckForUpdates = { updaterCoordinator.checkForUpdates(prefs.updaterReleaseChannel) },
        onDownloadAndInstall = { updaterCoordinator.downloadAndInstall() },
        onRequestInstallPermission = { onRequestInstallPermission(updaterCoordinator) },
        onDismiss = onDismiss,
    )
}

@Composable
private fun labelForProfile(profile: ApiProfile): String = when (profile) {
    ApiProfile.ZEN_FREE_TIER -> stringResource(R.string.openvibe_settings_profile_zen_free)
    ApiProfile.ZEN_PRO_BYOK -> stringResource(R.string.openvibe_settings_profile_zen_pro)
    ApiProfile.ANTHROPIC_BYOK -> stringResource(R.string.openvibe_settings_profile_anthropic)
    ApiProfile.OPENAI_BYOK -> stringResource(R.string.openvibe_settings_profile_openai)
    ApiProfile.GEMINI_BYOK -> stringResource(R.string.openvibe_settings_profile_gemini)
    ApiProfile.OPENROUTER_BYOK -> stringResource(R.string.openvibe_settings_profile_openrouter)
    ApiProfile.CUSTOM_OPENAI_BYOK -> stringResource(R.string.openvibe_settings_profile_custom)
}
