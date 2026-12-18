// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.chambers.RemoteChamberProfile
import ai.openvibe.android.core.chambers.RemoteChamberStore
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferences
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.credentials.CredentialCatalogSnapshot
import ai.openvibe.android.credentials.CredentialGrantApprovalRequest
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import ai.openvibe.android.credentials.HostCredentialHelperServer
import ai.openvibe.android.credentials.SshAgentBridgeServer
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.BootstrapUiState
import ai.openvibe.android.engine.bootstrap.EngineBootstrapController
import ai.openvibe.android.engine.bootstrap.GitProxyRule
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.DnsResolverSynchronizer
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.OpenChamberLaunchSpecBuilder
import ai.openvibe.android.engine.runtime.OpenChamberPorts
import ai.openvibe.android.engine.runtime.OpenChamberServerManager
import ai.openvibe.android.engine.runtime.OpenChamberServerState
import ai.openvibe.android.engine.runtime.OpenChamberStartConfig
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.engine.service.EngineControlCommandHandler
import ai.openvibe.android.engine.service.EngineForegroundService
import ai.openvibe.android.engine.service.TelemetryNotificationController
import ai.openvibe.android.guardrails.SystemPromptGuardrailInjector
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.HostGitHttpProxy
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ProxyTurnContext
import ai.openvibe.android.web.OpenChamberWebViewPool
import ai.openvibe.android.web.WebSessionProfiles
import ai.openvibe.android.workspace.direct.DirectPhoneStorageManager
import ai.openvibe.android.workspace.direct.RecentPhoneWorkspace
import ai.openvibe.android.workspace.direct.ResolvedPhoneWorkspace
import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unified OpenVibe runtime coordinator unifying:
 * - Rootfs verification/extraction & cached PRoot self-tests (`EngineBootstrapController`)
 * - Direct All-Files-Access phone folder selection (`DirectPhoneStorageManager`)
 * - Hardware-Keystore-backed provider BYOK + Git credentials (`HostResilienceInterceptor` / `HostGitHttpProxy`)
 * - Single-daemon PRoot `@openchamber/web` (`2.10.2`) + `opencode v2.5.1` (`OpenChamberServerManager`)
 * - Hardware-encrypted Remote Chambers (`RemoteChamberStore`) + profile-isolated `OpenChamberWebViewPool`
 */
class OpenVibeEngineCoordinator(
    private val context: Context,
) {
    private val appFilesRoot = File(context.filesDir, "openvibe")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val coordinatorMutex = Mutex()
    private val notifyCounter = AtomicInteger(409800)

    val prefsRepo by lazy { dependency(OpenVibePreferencesRepository) }
    val vault by lazy { dependency(EncryptedCredentialsVault) }
    val clock by lazy { dependency(MonotonicClock) }
    private val credentialCatalog by lazy { dependency(CredentialVaultCatalogStore) }
    private val credentialHelper by lazy { dependency(HostCredentialHelperServer) }
    private val gitProxy by lazy { dependency(HostGitHttpProxy) }
    private val sshAgent by lazy { dependency(SshAgentBridgeServer) }
    private val engineRepo by lazy {
        EngineControlBridge.lifecycleRepository
            ?: dependency(EngineLifecycleRepository).also { EngineControlBridge.lifecycleRepository = it }
    }

    val storageManager = DirectPhoneStorageManager(context = context)
    val remoteChamberStore by lazy { RemoteChamberStore(vault) }
    val webViewPool = OpenChamberWebViewPool()

    private val extractor by lazy { AssetRootfsVerifyAndExtractor(context = context, filesDir = appFilesRoot) }
    private val selfTester by lazy {
        ProotSeccompSelfTester(
            context = context,
            preferencesRepository = prefsRepo,
            filesDir = appFilesRoot,
        )
    }
    private val bootstrapController by lazy { EngineBootstrapController(extractor, selfTester) }
    private val specBuilder by lazy {
        OpenChamberLaunchSpecBuilder(
            filesDir = appFilesRoot,
            nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
        )
    }
    val serverManager by lazy {
        OpenChamberServerManager(
            filesDir = appFilesRoot,
            specBuilder = specBuilder,
            preferencesRepository = prefsRepo,
            lifecycleRepository = engineRepo,
            scope = scope,
            onDesktopNotification = { ev -> postDesktopNotification(ev.title, ev.body) },
        )
    }

    val bootstrapState: StateFlow<BootstrapUiState> get() = bootstrapController.state
    val serverState: StateFlow<OpenChamberServerState> get() = serverManager.state
    val preferences: Flow<OpenVibePreferences> get() = prefsRepo.preferences
    val remoteChambers: StateFlow<List<RemoteChamberProfile>> get() = remoteChamberStore.chambers
    val credentialCatalogState: StateFlow<CredentialCatalogSnapshot> get() = credentialCatalog.catalog

    private val _hasAllFilesAccess = MutableStateFlow(storageManager.hasAllFilesAccess())
    val hasAllFilesAccess: StateFlow<Boolean> = _hasAllFilesAccess.asStateFlow()

    private val guestHomeDir: File
        get() = File(appFilesRoot, "runtime/guest_home").apply { mkdirs() }

    private val _activeWorkspace = MutableStateFlow(
        storageManager.resolveWorkspaceBinding(OpenVibePreferencesRepository.DEFAULT_PHONE_WORKSPACE_PATH, guestHomeDir),
    )
    val activeWorkspace: StateFlow<ResolvedPhoneWorkspace> = _activeWorkspace.asStateFlow()

    private val _recentWorkspaces = MutableStateFlow<List<RecentPhoneWorkspace>>(emptyList())
    val recentWorkspaces: StateFlow<List<RecentPhoneWorkspace>> = _recentWorkspaces.asStateFlow()

    private val _apiKeyPresence = MutableStateFlow<Map<ApiProfile, Boolean>>(emptyMap())
    val apiKeyPresence: StateFlow<Map<ApiProfile, Boolean>> = _apiKeyPresence.asStateFlow()

    private val _pendingCredentialGrants = MutableStateFlow<List<CredentialGrantApprovalRequest>>(emptyList())
    val pendingCredentialGrants: StateFlow<List<CredentialGrantApprovalRequest>> = _pendingCredentialGrants.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()

    @Volatile
    private var activeInterceptor: HostResilienceInterceptor? = null

    fun clearNotice() {
        _lastNotice.value = null
    }

    suspend fun initializeStateOnly() {
        _hasAllFilesAccess.value = storageManager.hasAllFilesAccess()
        if (_hasAllFilesAccess.value) {
            storageManager.ensureDefaultWorkspaceExists()
        }
        val prefs = prefsRepo.current()
        _activeWorkspace.value = storageManager.resolveWorkspaceBinding(prefs.activeWorkspaceHostPath, guestHomeDir)
        _recentWorkspaces.value = ensureBaselineRecents(
            storageManager.parseRecentWorkspaces(prefs.recentWorkspacePathsJson),
        )
        remoteChamberStore.load()
        refreshApiKeyPresence()
    }

    suspend fun bootAndStartLocalIfNeeded(forceRestart: Boolean = false): Result<OpenChamberServerState.Running> =
        coordinatorMutex.withLock {
            initializeStateOnly()
            startLocalEngineLocked(forceRestart = forceRestart)
        }

    suspend fun refreshStorageAccessAndReconcile() = coordinatorMutex.withLock {
        val prev = _hasAllFilesAccess.value
        val now = storageManager.hasAllFilesAccess()
        _hasAllFilesAccess.value = now
        if (now) {
            storageManager.ensureDefaultWorkspaceExists()
        }
        val prefs = prefsRepo.current()
        val resolved = storageManager.resolveWorkspaceBinding(prefs.activeWorkspaceHostPath, guestHomeDir)
        _activeWorkspace.value = resolved
        if (!prev && now && !resolved.isPrivateGuest) {
            // Permission was just granted; restart local server with real phone folder bind
            if (bootstrapController.state.value is BootstrapUiState.Ready) {
                startLocalEngineLocked(forceRestart = true)
            }
        }
    }

    suspend fun selectPhoneFolderTreeUri(treeUri: Uri): Result<ResolvedPhoneWorkspace> =
        coordinatorMutex.withLock {
            val posixPath = storageManager.resolveDocumentTreeUriToPosixPath(treeUri)
                ?: return@withLock Result.failure(
                    IllegalArgumentException("Please select a local folder inside phone storage or SD card. Cloud, virtual, and restricted system folders (Android/data, Android/obb) are not supported."),
                )
            applyWorkspaceSelectionLocked(posixPath)
        }

    suspend fun selectWorkspacePath(path: String): Result<ResolvedPhoneWorkspace> =
        coordinatorMutex.withLock {
            applyWorkspaceSelectionLocked(path)
        }

    private suspend fun applyWorkspaceSelectionLocked(path: String): Result<ResolvedPhoneWorkspace> {
        _hasAllFilesAccess.value = storageManager.hasAllFilesAccess()
        prefsRepo.setActiveWorkspaceHostPath(path)
        prefsRepo.setActiveChamberTargetId(RemoteChamberStore.LOCAL_CHAMBER_ID)
        val prefs = prefsRepo.current()
        val isPrivate = path == DirectPhoneStorageManager.GUEST_PRIVATE_PATH ||
            path == DirectPhoneStorageManager.GUEST_PRIVATE_SENTINEL
        val updatedRecentsJson = storageManager.recordRecentWorkspace(
            currentJson = prefs.recentWorkspacePathsJson,
            path = path,
            isPrivateGuest = isPrivate,
        )
        prefsRepo.setRecentWorkspacePathsJson(updatedRecentsJson)
        val resolved = storageManager.resolveWorkspaceBinding(path, guestHomeDir)
        _activeWorkspace.value = resolved
        _recentWorkspaces.value = ensureBaselineRecents(storageManager.parseRecentWorkspaces(updatedRecentsJson))

        if (resolved.missingAllFilesPermission) {
            _lastNotice.value = "Grant All Files Access to work directly inside $path. Using ~/projects-private for now."
        }
        startLocalEngineLocked(forceRestart = true)
        return Result.success(resolved)
    }

    suspend fun restartLocalEngine(): Result<OpenChamberServerState.Running> = coordinatorMutex.withLock {
        startLocalEngineLocked(forceRestart = true)
    }

    suspend fun stopLocalEngine() = coordinatorMutex.withLock {
        serverManager.stop()
        teardownProxiesLocked()
    }

    suspend fun repairRuntimeRootfs(): Result<OpenChamberServerState.Running> = coordinatorMutex.withLock {
        serverManager.stop()
        teardownProxiesLocked()
        val resetRes = bootstrapController.resetAndReextractRootfs()
        if (resetRes.isFailure) {
            return@withLock Result.failure(resetRes.exceptionOrNull() ?: IllegalStateException("Rootfs repair failed"))
        }
        startLocalEngineLocked(forceRestart = true)
    }

    suspend fun saveProviderSecret(profile: ApiProfile, secret: String) {
        val slot = slotForProfile(profile) ?: return
        val clean = secret.trim()
        if (clean.isEmpty()) {
            vault.removeSecret(slot)
        } else {
            vault.putSecret(slot, clean)
        }
        refreshApiKeyPresence()
    }

    suspend fun updateProviderAndModel(
        profile: ApiProfile,
        activeModelId: String,
        customBaseUrl: String? = null,
        allowLanCustomByok: Boolean = false,
    ) {
        prefsRepo.setApiProfile(profile)
        prefsRepo.setActiveModelId(activeModelId.trim())
        if (profile == ApiProfile.CUSTOM_OPENAI_BYOK) {
            prefsRepo.setCustomByokConfig(customBaseUrl, allowLanCustomByok)
        }
        if (serverState.value is OpenChamberServerState.Running) {
            restartLocalEngine()
        }
    }

    suspend fun saveGitPat(host: String, username: String, pat: String): Result<Unit> = runCatching {
        val cleanHost = host.trim().lowercase().ifEmpty { "github.com" }
        val cleanUser = username.trim().ifEmpty { "x-access-token" }
        val chars = pat.trim().toCharArray()
        require(chars.isNotEmpty()) { "Personal Access Token must not be empty" }
        credentialCatalog.saveGitHttpsCredential(
            label = "OpenVibe $cleanHost",
            username = cleanUser,
            allowedHosts = setOf(cleanHost),
            rawPat = chars,
        )
    }

    suspend fun removeGitPat(credId: String) {
        credentialCatalog.removeGitCredential(credId)
    }

    fun trimInactiveWebViews(keepActiveTarget: String? = null) {
        webViewPool.evictInactive(keepActiveTarget)
    }

    suspend fun upsertRemoteChamber(
        id: String?,
        name: String,
        baseUrl: String,
        username: String,
        password: String?,
        clearExistingPassword: Boolean,
        allowInsecureHttp: Boolean,
        defaultDirectory: String,
    ): Result<RemoteChamberProfile> {
        val result = remoteChamberStore.upsertChamber(
            id = id,
            name = name,
            rawBaseUrl = baseUrl,
            username = username,
            password = password,
            clearExistingPassword = clearExistingPassword,
            allowInsecureHttp = allowInsecureHttp,
            defaultDirectory = defaultDirectory,
        )
        result.onSuccess { chamber ->
            webViewPool.evict(chamber.id)
        }
        return result
    }

    suspend fun deleteRemoteChamber(id: String) {
        val originUrl = remoteChambers.value.firstOrNull { it.id == id }?.baseUrl
        webViewPool.evict(id)
        WebSessionProfiles.deleteRemoteProfile(id, originUrl)
        remoteChamberStore.deleteChamber(id)
        if (prefsRepo.current().activeChamberTargetId == id) {
            prefsRepo.setActiveChamberTargetId(RemoteChamberStore.LOCAL_CHAMBER_ID)
        }
    }

    suspend fun selectTarget(targetId: String) {
        prefsRepo.setActiveChamberTargetId(targetId)
        if (targetId != RemoteChamberStore.LOCAL_CHAMBER_ID) {
            remoteChamberStore.markUsed(targetId)
        }
    }

    fun resolveCredentialGrant(requestId: String, approved: Boolean) {
        credentialHelper.resolveApproval(requestId, approved)
        _pendingCredentialGrants.value = _pendingCredentialGrants.value.filterNot { it.requestId == requestId }
    }

    fun recentLogs(limit: Int = 200): List<String> = serverManager.logsSnapshot(limit)

    private suspend fun startLocalEngineLocked(forceRestart: Boolean): Result<OpenChamberServerState.Running> {
        runCatching {
            ContextCompat.startForegroundService(context, EngineForegroundService.startServiceIntent(context))
        }

        val readyResult = bootstrapController.ensureReady()
        if (readyResult.isFailure) {
            val err = readyResult.exceptionOrNull() ?: IllegalStateException("Engine bootstrap failed")
            return Result.failure(err)
        }

        val prefs = prefsRepo.current()
        val resolvedWorkspace = storageManager.resolveWorkspaceBinding(prefs.activeWorkspaceHostPath, guestHomeDir)
        _activeWorkspace.value = resolvedWorkspace

        val existing = serverManager.state.value
        if (!forceRestart && existing is OpenChamberServerState.Running && existing.workspaceGuestDir == resolvedWorkspace.guestWorkDir) {
            return Result.success(existing)
        }

        val cm = context.getSystemService(ConnectivityManager::class.java)
        DnsResolverSynchronizer.refreshDnsFromNetwork(
            extractor.rootfsDir,
            cm?.activeNetwork?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() },
        )

        teardownProxiesLocked()

        val activeId = resolvedWorkspace.guestWorkDir.replace('/', '_').trim('_').ifEmpty { "default" }
        credentialHelper.activeProjectUuidLookup = { activeId }
        sshAgent.activeProjectUuidLookup = { activeId }
        credentialHelper.approvalListener = { req ->
            _pendingCredentialGrants.value = _pendingCredentialGrants.value
                .filterNot { it.requestId == req.requestId } + req
        }

        val ports = LoopbackPortAllocator.allocateZone1Ports()
        val proxyToken = ProotCommandSpecificationBuilder.generate256BitBase64UrlSecret()

        credentialHelper.start()
        gitProxy.startListening(ports.gitProxyPort)
        sshAgent.start()

        val rulesText = loadRuntimeRulesText()
        val workspaceHostFile = File(resolvedWorkspace.hostPath)
        val interceptor = HostResilienceInterceptor(
            credentialsVault = vault,
            preferencesRepository = prefsRepo,
            guardrailInjector = SystemPromptGuardrailInjector(rulesTextProvider = { rulesText }),
            snapshotSealer = FrozenRequestSnapshotSealer(appFilesRoot),
            walRecorder = PreFlushToolWalRecorder(
                filesDir = appFilesRoot,
                workspaceRootResolver = { workspaceHostFile },
            ),
            clock = clock,
            turnContextProvider = {
                ProxyTurnContext(
                    projectUuid = activeId,
                    turnUuid = "turn-${clock.elapsedRealtime()}",
                )
            },
        )
        val interceptorPort = interceptor.startListening(ports.interceptorPort, proxyToken)
        activeInterceptor = interceptor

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
            projectWorkspaceDir = workspaceHostFile,
            includeWorkspaceAgentsMd = false,
        )

        installControlBridgeHandler()

        val gitProxyRules = listOf(
            GitProxyRule(gitProxyPort = ports.gitProxyPort, allowedHost = "github.com"),
            GitProxyRule(gitProxyPort = ports.gitProxyPort, allowedHost = "gitlab.com"),
        )
        val startConfig = OpenChamberStartConfig(
            synthesizedConfig = cfg,
            workspaceGuestDir = resolvedWorkspace.guestWorkDir,
            workspaceHostDir = resolvedWorkspace.hostPath,
            extraBindMounts = resolvedWorkspace.extraBindSpecs.map { it.hostPath to it.guestPath },
            gitProxyRules = gitProxyRules,
            totalRamBytes = totalRamBytes,
        )
        return if (forceRestart) {
            serverManager.restart(startConfig)
        } else {
            serverManager.startOrReuse(startConfig)
        }
    }

    private fun installControlBridgeHandler() {
        EngineControlBridge.commandHandler = object : EngineControlCommandHandler {
            override fun onHaltAgent(turnUuid: String?) = Unit
            override fun onRetryFrozenTurn(turnUuid: String?) = Unit
            override fun onAbortFrozenTurn(turnUuid: String?) = Unit
            override fun onApprovePermission(turnUuid: String?) = Unit
            override fun onRejectPermission(turnUuid: String?) = Unit
            override fun onShutdownEngineIdle() {
                scope.launch {
                    coordinatorMutex.withLock {
                        serverManager.stop()
                        teardownProxiesLocked()
                    }
                    engineRepo.transitionState(EngineRuntimeState.STOPPED) {
                        it.copy(actionLine = "Engine stopped")
                    }
                }
            }
        }
    }

    private fun teardownProxiesLocked() {
        activeInterceptor?.stopListening()
        activeInterceptor = null
        runCatching { gitProxy.stop() }
        runCatching { sshAgent.stop() }
        runCatching { credentialHelper.stop() }
        _pendingCredentialGrants.value = emptyList()
    }

    private suspend fun refreshApiKeyPresence() {
        val slots = vault.listSlots()
        _apiKeyPresence.value = ApiProfile.entries.associateWith { profile ->
            val s = slotForProfile(profile)
            s == null || s in slots
        }
    }

    private fun ensureBaselineRecents(existing: List<RecentPhoneWorkspace>): List<RecentPhoneWorkspace> {
        val defaults = listOf(
            RecentPhoneWorkspace(
                path = storageManager.defaultWorkspacePath(),
                label = "OpenVibe/projects (Default)",
                isPrivateGuest = false,
            ),
            RecentPhoneWorkspace(
                path = DirectPhoneStorageManager.GUEST_PRIVATE_PATH,
                label = "Private Sandbox",
                isPrivateGuest = true,
            ),
        )
        return (existing + defaults).distinctBy { it.path }
    }

    private fun slotForProfile(profile: ApiProfile): String? = when (profile) {
        ApiProfile.ZEN_FREE_TIER -> null
        ApiProfile.ZEN_PRO_BYOK -> EncryptedCredentialsVault.SLOT_ZEN_PRO_KEY
        ApiProfile.ANTHROPIC_BYOK -> EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY
        ApiProfile.OPENAI_BYOK -> EncryptedCredentialsVault.SLOT_OPENAI_KEY
        ApiProfile.GEMINI_BYOK -> EncryptedCredentialsVault.SLOT_GEMINI_KEY
        ApiProfile.OPENROUTER_BYOK -> EncryptedCredentialsVault.SLOT_OPENROUTER_KEY
        ApiProfile.CUSTOM_OPENAI_BYOK -> EncryptedCredentialsVault.SLOT_CUSTOM_OPENAI_KEY
    }

    private fun postDesktopNotification(title: String, body: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val controller = TelemetryNotificationController(context)
        controller.ensureChannelsCreated()
        val notification = NotificationCompat.Builder(context, TelemetryNotificationController.CHANNEL_CRITICAL_ALERTS)
            .setSmallIcon(ai.openvibe.android.engine.R.drawable.ic_stat_openvibe_working)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(notifyCounter.incrementAndGet(), notification)
        }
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

    companion object Key : DependencyKey<OpenVibeEngineCoordinator> {
        override val liveValue: OpenVibeEngineCoordinator by lazy {
            OpenVibeEngineCoordinator(dependency(AppContext))
        }
    }
}
