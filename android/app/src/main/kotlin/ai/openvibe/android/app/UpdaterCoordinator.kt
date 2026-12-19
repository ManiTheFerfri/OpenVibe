// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.net.AllowedOrigin
import ai.openvibe.android.core.preferences.ReleaseChannel
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.updater.InstallPermissionCoordinator
import ai.openvibe.android.updater.PackageInstallerSessionExecutor
import ai.openvibe.android.updater.PreUpdateEngineQuiescer
import ai.openvibe.android.updater.ResumableApkDownloader
import ai.openvibe.android.updater.UpdateManifestPoller
import ai.openvibe.android.updater.UpdateSignatureVerifier
import ai.openvibe.android.updater.UpdaterRuntimeConfig
import ai.openvibe.android.updater.VerifiedUpdateManifest
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class UpdaterUiState(
    val verifiedManifest: VerifiedUpdateManifest? = null,
    val downloadProgressPercent: Int = 0,
    val errorMessage: String? = null,
    val isChecking: Boolean = false,
    val isDownloadingOrInstalling: Boolean = false,
) {
    val isBusy: Boolean get() = isChecking || isDownloadingOrInstalling
}

/**
 * Application-scoped coordinator for autonomous update checks, resumable APK downloads,
 * and install session handoff (BUG-08).
 *
 * Lives outside Compose sheet scopes so dismissing `AutonomousUpdateBottomSheet` never cancels
 * an in-flight download or installer commit, and guards against concurrent double-taps.
 */
class UpdaterCoordinator(
    private val context: Context,
    private val db: OpenVibeCoreDatabase,
    private val clock: MonotonicClock,
    private val runtimeConfig: UpdaterRuntimeConfig,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busyGuard = AtomicBoolean(false)

    private val updateDao = db.autonomousUpdateStateDao()
    private val appFilesRoot = File(context.filesDir, "openvibe")

    private val verifier = UpdateSignatureVerifier(
        pinnedPublicKeyB64 = runtimeConfig.pinnedPublicKeyB64,
        repoSlug = runtimeConfig.repoSlug,
    )
    private val poller = UpdateManifestPoller(
        verifier = verifier,
        updateStateDao = updateDao,
        clock = clock,
        repoSlug = runtimeConfig.repoSlug,
        installedVersionCodeProvider = { runtimeConfig.installedVersionCode },
        installedRootfsSchemaVersionProvider = { runtimeConfig.installedRootfsSchemaVersion },
    )
    private val permissionCoordinator = InstallPermissionCoordinator(
        context = context,
        updateStateDao = updateDao,
        clock = clock,
    )
    private val downloader = ResumableApkDownloader(
        stagingDir = File(appFilesRoot, "updates"),
        verifier = verifier,
        updateStateDao = updateDao,
    )
    private val installer = PackageInstallerSessionExecutor(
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

    private val _uiState = MutableStateFlow(UpdaterUiState())
    val uiState: StateFlow<UpdaterUiState> = _uiState.asStateFlow()

    fun observeUpdateEntity(): Flow<AutonomousUpdateStateEntity?> = updateDao.observe()

    fun canRequestPackageInstalls(): Boolean = permissionCoordinator.canRequestPackageInstalls()

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun clearVerifiedManifest() {
        _uiState.update { it.copy(verifiedManifest = null, downloadProgressPercent = 0, errorMessage = null) }
    }

    fun checkForUpdates(channel: ReleaseChannel) {
        if (!busyGuard.compareAndSet(false, true)) return
        _uiState.update { it.copy(isChecking = true, errorMessage = null) }
        scope.launch {
            try {
                val result = poller.checkForUpdates(channel)
                result
                    .onSuccess { manifest ->
                        _uiState.update { it.copy(verifiedManifest = manifest, errorMessage = null) }
                    }
                    .onFailure { err ->
                        if (err is CancellationException) throw err
                        _uiState.update {
                            it.copy(errorMessage = sanitizeErrorMessage(err.message) ?: "Manifest check failed")
                        }
                    }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                _uiState.update {
                    it.copy(errorMessage = sanitizeErrorMessage(err.message) ?: "Manifest check failed")
                }
            } finally {
                _uiState.update { it.copy(isChecking = false) }
                busyGuard.set(false)
            }
        }
    }

    fun downloadAndInstall() {
        val selected = _uiState.value.verifiedManifest ?: return
        if (!busyGuard.compareAndSet(false, true)) return
        _uiState.update { it.copy(isDownloadingOrInstalling = true, downloadProgressPercent = 0, errorMessage = null) }
        scope.launch {
            try {
                var completedApk: File? = null
                downloader.downloadOrResumeApk(
                    artifact = selected.artifact,
                    pendingFullRootfsUncompressedBytes = selected.artifact.uncompressed_rootfs_bytes,
                ).collect { evt ->
                    val total = evt.totalBytes.coerceAtLeast(1L)
                    val pct = ((evt.bytesDownloaded * 100L) / total).toInt().coerceIn(0, 100)
                    _uiState.update { it.copy(downloadProgressPercent = pct) }
                    if (evt.errorMessage != null) {
                        throw IllegalStateException(evt.errorMessage)
                    }
                    if (evt.verifiedApkFile != null) {
                        completedApk = evt.verifiedApkFile
                    }
                }
                val apk = completedApk ?: throw IllegalStateException("APK download did not produce a file")
                installer.quiesceAndCommitInstallSession(
                    verifiedApk = apk,
                    targetVersionCode = selected.manifest.version_code,
                    targetVersionName = selected.manifest.version_name,
                    targetRootfsSchemaVersion = selected.manifest.rootfs_schema_version,
                    migrationMode = selected.migrationMode,
                ).getOrThrow()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                _uiState.update {
                    it.copy(errorMessage = sanitizeErrorMessage(err.message) ?: "Update install failed")
                }
            } finally {
                _uiState.update { it.copy(isDownloadingOrInstalling = false) }
                busyGuard.set(false)
            }
        }
    }

    fun requestInstallPermission() {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                permissionCoordinator.beginPermissionWait()
                val intent = permissionCoordinator.buildManageUnknownSourcesIntent(newTask = true)
                withContext(Dispatchers.Main.immediate) {
                    appContext.startActivity(intent)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                _uiState.update {
                    it.copy(errorMessage = sanitizeErrorMessage(err.message) ?: "Unable to open install permission settings")
                }
            }
        }
    }

    private fun sanitizeErrorMessage(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return raw.replace(Regex("https?://\\S+")) { match ->
            AllowedOrigin.redactUrlForError(match.value)
        }.take(240)
    }

    companion object Key : DependencyKey<UpdaterCoordinator> {
        override val liveValue: UpdaterCoordinator by lazy {
            UpdaterCoordinator(
                context = dependency(AppContext).applicationContext,
                db = dependency(OpenVibeCoreDatabase),
                clock = dependency(MonotonicClock),
                runtimeConfig = dependency(UpdaterRuntimeConfig),
            )
        }
    }
}
