// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.app.AppFeature
import ai.opencode.feature.system.NotificationDestination
import ai.opencode.feature.system.SystemAction
import ai.opencode.feature.system.share.ShareConversation
import ai.opencode.server.OpenCodePairingLink
import android.content.Intent

/**
 * Unified Android Intent & deep-link router for OpenVibe (`§4.7`, `AND-03`).
 * Routes notifications, share handoffs, and `opencode://` system actions into [AppFeature.Action],
 * while blocking legacy external LAN pairing links in embedded local mode.
 */
object DeepLinkIntentRouter {
    fun routeIncomingIntent(intent: Intent): AppFeature.Action? =
        routeIncomingIntent(intent = intent, allowLegacyExternalPairing = false)

    fun routeIncomingIntent(
        intent: Intent?,
        allowLegacyExternalPairing: Boolean,
    ): AppFeature.Action? {
        intent ?: return null
        if (intent.action == NotificationDestination.ACTION_OPEN) {
            val server = intent.getStringExtra(NotificationDestination.EXTRA_SERVER) ?: return null
            val session = intent.getStringExtra(NotificationDestination.EXTRA_SESSION) ?: return null
            return AppFeature.Action.NotificationOpened(NotificationDestination(server, session))
        }
        if (intent.action != Intent.ACTION_VIEW) return null
        val url = intent.dataString ?: return null
        val host = intent.data?.host?.lowercase()
        if (host == "scrawl" || host == "tether") return null
        if (ShareConversation.isContinueURL(url)) return AppFeature.Action.PendingSharesRequested
        SystemAction.fromUrl(url)?.let { return AppFeature.Action.SystemActionReceived(it) }
        if (!allowLegacyExternalPairing) return null
        if (!OpenCodePairingLink.shouldHandleOpenURL(url)) return null
        return AppFeature.Action.PairingURLOpened(url)
    }
}
