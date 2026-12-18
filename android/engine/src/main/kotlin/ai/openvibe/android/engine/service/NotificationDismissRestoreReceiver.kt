// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Collections

/**
 * Re-posts the ongoing telemetry notification at most once per `turnUuid` if dismissed
 * on Android 14+ (Section 1.7.2).
 */
class NotificationDismissRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TelemetryNotificationController.ACTION_NOTIFICATION_DISMISSED) return
        val turnUuid = intent.getStringExtra(TelemetryNotificationController.EXTRA_TURN_UUID) ?: return
        val snapshot = EngineControlBridge.lifecycleRepository?.snapshot?.value ?: return
        if (snapshot.activeTurnUuid != turnUuid) return
        if (!snapshot.runtimeState.holdsWakeLock &&
            snapshot.runtimeState != ai.openvibe.android.engine.runtime.EngineRuntimeState.FROZEN_NETWORK_WAIT
        ) {
            return
        }

        if (!repostedTurnUuids.add(turnUuid)) {
            return
        }
        TelemetryNotificationController(context).postOrUpdateLiveNotification(
            snapshot = snapshot,
            forceImmediate = true,
        )
    }

    companion object {
        internal val repostedTurnUuids: MutableSet<String> =
            Collections.synchronizedSet(HashSet())

        fun clearTrackedDismissalsForTest() {
            repostedTurnUuids.clear()
        }
    }
}
