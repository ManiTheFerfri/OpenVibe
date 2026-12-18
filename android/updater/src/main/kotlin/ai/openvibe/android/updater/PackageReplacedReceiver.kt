// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.engine.service.EngineForegroundService
import ai.openvibe.android.engine.service.TelemetryNotificationController
import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Receives `Intent.ACTION_MY_PACKAGE_REPLACED` and delegates post-update rootfs migration or
 * interrupted journal reconciliation strictly to [EngineForegroundService] (`Section 7.5`;
 * never executes heavy migration inside `Application.onCreate()`).
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val filesDir = context.filesDir
        val hasPendingMarker = File(filesDir, "runtime/pending_migration.marker").isFile
        val hasJournal = File(filesDir, "migration/journal.json").isFile
        if (!hasPendingMarker && !hasJournal) return

        val fgsIntent = Intent(context, EngineForegroundService::class.java)
            .setAction(EngineControlBridge.ACTION_RUN_POST_UPDATE_MIGRATION)
        try {
            ContextCompat.startForegroundService(context, fgsIntent)
        } catch (err: Throwable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && err is ForegroundServiceStartNotAllowedException) {
                TelemetryNotificationController(context).postCriticalAlert(
                    notificationId = PackageInstallerSessionExecutor.REQUEST_CODE_CONFIRM_UPDATE,
                    title = "OpenVibe Update Migration Pending",
                    body = "Tap to open OpenVibe and finalize runtime migration.",
                    projectUuid = null,
                )
            }
        }
    }
}
