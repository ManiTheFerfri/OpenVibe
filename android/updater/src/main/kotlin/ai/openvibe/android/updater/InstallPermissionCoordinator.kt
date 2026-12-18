// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.database.AutonomousUpdateStateDao
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Coordinates Android `REQUEST_INSTALL_PACKAGES` (`canRequestPackageInstalls()`) permission
 * checks, `ACTION_MANAGE_UNKNOWN_APP_SOURCES` settings routing, and 10-minute permission
 * window expiry tracking (`Section 7.4`, `Section 8.2.9`).
 */
class InstallPermissionCoordinator(
    private val context: Context,
    private val updateStateDao: AutonomousUpdateStateDao? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val canInstallProvider: () -> Boolean = {
        context.packageManager.canRequestPackageInstalls()
    },
) {
    fun canRequestPackageInstalls(): Boolean = canInstallProvider()

    fun buildManageUnknownSourcesIntent(newTask: Boolean = true): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            if (newTask) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

    suspend fun beginPermissionWait(): Long {
        val now = clock.currentTimeMillis()
        val expiresAt = now + PERMISSION_WINDOW_MS
        val cur = updateStateDao?.get() ?: AutonomousUpdateStateEntity()
        updateStateDao?.upsert(
            cur.copy(
                lastPermissionPromptEpochMs = now,
                pendingPermissionExpiresEpochMs = expiresAt,
                updateStatus = UpdaterLifecycleState.AWAITING_UNKNOWN_SOURCES_PERMISSION,
            ),
        )
        return expiresAt
    }

    suspend fun reconcilePermissionState(): UpdaterLifecycleState {
        val cur = updateStateDao?.get() ?: return UpdaterLifecycleState.IDLE_UP_TO_DATE
        if (canRequestPackageInstalls()) {
            if (cur.updateStatus == UpdaterLifecycleState.AWAITING_UNKNOWN_SOURCES_PERMISSION ||
                cur.updateStatus == UpdaterLifecycleState.INSTALL_PERMISSION_EXPIRED
            ) {
                updateStateDao?.upsert(
                    cur.copy(
                        pendingPermissionExpiresEpochMs = null,
                        updateStatus = UpdaterLifecycleState.READY_TO_INSTALL,
                    ),
                )
                return UpdaterLifecycleState.READY_TO_INSTALL
            }
            return cur.updateStatus
        }

        val expiresAt = cur.pendingPermissionExpiresEpochMs
        if (cur.updateStatus == UpdaterLifecycleState.AWAITING_UNKNOWN_SOURCES_PERMISSION &&
            expiresAt != null &&
            clock.currentTimeMillis() >= expiresAt
        ) {
            updateStateDao?.upsert(
                cur.copy(updateStatus = UpdaterLifecycleState.INSTALL_PERMISSION_EXPIRED),
            )
            return UpdaterLifecycleState.INSTALL_PERMISSION_EXPIRED
        }
        return cur.updateStatus
    }

    companion object {
        const val PERMISSION_WINDOW_MS: Long = 10L * 60L * 1_000L
    }
}
