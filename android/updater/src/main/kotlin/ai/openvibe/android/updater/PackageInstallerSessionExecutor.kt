// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.database.AutonomousUpdateStateDao
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.database.UpdaterLifecycleState
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

interface PackageInstallerDriver {
    fun createAndCommitSession(
        apkFile: File,
        statusSender: IntentSender,
    ): Int
}

class AndroidPackageInstallerDriver(
    private val context: Context,
) : PackageInstallerDriver {
    override fun createAndCommitSession(
        apkFile: File,
        statusSender: IntentSender,
    ): Int {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("openvibe_base.apk", 0, apkFile.length()).use { out ->
                apkFile.inputStream().use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
                session.fsync(out)
            }
            session.commit(statusSender)
            return sessionId
        } catch (err: Throwable) {
            runCatching { session.abandon() }
            throw err
        } finally {
            runCatching { session.close() }
        }
    }
}

/**
 * Coordinates Gates 3–4 APK signature verification, [PreUpdateEngineQuiescer], and
 * `PackageInstaller.Session` commit using `MODE_FULL_INSTALL`, `SDK_INT >= 34`
 * `setRequestUpdateOwnership(true)`, `session.fsync(out)`, and an explicit
 * `UpdateInstallStatusReceiver` `PendingIntent` (`FLAG_UPDATE_CURRENT or FLAG_MUTABLE`) (`Section 7.4`, `7.6`).
 */
class PackageInstallerSessionExecutor(
    private val context: Context,
    private val verifier: UpdateSignatureVerifier,
    private val quiescer: PreUpdateEngineQuiescer,
    private val updateStateDao: AutonomousUpdateStateDao? = null,
    private val archiveInspector: PackageArchiveInspector = AndroidPackageArchiveInspector(context),
    private val installedSignersProvider: () -> List<ByteArray> = {
        AndroidPackageArchiveInspector(context).installedSigners()
    },
    private val installerDriver: PackageInstallerDriver = AndroidPackageInstallerDriver(context),
) {
    suspend fun quiesceAndCommitInstallSession(verifiedApk: File): Result<Int> {
        val state = updateStateDao?.get()
        val versionCode = state?.availableVersionCode ?: 1L
        val versionName = state?.availableVersionName ?: "unknown"
        val rootfsSchema = state?.availableRootfsSchemaVersion ?: 1
        val mode = state?.rootfsMigrationMode ?: RootfsMigrationMode.NONE_APK_ONLY
        return quiesceAndCommitInstallSession(
            verifiedApk = verifiedApk,
            targetVersionCode = versionCode,
            targetVersionName = versionName,
            targetRootfsSchemaVersion = rootfsSchema,
            migrationMode = mode,
        )
    }

    suspend fun quiesceAndCommitInstallSession(
        verifiedApk: File,
        targetVersionCode: Long,
        targetVersionName: String,
        targetRootfsSchemaVersion: Int,
        migrationMode: RootfsMigrationMode,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            verifier.verifyArchiveSignatureAndMetadata(
                apkFile = verifiedApk,
                expectedPackageName = context.packageName,
                expectedVersionCode = targetVersionCode,
                installedSigners = installedSignersProvider(),
                inspector = archiveInspector,
            ).getOrThrow()

            val lease = quiescer.quiesceForInstall(
                targetVersionCode = targetVersionCode,
                targetVersionName = targetVersionName,
                targetRootfsSchemaVersion = targetRootfsSchemaVersion,
                migrationMode = migrationMode,
            ).getOrThrow()

            UpdaterStatusBridge.activeLease = lease
            UpdaterStatusBridge.updateStateDao = updateStateDao

            try {
                val callbackIntent = Intent(context, UpdateInstallStatusReceiver::class.java)
                    .setPackage(context.packageName)
                    .setAction(ACTION_UPDATE_INSTALL_STATUS)
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    REQUEST_CODE_INSTALL_STATUS,
                    callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                val sessionId = installerDriver.createAndCommitSession(verifiedApk, pendingIntent.intentSender)
                updateStateDao?.upsert(
                    (updateStateDao?.get() ?: AutonomousUpdateStateEntity()).copy(
                        updateStatus = UpdaterLifecycleState.AWAITING_USER_OS_CONFIRMATION,
                    ),
                )
                sessionId
            } catch (err: Throwable) {
                lease.releaseOnAbortOrFailure()
                UpdaterStatusBridge.activeLease = null
                updateStateDao?.upsert(
                    (updateStateDao?.get() ?: AutonomousUpdateStateEntity()).copy(
                        updateStatus = UpdaterLifecycleState.INSTALL_FAILED_RECOVERABLE,
                    ),
                )
                throw err
            }
        }
    }

    companion object {
        const val ACTION_UPDATE_INSTALL_STATUS: String = "ai.openvibe.android.action.UPDATE_INSTALL_STATUS"
        const val ACTION_CONFIRM_PENDING_UPDATE: String = "ai.openvibe.android.action.CONFIRM_PENDING_UPDATE"
        const val EXTRA_INSTALL_SESSION_ID: String = "ai.openvibe.android.extra.INSTALL_SESSION_ID"
        const val REQUEST_CODE_INSTALL_STATUS: Int = 409610
        const val REQUEST_CODE_CONFIRM_UPDATE: Int = 409611
    }
}
