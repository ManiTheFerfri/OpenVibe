package ai.opencode.feature.system.notifications

import android.content.Context

/**
 * Push token provider stub replacing FCM. OpenVibe uses zero custom backend infrastructure
 * and relies on local EngineForegroundService / NotificationManager notifications exclusively.
 */
class FcmPushTokenProvider(@Suppress("UNUSED_PARAMETER") private val context: Context) : PushTokenProvider {
    override fun register(onToken: (String) -> Unit, onFailure: () -> Unit) {
        onFailure()
    }

    companion object {
        fun isConfigured(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false
    }
}
