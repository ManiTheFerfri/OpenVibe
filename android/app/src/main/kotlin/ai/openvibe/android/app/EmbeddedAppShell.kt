package ai.openvibe.android.app

import ai.opencode.app.AppFeature
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.store.rememberScope
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.drawer.HomeView
import ai.opencode.feature.media.MediaView
import ai.opencode.server.OpenCodeServer
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.engine.ipc.GuestPortScanner
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineLifecycleSnapshot
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.engine.service.EngineForegroundService
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.feature.drawer.editor.ManualCodeEditorScreen
import ai.openvibe.android.feature.media.preview.LocalWebPreviewSheet
import ai.openvibe.android.feature.media.terminal.AnsiVt100RingBufferParser
import ai.openvibe.android.feature.media.terminal.EmbeddedTerminalSheet
import ai.openvibe.android.feature.media.terminal.VirtualizedTerminalCanvas
import ai.openvibe.android.resilience.preview.PreviewLoopbackProxy
import ai.openvibe.android.ui.state.EngineBadgeUiState
import ai.openvibe.android.ui.state.OpenVibeWorkspaceUiState
import ai.openvibe.android.ui.state.ProjectSummaryUiModel
import ai.openvibe.android.ui.state.TopBannerUiModel
import ai.openvibe.android.ui.state.UiHarnessConstants
import ai.openvibe.android.ui.state.WorkspaceLockUiModel
import ai.openvibe.android.workspace.sync.AndroidPersistedUriGrantAccess
import ai.openvibe.android.workspace.sync.SafProjectRegistry
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates cold-start embedded local engine bootstrap + SAF picker ([OpenVibeRootNavHost])
 * and wraps Home inside [AdaptiveWorkspaceScaffold] once an active workspace session loads.
 */
@Composable
fun EmbeddedWorkspaceShell(
    store: StoreOf<AppFeature.State, AppFeature.Action>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hasHome by store.observe { it.home != null }
    val engineRepo = remember {
        EngineControlBridge.lifecycleRepository
            ?: dependency(EngineLifecycleRepository).also { EngineControlBridge.lifecycleRepository = it }
    }
    val workspaceLocks = remember { dependency(WorkspaceLockCoordinator) }
    val engineSnapshot by engineRepo.snapshot.collectAsState()
    val lockState by workspaceLocks.lockState.collectAsState()
    var projects by remember { mutableStateOf<ImmutableList<ProjectSummaryUiModel>>(persistentListOf()) }
    var activeProject by remember { mutableStateOf<ProjectSummaryUiModel?>(null) }
    var showProjectPicker by rememberSaveable { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(WorkspaceTab.TIMELINE) }
    var banners by remember { mutableStateOf<ImmutableList<TopBannerUiModel>>(persistentListOf()) }
    val terminalParser = remember { AnsiVt100RingBufferParser(AnsiVt100RingBufferParser.COMBINED_CAPACITY) }
    val portScanner = remember { GuestPortScanner() }
    val previewProxy = remember { PreviewLoopbackProxy() }
    val detectedPorts by portScanner.observeDetectedGuestPorts().collectAsState()
    var activePreviewPort by remember { mutableStateOf<Int?>(null) }
    var showTerminalSheet by remember { mutableStateOf(false) }

    DisposableEffect(previewProxy) {
        onDispose { previewProxy.stop() }
    }

    LaunchedEffect(context) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                dependency(OpenVibeCoreDatabase).workspaceProjectDao().listAll().map { entity ->
                    ProjectSummaryUiModel(
                        projectUuid = entity.projectUuid,
                        displayName = entity.displayName,
                        syncHeavyDependenciesEnabled = entity.syncHeavyDependencies != 0,
                    )
                }.toImmutableList()
            }.getOrElse { persistentListOf() }
        }
        projects = loaded
        if (activeProject == null && loaded.isNotEmpty()) {
            activeProject = loaded.first()
        }
    }

    BackHandler(enabled = hasHome && showProjectPicker) {
        showProjectPicker = false
    }

    fun launchProject(project: ProjectSummaryUiModel) {
        activeProject = project
        showProjectPicker = false
        scope.launch {
            runCatching {
                ContextCompat.startForegroundService(context, EngineForegroundService.startServiceIntent(context))
            }
            val server = OpenCodeServer.embeddedLocalServer(
                password = ProotCommandSpecificationBuilder.generate256BitBase64UrlSecret(),
            )
            store.send(AppFeature.Action.EmbeddedServerSelected(server))
        }
    }

    if (hasHome && !showProjectPicker) {
        val home = store.rememberScope<AppFeature.State, AppFeature.Action, HomeFeature.State, HomeFeature.Action>(
            state = { it.home ?: HomeFeature.State.placeholder(OpenCodeServer(url = "", username = "", password = "")) },
            action = AppFeature.Action::Home,
        )
        val workspaceUiState = OpenVibeWorkspaceUiState(
            activeProject = activeProject,
            engineStatus = engineSnapshot.toBadgeUiState(),
            lockUiState = WorkspaceLockUiModel(lockState = lockState),
            visibleTopBanners = banners.take(2).toImmutableList(),
            collapsedBannerCount = (banners.size - 2).coerceAtLeast(0),
        )
        AdaptiveWorkspaceScaffold(
            workspaceUiState = workspaceUiState,
            banners = banners,
            selectedTab = selectedTab,
            onSelectTab = { selectedTab = it },
            onBannerAction = { banner, _ ->
                banners = banners.filterNot { it.id == banner.id }.toImmutableList()
            },
            onBannerDismiss = { banner ->
                banners = banners.filterNot { it.id == banner.id }.toImmutableList()
            },
            onOpenDrawer = {
                store.send(AppFeature.Action.Home(HomeFeature.Action.SessionDrawerArrived(true)))
            },
            onOpenProjectSwitcher = {
                showProjectPicker = true
            },
            onOpenSettings = {
                store.send(AppFeature.Action.Home(HomeFeature.Action.SettingsTapped))
            },
            timelineContent = {
                Box(modifier.fillMaxSize()) {
                    MediaView { HomeView(home) }
                }
            },
            codeDiffsContent = {
                Box(Modifier.fillMaxSize().testTag("openvibe_code_diffs_pane")) {
                    ManualCodeEditorScreen(
                        openTabs = emptyList(),
                        activeTabPath = null,
                        lockState = WorkspaceLockState.UNLOCKED_USER_EDITABLE,
                        onSelectTab = {},
                        onCloseTab = {},
                        onContentChanged = { _, _ -> },
                        onSaveTab = {},
                        onFontSizeChanged = { _, _ -> },
                        onPauseAndEdit = {},
                        onResumeAgent = {},
                        onAbortAndUnlock = {},
                    )
                }
            },
            terminalContent = {
                Column(Modifier.fillMaxSize().testTag("openvibe_terminal_pane")) {
                    androidx.compose.foundation.layout.Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showTerminalSheet = true },
                            modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                        ) {
                            Text("Search & Export Logs")
                        }
                        OutlinedButton(
                            onClick = { terminalParser.clear() },
                            modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                        ) {
                            Text("Clear")
                        }
                    }
                    VirtualizedTerminalCanvas(
                        snapshotProvider = { terminalParser.snapshot() },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                    if (showTerminalSheet) {
                        EmbeddedTerminalSheet(
                            title = activeProject?.displayName ?: "Terminal",
                            snapshotProvider = { terminalParser.snapshot() },
                            onClear = { terminalParser.clear() },
                            onDismiss = { showTerminalSheet = false },
                        )
                    }
                }
            },
            previewContent = {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                        .testTag("openvibe_preview_pane"),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val primaryPort = detectedPorts.firstOrNull()?.port ?: 5173
                    OutlinedButton(
                        onClick = {
                            previewProxy.start()
                            activePreviewPort = primaryPort
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_open_preview_sheet_btn"),
                    ) {
                        Text("Open Local Web Preview (Port $primaryPort)")
                    }
                    activePreviewPort?.let { port ->
                        val initialBootstrapUrl = remember(previewProxy, port) {
                            previewProxy.createPreviewBootstrapUrl(port)
                        }
                        LocalWebPreviewSheet(
                            initialPort = port,
                            bootstrapUrl = initialBootstrapUrl,
                            onSwitchPort = { requested ->
                                portScanner.probeManualPort(requested)
                                    .map { detected -> previewProxy.createPreviewBootstrapUrl(detected.port) }
                            },
                            onStageConsoleErrorToPrompt = { _ -> },
                            onDismiss = { activePreviewPort = null },
                        )
                    }
                }
            },
        )
    } else {
        OpenVibeRootNavHost(
            engineSnapshot = engineSnapshot,
            projects = projects,
            banners = banners,
            onSafTreePicked = { uri: Uri ->
                scope.launch {
                    val imported = withContext(Dispatchers.IO) {
                        val db = dependency(OpenVibeCoreDatabase)
                        val registry = SafProjectRegistry(
                            filesDir = File(context.filesDir, "openvibe"),
                            grantAccess = AndroidPersistedUriGrantAccess(context),
                            projectDao = db.workspaceProjectDao(),
                            contentResolver = context.contentResolver,
                        )
                        registry.importOrAttachProject(uri)
                    }
                    imported.onSuccess { entity ->
                        val model = ProjectSummaryUiModel(
                            projectUuid = entity.projectUuid,
                            displayName = entity.displayName,
                            syncHeavyDependenciesEnabled = entity.syncHeavyDependencies != 0,
                        )
                        projects = (listOf(model) + projects.filterNot { it.projectUuid == model.projectUuid }).toImmutableList()
                        launchProject(model)
                    }
                }
            },
            onOpenProject = { project -> launchProject(project) },
            onRetryBootstrap = {
                scope.launch {
                    ContextCompat.startForegroundService(context, EngineForegroundService.startServiceIntent(context))
                }
            },
            onBannerAction = { banner, _ ->
                banners = banners.filterNot { it.id == banner.id }.toImmutableList()
            },
        )
    }
}

private fun EngineLifecycleSnapshot.toBadgeUiState(): EngineBadgeUiState = when (runtimeState) {
    EngineRuntimeState.UNINITIALIZED,
    EngineRuntimeState.VERIFYING_ROOTFS,
    -> EngineBadgeUiState.BootstrappingExtracting(progressPercent = 10)
    EngineRuntimeState.EXTRACTING_ROOTFS -> EngineBadgeUiState.BootstrappingExtracting(progressPercent = 50)
    EngineRuntimeState.ALLOCATING_IPC_AND_PORTS,
    EngineRuntimeState.SPAWNING_PROOT_DAEMON,
    EngineRuntimeState.AWAITING_HANDSHAKE,
    -> EngineBadgeUiState.StartingDaemon
    EngineRuntimeState.READY_IDLE -> EngineBadgeUiState.IdleReady
    EngineRuntimeState.EXECUTING_AGENT_TURN -> EngineBadgeUiState.Working(
        actionLabel = actionLine,
        stepNumber = stepNumber.coerceAtLeast(1),
        accumulatedPriorWorkMs = 0L,
        currentSegmentStartElapsedMs = turnStartedElapsedMs,
    )
    EngineRuntimeState.HALTING_TURN,
    EngineRuntimeState.SHUTTING_DOWN,
    EngineRuntimeState.STOPPED,
    -> EngineBadgeUiState.Halting
    EngineRuntimeState.FROZEN_NETWORK_WAIT -> EngineBadgeUiState.FrozenOffline
    EngineRuntimeState.CRASHED_RECOVERING -> EngineBadgeUiState.RecoveringFromLmkd
    EngineRuntimeState.BOOTSTRAP_FAILED -> EngineBadgeUiState.FatalError(
        reasonCode = bootstrapFailureReason?.name ?: "BOOTSTRAP_FAILED",
        diagnosticMessage = actionLine,
        canRetry = true,
        canResetRootfs = true,
    )
}
