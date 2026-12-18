package ai.openvibe.android.app

import ai.opencode.app.AppFeature
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.store.rememberScope
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.drawer.HomeView
import ai.opencode.feature.media.MediaView
import ai.opencode.feature.session.SessionFeature
import ai.opencode.feature.session.isRunning
import ai.opencode.feature.session.permissionRequests
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.WorkspaceConflictEntity
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.engine.ipc.GuestPortScanner
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineLifecycleSnapshot
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.engine.service.EngineForegroundService
import ai.openvibe.android.feature.composer.openvibe.PermissionDecisionCoordinator
import ai.openvibe.android.feature.composer.openvibe.PromptComposerDock
import ai.openvibe.android.feature.composer.openvibe.DuplicateToolReplayApprovalCard
import ai.openvibe.android.feature.drawer.conflict.AbortAndUnlockCoordinator
import ai.openvibe.android.feature.drawer.conflict.ConflictResolutionChoice
import ai.openvibe.android.feature.drawer.conflict.ExternalConflictResolutionModal
import ai.openvibe.android.feature.drawer.editor.CodeEditorSessionManager
import ai.openvibe.android.feature.drawer.editor.ManualCodeEditorScreen
import ai.openvibe.android.feature.drawer.tree.WorkspaceContextAction
import ai.openvibe.android.feature.drawer.tree.WorkspaceFileBadgeResolver
import ai.openvibe.android.feature.drawer.tree.WorkspaceFileMutationController
import ai.openvibe.android.feature.drawer.tree.WorkspaceFileTreeDrawer
import ai.openvibe.android.feature.drawer.tree.WorkspaceTreeNodeUi
import ai.openvibe.android.feature.media.preview.LocalWebPreviewSheet
import ai.openvibe.android.feature.media.terminal.AnsiVt100RingBufferParser
import ai.openvibe.android.feature.media.terminal.EmbeddedTerminalSheet
import ai.openvibe.android.feature.media.terminal.VirtualizedTerminalCanvas
import ai.openvibe.android.feature.system.banners.LmkdCrashRecoveryBanner
import ai.openvibe.android.feature.system.banners.NetworkBackoffAndFreezeBanner
import ai.openvibe.android.feature.system.banners.NonBlockingThermalWarningBanner
import ai.openvibe.android.feature.transcript.diff.SideBySideAndUnifiedDiffViewer
import ai.openvibe.android.feature.transcript.openvibe.LiveReasoningStreamingCard
import ai.openvibe.android.feature.transcript.openvibe.SessionTimelineEntry
import ai.openvibe.android.feature.transcript.openvibe.SessionTimelineLazyList
import ai.openvibe.android.feature.transcript.openvibe.ToolExecutionStatus
import ai.openvibe.android.feature.transcript.openvibe.ToolExecutionUiModel
import ai.openvibe.android.network.proxy.DuplicateToolHoldRequest
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.network.proxy.LiveReasoningPreviewRepository
import ai.openvibe.android.network.proxy.NetworkResilienceCoordinator
import ai.openvibe.android.network.proxy.NetworkTurnResilienceState
import ai.openvibe.android.recovery.LmkdRecoveryCoordinator
import ai.openvibe.android.recovery.LmkdRecoveryState
import ai.openvibe.android.resilience.preview.PreviewLoopbackProxy
import ai.openvibe.android.thermal.ThermalDeviceState
import ai.openvibe.android.thermal.ThermalMonitorRepository
import ai.openvibe.android.ui.state.EngineBadgeUiState
import ai.openvibe.android.ui.state.NetworkResilienceUiState
import ai.openvibe.android.ui.state.OpenVibeWorkspaceUiState
import ai.openvibe.android.ui.state.ProjectSummaryUiModel
import ai.openvibe.android.ui.state.ThermalWarningUiState
import ai.openvibe.android.ui.state.TopBannerUiModel
import ai.openvibe.android.ui.state.UiHarnessConstants
import ai.openvibe.android.ui.state.WorkspaceLockUiModel
import ai.openvibe.android.workspace.lock.PauseReconcileChoice
import ai.openvibe.android.workspace.lock.TurnEndReason
import ai.openvibe.android.workspace.lock.TurnLockToken
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.sync.AndroidPersistedUriGrantAccess
import ai.openvibe.android.workspace.sync.SafProjectRegistry
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import java.util.UUID
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates cold-start embedded local engine bootstrap + SAF picker ([OpenVibeRootNavHost])
 * and wraps Home inside [AdaptiveWorkspaceScaffold] once an active workspace session loads.
 */
@OptIn(ExperimentalMaterial3Api::class)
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
    val appFilesRoot = remember(context) { File(context.filesDir, "openvibe") }
    val editorManager = remember(appFilesRoot, workspaceLocks) {
        CodeEditorSessionManager(filesDir = appFilesRoot, lockCoordinator = workspaceLocks)
    }
    val fileMutations = remember(appFilesRoot, workspaceLocks) {
        WorkspaceFileMutationController(filesDir = appFilesRoot, lockCoordinator = workspaceLocks)
    }
    val openTabs by editorManager.openTabs.collectAsState()
    val activeTabPath by editorManager.activeTabPath.collectAsState()
    val tabCapNotice by editorManager.tabCapErrorNotice.collectAsState()
    val targetFileLocks by workspaceLocks.targetFileLocks.collectAsState()
    val engineSnapshot by engineRepo.snapshot.collectAsState()
    val lockState by workspaceLocks.lockState.collectAsState()
    val liveReasoningRepo = remember { dependency(LiveReasoningPreviewRepository) }
    val liveReasoningSnapshot by liveReasoningRepo.preview.collectAsState()
    val thermalMonitor = remember { dependency(ThermalMonitorRepository) }
    val thermalSnapshot by thermalMonitor.uiSnapshot.collectAsState()
    val networkCoordinator = remember { dependency(NetworkResilienceCoordinator) }
    val networkSnapshot by networkCoordinator.uiState.collectAsState()
    val lmkdCoordinator = remember { dependency(LmkdRecoveryCoordinator) }
    val lmkdSnapshot by lmkdCoordinator.snapshot.collectAsState()
    val monotonicClock = remember { dependency(MonotonicClock) }
    val runtimeController = remember { dependency(EmbeddedEngineRuntimeController) }
    val permissionCoordinator = remember(monotonicClock) {
        PermissionDecisionCoordinator(
            clock = monotonicClock,
            replySender = { srv, sid, rid, rep, msg ->
                dependency(OpenCodeClient).replyPermission(srv, sid, rid, rep, msg)
            },
        )
    }
    val promptFieldState = rememberTextFieldState()
    var useOpenVibeTimeline by rememberSaveable { mutableStateOf(false) }
    var permissionSeenAt by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    val activeInterceptor by runtimeController.activeInterceptor.collectAsState()
    val pendingCredentialGrants by runtimeController.pendingCredentialGrants.collectAsState()
    val pendingDuplicateHolds by (activeInterceptor?.pendingDuplicateHolds
        ?.collectAsState()
        ?: remember { mutableStateOf<List<DuplicateToolHoldRequest>>(emptyList()) })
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
    var showFilesDrawerSheet by remember { mutableStateOf(false) }
    var showDiffView by remember { mutableStateOf(false) }
    var showConflictModal by remember { mutableStateOf(false) }
    var treeRefreshTick by remember { mutableStateOf(0) }
    var treeNodes by remember { mutableStateOf<List<WorkspaceTreeNodeUi>>(emptyList()) }
    var unresolvedConflicts by remember { mutableStateOf<List<WorkspaceConflictEntity>>(emptyList()) }

    DisposableEffect(previewProxy) {
        onDispose { previewProxy.stop() }
    }

    DisposableEffect(editorManager) {
        WorkspaceLockCoordinator.activeDirtyTabSource = editorManager
        onDispose {
            if (WorkspaceLockCoordinator.activeDirtyTabSource === editorManager) {
                WorkspaceLockCoordinator.activeDirtyTabSource = null
            }
        }
    }

    LaunchedEffect(runtimeController) {
        withContext(Dispatchers.IO) {
            runtimeController.bootstrapIfNeeded()
        }
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab == WorkspaceTab.PREVIEW) {
            val snapText = terminalParser.snapshot().lines.joinToString("\n") { it.plainText }
            if (snapText.isNotBlank()) {
                portScanner.ingestToolOutput(snapText)
            }
        }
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

    LaunchedEffect(activeProject, treeRefreshTick, targetFileLocks, openTabs) {
        val project = activeProject ?: return@LaunchedEffect
        val conflicts = withContext(Dispatchers.IO) {
            runCatching {
                dependency(OpenVibeCoreDatabase).workspaceConflictAndLockDao()
                    .listConflictsForProject(project.projectUuid)
                    .filter { it.resolved == 0 }
            }.getOrDefault(emptyList())
        }
        unresolvedConflicts = conflicts
        val modifiedSet = openTabs.filter { it.isDirty }.mapTo(HashSet()) { it.relativePath }
        val conflictSet = conflicts.mapTo(HashSet()) { it.relativePath }
        treeNodes = withContext(Dispatchers.IO) {
            scanWorkspaceTreeUiNodes(
                workspaceDir = File(File(appFilesRoot, "workspace"), project.projectUuid),
                targetFileLocks = targetFileLocks,
                modifiedPaths = modifiedSet,
                conflictPaths = conflictSet,
                syncHeavyDependencies = project.syncHeavyDependenciesEnabled,
            )
        }
    }

    BackHandler(enabled = hasHome && showProjectPicker) {
        showProjectPicker = false
    }

    fun launchProject(project: ProjectSummaryUiModel) {
        activeProject = project
        showProjectPicker = false
        scope.launch {
            runtimeController.launchProject(
                projectUuid = project.projectUuid,
                projectDisplayName = project.displayName,
            ).onSuccess { server ->
                store.send(AppFeature.Action.EmbeddedServerSelected(server))
            }.onFailure { err ->
                banners = (banners + TopBannerUiModel(
                    id = "engine_boot_err_${System.currentTimeMillis()}",
                    severity = ai.openvibe.android.ui.state.TopBannerSeverity.LMKD_CRASH_RECOVERY,
                    title = "Engine Boot Error",
                    detail = err.message ?: "Unable to start embedded OpenCode engine",
                )).toImmutableList()
            }
        }
    }

    val handleTreeContextAction: (WorkspaceTreeNodeUi?, WorkspaceContextAction) -> Unit = { node, action ->
        val projId = activeProject?.projectUuid
        if (projId != null) {
            scope.launch(Dispatchers.IO) {
                when (action) {
                    WorkspaceContextAction.NEW_FILE -> {
                        val base = if (node?.isDirectory == true) "${node.relativePath}/" else ""
                        fileMutations.createNewFile(projId, "${base}untitled_${System.currentTimeMillis()}.txt")
                    }
                    WorkspaceContextAction.NEW_FOLDER -> {
                        val base = if (node?.isDirectory == true) "${node.relativePath}/" else ""
                        fileMutations.createNewFolder(projId, "${base}folder_${System.currentTimeMillis()}")
                    }
                    WorkspaceContextAction.DELETE -> if (node != null) {
                        fileMutations.deletePath(projId, node.relativePath)
                    }
                    WorkspaceContextAction.RENAME -> Unit
                }
                treeRefreshTick++
            }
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
        val networkBannerUi: NetworkResilienceUiState = when (networkSnapshot.state) {
            NetworkTurnResilienceState.WAITING_BACKOFF_TIMER -> {
                val secs = ((networkSnapshot.nextRetryElapsedMs - monotonicClock.elapsedRealtime()) / 1_000L)
                    .coerceAtLeast(0L).toInt()
                NetworkResilienceUiState.RetryingCountdown(
                    attempt = networkSnapshot.retryAttempt,
                    maxAttempts = networkSnapshot.maxRetryAttempts,
                    secondsRemaining = secs,
                    faultReason = networkSnapshot.lastErrorSummary ?: "Transient network interruption",
                    isCaptivePortal = networkSnapshot.isCaptivePortal,
                )
            }
            NetworkTurnResilienceState.FROZEN_CONNECTION_LOST -> NetworkResilienceUiState.FrozenConnectionLost(
                frozenSinceEpochMs = networkSnapshot.frozenSinceEpochMs ?: monotonicClock.currentTimeMillis(),
                snapshotBytes = networkSnapshot.frozenSnapshotBytes,
                retryNotBeforeEpochMs = networkSnapshot.retryNotBeforeEpochMs,
                lastErrorSummary = networkSnapshot.lastErrorSummary ?: "Connection lost — encrypted turn frozen",
            )
            else -> NetworkResilienceUiState.Hidden
        }
        val thermalBannerUi: ThermalWarningUiState = if (!thermalSnapshot.isBannerVisible || thermalSnapshot.isSnoozed) {
            ThermalWarningUiState.Hidden
        } else {
            val tempTenths = thermalSnapshot.batteryTempTenthsC ?: 430
            when (thermalSnapshot.state) {
                ThermalDeviceState.ELEVATED_WARM_WARNING -> ThermalWarningUiState.ElevatedAdvisory(
                    celsiusTenths = tempTenths,
                    isPluggedIn = thermalSnapshot.plugged != 0,
                )
                ThermalDeviceState.CRITICAL_DANGEROUS_HEAT -> ThermalWarningUiState.CriticalOverheatAdvisory(
                    celsiusTenths = tempTenths,
                )
                ThermalDeviceState.NOMINAL_COOL -> ThermalWarningUiState.Hidden
            }
        }
        val activeCredGrant = pendingCredentialGrants.firstOrNull()
        val hasSystemOverlayBanner = networkBannerUi !is NetworkResilienceUiState.Hidden ||
            thermalBannerUi !is ThermalWarningUiState.Hidden ||
            lmkdSnapshot.state != LmkdRecoveryState.MONITORING_HEALTHY ||
            activeCredGrant != null

        Column(modifier.fillMaxSize()) {
            if (hasSystemOverlayBanner) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (activeCredGrant != null) {
                        androidx.compose.material3.Surface(
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                            color = ai.opencode.core.ui.OpenCodeTheme.colors.groupedCard,
                            border = androidx.compose.foundation.BorderStroke(
                                1.5.dp,
                                ai.opencode.core.ui.OpenCodeTheme.colors.accent,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("openvibe_cred_grant_approval_card"),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Credential Broker Request · ${activeCredGrant.targetHost} (${activeCredGrant.kind.name})",
                                    style = ai.opencode.core.ui.OpenCodeTextStyles.subheadline,
                                    color = ai.opencode.core.ui.OpenCodeTheme.colors.strongText,
                                )
                                Text(
                                    text = "${activeCredGrant.credLabel} · ${activeCredGrant.repoPath}",
                                    style = ai.opencode.core.ui.OpenCodeTextStyles.caption1,
                                    color = ai.opencode.core.ui.OpenCodeTheme.colors.secondaryText,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = { runtimeController.resolveCredentialGrant(activeCredGrant.requestId, approved = false) },
                                        modifier = Modifier.weight(1f).heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                                    ) { Text("Deny") }
                                    androidx.compose.material3.Button(
                                        onClick = { runtimeController.resolveCredentialGrant(activeCredGrant.requestId, approved = true) },
                                        modifier = Modifier.weight(1f).heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                                    ) { Text("Approve 10m") }
                                }
                            }
                        }
                    }
                    NetworkBackoffAndFreezeBanner(
                        state = networkBannerUi,
                        onRetryNow = {
                            val projId = networkSnapshot.activeProjectUuid ?: activeProject?.projectUuid
                            val turnId = networkSnapshot.activeTurnUuid ?: engineSnapshot.activeTurnUuid
                            if (projId != null && turnId != null) {
                                scope.launch { networkCoordinator.retryFrozenTurnNow(projId, turnId) }
                            }
                        },
                        onPauseAndEdit = {
                            val projId = activeProject?.projectUuid
                            val turnId = engineSnapshot.activeTurnUuid ?: "manual-pause"
                            if (projId != null) {
                                scope.launch { workspaceLocks.pauseTurnForManualEdit(projId, turnId) }
                            }
                        },
                        onAbortAndUnlock = {
                            networkCoordinator.abortTurnByUser()
                            val projId = activeProject?.projectUuid
                            if (projId != null) {
                                val turnToken = TurnLockToken(
                                    projectUuid = projId,
                                    sessionId = engineSnapshot.activeSessionId ?: "active",
                                    turnUuid = engineSnapshot.activeTurnUuid ?: "manual-abort",
                                    issuedAtElapsedMs = monotonicClock.elapsedRealtime(),
                                )
                                scope.launch {
                                    engineRepo.haltActiveTurn(turnToken.turnUuid)
                                    workspaceLocks.releaseAfterAgentTurn(turnToken, TurnEndReason.HALTED_BY_USER)
                                }
                            }
                        },
                    )
                    NonBlockingThermalWarningBanner(
                        state = thermalBannerUi,
                        directives = thermalSnapshot.mitigationDirectives,
                        onSnooze = { thermalMonitor.snoozeCurrentAdvisory() },
                    )
                    LmkdCrashRecoveryBanner(
                        snapshot = lmkdSnapshot,
                        onApproveShellRecovery = {
                            val projId = lmkdSnapshot.projectUuid ?: activeProject?.projectUuid
                            if (projId != null) {
                                scope.launch(Dispatchers.IO) { lmkdCoordinator.approveShellRecoveryAndResume(projId) }
                            }
                        },
                        onApproveFileReview = {
                            val projId = lmkdSnapshot.projectUuid ?: activeProject?.projectUuid
                            if (projId != null) {
                                scope.launch(Dispatchers.IO) { lmkdCoordinator.confirmFileReviewAndResume(projId) }
                            }
                        },
                        onManualResume = {
                            val projId = lmkdSnapshot.projectUuid ?: activeProject?.projectUuid
                            if (projId != null) {
                                scope.launch(Dispatchers.IO) { lmkdCoordinator.manualResumeHaltedRecovery(projId) }
                            }
                        },
                        onAbortRecovery = {
                            val projId = lmkdSnapshot.projectUuid ?: activeProject?.projectUuid
                            if (projId != null) {
                                scope.launch(Dispatchers.IO) { lmkdCoordinator.dismissRecoveryAndUnlock(projId) }
                            }
                        },
                        onReviewDiffFile = { relPath ->
                            val projId = lmkdSnapshot.projectUuid ?: activeProject?.projectUuid
                            if (projId != null) {
                                scope.launch {
                                    if (editorManager.openOrFocusTab(projId, relPath).isSuccess) {
                                        selectedTab = WorkspaceTab.CODE_AND_DIFFS
                                        showDiffView = true
                                    }
                                }
                            }
                        },
                    )
                }
            }
            AdaptiveWorkspaceScaffold(
                modifier = Modifier.weight(1f).fillMaxWidth(),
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
            sideInspectorPane = {
                WorkspaceFileTreeDrawer(
                    nodes = treeNodes,
                    lockState = lockState,
                    onSelectFile = { node ->
                        val projId = activeProject?.projectUuid
                        if (!node.isDirectory && projId != null) {
                            scope.launch {
                                if (editorManager.openOrFocusTab(projId, node.relativePath).isSuccess) {
                                    selectedTab = WorkspaceTab.CODE_AND_DIFFS
                                    showDiffView = false
                                }
                            }
                        }
                    },
                    onContextAction = handleTreeContextAction,
                )
            },
            timelineContent = {
                val sessionDetail by home.observe { it.sessionDetail }
                val homeServer by home.observe { it.server }
                val pendingRequests = sessionDetail?.permissionRequests.orEmpty()
                val firstPermission = pendingRequests.firstOrNull()
                val firstPermissionPair = firstPermission?.let { req ->
                    req to (permissionSeenAt[req.id] ?: monotonicClock.elapsedRealtime())
                }
                val activeDuplicateHold = pendingDuplicateHolds.firstOrNull()

                LaunchedEffect(pendingRequests, homeServer) {
                    val activeIds = pendingRequests.mapTo(HashSet()) { it.id }
                    val nowMs = monotonicClock.elapsedRealtime()
                    val nextMap = permissionSeenAt.filterKeys { it in activeIds }.toMutableMap()
                    for (req in pendingRequests) {
                        nextMap.putIfAbsent(req.id, nowMs)
                    }
                    permissionSeenAt = nextMap
                    if (pendingRequests.isEmpty()) return@LaunchedEffect
                    while (true) {
                        delay(5_000L)
                        for (req in pendingRequests) {
                            val askedAt = nextMap[req.id] ?: nowMs
                            runCatching {
                                permissionCoordinator.evaluateTimeoutAndAutoRejectIfExpired(
                                    server = homeServer,
                                    request = req,
                                    askedAtElapsedMs = askedAt,
                                )
                            }
                        }
                    }
                }

                Column(modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { useOpenVibeTimeline = !useOpenVibeTimeline },
                            modifier = Modifier
                                .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                .testTag("openvibe_toggle_timeline_mode_btn"),
                        ) {
                            Text(if (useOpenVibeTimeline) "Standard View" else "Agent Timeline")
                        }
                    }
                    if (useOpenVibeTimeline) {
                        val timelineEntries = remember(sessionDetail?.items, monotonicClock) {
                            projectSessionTimelineEntries(
                                items = sessionDetail?.items.orEmpty(),
                                fallbackElapsedMs = monotonicClock.elapsedRealtime(),
                            )
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            SessionTimelineLazyList(
                                entries = timelineEntries,
                                reasoningFlow = liveReasoningRepo.preview,
                            )
                        }
                        PromptComposerDock(
                            textFieldState = promptFieldState,
                            isTurnRunning = sessionDetail?.isRunning == true || engineSnapshot.activeTurnUuid != null,
                            pendingPermission = firstPermissionPair,
                            pendingDuplicateHold = activeDuplicateHold,
                            interceptor = activeInterceptor,
                            clock = monotonicClock,
                            onPermissionDecision = { req, reply ->
                                scope.launch {
                                    permissionCoordinator.submitDecision(
                                        server = homeServer,
                                        sessionID = req.sessionID,
                                        requestID = req.id,
                                        reply = reply,
                                    )
                                }
                            },
                            onSendPrompt = { promptText ->
                                val sid = sessionDetail?.session?.id ?: engineSnapshot.activeSessionId
                                if (!sid.isNullOrBlank()) {
                                    scope.launch {
                                        runCatching {
                                            dependency(OpenCodeClient).sendPrompt(
                                                homeServer,
                                                sid,
                                                promptText,
                                                emptyList(),
                                                emptyList(),
                                                "msg_${UUID.randomUUID()}",
                                                OpenCodeDelivery.Steer,
                                            )
                                        }
                                    }
                                }
                            },
                            onHaltTurn = {
                                val turnId = engineSnapshot.activeTurnUuid ?: "manual-halt"
                                val sid = sessionDetail?.session?.id ?: engineSnapshot.activeSessionId
                                scope.launch {
                                    engineRepo.haltActiveTurn(turnId)
                                    if (!sid.isNullOrBlank()) {
                                        runCatching { dependency(OpenCodeClient).interrupt(homeServer, sid) }
                                    }
                                }
                            },
                            modifier = Modifier.imePadding(),
                        )
                    } else {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            MediaView { HomeView(home) }
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (liveReasoningSnapshot.previewText.isNotBlank()) {
                                    LiveReasoningStreamingCard(reasoningFlow = liveReasoningRepo.preview)
                                }
                                if (activeDuplicateHold != null) {
                                    DuplicateToolReplayApprovalCard(
                                        hold = activeDuplicateHold,
                                        interceptor = activeInterceptor,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            codeDiffsContent = {
                val activeTab = openTabs.firstOrNull { it.relativePath == activeTabPath } ?: openTabs.firstOrNull()
                val pauseTurn = {
                    val projId = activeProject?.projectUuid
                    val turnId = engineSnapshot.activeTurnUuid ?: "manual-pause"
                    if (projId != null) {
                        scope.launch { workspaceLocks.pauseTurnForManualEdit(projId, turnId) }
                    }
                }
                val resumeAgent = {
                    val projId = activeProject?.projectUuid
                    val turnId = engineSnapshot.activeTurnUuid ?: "manual-pause"
                    if (projId != null) {
                        scope.launch {
                            workspaceLocks.resumeFromPausedEdit(
                                projId,
                                turnId,
                                PauseReconcileChoice.APPLY_MANUAL_EDITS,
                            )
                        }
                    }
                }
                val abortAndUnlock = {
                    val projId = activeProject?.projectUuid
                    if (projId != null) {
                        val turnToken = TurnLockToken(
                            projectUuid = projId,
                            sessionId = engineSnapshot.activeSessionId ?: "active",
                            turnUuid = engineSnapshot.activeTurnUuid ?: "manual-abort",
                            issuedAtElapsedMs = 0L,
                        )
                        scope.launch {
                            engineRepo.haltActiveTurn(turnToken.turnUuid)
                            workspaceLocks.releaseAfterAgentTurn(turnToken, TurnEndReason.HALTED_BY_USER)
                        }
                    }
                }
                Column(Modifier.fillMaxSize().testTag("openvibe_code_diffs_pane")) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showFilesDrawerSheet = true },
                            modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                        ) {
                            Text("Files (${treeNodes.size})")
                        }
                        if (activeTab != null) {
                            OutlinedButton(
                                onClick = { showDiffView = !showDiffView },
                                modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                            ) {
                                Text(if (showDiffView) "Editor" else "Diff")
                            }
                        }
                        if (unresolvedConflicts.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { showConflictModal = true },
                                modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                            ) {
                                Text("Conflicts (${unresolvedConflicts.size})")
                            }
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        if (showDiffView && activeTab != null) {
                            SideBySideAndUnifiedDiffViewer(
                                relativePath = activeTab.relativePath,
                                beforeText = activeTab.savedDiskContent,
                                afterText = activeTab.content,
                            )
                        } else {
                            ManualCodeEditorScreen(
                                openTabs = openTabs,
                                activeTabPath = activeTabPath,
                                lockState = lockState,
                                noticeMessage = tabCapNotice,
                                onSelectTab = { path ->
                                    val projId = activeProject?.projectUuid ?: return@ManualCodeEditorScreen
                                    scope.launch { editorManager.openOrFocusTab(projId, path) }
                                },
                                onCloseTab = { path -> editorManager.closeTab(path) },
                                onContentChanged = { path, updated -> editorManager.updateTabContent(path, updated) },
                                onSaveTab = { path ->
                                    scope.launch(Dispatchers.IO) {
                                        editorManager.saveTab(path)
                                        treeRefreshTick++
                                    }
                                },
                                onFontSizeChanged = { path, sizeSp -> editorManager.updateFontSize(path, sizeSp) },
                                onPauseAndEdit = { pauseTurn() },
                                onResumeAgent = { resumeAgent() },
                                onAbortAndUnlock = { abortAndUnlock() },
                                onDismissNotice = { editorManager.dismissNotice() },
                            )
                        }
                    }
                    if (showFilesDrawerSheet) {
                        ModalBottomSheet(onDismissRequest = { showFilesDrawerSheet = false }) {
                            Box(Modifier.fillMaxWidth().fillMaxHeight(0.75f)) {
                                WorkspaceFileTreeDrawer(
                                    nodes = treeNodes,
                                    lockState = lockState,
                                    onSelectFile = { node ->
                                        val projId = activeProject?.projectUuid
                                        if (!node.isDirectory && projId != null) {
                                            scope.launch {
                                                if (editorManager.openOrFocusTab(projId, node.relativePath).isSuccess) {
                                                    showDiffView = false
                                                    showFilesDrawerSheet = false
                                                }
                                            }
                                        }
                                    },
                                    onContextAction = handleTreeContextAction,
                                )
                            }
                        }
                    }
                    if (showConflictModal && unresolvedConflicts.isNotEmpty()) {
                        ExternalConflictResolutionModal(
                            conflicts = unresolvedConflicts,
                            onResolveConflict = { conflict, choice ->
                                scope.launch(Dispatchers.IO) {
                                    if (choice == ConflictResolutionChoice.KEEP_INTERNAL) {
                                        dependency(OpenVibeCoreDatabase).workspaceConflictAndLockDao()
                                            .markConflictResolved(conflict.conflictId, exportedToSaf = 0)
                                    } else {
                                        dependency(OpenVibeCoreDatabase).workspaceConflictAndLockDao()
                                            .markConflictResolved(conflict.conflictId, exportedToSaf = 1)
                                    }
                                    treeRefreshTick++
                                }
                            },
                            onAbortAndUnlock = {
                                abortAndUnlock()
                                showConflictModal = false
                            },
                            onDismiss = { showConflictModal = false },
                        )
                    }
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
                            onStageConsoleErrorToPrompt = { fencedBlock ->
                                promptFieldState.edit {
                                    if (length > 0 && !toString().endsWith("\n")) {
                                        append("\n\n")
                                    }
                                    append(fencedBlock)
                                }
                                activePreviewPort = null
                                selectedTab = WorkspaceTab.TIMELINE
                                useOpenVibeTimeline = true
                            },
                            onDismiss = { activePreviewPort = null },
                        )
                    }
                }
            },
        )
        }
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
                    runtimeController.retryBootstrap()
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

private fun scanWorkspaceTreeUiNodes(
    workspaceDir: File,
    targetFileLocks: Map<String, ai.openvibe.android.workspace.lock.ActiveFileLockDescriptor>,
    modifiedPaths: Set<String>,
    conflictPaths: Set<String>,
    syncHeavyDependencies: Boolean,
): List<WorkspaceTreeNodeUi> {
    if (!workspaceDir.isDirectory) return emptyList()
    val result = ArrayList<WorkspaceTreeNodeUi>()
    fun walk(dir: File, relPrefix: String, depth: Int) {
        if (result.size >= 500 || depth > 8) return
        val children = dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: return
        for (child in children) {
            if (result.size >= 500) break
            if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
            if (child.name == ".git" || child.name == ".openvibe") continue
            val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
            result += WorkspaceTreeNodeUi(
                relativePath = rel,
                displayName = child.name,
                isDirectory = child.isDirectory,
                depth = depth,
                badge = WorkspaceFileBadgeResolver.resolveBadge(
                    relativePath = rel,
                    targetLocks = targetFileLocks,
                    modifiedPaths = modifiedPaths,
                    conflictPaths = conflictPaths,
                    syncHeavyDependencies = syncHeavyDependencies,
                ),
            )
            if (child.isDirectory && child.name != "node_modules" && child.name != ".venv") {
                walk(child, rel, depth + 1)
            }
        }
    }
    walk(workspaceDir, "", 0)
    return result
}

private fun projectSessionTimelineEntries(
    items: List<OpenCodeTranscriptItem>,
    fallbackElapsedMs: Long,
): List<SessionTimelineEntry> = items.mapNotNull { item ->
    when (item) {
        is OpenCodeTranscriptItem.UserText -> SessionTimelineEntry.UserPrompt(
            stableId = item.id,
            text = item.text,
        )
        is OpenCodeTranscriptItem.AssistantMarkdown -> {
            val fenceIdx = item.text.indexOf("```")
            if (fenceIdx >= 0) {
                val prose = item.text.substring(0, fenceIdx).trim()
                val tail = item.text.substring(fenceIdx + 3)
                val closeIdx = tail.indexOf("```")
                val codeBlock = if (closeIdx >= 0) {
                    tail.substring(0, closeIdx).substringAfter('\n', tail.substring(0, closeIdx)).trim()
                } else {
                    tail.trim()
                }
                SessionTimelineEntry.AssistantMessage(
                    stableId = item.id,
                    text = prose,
                    codeFenceSample = codeBlock.ifBlank { null },
                )
            } else {
                SessionTimelineEntry.AssistantMessage(
                    stableId = item.id,
                    text = item.text,
                )
            }
        }
        is OpenCodeTranscriptItem.Tool -> {
            val call = item.call
            val normalizedName = when (call.name) {
                "bash" -> "shell"
                "task" -> "subagent"
                else -> call.name
            }
            val uiStatus = when (call.status) {
                OpenCodeToolCall.Status.Streaming,
                OpenCodeToolCall.Status.Running,
                -> ToolExecutionStatus.RUNNING
                OpenCodeToolCall.Status.Completed -> ToolExecutionStatus.COMPLETED
                OpenCodeToolCall.Status.Error -> {
                    if (call.errorType == "permission.rejected") {
                        ToolExecutionStatus.REJECTED
                    } else {
                        ToolExecutionStatus.FAILED
                    }
                }
            }
            val durationMs = if (call.startedAt != null && call.completedAt != null) {
                (call.completedAt!!.toEpochMilli() - call.startedAt!!.toEpochMilli()).coerceAtLeast(0L)
            } else {
                null
            }
            val detail = (call.output + listOfNotNull(call.error)).joinToString("\n").ifBlank { null }
            SessionTimelineEntry.ToolCall(
                stableId = item.id,
                tool = ToolExecutionUiModel(
                    toolCallId = call.callID,
                    toolName = normalizedName,
                    status = uiStatus,
                    startedElapsedMs = fallbackElapsedMs,
                    fixedDurationMs = durationMs,
                    latestStdoutLine = call.output.lastOrNull()?.lineSequence()?.lastOrNull() ?: call.error,
                    detailOutput = detail,
                ),
            )
        }
        is OpenCodeTranscriptItem.Notice -> SessionTimelineEntry.AssistantMessage(
            stableId = item.id,
            text = item.text,
        )
        is OpenCodeTranscriptItem.Info -> SessionTimelineEntry.AssistantMessage(
            stableId = item.id,
            text = item.text,
        )
        is OpenCodeTranscriptItem.RunError -> SessionTimelineEntry.AssistantMessage(
            stableId = item.id,
            text = item.error.message,
        )
        is OpenCodeTranscriptItem.SendFailure -> SessionTimelineEntry.AssistantMessage(
            stableId = item.id,
            text = item.message,
        )
        is OpenCodeTranscriptItem.Reasoning,
        is OpenCodeTranscriptItem.Compaction,
        is OpenCodeTranscriptItem.ModelSwitch,
        is OpenCodeTranscriptItem.RunRetry,
        is OpenCodeTranscriptItem.Undone,
        is OpenCodeTranscriptItem.UserFiles,
        is OpenCodeTranscriptItem.UserImages,
        -> null
    }
}
