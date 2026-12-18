// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.database.AutonomousUpdateStateDao
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.UpdaterLifecycleState
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object UpdaterStatusBridge {
    @Volatile
    var activeLease: UpdateQuiesceLease? = null

    @Volatile
    var updateStateDao: AutonomousUpdateStateDao? = null

    @Volatile
    var onPendingUserActionIntent: ((sessionId: Int, confirmIntent: Intent) -> Unit)? = null

    @Volatile
    var lastStatusReceived: Int? = null
        internal set

    fun resetForTest() {
        activeLease = null
        updateStateDao = null
        onPendingUserActionIntent = null
        lastStatusReceived = null
    }
}

/**
 * Handles `PackageInstaller.Session` status callbacks (`STATUS_PENDING_USER_ACTION`,
 * `STATUS_SUCCESS`, `STATUS_FAILURE_ABORTED`, and recoverable failures), releasing
 * `UPDATE_CONFIRMATION_LEASE` cleanly on abort/failure (`Section 7.4`, `TC-25`).
 */
class UpdateInstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        UpdaterStatusBridge.lastStatusReceived = status

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val handler = UpdaterStatusBridge.onPendingUserActionIntent
                if (handler != null) {
                    handler(sessionId, confirmIntent)
                } else {
                    runCatching { context.startActivity(confirmIntent) }
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                val pending = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        val dao = UpdaterStatusBridge.updateStateDao
                        dao?.upsert(
                            (dao.get() ?: AutonomousUpdateStateEntity()).copy(
                                updateStatus = UpdaterLifecycleState.MIGRATING_POST_UPDATE,
                            ),
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                val pending = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        releaseLeaseAndMark(UpdaterLifecycleState.INSTALL_REJECTED_BY_USER, context)
                    } finally {
                        pending.finish()
                    }
                }
            }

            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_STORAGE -> {
                val pending = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        releaseLeaseAndMark(UpdaterLifecycleState.INSTALL_FAILED_RECOVERABLE, context)
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    internal suspend fun releaseLeaseAndMark(
        terminalState: UpdaterLifecycleState,
        context: Context? = null,
    ) {
        val activeLease = UpdaterStatusBridge.activeLease
        if (activeLease != null) {
            activeLease.releaseOnAbortOrFailure()
            UpdaterStatusBridge.activeLease = null
        } else if (context != null) {
            runCatching {
                val marker = java.io.File(context.filesDir, "runtime/pending_migration.marker")
                if (marker.exists()) marker.delete()
                val store = ai.openvibe.android.workspace.lock.PersistedLockStore(context.filesDir)
                if (store.readSynchronousState()?.lockState?.name == "UPDATE_CONFIRMATION_LEASE") {
                    store.clearLock(ai.openvibe.android.workspace.lock.PersistedLockStore.UPDATE_LEASE_PROJECT_KEY)
                }
            }
        }
        val dao = UpdaterStatusBridge.updateStateDao ?: return
        dao.upsert(
            (dao.get() ?: AutonomousUpdateStateEntity()).copy(
                installArmedOnIdle = 0,
                updateStatus = terminalState,
            ),
        )
    }
}
