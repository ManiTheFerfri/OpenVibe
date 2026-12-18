// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.credentials.CredentialGrantApprovalRequest
import ai.openvibe.android.credentials.HostCredentialHelperServer
import ai.openvibe.android.credentials.SshAgentBridgeServer
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.BootstrapFailureException
import ai.openvibe.android.engine.bootstrap.BootstrapFailureReason
import ai.openvibe.android.engine.bootstrap.BootstrapUiState
import ai.openvibe.android.engine.bootstrap.EngineBootstrapController
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.DnsResolverSynchronizer
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.HandshakeWaitOutcome
import ai.openvibe.android.engine.runtime.ManagedDaemonHandle
import ai.openvibe.android.engine.runtime.ProcessTreeSupervisor
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.engine.service.EngineControlCommandHandler
import ai.openvibe.android.engine.service.EngineForegroundService
import ai.openvibe.android.guardrails.SystemPromptGuardrailInjector
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.HostGitHttpProxy
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.network.proxy.NetworkResilienceCoordinator
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ProxyTurnContext
import ai.openvibe.android.recovery.LmkdRecoveryCoordinator
import ai.openvibe.android.workspace.lock.TurnEndReason
import ai.openvibe.android.workspace.lock.TurnLockToken
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * End-to-end Zone-1 runtime orchestrator wiring bootstrap (`AssetRootfsVerifyAndExtractor` +
 * `ProotSeccompSelfTester`), LMKD crash recovery (`LmkdRecoveryCoordinator`), Zone-1 IPC/brokers
 * (`HostCredentialHelperServer`, `HostGitHttpProxy`, `SshAgentBridgeServer`), API resilience
 * proxy (`HostResilienceInterceptor`), `GuestConfigSynthesizer`, and `ProcessTreeSupervisor`
 * -> `OpenCodeServer.embeddedLocalServer` (`FINAL_GATE`).
 */
class EmbeddedEngineRuntimeController(
    private val context: Context,
    private val engineRepoOverride: EngineLifecycleRepository? = null,
    private val bootstrapControllerOverride: EngineBootstrapController? = null,
) {
    private val appFilesRoot = File(context.filesDir, "openvibe")
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimeMutex = Mutex()

    private val prefsRepo by lazy { dependency(OpenVibePreferencesRepository) }
    private val vault by lazy { dependency(EncryptedCredentialsVault) }
    private val db by lazy { dependency(OpenVibeCoreDatabase) }
    private val clock by lazy { dependency(MonotonicClock) }
    private val workspaceLocks by lazy { dependency(WorkspaceLockCoordinator) }
    private val engineRepo by lazy {
        engineRepoOverride
            ?: EngineControlBridge.lifecycleRepository
            ?: dependency(EngineLifecycleRepository).also { EngineControlBridge.lifecycleRepository = it }
    }
    private val networkCoordinator by lazy { dependency(NetworkResilienceCoordinator) }
    private val lmkdCoordinator by lazy { dependency(LmkdRecoveryCoordinator) }
    private val credentialHelper by lazy { dependency(HostCredentialHelperServer) }
    private val gitProxy by lazy { dependency(HostGitHttpProxy) }
    private val sshAgent by lazy { dependency(SshAgentBridgeServer) }

    private val extractor by lazy { AssetRootfsVerifyAndExtractor(context = context, filesDir = appFilesRoot) }
    private val selfTester by lazy { ProotSeccompSelfTester(context = context, preferencesRepository = prefsRepo, filesDir = appFilesRoot) }
    private val bootstrapController by lazy { bootstrapControllerOverride ?: EngineBootstrapController(extractor, selfTester) }

    private val _activeInterceptor = MutableStateFlow<HostResilienceInterceptor?>(null)
    val activeInterceptor: StateFlow<HostResilienceInterceptor?> = _activeInterceptor.asStateFlow()

    private val _pendingCredentialGrants = MutableStateFlow<List<CredentialGrantApprovalRequest>>(emptyList())
    val pendingCredentialGrants: StateFlow<List<CredentialGrantApprovalRequest>> = _pendingCredentialGrants.asStateFlow()

    @Volatile
    private var activeDaemonHandle: ManagedDaemonHandle? = null

    @Volatile
    private var activeProjectUuid: String? = null

    val currentDaemonPid: Int?
        get() = activeDaemonHandle?.prootPid

    val bootstrapState: StateFlow<BootstrapUiState>
        get() = bootstrapController.state

    suspend fun bootstrapIfNeeded(): Result<BootstrapUiState.Ready> = runtimeMutex.withLock {
        runBootstrapInternal(retryMode = false)
    }

    suspend fun retryBootstrap(): Result<BootstrapUiState.Ready> = runtimeMutex.withLock {
        runBootstrapInternal(retryMode = true)
    }

    private suspend fun runBootstrapInternal(retryMode: Boolean): Result<BootstrapUiState.Ready> = withContext(Dispatchers.IO) {
        val observerJob: Job = controllerScope.launch {
            bootstrapController.state.collect { state ->
                syncEngineRepoFromBootstrapState(state)
            }
        }
        val result = try {
            if (retryMode) bootstrapController.retryBootstrap() else bootstrapController.ensureReady()
        } finally {
            // Drain/stop the live progress observer BEFORE syncing the terminal state so
            // it can never lag behind or overwrite READY_IDLE / BOOTSTRAP_FAILED.
            observerJob.cancelAndJoin()
        }
        result.fold(
            onSuccess = { ready -> syncEngineRepoFromBootstrapState(ready) },
            onFailure = { error ->
                val failure = (error as? BootstrapFailureException)
                    ?: BootstrapFailureException(
                        BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                        error.message ?: "Embedded engine bootstrap failed",
                        cause = error,
                    )
                syncEngineRepoFromBootstrapState(
                    BootstrapUiState.Failed(
                        reason = failure.reason,
                        message = failure.message ?: failure.reason.name,
                        missingBytes = failure.missingBytes,
                    ),
                )
            },
        )
        result
    }

    private suspend fun syncEngineRepoFromBootstrapState(state: BootstrapUiState) {
        when (state) {
            BootstrapUiState.Idle -> Unit
            is BootstrapUiState.Verifying -> engineRepo.transitionState(EngineRuntimeState.VERIFYING_ROOTFS) {
                it.copy(actionLine = state.message)
            }
            is BootstrapUiState.Extracting -> engineRepo.transitionState(EngineRuntimeState.EXTRACTING_ROOTFS) {
                it.copy(actionLine = "Extracting runtime (${state.progress.extractedEntries} entries)...")
            }
            is BootstrapUiState.Failed -> engineRepo.transitionState(EngineRuntimeState.BOOTSTRAP_FAILED) {
                it.copy(bootstrapFailureReason = state.reason, actionLine = state.message)
            }
            is BootstrapUiState.Ready -> {
                if (activeDaemonHandle == null && engineRepo.snapshot.value.runtimeState != EngineRuntimeState.READY_IDLE) {
                    engineRepo.transitionState(EngineRuntimeState.READY_IDLE) {
                        it.copy(bootstrapFailureReason = null, actionLine = "Ready — select a project folder")
                    }
                }
            }
        }
    }

    suspend fun launchProject(
        projectUuid: String,
        projectDisplayName: String,
        confirmedIfActive: Boolean = true,
    ): Result<OpenCodeServer> = runtimeMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                runCatching {
                    ContextCompat.startForegroundService(context, EngineForegroundService.startServiceIntent(context))
                }

                // Check for an unclosed turn requiring LMKD forensics/crash recovery before spawning.
                val hasOpenTurn = db.agentTurnLedgerDao().listForProject(projectUuid)
                    .any { !it.turnLifecycleStatus.isTerminalForRetention }
                if (hasOpenTurn) {
                    lmkdCoordinator.coordinateRecoveryIfNeeded(projectUuid)
                }

                val ready = runBootstrapInternal(retryMode = false).getOrThrow()

                engineRepo.switchActiveProject(
                    newProjectUuid = projectUuid,
                    newProjectDisplayName = projectDisplayName,
                    confirmedIfActive = confirmedIfActive,
                    onTeardownDaemon = { teardownUnlocked() },
                ).getOrThrow()

                activeProjectUuid = projectUuid
                credentialHelper.activeProjectUuidLookup = { activeProjectUuid ?: projectUuid }
                sshAgent.activeProjectUuidLookup = { activeProjectUuid ?: projectUuid }
                credentialHelper.approvalListener = { req ->
                    _pendingCredentialGrants.value = _pendingCredentialGrants.value
                        .filterNot { it.requestId == req.requestId } + req
                }

                val cm = context.getSystemService(ConnectivityManager::class.java)
                DnsResolverSynchronizer.refreshDnsFromNetwork(
                    extractor.rootfsDir,
                    cm?.activeNetwork?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() },
                )

                val ports = LoopbackPortAllocator.allocateZone1Ports()
                val proxyToken = ProotCommandSpecificationBuilder.generate256BitBase64UrlSecret()

                credentialHelper.start()
                gitProxy.startListening(ports.gitProxyPort)
                sshAgent.start()

                val rulesText = loadRuntimeRulesText()
                val workspaceProjectDir = File(File(appFilesRoot, "workspace"), projectUuid).apply { mkdirs() }
                val interceptor = HostResilienceInterceptor(
                    credentialsVault = vault,
                    preferencesRepository = prefsRepo,
                    guardrailInjector = SystemPromptGuardrailInjector(rulesTextProvider = { rulesText }),
                    snapshotSealer = FrozenRequestSnapshotSealer(appFilesRoot),
                    walRecorder = PreFlushToolWalRecorder(
                        filesDir = appFilesRoot,
                        workspaceRootResolver = { workspaceProjectDir },
                    ),
                    clock = clock,
                    turnContextProvider = {
                        val snap = engineRepo.snapshot.value
                        ProxyTurnContext(
                            projectUuid = activeProjectUuid ?: projectUuid,
                            turnUuid = snap.activeTurnUuid ?: "turn-${clock.elapsedRealtime()}",
                        )
                    },
                )
                val interceptorPort = interceptor.startListening(ports.interceptorPort, proxyToken)
                _activeInterceptor.value = interceptor

                val prefs = prefsRepo.current()
                val totalRamBytes = readTotalRamBytes()
                val synth = GuestConfigSynthesizer { rulesText }
                val cfg = synth.synthesizeOpenCodeV2Config(
                    interceptorPort = interceptorPort,
                    proxyToken = proxyToken,
                    activeProfile = prefs.apiProfile,
                    activeModelId = prefs.activeModelId.ifBlank { GuestConfigSynthesizer.defaultModelFor(prefs.apiProfile) },
                    enableExperimentalLsp = prefs.enableExperimentalLspHighRam,
                    totalRamBytes = totalRamBytes,
                    guestConfigDir = File(appFilesRoot, "runtime/guest_config"),
                    projectWorkspaceDir = workspaceProjectDir,
                    includeWorkspaceAgentsMd = true,
                )

                engineRepo.transitionState(EngineRuntimeState.SPAWNING_PROOT_DAEMON) {
                    it.copy(actionLine = "Starting local OpenCode daemon...")
                }

                val specBuilder = ProotCommandSpecificationBuilder(
                    filesDir = appFilesRoot,
                    nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
                )
                val spec = specBuilder.buildLaunchSpec(
                    activeProjectUuid = projectUuid,
                    synthesizedConfig = cfg,
                    proxyToken = proxyToken,
                    totalRamBytes = totalRamBytes,
                    disableSeccompCompat = ready.selfTest.prootNoSeccompCompat,
                    useLifelineStdinDup = true,
                )

                val supervisor = ProcessTreeSupervisor(filesDir = appFilesRoot, clock = clock)
                val handle = supervisor.spawnDaemon(spec)
                activeDaemonHandle = handle

                engineRepo.transitionState(EngineRuntimeState.AWAITING_HANDSHAKE) {
                    it.copy(actionLine = "Waiting for OpenCode v2.5.1 handshake...")
                }
                val handshake = supervisor.awaitHandshake(
                    handle = handle,
                    transport = OpenCodeTransport.liveValue,
                    timeoutMs = ProcessTreeSupervisor.COLD_BOOT_HANDSHAKE_TIMEOUT_MS,
                )
                if (handshake != HandshakeWaitOutcome.READY) {
                    teardownUnlocked()
                    engineRepo.transitionState(EngineRuntimeState.BOOTSTRAP_FAILED) {
                        it.copy(
                            bootstrapFailureReason = BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                            actionLine = "OpenCode handshake failed ($handshake)",
                        )
                    }
                    throw IllegalStateException("Embedded OpenCode handshake failed: $handshake")
                }

                installEngineControlHandler()
                engineRepo.transitionState(EngineRuntimeState.READY_IDLE) {
                    it.copy(bootstrapFailureReason = null, actionLine = "OpenCode v2.5.1 ready")
                }
                OpenCodeServer.embeddedLocalServer(password = spec.opencodePassword)
            }
        }
    }

    fun resolveCredentialGrant(requestId: String, approved: Boolean) {
        credentialHelper.resolveApproval(requestId, approved)
        _pendingCredentialGrants.value = _pendingCredentialGrants.value.filterNot { it.requestId == requestId }
    }

    suspend fun shutdownEngine(): Unit = runtimeMutex.withLock {
        withContext(Dispatchers.IO) { teardownUnlocked() }
    }

    private fun installEngineControlHandler() {
        EngineControlBridge.commandHandler = object : EngineControlCommandHandler {
            override fun onHaltAgent(turnUuid: String?) {
                controllerScope.launch {
                    val id = turnUuid ?: engineRepo.snapshot.value.activeTurnUuid ?: "manual-halt"
                    engineRepo.haltActiveTurn(id)
                }
            }

            override fun onRetryFrozenTurn(turnUuid: String?) {
                val projId = activeProjectUuid ?: return
                val id = turnUuid ?: engineRepo.snapshot.value.activeTurnUuid ?: return
                controllerScope.launch { networkCoordinator.retryFrozenTurnNow(projId, id) }
            }

            override fun onAbortFrozenTurn(turnUuid: String?) {
                networkCoordinator.abortTurnByUser()
                val projId = activeProjectUuid ?: return
                val token = TurnLockToken(
                    projectUuid = projId,
                    sessionId = engineRepo.snapshot.value.activeSessionId ?: "active",
                    turnUuid = turnUuid ?: engineRepo.snapshot.value.activeTurnUuid ?: "manual-abort",
                    issuedAtElapsedMs = clock.elapsedRealtime(),
                )
                controllerScope.launch {
                    engineRepo.haltActiveTurn(token.turnUuid)
                    workspaceLocks.releaseAfterAgentTurn(token, TurnEndReason.HALTED_BY_USER)
                }
            }

            override fun onApprovePermission(turnUuid: String?) = Unit
            override fun onRejectPermission(turnUuid: String?) = Unit

            override fun onShutdownEngineIdle() {
                controllerScope.launch {
                    runtimeMutex.withLock { teardownUnlocked() }
                    engineRepo.transitionState(EngineRuntimeState.STOPPED)
                }
            }
        }
    }

    private fun teardownUnlocked() {
        _activeInterceptor.value?.stopListening()
        _activeInterceptor.value = null
        activeDaemonHandle?.terminateCleanly()
        activeDaemonHandle = null
        OpenCodeTransport.clearAfUnixBridge()
        runCatching { gitProxy.stop() }
        runCatching { sshAgent.stop() }
        runCatching { credentialHelper.stop() }
        _pendingCredentialGrants.value = emptyList()
    }

    private fun loadRuntimeRulesText(): String = runCatching {
        context.assets.open("guardrails/OPENVIBE_RUNTIME_RULES.md").bufferedReader().use { it.readText() }
    }.getOrDefault("")

    private fun readTotalRamBytes(): Long {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        return info.totalMem
    }

    companion object Key : DependencyKey<EmbeddedEngineRuntimeController> {
        override val liveValue: EmbeddedEngineRuntimeController by lazy {
            EmbeddedEngineRuntimeController(dependency(AppContext))
        }
    }
}
