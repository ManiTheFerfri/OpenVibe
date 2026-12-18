// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.app.OpenVibeEngineCoordinator
import ai.openvibe.android.core.chambers.RemoteChamberStore
import ai.openvibe.android.core.preferences.OpenVibePreferences
import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch

sealed interface ControlRoomRoute {
    data object Home : ControlRoomRoute
    data class Web(val targetId: String) : ControlRoomRoute
    data object Settings : ControlRoomRoute
}

@Composable
fun OpenVibeControlRoomShell(
    onCustomPickSafClick: (() -> Unit)? = null,
    autoStartEngine: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val colors = OpenCodeTheme.colors
    val coordinator = remember { dependency(OpenVibeEngineCoordinator) }

    val bootstrapState by coordinator.bootstrapState.collectAsState()
    val serverState by coordinator.serverState.collectAsState()
    val prefs by coordinator.preferences.collectAsState(initial = OpenVibePreferences())
    val hasAllFilesAccess by coordinator.hasAllFilesAccess.collectAsState()
    val activeWorkspace by coordinator.activeWorkspace.collectAsState()
    val recentWorkspaces by coordinator.recentWorkspaces.collectAsState()
    val remoteChambers by coordinator.remoteChambers.collectAsState()
    val credentialCatalog by coordinator.credentialCatalogState.collectAsState()
    val apiKeyPresence by coordinator.apiKeyPresence.collectAsState()
    val pendingCredentialGrants by coordinator.pendingCredentialGrants.collectAsState()
    val noticeBanner by coordinator.lastNotice.collectAsState()

    var route by remember { mutableStateOf<ControlRoomRoute>(ControlRoomRoute.Home) }
    var userDismissedAutoOpen by rememberSaveable { mutableStateOf(false) }
    var logRefreshTick by remember { mutableStateOf(0) }
    var localNotice by remember { mutableStateOf<String?>(null) }

    val pickFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                coordinator.selectPhoneFolderTreeUri(uri)
                    .onSuccess {
                        userDismissedAutoOpen = false
                        route = ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID)
                    }
                    .onFailure { err ->
                        localNotice = err.message ?: "Unable to select folder"
                    }
            }
        }
    }

    // Re-check All Files Access whenever returning from Android System Settings.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    coordinator.refreshStorageAccessAndReconcile()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(autoStartEngine) {
        if (autoStartEngine) {
            coordinator.bootAndStartLocalIfNeeded()
        } else {
            coordinator.initializeStateOnly()
        }
    }

    // Direct auto-open into OpenChamber WebView once local engine is healthy AND requested phone storage is accessible.
    LaunchedEffect(
        serverState,
        prefs.autoOpenOpenChamber,
        prefs.activeChamberTargetId,
        remoteChambers,
        activeWorkspace.missingAllFilesPermission,
    ) {
        if (!userDismissedAutoOpen && prefs.autoOpenOpenChamber && route == ControlRoomRoute.Home) {
            val selectedTarget = prefs.activeChamberTargetId
            if (selectedTarget != RemoteChamberStore.LOCAL_CHAMBER_ID &&
                remoteChambers.any { it.id == selectedTarget }
            ) {
                route = ControlRoomRoute.Web(selectedTarget)
            } else if (
                serverState is ai.openvibe.android.engine.runtime.OpenChamberServerState.Running &&
                !activeWorkspace.missingAllFilesPermission
            ) {
                route = ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID)
            }
        }
    }

    val launchAllFilesSettings: () -> Unit = {
        try {
            context.startActivity(coordinator.storageManager.buildAllFilesAccessIntent(context.packageName))
        } catch (_: ActivityNotFoundException) {
            runCatching {
                context.startActivity(coordinator.storageManager.buildAllFilesAccessFallbackIntent())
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
        when (val activeRoute = route) {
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
                                    route = ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID)
                                }
                                .onFailure { err -> localNotice = err.message }
                        }
                    },
                    onOpenLocalChamber = {
                        userDismissedAutoOpen = false
                        scope.launch { coordinator.selectTarget(RemoteChamberStore.LOCAL_CHAMBER_ID) }
                        route = ControlRoomRoute.Web(RemoteChamberStore.LOCAL_CHAMBER_ID)
                    },
                    onOpenRemoteChamber = { chamber ->
                        userDismissedAutoOpen = false
                        scope.launch { coordinator.selectTarget(chamber.id) }
                        route = ControlRoomRoute.Web(chamber.id)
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
                    onOpenSettings = { route = ControlRoomRoute.Settings },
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
                    val password by produceState<String?>(initialValue = null, key1 = remoteProfile.id) {
                        value = coordinator.remoteChamberStore.getPassword(remoteProfile.id)
                    }
                    ChamberTarget.Remote(profile = remoteProfile, password = password)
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
                            route = ControlRoomRoute.Home
                        },
                        onNavigateSettings = {
                            userDismissedAutoOpen = true
                            route = ControlRoomRoute.Settings
                        },
                        onPickPhoneFolder = triggerFolderPicker,
                        onRestartLocalEngine = {
                            scope.launch { coordinator.restartLocalEngine() }
                        },
                    )
                } else {
                    LaunchedEffect(activeRoute.targetId) {
                        route = ControlRoomRoute.Home
                    }
                }
            }

            ControlRoomRoute.Settings -> {
                SettingsScreen(
                    prefs = prefs,
                    remoteChambers = remoteChambers,
                    savedGitCredentials = credentialCatalog.gitCredentials,
                    apiKeyPresence = apiKeyPresence,
                    onBack = { route = ControlRoomRoute.Home },
                    onSetAutoOpen = { v -> scope.launch { coordinator.prefsRepo.setAutoOpenOpenChamber(v) } },
                    onSetKeepScreenAwake = { v -> scope.launch { coordinator.prefsRepo.setKeepScreenAwake(v) } },
                    onSetSeccompCompat = { v ->
                        scope.launch {
                            coordinator.prefsRepo.setSeccompState(
                                disableSeccompCompat = v,
                                buildFingerprint = android.os.Build.FINGERPRINT ?: "",
                            )
                        }
                    },
                    onSetLockscreenRedacted = { v ->
                        scope.launch { coordinator.prefsRepo.setLockscreenRedactedNotifications(v) }
                    },
                    onSetExperimentalLsp = { v ->
                        scope.launch { coordinator.prefsRepo.setExperimentalLspHighRam(v) }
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
                        route = ControlRoomRoute.Web(chamber.id)
                    },
                    onRepairRuntime = {
                        route = ControlRoomRoute.Home
                        scope.launch { coordinator.repairRuntimeRootfs() }
                    },
                )
            }
        }

        // Keystore Git credential prompt (when git inside OpenChamber terminal accesses a protected remote)
        val grantRequest = pendingCredentialGrants.firstOrNull()
        if (grantRequest != null) {
            OpenCodeAlertDialog(
                onDismissRequest = { coordinator.resolveCredentialGrant(grantRequest.requestId, approved = false) },
                title = { Text("Git Credential Request") },
                text = {
                    Column {
                        Text(
                            text = "Allow Git to authenticate with ${grantRequest.targetHost}?",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Credential: ${grantRequest.credLabel}",
                            fontSize = 12.sp,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { coordinator.resolveCredentialGrant(grantRequest.requestId, approved = true) },
                    ) { Text("Allow Once") }
                },
                dismissButton = {
                    TextButton(
                        onClick = { coordinator.resolveCredentialGrant(grantRequest.requestId, approved = false) },
                    ) { Text("Deny") }
                },
            )
        }
    }
}
