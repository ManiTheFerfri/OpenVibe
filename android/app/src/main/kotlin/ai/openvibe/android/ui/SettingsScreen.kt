// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.app.BuildConfig
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.chambers.RemoteChamberProfile
import ai.openvibe.android.credentials.GitHttpsCredentialRecord
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferences
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.feature.settings.AutonomousUpdateBottomSheet
import ai.openvibe.android.updater.InstallPermissionCoordinator
import ai.openvibe.android.updater.PackageInstallerSessionExecutor
import ai.openvibe.android.updater.PreUpdateEngineQuiescer
import ai.openvibe.android.updater.ResumableApkDownloader
import ai.openvibe.android.updater.UpdateManifestPoller
import ai.openvibe.android.updater.UpdateSignatureVerifier
import ai.openvibe.android.updater.UpdaterRuntimeConfig
import ai.openvibe.android.updater.VerifiedUpdateManifest
import android.content.Context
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.io.File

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
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = OpenCodeTheme.colors

    var editingChamber by remember { mutableStateOf<RemoteChamberProfile?>(null) }
    var showAddRemoteDialog by remember { mutableStateOf(false) }
    var remoteDialogError by remember { mutableStateOf<String?>(null) }
    var showUpdateSheet by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var selectedProfile by remember(prefs.apiProfile) { mutableStateOf(prefs.apiProfile) }
    var modelIdText by remember(prefs.activeModelId) { mutableStateOf(prefs.activeModelId) }
    var customUrlText by remember(prefs.byokCustomBaseUrl) { mutableStateOf(prefs.byokCustomBaseUrl.orEmpty()) }
    var apiSecretInput by remember { mutableStateOf("") }

    var gitHostInput by remember { mutableStateOf("github.com") }
    var gitUserInput by remember { mutableStateOf("x-access-token") }
    var gitPatInput by remember { mutableStateOf("") }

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
                    text = "Settings",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.strongText,
                )
                OutlinedButton(onClick = onBack, shape = RoundedCornerShape(12.dp)) {
                    Text("Done")
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                val bannerBg = if (colors.isDark) Color(0xFF143524) else Color(0xFFEAF7EF)
                val bannerBorder = if (colors.isDark) Color(0xFF2B7A4B) else Color(0xFF7BC899)
                val bannerInk = if (colors.isDark) Color(0xFF7DE0A4) else Color(0xFF14532D)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = bannerBg,
                    border = BorderStroke(1.dp, bannerBorder),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(statusMessage.orEmpty(), fontSize = 13.sp, color = bannerInk, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusMessage = null }) { Text("OK", color = bannerInk) }
                    }
                }
            }

            // Section 1: Remote Chambers
            SettingsCard(title = "Remote Chambers") {
                Text(
                    text = "Connect to remote OpenChamber instances over HTTPS, Tailscale, Cloudflare Tunnel, or SSH loopback forwarding (http://127.0.0.1:<port>). Credentials are encrypted with Android Keystore.",
                    fontSize = 12.sp,
                    color = colors.secondaryText,
                )
                Button(
                    onClick = {
                        editingChamber = null
                        remoteDialogError = null
                        showAddRemoteDialog = true
                    },
                    modifier = Modifier.fillMaxWidth().testTag("openvibe_add_remote_chamber_btn"),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Add Remote Chamber", maxLines = 1, softWrap = false)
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
                            Text(chamber.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.strongText)
                            LtrCodeSubtree {
                                Text(
                                    chamber.baseUrl,
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontSize = 12.sp,
                                    color = colors.secondaryText,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onConnectRemoteChamber(chamber) },
                                    shape = RoundedCornerShape(10.dp),
                                ) { Text("Open") }
                                OutlinedButton(
                                    onClick = {
                                        editingChamber = chamber
                                        remoteDialogError = null
                                        showAddRemoteDialog = true
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                ) { Text("Edit") }
                                TextButton(onClick = { onDeleteRemoteChamber(chamber.id) }) {
                                    Text("Delete", color = colors.danger)
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Local AI Providers & Keystore API Keys
            SettingsCard(title = "Local AI Provider & Model") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ApiProfile.entries.forEach { profile ->
                        FilterChip(
                            selected = selectedProfile == profile,
                            onClick = { selectedProfile = profile },
                            label = { Text(labelForProfile(profile), maxLines = 1, softWrap = false) },
                        )
                    }
                }

                OutlinedTextField(
                    value = modelIdText,
                    onValueChange = { modelIdText = it },
                    label = { Text("Active Model ID (leave blank for default)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (selectedProfile == ApiProfile.CUSTOM_OPENAI_BYOK) {
                    OutlinedTextField(
                        value = customUrlText,
                        onValueChange = { customUrlText = it },
                        label = { Text("Custom OpenAI-Compatible Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (selectedProfile != ApiProfile.ZEN_FREE_TIER) {
                    val hasStoredKey = apiKeyPresence[selectedProfile] == true
                    OutlinedTextField(
                        value = apiSecretInput,
                        onValueChange = { apiSecretInput = it },
                        label = {
                            Text(if (hasStoredKey) "API Key (saved in Keystore — enter to replace)" else "API Key")
                        },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Button(
                    onClick = {
                        scope.launch {
                            if (selectedProfile != ApiProfile.ZEN_FREE_TIER && apiSecretInput.isNotBlank()) {
                                onSaveProviderSecret(selectedProfile, apiSecretInput)
                                apiSecretInput = ""
                            }
                            onUpdateProviderAndModel(
                                selectedProfile,
                                modelIdText,
                                customUrlText.takeIf { it.isNotBlank() },
                                false,
                            )
                            statusMessage = "Saved provider settings (${labelForProfile(selectedProfile)})."
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Save Provider & Reload Local Engine")
                }
            }

            // Section 3: Git Personal Access Token (PAT)
            SettingsCard(title = "Git HTTPS Credential Vault") {
                OutlinedTextField(
                    value = gitHostInput,
                    onValueChange = { gitHostInput = it },
                    label = { Text("Git Host") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = gitUserInput,
                    onValueChange = { gitUserInput = it },
                    label = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = gitPatInput,
                    onValueChange = { gitPatInput = it },
                    label = { Text("Personal Access Token (PAT)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            onSaveGitPat(gitHostInput, gitUserInput, gitPatInput)
                                .onSuccess {
                                    gitPatInput = ""
                                    statusMessage = "Saved Git PAT securely in Keystore."
                                }
                                .onFailure { err ->
                                    statusMessage = err.message ?: "Failed to save Git PAT"
                                }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Save Git PAT to Keystore")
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
                                TextButton(onClick = { onRemoveGitPat(cred.credId) }) {
                                    Text("Remove", color = colors.danger)
                                }
                            }
                        }
                    }
                }
            }

            // Section 4: App & Runtime Behavior
            SettingsCard(title = "App & Runtime Behavior") {
                SettingsSwitchRow(
                    title = "Auto-open OpenChamber on launch",
                    subtitle = "Jump straight into OpenChamber Web UI once the local engine is healthy",
                    checked = prefs.autoOpenOpenChamber,
                    onCheckedChange = onSetAutoOpen,
                )
                SettingsSwitchRow(
                    title = "Keep screen awake in workspace",
                    subtitle = "Prevent device sleep while viewing active OpenChamber sessions",
                    checked = prefs.keepScreenAwake,
                    onCheckedChange = onSetKeepScreenAwake,
                )
                SettingsSwitchRow(
                    title = "PRoot seccomp compatibility mode",
                    subtitle = "Force PROOT_NO_SECCOMP=1 (recommended on older 4.x / strict OEM kernels)",
                    checked = prefs.prootDisableSeccompCompat,
                    onCheckedChange = onSetSeccompCompat,
                )
                SettingsSwitchRow(
                    title = "Redact lockscreen notifications",
                    subtitle = "Hide detailed agent action lines on locked device screens",
                    checked = prefs.lockscreenRedactedNotifications,
                    onCheckedChange = onSetLockscreenRedacted,
                )
                SettingsSwitchRow(
                    title = "Enable experimental LSP (> 8 GB RAM)",
                    subtitle = "Allows OpenCode language servers on high-memory devices",
                    checked = prefs.enableExperimentalLspHighRam,
                    onCheckedChange = onSetExperimentalLsp,
                )
            }

            // Section 5: Updates & Maintenance
            SettingsCard(title = "Updates & Maintenance") {
                LtrCodeSubtree {
                    Text(
                        text = "OpenVibe v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) • Kernel ${runCatching { Os.uname().release }.getOrDefault("unknown")}",
                        fontFamily = OpenCodeFonts.jetbrainsMono,
                        fontSize = 12.sp,
                        color = colors.secondaryText,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { showUpdateSheet = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = "Check Updates",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                    OutlinedButton(
                        onClick = onRepairRuntime,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = "Repair Runtime",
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
                    ).onSuccess {
                        remoteDialogError = null
                        showAddRemoteDialog = false
                        statusMessage = "Saved remote chamber '${it.name}'."
                    }.onFailure { err ->
                        remoteDialogError = err.message ?: "Invalid remote server configuration"
                    }
                }
            },
        )
    }

    if (showUpdateSheet) {
        OpenVibeUpdateSheetHost(
            context = context,
            prefs = prefs,
            onSetChannel = { ch ->
                scope.launch { dependency(ai.openvibe.android.core.preferences.OpenVibePreferencesRepository).setUpdaterReleaseChannel(ch) }
            },
            onDismiss = { showUpdateSheet = false },
        )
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
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = colors.strongText)
            Text(subtitle, fontSize = 12.sp, color = colors.secondaryText)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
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
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var baseUrl by remember { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var username by remember { mutableStateOf(initial?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var clearPassword by remember { mutableStateOf(false) }
    var allowInsecureHttp by remember { mutableStateOf(initial?.allowInsecureHttp ?: false) }
    var defaultDir by remember { mutableStateOf(initial?.defaultDirectory.orEmpty()) }

    OpenCodeAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add Remote Chamber" else "Edit Remote Chamber") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Display Name") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Server URL (e.g. https://workstation.ts.net)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = defaultDir,
                    onValueChange = { defaultDir = it },
                    label = { Text("Default Directory (optional)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username (optional)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (it.isNotEmpty()) clearPassword = false
                    },
                    label = {
                        Text(if (initial?.hasPassword == true) "UI Password (saved — enter to replace)" else "UI Password (optional)")
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (initial?.hasPassword == true) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = clearPassword, onCheckedChange = { clearPassword = it })
                        Text("Remove stored password", fontSize = 12.sp)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = allowInsecureHttp, onCheckedChange = { allowInsecureHttp = it })
                    Text("Allow plain HTTP (loopback/SSH forward)", fontSize = 12.sp)
                }
                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage,
                        fontSize = 12.sp,
                        color = OpenCodeTheme.colors.danger,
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
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun OpenVibeUpdateSheetHost(
    context: Context,
    prefs: OpenVibePreferences,
    onSetChannel: (ai.openvibe.android.core.preferences.ReleaseChannel) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val db = remember { dependency(OpenVibeCoreDatabase) }
    val clock = remember { dependency(MonotonicClock) }
    val runtimeConfig = remember { dependency(UpdaterRuntimeConfig) }
    val updateDao = remember(db) { db.autonomousUpdateStateDao() }
    val updateEntity by updateDao.observe().collectAsState(initial = AutonomousUpdateStateEntity())

    val verifier = remember(runtimeConfig) {
        UpdateSignatureVerifier(
            pinnedPublicKeyB64 = runtimeConfig.pinnedPublicKeyB64,
            repoSlug = runtimeConfig.repoSlug,
        )
    }
    val poller = remember(verifier, updateDao, clock, runtimeConfig) {
        UpdateManifestPoller(
            verifier = verifier,
            updateStateDao = updateDao,
            clock = clock,
            repoSlug = runtimeConfig.repoSlug,
            installedVersionCodeProvider = { runtimeConfig.installedVersionCode },
            installedRootfsSchemaVersionProvider = { runtimeConfig.installedRootfsSchemaVersion },
        )
    }
    val permissionCoordinator = remember(context, updateDao, clock) {
        InstallPermissionCoordinator(context = context, updateStateDao = updateDao, clock = clock)
    }
    val appFilesRoot = remember(context) { File(context.filesDir, "openvibe") }
    val downloader = remember(appFilesRoot, verifier, updateDao) {
        ResumableApkDownloader(
            stagingDir = File(appFilesRoot, "updates"),
            verifier = verifier,
            updateStateDao = updateDao,
        )
    }
    val installer = remember(context, verifier, appFilesRoot, db, updateDao, clock) {
        PackageInstallerSessionExecutor(
            context = context,
            verifier = verifier,
            quiescer = PreUpdateEngineQuiescer(
                filesDir = appFilesRoot,
                coreDatabase = db,
                updateStateDao = updateDao,
                clock = clock,
            ),
            updateStateDao = updateDao,
        )
    }

    var verifiedManifest by remember { mutableStateOf<VerifiedUpdateManifest?>(null) }
    var progressPercent by remember { mutableStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val entity = updateEntity ?: AutonomousUpdateStateEntity()

    AutonomousUpdateBottomSheet(
        updaterState = entity.updateStatus,
        selectedChannel = prefs.updaterReleaseChannel,
        manifest = verifiedManifest?.manifest,
        downloadProgressPercent = progressPercent,
        errorMessage = errorMessage,
        canInstallPackages = permissionCoordinator.canRequestPackageInstalls(),
        onSelectChannel = onSetChannel,
        onCheckForUpdates = {
            scope.launch {
                errorMessage = null
                poller.checkForUpdates(prefs.updaterReleaseChannel)
                    .onSuccess { verifiedManifest = it }
                    .onFailure { err -> errorMessage = err.message ?: "Manifest check failed" }
            }
        },
        onDownloadAndInstall = {
            val selected = verifiedManifest ?: return@AutonomousUpdateBottomSheet
            scope.launch {
                errorMessage = null
                runCatching {
                    var completedApk: File? = null
                    downloader.downloadOrResumeApk(
                        artifact = selected.artifact,
                        pendingFullRootfsUncompressedBytes = selected.artifact.uncompressed_rootfs_bytes,
                    ).collect { evt ->
                        val total = evt.totalBytes.coerceAtLeast(1L)
                        progressPercent = ((evt.bytesDownloaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (evt.errorMessage != null) throw IllegalStateException(evt.errorMessage)
                        if (evt.verifiedApkFile != null) completedApk = evt.verifiedApkFile
                    }
                    val apk = completedApk ?: throw IllegalStateException("APK download did not produce a file")
                    installer.quiesceAndCommitInstallSession(
                        verifiedApk = apk,
                        targetVersionCode = selected.manifest.version_code,
                        targetVersionName = selected.manifest.version_name,
                        targetRootfsSchemaVersion = selected.manifest.rootfs_schema_version,
                        migrationMode = selected.migrationMode,
                    ).getOrThrow()
                }.onFailure { err ->
                    errorMessage = err.message ?: "Update install failed"
                }
            }
        },
        onRequestInstallPermission = {
            scope.launch {
                permissionCoordinator.beginPermissionWait()
                runCatching {
                    context.startActivity(permissionCoordinator.buildManageUnknownSourcesIntent(newTask = true))
                }.onFailure { err ->
                    errorMessage = err.message ?: "Unable to open install permission settings"
                }
            }
        },
        onDismiss = onDismiss,
    )
}

private fun labelForProfile(profile: ApiProfile): String = when (profile) {
    ApiProfile.ZEN_FREE_TIER -> "Zen Free"
    ApiProfile.ZEN_PRO_BYOK -> "Zen Pro"
    ApiProfile.ANTHROPIC_BYOK -> "Anthropic"
    ApiProfile.OPENAI_BYOK -> "OpenAI"
    ApiProfile.GEMINI_BYOK -> "Gemini"
    ApiProfile.OPENROUTER_BYOK -> "OpenRouter"
    ApiProfile.CUSTOM_OPENAI_BYOK -> "Custom"
}
