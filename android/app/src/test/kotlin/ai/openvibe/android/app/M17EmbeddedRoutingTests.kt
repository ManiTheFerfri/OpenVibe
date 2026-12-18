// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.app.AppFeature
import ai.opencode.app.AppTestShared
import ai.opencode.app.showsResonance
import ai.opencode.feature.system.NotificationDestination
import android.app.Application
import android.content.Intent
import androidx.core.net.toUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class M17EmbeddedRoutingTests {
    @Test
    fun embeddedModeDisablesLanOnboardingAndPairingDeepLinks() {
        val shared = AppTestShared()
        val state = shared.run { AppFeature.State.initial(embeddedLocalMode = true) }
        assertTrue(state.embeddedLocalMode)
        assertFalse(state.showsResonance)

        val lanPairIntent = Intent(
            Intent.ACTION_VIEW,
            "https://opencode.ai/connect/abc?address=192.168.1.5:4096&token=t".toUri(),
        )
        assertNull(DeepLinkIntentRouter.routeIncomingIntent(lanPairIntent))

        val notificationIntent = Intent(NotificationDestination.ACTION_OPEN).apply {
            putExtra(NotificationDestination.EXTRA_SERVER, "local-engine")
            putExtra(NotificationDestination.EXTRA_SESSION, "ses_123")
        }
        val routed = DeepLinkIntentRouter.routeIncomingIntent(notificationIntent)
        assertEquals(
            AppFeature.Action.NotificationOpened(NotificationDestination("local-engine", "ses_123")),
            routed,
        )
    }
}
