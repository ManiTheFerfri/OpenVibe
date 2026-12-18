// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.app.SceneWindows
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.feature.system.notifications.PushActionReceiver
import ai.opencode.feature.system.notifications.SessionNotifications
import ai.opencode.server.OpenCodeClient
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.feature.composer.openvibe.PermissionDecisionCoordinator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * Handles background notification parity actions (`PermissionDecisionCoordinator.ACTION_PERMISSION_DECISION`)
 * via [PermissionDecisionCoordinator.handleNotificationAction] (`§4.2.4`, `M20`).
 */
class PermissionDecisionBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PermissionDecisionCoordinator.ACTION_PERMISSION_DECISION) return
        val pending = goAsync()
        scope.launch {
            try {
                val ref = intent.getStringExtra(PushActionReceiver.EXTRA_REF)
                val server = (ref?.let { SessionNotifications.shared.server(it) })
                    ?: SceneWindows.all.firstNotNullOfOrNull { window ->
                        if (window.isResolved) window.store.state.home?.server else null
                    }
                if (server == null) {
                    AppLog.app.notice { "Ignoring ACTION_PERMISSION_DECISION: no active OpenCodeServer" }
                    return@launch
                }
                val coordinator = PermissionDecisionCoordinator(
                    clock = dependency(MonotonicClock),
                    replySender = { srv, sid, rid, rep, msg ->
                        dependency(OpenCodeClient).replyPermission(srv, sid, rid, rep, msg)
                    },
                )
                withTimeoutOrNull(9.seconds) {
                    coordinator.handleNotificationAction(server, intent)
                        .onFailure { err ->
                            AppLog.app.notice { "ACTION_PERMISSION_DECISION failed: ${err.message}" }
                        }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
