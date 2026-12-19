// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.app.OpenVibeEngineCoordinator
import ai.openvibe.android.core.chambers.RemoteChamberStore
import ai.openvibe.android.core.preferences.OpenVibePreferences
import ai.openvibe.android.engine.runtime.OpenChamberServerState
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val MAX_CLIPBOARD_LOG_BYTES = 128 * 1024

private fun truncateUtf8Trailing(text: String, maxBytes: Int): String {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return text
    var start = bytes.size - maxBytes
    // Advance past any UTF-8 continuation bytes (10xxxxxx) so we never split a multi-byte character.
    while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
        start++
    }
    return String(bytes, start, bytes.size - start, Charsets.UTF_8)
}

private sealed interface PasswordLoadState {
    data object Loading : PasswordLoadState
    data class Ready(val targetId: String, val password: String?) : PasswordLoadState
}

sealed interface ControlRoomRoute {
    data object Home : ControlRoomRoute
    data class Web(val targetId: String) : ControlRoomRoute
    data object Settings : ControlRoomRoute
}

private fun ControlRoomRoute.toSaveableKey(): String = when (this) {
    ControlRoomRoute.Home -> "home"
    ControlRoomRoute.Settings -> "settings"
    is ControlRoomRoute.Web -> "web:$targetId"
}

private fun controlRoomRouteFromKey(key: String): ControlRoomRoute = when {
    key == "home" -> ControlRoomRoute.Home
    key == "settings" -> ControlRoomRoute.Settings
    key.startsWith("web:") && key.length > 4 -> ControlRoomRoute.Web(key.removePrefix("web:"))
    else -> ControlRoomRoute.Home
}

@Composable
fun OpenVibeControlRoomShell(
    onCustomPickSafClick: (() -> Unit)? = null,
    autoStartEngine: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val layoutDir = LocalLayoutDirection.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val colors = OpenCodeTheme.colors
    val coordinator = remember { dependency(OpenVibeEngineCoordinator) }

    val bootstrapState by coordinator.bootstrapState.collectAsState()
    val serverState by coordinator.serverState.collectAsState()
    val prefsOrNull by remember(coordinator) {
        coordinator.preferences.map<OpenVibePreferences, OpenVibePreferences?> { it }
    }.collectAsState(initial = null)
    val prefsLoaded = prefsOrNull != null
    val prefs = prefsOrNull ?: OpenVibePreferences()
    val hasAllFilesAccess by coordinator.hasAllFilesAccess.collectAsState()
    val activeWorkspace by coordinator.activeWorkspace.collectAsState()
    val recentWorkspaces by coordinator.recentWorkspaces.collectAsState()
    val remoteChambers by coordinator.remoteChambers.collectAsState()
    val remoteChambersLoaded by coordinator.remoteChambersLoaded.collectAsState()
    val credentialCatalog by coordinator.credentialCatalogState.collectAsState()
    val apiKeyPresence by coordinator.apiKeyPresence.collectAsState()
    val pendingCredentialGrants by coordinator.pendingCredentialGrants.collectAsState()
    val noticeBanner by coordinator.lastNotice.collectAsState()

    val selectFolderFailedMsg = stringResource(R.string.openvibe_notice_select_folder_failed)
    val selectWorkspaceFailedMsg = stringResource(R.string.openvibe_notice_select_workspace_failed)
    val allFilesSettingsFailedMsg = stringResource(R.string.openvibe_notice_all_files_settings_failed)
    val logsCopiedMsg = stringResource(R.string.openvibe_logs_copied)

    var routeKey by rememberSaveable { mutableStateOf(ControlRoomRoute.Home.toSaveableKey()) }
    val route = remember(routeKey) { controlRoomRouteFromKey(routeKey) }
    val currentRoute by rememberUpdatedState(route)
    val navigate: (ControlRoomRoute) -> Unit = { next -> routeKey = next.toSaveableKey() }

    var userDismissedAutoOpen by rememberSaveable { mutableStateOf(false) }
    var logRefreshTick by remember { mutableIntStateOf(0) }
    var logsExpanded by remember { mutableStateOf(false) }
    var localNotice by remember { mutableStateOf<String?>(null) }

    val copyLogsToClipboard: () -> Unit = {
        val rawText = coordinator.recentLogs(200).joinToString("\n")
        val text = truncateUtf8Trailing(rawText, MAX_CLIPBOARD_LOG_BYTES)
        val cm = context.getSystemService(ClipboardManager::class.java)
        if (cm != null) {
            runCatching {
                cm.setPrimaryClip(ClipData.newPlainText("OpenVibe Daemon Logs", text))
            }.onSuccess {
                localNotice = logsCopiedMsg
            }.onFailure { err ->
                localNotice = "Unable to copy logs (${err.javaClass.simpleName})."
            }
        }
    }

    val pickFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                coordinator.selectPhoneFolderTreeUri(uri)
                    .onSuccess {
                        userDismissedAutoOpen = false
                        navigate(ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID))
                    }
                    .onFailure { err ->
                        localNotice = err.message?.ifBlank { null } ?: selectFolderFailedMsg
                    }
            }
        }
    }

    // Re-check All Files Access and manage WebView lifecycle timers on pause/resume.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    coordinator.webViewPool.onPause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    val activeWebId = (currentRoute as? ControlRoomRoute.Web)?.targetId
                    coordinator.webViewPool.onResume(activeWebId)
                    scope.launch {
                        coordinator.refreshStorageAccessAndReconcile()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(route, logsExpanded) {
        if (route == ControlRoomRoute.Home && logsExpanded) {
            while (true) {
                delay(1_000L)
                logRefreshTick++
            }
        }
    }

    LaunchedEffect(autoStartEngine) {
        if (autoStartEngine) {
            coordinator.bootAndStartLocalIfNeeded()
        } else {
            coordinator.initializeStateOnly()
        }
    }

    // Direct auto-open into OpenChamber WebView once prefs are loaded AND local engine is healthy.
    LaunchedEffect(
        prefsLoaded,
        serverState,
        prefs.autoOpenOpenChamber,
        prefs.activeChamberTargetId,
        remoteChambers,
        activeWorkspace.missingAllFilesPermission,
    ) {
        if (prefsLoaded && !userDismissedAutoOpen && prefs.autoOpenOpenChamber && route == ControlRoomRoute.Home) {
            val selectedTarget = prefs.activeChamberTargetId
            if (selectedTarget != RemoteChamberStore.LOCAL_CHAMBER_ID &&
                remoteChambers.any { it.id == selectedTarget }
            ) {
                navigate(ControlRoomRoute.Web(selectedTarget))
            } else if (
                serverState is OpenChamberServerState.Running &&
                !activeWorkspace.missingAllFilesPermission
            ) {
                navigate(ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID))
            }
        }
    }

    val launchAllFilesSettings: () -> Unit = {
        val primary = runCatching {
            context.startActivity(coordinator.storageManager.buildAllFilesAccessIntent(context.packageName))
        }
        if (primary.isFailure) {
            val fallback = runCatching {
                context.startActivity(coordinator.storageManager.buildAllFilesAccessFallbackIntent())
            }
            if (fallback.isFailure) {
                localNotice = allFilesSettingsFailedMsg
            }
        }
    }

    val triggerFolderPicker: () -> Unit = {
        if (onCustomPickSafClick != null) {
            onCustomPickSafClick()
        } else {
            pickFolderLauncher.launch(null)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas),
    ) {
        AnimatedContent(
            targetState = route,
            contentKey = { it.toSaveableKey() },
            transitionSpec = {
                val animationsEnabled = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
                if (!animationsEnabled) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    val forward = targetState !is ControlRoomRoute.Home
                    val dirMultiplier = if (layoutDir == LayoutDirection.Rtl) -1 else 1
                    val shift = (if (forward) 1 else -1) * dirMultiplier
                    (fadeIn(tween(180)) + slideInHorizontally(tween(180)) { it / 16 * shift }) togetherWith
                        (fadeOut(tween(140)) + slideOutHorizontally(tween(140)) { -it / 16 * shift })
                }
            },
            label = "openvibe_route_transition",
        ) { activeRoute ->
            when (activeRoute) {
                ControlRoomRoute.Home -> {
                    val recentLogs = remember(serverState, logRefreshTick) {
                        coordinator.recentLogs(120)
                    }
                    HomeScreen(
                        bootstrapState = bootstrapState,
                        serverState = serverState,
                        prefs = prefs,
                        hasAllFilesAccess = hasAllFilesAccess,
                        activeWorkspace = activeWorkspace,
                        recentWorkspaces = recentWorkspaces,
                        remoteChambers = remoteChambers,
                        recentLogs = recentLogs,
                        noticeBanner = localNotice ?: noticeBanner,
                        onDismissNotice = {
                            localNotice = null
                            coordinator.clearNotice()
                        },
                        onRequestAllFilesAccess = launchAllFilesSettings,
                        onPickPhoneFolder = triggerFolderPicker,
                        onSelectWorkspacePath = { path ->
                            scope.launch {
                                coordinator.selectWorkspacePath(path)
                                    .onSuccess {
                                        userDismissedAutoOpen = false
                                        navigate(ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID))
                                    }
                                    .onFailure { err ->
                                        localNotice = err.message?.ifBlank { null } ?: selectWorkspaceFailedMsg
                                    }
                            }
                        },
                        onOpenLocalChamber = {
                            userDismissedAutoOpen = false
                            scope.launch { coordinator.selectTarget(RemoteChamberStore.LOCAL_CHAMBER_ID) }
                            navigate(ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID))
                        },
                        onOpenRemoteChamber = { chamber ->
                            userDismissedAutoOpen = false
                            scope.launch { coordinator.selectTarget(chamber.id) }
                            navigate(ControlRoomRoute.Web(chamber.id))
                        },
                        onRestartEngine = {
                            scope.launch {
                                coordinator.restartLocalEngine()
                                logRefreshTick++
                            }
                        },
                        onStopEngine = {
                            scope.launch {
                                userDismissedAutoOpen = true
                                coordinator.stopLocalEngine()
                                logRefreshTick++
                            }
                        },
                        onRepairRuntime = {
                            scope.launch {
                                coordinator.repairRuntimeRootfs()
                                logRefreshTick++
                            }
                        },
                        onOpenSettings = { navigate(ControlRoomRoute.Settings) },
                        defaultWorkspacePath = coordinator.storageManager.defaultWorkspacePath(),
                        onCopyLogs = copyLogsToClipboard,
                        onLogsExpandedChanged = { expanded ->
                            logsExpanded = expanded
                            if (expanded) logRefreshTick++
                        },
                    )
                }

                is ControlRoomRoute.Web -> {
                    val remoteProfile = if (activeRoute.targetId == RemoteChamberStore.LOCAL_CHAMBER_ID) {
                        null
                    } else {
                        remoteChambers.firstOrNull { it.id == activeRoute.targetId }
                    }

                    val target: ChamberTarget? = if (activeRoute.targetId == RemoteChamberStore.LOCAL_CHAMBER_ID) {
                        ChamberTarget.Local(
                            state = serverState,
                            activeWorkspaceDir = activeWorkspace.guestWorkDir,
                        )
                    } else if (remoteProfile != null) {
                        // Keyed sealed state prevents cross-chamber password leakage when switching between
                        // Remote A and Remote B before the async Vault read finishes (SEC-01).
                        val passwordState by produceState<PasswordLoadState>(
                            initialValue = PasswordLoadState.Loading,
                            key1 = remoteProfile.id,
                        ) {
                            value = PasswordLoadState.Loading
                            val loaded = coordinator.remoteChamberStore.getPassword(remoteProfile.id)
                            value = PasswordLoadState.Ready(targetId = remoteProfile.id, password = loaded)
                        }
                        val matchingReady = (passwordState as? PasswordLoadState.Ready)
                            ?.takeIf { it.targetId == remoteProfile.id }
                        ChamberTarget.Remote(
                            profile = remoteProfile,
                            password = matchingReady?.password,
                            credentialsLoading = matchingReady == null,
                        )
                    } else {
                        null
                    }

                    if (target != null) {
                        WebScreen(
                            target = target,
                            webViewPool = coordinator.webViewPool,
                            keepScreenAwake = prefs.keepScreenAwake,
                            onNavigateHome = {
                                userDismissedAutoOpen = true
                                navigate(ControlRoomRoute.Home)
                            },
                            onNavigateSettings = {
                                userDismissedAutoOpen = true
                                navigate(ControlRoomRoute.Settings)
                            },
                            onPickPhoneFolder = triggerFolderPicker,
                            onRestartLocalEngine = {
                                scope.launch { coordinator.restartLocalEngine() }
                            },
                            onCopyLogs = copyLogsToClipboard,
                            onNotice = { msg -> localNotice = msg },
                        )
                    } else if (remoteChambersLoaded) {
                        LaunchedEffect(activeRoute.targetId) {
                            navigate(ControlRoomRoute.Home)
                        }
                    }
                }

                ControlRoomRoute.Settings -> {
                    SettingsScreen(
                        prefs = prefs,
                        prefsLoaded = prefsLoaded,
                        remoteChambers = remoteChambers,
                        savedGitCredentials = credentialCatalog.gitCredentials,
                        apiKeyPresence = apiKeyPresence,
                        onBack = { navigate(ControlRoomRoute.Home) },
                        onSetAutoOpen = { v -> scope.launch { coordinator.prefsRepo.setAutoOpenOpenChamber(v) } },
                        onSetKeepScreenAwake = { v -> scope.launch { coordinator.prefsRepo.setKeepScreenAwake(v) } },
                        onSetSeccompCompat = { v ->
                            scope.launch {
                                coordinator.prefsRepo.setSeccompState(
                                    disableSeccompCompat = v,
                                    buildFingerprint = Build.FINGERPRINT ?: "",
                                )
                            }
                        },
                        onSetLockscreenRedacted = { v ->
                            scope.launch { coordinator.prefsRepo.setLockscreenRedactedNotifications(v) }
                        },
                        onSetExperimentalLsp = { v ->
                            scope.launch { coordinator.prefsRepo.setExperimentalLspHighRam(v) }
                        },
                        onSetEnableOtherProviders = { v ->
                            scope.launch { coordinator.setEnableOtherProviders(v) }
                        },
                        onSetShowPaidZenModels = { v ->
                            scope.launch {
                                coordinator.setShowPaidZenModels(v).onFailure { err ->
                                    localNotice = err.message?.ifBlank { null }
                                }
                            }
                        },
                        onUpdateProviderAndModel = { profile, modelId, customUrl, allowLan ->
                            coordinator.updateProviderAndModel(profile, modelId, customUrl, allowLan)
                        },
                        onSaveProviderSecret = { profile, secret ->
                            coordinator.saveProviderSecret(profile, secret)
                        },
                        onSaveGitPat = { host, user, pat ->
                            coordinator.saveGitPat(host, user, pat)
                        },
                        onRemoveGitPat = { credId ->
                            scope.launch { coordinator.removeGitPat(credId) }
                        },
                        onUpsertRemoteChamber = { id, name, baseUrl, username, pw, clearPw, allowHttp, defaultDir ->
                            coordinator.upsertRemoteChamber(
                                id = id,
                                name = name,
                                baseUrl = baseUrl,
                                username = username,
                                password = pw,
                                clearExistingPassword = clearPw,
                                allowInsecureHttp = allowHttp,
                                defaultDirectory = defaultDir,
                            )
                        },
                        onDeleteRemoteChamber = { id ->
                            scope.launch { coordinator.deleteRemoteChamber(id) }
                        },
                        onConnectRemoteChamber = { chamber ->
                            userDismissedAutoOpen = false
                            scope.launch { coordinator.selectTarget(chamber.id) }
                            navigate(ControlRoomRoute.Web(chamber.id))
                        },
                        onRepairRuntime = {
                            navigate(ControlRoomRoute.Home)
                            scope.launch { coordinator.repairRuntimeRootfs() }
                        },
                    )
                }
            }
        }

        // Keystore Git credential prompt (when git inside OpenChamber terminal accesses a protected remote)
        val grantRequest = pendingCredentialGrants.firstOrNull()
        if (grantRequest != null) {
            OpenCodeAlertDialog(
                onDismissRequest = { coordinator.resolveCredentialGrant(grantRequest.requestId, approved = false) },
                title = { Text(stringResource(R.string.openvibe_git_grant_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.openvibe_git_grant_message, "\u2066${grantRequest.targetHost}\u2069"),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = stringResource(R.string.openvibe_git_grant_credential, "\u2066${grantRequest.credLabel}\u2069"),
                            fontSize = 12.sp,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { coordinator.resolveCredentialGrant(grantRequest.requestId, approved = true) },
                    ) { Text(stringResource(R.string.openvibe_git_grant_allow)) }
                },
                dismissButton = {
                    TextButton(
                        onClick = { coordinator.resolveCredentialGrant(grantRequest.requestId, approved = false) },
                    ) { Text(stringResource(R.string.openvibe_git_grant_deny)) }
                },
            )
        }
    }
}
