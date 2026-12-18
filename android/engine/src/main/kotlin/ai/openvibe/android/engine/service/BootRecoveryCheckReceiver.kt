// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.service

import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.PersistedLockState
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Checks on boot (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`) or cold start whether an unfinished
 * agent turn survived a device reboot (`boot_id` changed while workspace lock / turn remained open)
 * and posts at most one silent alert notification on `openvibe_critical_alerts_v1` (Section 1.8.2).
 */
class BootRecoveryCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                checkAndNotifyUnfinishedTurn(context)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        suspend fun checkAndNotifyUnfinishedTurn(
            context: Context,
            clock: MonotonicClock = SystemMonotonicClock(),
        ): Boolean {
            if (!OpenVibeCoreDatabase.databaseFile(context).exists()) {
                return false
            }
            val db = OpenVibeCoreDatabase.build(context)
            try {
                val locks = db.workspaceConflictAndLockDao().listAllLocks()
                val interruptedLock = locks.firstOrNull { lock ->
                    lock.lockState == PersistedLockState.LOCKED_AGENT_EXCLUSIVE ||
                        lock.lockState == PersistedLockState.FLUSHING_PRE_TURN_USER_EDITS ||
                        lock.lockState == PersistedLockState.FLUSHING_POST_TURN_SAF_SYNC
                } ?: return false

                val currentBootId = clock.bootId()
                if (interruptedLock.bootId == currentBootId) {
                    // Same boot session; regular LMKD/daemon supervisor handles it
                    return false
                }

                val prefs = runCatching { OpenVibePreferencesRepository(context).current() }.getOrNull()
                val projectUuid = interruptedLock.projectUuid.ifBlank { prefs?.activeProjectUuid }
                TelemetryNotificationController(context).postCriticalAlert(
                    notificationId = TelemetryNotificationController.CRITICAL_ALERT_REBOOT_UNFINISHED_ID,
                    title = "OpenVibe task paused by reboot",
                    body = "An unfinished task requires review & resume when ready.",
                    projectUuid = projectUuid,
                    silent = true,
                )
                return true
            } finally {
                db.close()
            }
        }
    }
}
