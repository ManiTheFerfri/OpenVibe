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
import ai.openvibe.android.recovery.CrashCauseCategory
import ai.openvibe.android.recovery.LmkdForensicsCollector
import ai.openvibe.android.web.OpenChamberModelVisibilitySync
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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    private val visibilitySyncMutex = Mutex()
    private val retryOnReadyJob = AtomicReference<Job?>(null)
    private val notifyRingIndex = AtomicInteger(0)
    private val lastDesktopNotifyElapsedMs = AtomicLong(0L)
    private val turnSequence = AtomicLong(0L)

    @Volatile
    var activeChamberTargetId: String = RemoteChamberStore.LOCAL_CHAMBER_ID
        private set

    private val telemetryNotifications by lazy {
        TelemetryNotificationController(context, clock).also { it.ensureChannelsCreated() }
    }
    private val forensicsCollector by lazy {
        LmkdForensicsCollector(context, prefsRepo, clock)
    }
    @Volatile
    private var coldStartExitChecked = false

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
            clock = clock,
        )
    }

    val bootstrapState: StateFlow<BootstrapUiState> get() = bootstrapController.state
    val serverState: StateFlow<OpenChamberServerState> get() = serverManager.state
    val preferences: Flow<OpenVibePreferences> get() = prefsRepo.preferences
    val remoteChambers: StateFlow<List<RemoteChamberProfile>> get() = remoteChamberStore.chambers
    private val _remoteChambersLoaded = MutableStateFlow(false)
    val remoteChambersLoaded: StateFlow<Boolean> = _remoteChambersLoaded.asStateFlow()
    val credentialCatalogState: StateFlow<CredentialCatalogSnapshot> get() = credentialCatalog.catalog

    private val _hasAllFilesAccess = MutableStateFlow(storageManager.hasAllFilesAccess())
    val hasAllFilesAccess: StateFlow<Boolean> = _hasAllFilesAccess.asStateFlow()

    private val guestHomeDir: File
        get() = File(appFilesRoot, "runtime/guest_home").also { it.mkdirs() }

    private val openChamberSettingsFile: File
        get() = File(guestHomeDir, ".config/openchamber/settings.json")

    private val _activeWorkspace = MutableStateFlow(
        ResolvedPhoneWorkspace(
            requestedPath = OpenVibePreferencesRepository.DEFAULT_PHONE_WORKSPACE_PATH,
            hostPath = OpenVibePreferencesRepository.DEFAULT_PHONE_WORKSPACE_PATH,
            guestWorkDir = OpenVibePreferencesRepository.DEFAULT_PHONE_WORKSPACE_PATH,
            displayLabel = "OpenVibe/projects",
            isPrivateGuest = false,
            extraBindSpecs = emptyList(),
            missingAllFilesPermission = !_hasAllFilesAccess.value,
        ),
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

    suspend fun initializeStateOnly() = withContext(Dispatchers.IO) {
        _hasAllFilesAccess.value = storageManager.hasAllFilesAccess()
        if (_hasAllFilesAccess.value) {
            storageManager.ensureDefaultWorkspaceExists().onFailure { err ->
                Log.w(TAG, "Unable to create default workspace directory", err)
                _lastNotice.value = "Could not create default workspace folder: ${err.message ?: err.javaClass.simpleName}"
            }
        }
        val prefs = prefsRepo.current()
        activeChamberTargetId = prefs.activeChamberTargetId.ifBlank { RemoteChamberStore.LOCAL_CHAMBER_ID }
        _activeWorkspace.value = storageManager.resolveWorkspaceBinding(prefs.activeWorkspaceHostPath, guestHomeDir)
        _recentWorkspaces.value = ensureBaselineRecents(
            storageManager.parseRecentWorkspaces(prefs.recentWorkspacePathsJson),
        )
        remoteChamberStore.load()
        _remoteChambersLoaded.value = true
        refreshApiKeyPresence()
        checkPreviousProcessExitOnce()
    }

    private suspend fun checkPreviousProcessExitOnce() {
        if (coldStartExitChecked) return
        coldStartExitChecked = true
        runCatching {
            val report = forensicsCollector.inspectLatestExitForensics() ?: return
            val notice = when {
                report.shouldWarnPhantomKiller || report.category == CrashCauseCategory.PHANTOM_PROCESS_KILL ->
                    "Previous session was stopped by Android's background process killer. Disable battery restrictions to keep long runs alive."
                report.category == CrashCauseCategory.LMKD_LOW_MEMORY ->
                    "Previous session was closed by Android due to low memory. Closing background apps can help stability."
                report.category == CrashCauseCategory.OEM_EXCESSIVE_KILL ->
                    "Previous session was terminated by device battery optimization."
                else -> null
            }
            if (notice != null && _lastNotice.value == null) {
                _lastNotice.value = notice
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed checking previous process exit reason", err)
        }
    }

    suspend fun bootAndStartLocalIfNeeded(forceRestart: Boolean = false): Result<OpenChamberServerState.Running> {
        val startResult = coordinatorMutex.withLock {
            initializeStateOnly()
            startLocalEngineLocked(forceRestart = forceRestart)
        }
        startResult.getOrNull()?.let { syncZenModelVisibilitySerialized(it) }
        return startResult
    }

    suspend fun refreshStorageAccessAndReconcile() {
        val restarted = coordinatorMutex.withLock {
            withContext(Dispatchers.IO) {
                val prev = _hasAllFilesAccess.value
                val now = storageManager.hasAllFilesAccess()
                _hasAllFilesAccess.value = now
                if (now) {
                    storageManager.ensureDefaultWorkspaceExists().onFailure { err ->
                        Log.w(TAG, "Unable to create default workspace after permission grant", err)
                        _lastNotice.value = "Could not create default workspace folder: ${err.message ?: err.javaClass.simpleName}"
                    }
                    if (_lastNotice.value?.startsWith("Grant All Files Access") == true) {
                        _lastNotice.value = null
                    }
                }
                val prefs = prefsRepo.current()
                val resolved = storageManager.resolveWorkspaceBinding(prefs.activeWorkspaceHostPath, guestHomeDir)
                _activeWorkspace.value = resolved
                if (!prev && now && !resolved.isPrivateGuest && activeChamberTargetId == RemoteChamberStore.LOCAL_CHAMBER_ID) {
                    // Permission was just granted while local chamber is active; restart with real phone folder bind
                    if (bootstrapController.state.value is BootstrapUiState.Ready) {
                        return@withContext startLocalEngineLocked(forceRestart = true).getOrNull()
                    }
                }
                null
            }
        }
        restarted?.let { syncZenModelVisibilitySerialized(it) }
    }

    suspend fun selectPhoneFolderTreeUri(treeUri: Uri): Result<ResolvedPhoneWorkspace> {
        val (result, started) = coordinatorMutex.withLock {
            val posixPath = storageManager.resolveDocumentTreeUriToPosixPath(treeUri)
                ?: return@withLock Result.failure<ResolvedPhoneWorkspace>(
                    IllegalArgumentException("Please select a local folder inside phone storage or SD card. Cloud, virtual, and restricted system folders (Android/data, Android/obb) are not supported."),
                ) to null
            applyWorkspaceSelectionLocked(posixPath)
        }
        started?.let { syncZenModelVisibilitySerialized(it) }
        return result
    }

    suspend fun selectWorkspacePath(path: String): Result<ResolvedPhoneWorkspace> {
        val (result, started) = coordinatorMutex.withLock {
            applyWorkspaceSelectionLocked(path)
        }
        started?.let { syncZenModelVisibilitySerialized(it) }
        return result
    }

    private suspend fun applyWorkspaceSelectionLocked(path: String): Pair<Result<ResolvedPhoneWorkspace>, OpenChamberServerState.Running?> =
        withContext(Dispatchers.IO) {
            _hasAllFilesAccess.value = storageManager.hasAllFilesAccess()
            prefsRepo.setActiveWorkspaceHostPath(path)
            activeChamberTargetId = RemoteChamberStore.LOCAL_CHAMBER_ID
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
            val started = startLocalEngineLocked(forceRestart = true).getOrNull()
            Result.success(resolved) to started
        }

    suspend fun restartLocalEngine(): Result<OpenChamberServerState.Running> {
        val startResult = coordinatorMutex.withLock {
            startLocalEngineLocked(forceRestart = true)
        }
        startResult.getOrNull()?.let { syncZenModelVisibilitySerialized(it) }
        return startResult
    }

    suspend fun stopLocalEngine() {
        retryOnReadyJob.getAndSet(null)?.cancel()
        coordinatorMutex.withLock {
            serverManager.stop()
            teardownProxiesLocked()
        }
    }

    suspend fun repairRuntimeRootfs(): Result<OpenChamberServerState.Running> {
        retryOnReadyJob.getAndSet(null)?.cancel()
        val startResult = coordinatorMutex.withLock {
            serverManager.stop()
            teardownProxiesLocked()
            val resetRes = bootstrapController.resetAndReextractRootfs()
            if (resetRes.isFailure) {
                return@withLock Result.failure(resetRes.exceptionOrNull() ?: IllegalStateException("Rootfs repair failed"))
            }
            startLocalEngineLocked(forceRestart = true)
        }
        startResult.getOrNull()?.let { syncZenModelVisibilitySerialized(it) }
        return startResult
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
        val restarted = coordinatorMutex.withLock {
            prefsRepo.setApiProfile(profile)
            prefsRepo.setActiveModelId(activeModelId.trim())
            if (profile == ApiProfile.CUSTOM_OPENAI_BYOK) {
                prefsRepo.setCustomByokConfig(customBaseUrl, allowLanCustomByok)
            }
            if (serverState.value is OpenChamberServerState.Running) {
                startLocalEngineLocked(forceRestart = true).getOrNull()
            } else {
                null
            }
        }
        restarted?.let { syncZenModelVisibilitySerialized(it) }
    }

    suspend fun setEnableOtherProviders(enabled: Boolean) {
        val restarted = coordinatorMutex.withLock {
            prefsRepo.setEnableOtherProviders(enabled)
            if (serverState.value is OpenChamberServerState.Running) {
                startLocalEngineLocked(forceRestart = true).getOrNull()
            } else {
                null
            }
        }
        restarted?.let { syncZenModelVisibilitySerialized(it) }
    }

    suspend fun setShowPaidZenModels(showPaid: Boolean): Result<Int> {
        val running = coordinatorMutex.withLock {
            val baselineHash = if (showPaid) {
                withContext(Dispatchers.IO) {
                    OpenChamberModelVisibilitySync.readOpencodeHiddenModelsHash(openChamberSettingsFile)
                }
            } else {
                null
            }
            prefsRepo.setShowPaidZenModels(showPaid, hiddenBaselineHash = baselineHash)
            serverState.value as? OpenChamberServerState.Running
        } ?: return Result.success(0)
        return syncZenModelVisibilitySerialized(running)
    }

    private suspend fun syncZenModelVisibilitySerialized(running: OpenChamberServerState.Running): Result<Int> =
        visibilitySyncMutex.withLock {
            val before = runCatching { prefsRepo.current() }.getOrNull()
            val result = OpenChamberModelVisibilitySync.applyPendingZenModelVisibility(
                prefsRepo = prefsRepo,
                baseUrl = running.baseUrl,
                uiPassword = running.uiPassword,
                guestWorkDir = running.workspaceGuestDir,
                settingsFile = openChamberSettingsFile,
            )
            result.onSuccess { hiddenCount ->
                val after = runCatching { prefsRepo.current() }.getOrNull()
                if (before?.zenModelVisibilityPending == true && after?.zenModelVisibilityPending == false) {
                    val prev = retryOnReadyJob.getAndSet(null)
                    if (prev != null && prev !== kotlin.coroutines.coroutineContext[Job]) {
                        prev.cancel()
                    }
                    Log.i(TAG, "Applied OpenChamber Zen model visibility sync (showPaid=${after.showPaidZenModels}, hidden=$hiddenCount)")
                }
            }.onFailure { err ->
                val reason = classifyVisibilitySyncError(err)
                Log.w(TAG, "Deferred OpenChamber Zen model visibility sync ($reason)")
                if (!running.opencodeReady) {
                    scheduleRetryOnOpenCodeReady(running)
                }
            }
            result
        }

    private fun scheduleRetryOnOpenCodeReady(running: OpenChamberServerState.Running) {
        val targetInstanceId = running.instanceId
        val nextJob = scope.launch {
            val transitioned = serverState.first { state ->
                state !is OpenChamberServerState.Running ||
                    state.instanceId != targetInstanceId ||
                    state.opencodeReady
            }
            if (transitioned is OpenChamberServerState.Running &&
                transitioned.instanceId == targetInstanceId &&
                transitioned.opencodeReady
            ) {
                syncZenModelVisibilitySerialized(transitioned)
            }
        }
        retryOnReadyJob.getAndSet(nextJob)?.cancel()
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

    suspend fun deleteRemoteChamber(id: String) = coordinatorMutex.withLock {
        val originUrl = remoteChambers.value.firstOrNull { it.id == id }?.baseUrl
        webViewPool.evict(id)
        WebSessionProfiles.deleteRemoteProfile(id, originUrl)
        remoteChamberStore.deleteChamber(id)
        if (prefsRepo.current().activeChamberTargetId == id || activeChamberTargetId == id) {
            activeChamberTargetId = RemoteChamberStore.LOCAL_CHAMBER_ID
            prefsRepo.setActiveChamberTargetId(RemoteChamberStore.LOCAL_CHAMBER_ID)
        }
    }

    suspend fun selectTarget(targetId: String) = coordinatorMutex.withLock {
        activeChamberTargetId = targetId.ifBlank { RemoteChamberStore.LOCAL_CHAMBER_ID }
        prefsRepo.setActiveChamberTargetId(activeChamberTargetId)
        if (activeChamberTargetId != RemoteChamberStore.LOCAL_CHAMBER_ID) {
            remoteChamberStore.markUsed(activeChamberTargetId)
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
        }.onFailure { err ->
            Log.w(TAG, "Unable to start EngineForegroundService", err)
            _lastNotice.value = "Background service could not start (${err.javaClass.simpleName}). Engine may stop when leaving the app."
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

        val safeProjectUuid = safeProjectUuidForGuestDir(resolvedWorkspace.guestWorkDir)
        credentialHelper.activeProjectUuidLookup = { safeProjectUuid }
        sshAgent.activeProjectUuidLookup = { safeProjectUuid }
        credentialHelper.approvalListener = { req ->
            _pendingCredentialGrants.value = _pendingCredentialGrants.value
                .filterNot { it.requestId == req.requestId } + req
        }

        val ports = LoopbackPortAllocator.allocateZone1Ports()
        val proxyToken = ProotCommandSpecificationBuilder.generate256BitBase64UrlSecret()

        val rulesText = loadRuntimeRulesText()
        val workspaceHostFile = File(resolvedWorkspace.hostPath)
        val totalRamBytes = readTotalRamBytes()
        val actualGitProxyPort: Int
        val cfg = try {
            credentialHelper.start()
            actualGitProxyPort = gitProxy.startListening(ports.gitProxyPort)
            sshAgent.start()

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
                    val activeTurn = engineRepo.snapshot.value.activeTurnUuid
                    ProxyTurnContext(
                        projectUuid = safeProjectUuid,
                        turnUuid = activeTurn ?: nextMonotonicTurnUuid(),
                    )
                },
            )
            val interceptorPort = interceptor.startListening(ports.interceptorPort, proxyToken)
            activeInterceptor = interceptor
            EngineControlBridge.isTurnActiveProvider = { interceptor.hasActiveInFlightCalls() }

            val synth = GuestConfigSynthesizer { rulesText }
            synth.synthesizeOpenCodeV2Config(
                interceptorPort = interceptorPort,
                proxyToken = proxyToken,
                activeProfile = prefs.apiProfile,
                activeModelId = prefs.activeModelId.ifBlank { GuestConfigSynthesizer.defaultModelFor(prefs.apiProfile) },
                enableExperimentalLsp = prefs.enableExperimentalLspHighRam,
                totalRamBytes = totalRamBytes,
                guestConfigDir = File(appFilesRoot, "runtime/guest_config"),
                projectWorkspaceDir = workspaceHostFile,
                includeWorkspaceAgentsMd = false,
                enableOtherProviders = prefs.enableOtherProviders,
            )
        } catch (ce: CancellationException) {
            teardownProxiesLocked()
            throw ce
        } catch (t: Throwable) {
            teardownProxiesLocked()
            return Result.failure(t)
        }

        installControlBridgeHandler()

        val gitProxyRules = listOf(
            GitProxyRule(gitProxyPort = actualGitProxyPort, allowedHost = "github.com"),
            GitProxyRule(gitProxyPort = actualGitProxyPort, allowedHost = "gitlab.com"),
        )
        val startConfig = OpenChamberStartConfig(
            synthesizedConfig = cfg,
            workspaceGuestDir = resolvedWorkspace.guestWorkDir,
            workspaceHostDir = resolvedWorkspace.hostPath,
            extraBindMounts = resolvedWorkspace.extraBindSpecs.map { it.hostPath to it.guestPath },
            gitProxyRules = gitProxyRules,
            totalRamBytes = totalRamBytes,
        )
        val startResult = if (forceRestart) {
            serverManager.restart(startConfig)
        } else {
            serverManager.startOrReuse(startConfig)
        }
        return startResult
            .onFailure { teardownProxiesLocked() }
    }

    private fun installControlBridgeHandler() {
        EngineControlBridge.commandHandler = object : EngineControlCommandHandler {
            override fun onHaltAgent(turnUuid: String?) {
                val interceptor = activeInterceptor
                if (interceptor != null) {
                    if (!turnUuid.isNullOrBlank()) {
                        interceptor.cancelInFlightUpstreamCall(turnUuid)
                    } else {
                        interceptor.cancelAllInFlightUpstreamCalls()
                    }
                }
                scope.launch {
                    val activeId = turnUuid?.takeIf { it.isNotBlank() } ?: engineRepo.snapshot.value.activeTurnUuid
                    if (activeId != null) {
                        engineRepo.haltActiveTurn(
                            requestedTurnUuid = activeId,
                            onCancelProxyCalls = {
                                interceptor?.cancelInFlightUpstreamCall(activeId)
                                if (turnUuid.isNullOrBlank()) {
                                    interceptor?.cancelAllInFlightUpstreamCalls()
                                }
                            },
                        )
                    } else {
                        Log.i(TAG, "onHaltAgent cancelled upstream proxy calls (no tracked native turnUuid in OpenChamber mode)")
                    }
                }
            }

            override fun onRetryFrozenTurn(turnUuid: String?) {
                Log.i(TAG, "onRetryFrozenTurn($turnUuid) is not applicable in OpenChamber web mode")
            }

            override fun onAbortFrozenTurn(turnUuid: String?) {
                Log.i(TAG, "onAbortFrozenTurn($turnUuid) is not applicable in OpenChamber web mode; cancelling upstream calls")
                activeInterceptor?.cancelAllInFlightUpstreamCalls()
            }

            override fun onApprovePermission(turnUuid: String?) {
                Log.i(TAG, "onApprovePermission($turnUuid) is handled inside OpenChamber web UI")
            }

            override fun onRejectPermission(turnUuid: String?) {
                Log.i(TAG, "onRejectPermission($turnUuid) is handled inside OpenChamber web UI")
            }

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
        EngineControlBridge.isTurnActiveProvider = null
        runCatching { activeInterceptor?.stopListening() }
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

    private fun nextMonotonicTurnUuid(): String =
        "turn-${turnSequence.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}"

    private fun postDesktopNotification(title: String, body: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val cleanTitle = sanitizeNotificationText(title, MAX_DESKTOP_NOTIFY_TITLE_CHARS).ifEmpty { "OpenVibe Agent" }
        val cleanBody = sanitizeNotificationText(body, MAX_DESKTOP_NOTIFY_BODY_CHARS)
        if (cleanBody.isEmpty()) return
        val now = clock.elapsedRealtime()
        val prev = lastDesktopNotifyElapsedMs.get()
        if (prev > 0L && (now - prev) < DESKTOP_NOTIFY_MIN_INTERVAL_MS) {
            return
        }
        if (!lastDesktopNotifyElapsedMs.compareAndSet(prev, now)) {
            return
        }

        // Reuse cached controller (channels created once lazily) and route to non-critical agent channel
        telemetryNotifications
        val notification = NotificationCompat.Builder(context, TelemetryNotificationController.CHANNEL_AGENT_ALERTS)
            .setSmallIcon(ai.openvibe.android.engine.R.drawable.ic_stat_openvibe_working)
            .setContentTitle(cleanTitle)
            .setContentText(cleanBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(cleanBody))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        val notificationId = DESKTOP_NOTIFY_BASE_ID + (Math.floorMod(notifyRingIndex.getAndIncrement(), DESKTOP_NOTIFY_RING_SIZE))
        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        }.onFailure { err ->
            Log.w(TAG, "Failed posting desktop notification", err)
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
        private const val TAG = "OpenVibeCoordinator"
        private const val DESKTOP_NOTIFY_MIN_INTERVAL_MS = 5_000L
        private const val DESKTOP_NOTIFY_BASE_ID = 409800
        private const val DESKTOP_NOTIFY_RING_SIZE = 8
        private const val MAX_DESKTOP_NOTIFY_TITLE_CHARS = 80
        private const val MAX_DESKTOP_NOTIFY_BODY_CHARS = 240

        @Volatile
        var hasLiveInstance: Boolean = false
            private set

        internal fun safeProjectUuidForGuestDir(guestWorkDir: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(guestWorkDir.trim().toByteArray(Charsets.UTF_8))
            val hexPrefix = digest.take(12).joinToString("") { "%02x".format(it) }
            return "proj_$hexPrefix"
        }

        internal fun classifyVisibilitySyncError(err: Throwable): String {
            val msg = err.message.orEmpty()
            val httpMatch = Regex("""HTTP\s+(\d{3})""").find(msg)
            return when {
                httpMatch != null -> "HTTP ${httpMatch.groupValues[1]}"
                msg.contains("0 opencode models", ignoreCase = true) -> "catalog not ready"
                msg.contains("Failed to authenticate", ignoreCase = true) -> "auth failed"
                err is java.net.SocketTimeoutException -> "timeout"
                else -> err.javaClass.simpleName
            }
        }

        internal fun sanitizeNotificationText(raw: String, maxChars: Int): String =
            raw.filter { it >= ' ' && it != '\u007F' }
                .replace(Regex("""\s+"""), " ")
                .trim()
                .take(maxChars)

        override val liveValue: OpenVibeEngineCoordinator by lazy {
            hasLiveInstance = true
            OpenVibeEngineCoordinator(dependency(AppContext))
        }
    }
}
