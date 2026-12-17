package ai.opencode.app

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.VoiceAvailability
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeConnectionFeature
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.drawer.drawerOffersCall
import ai.opencode.feature.session.SessionFeature
import ai.opencode.feature.session.isVoiceAvailable
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsPage
import ai.opencode.feature.system.notifications.FcmPushTokenProvider
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import android.Manifest
import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OpenVibeM01ComplianceTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun voiceAvailabilityLiveValueIsDisabled() {
        assertFalse(VoiceAvailability.liveValue)
    }

    @Test
    fun voiceAvailabilityFalseDisablesSessionVoice() {
        val values = DependencyValues.testing().update {
            this[VoiceAvailability] = false
        }
        DependencyValues.withValues(values) {
            val server = OpenCodeServer(url = "http://127.0.0.1:4096", username = "opencode", password = "secret")
            val session = OpenCodeSession(
                id = "ses_m01",
                serverTitle = "M01",
                projectID = "/workspace/p1",
                directory = "/workspace/p1",
                updatedAt = Instant.ofEpochSecond(1_800_000_000),
            )
            val state = SessionFeature.State.session(server = server, session = session)
            assertFalse(state.isVoiceAvailable)

            // Reducer-level voice & dictation gates (no bypasses via CallButtonTapped/VoiceTapped/MicPressBegan).
            val sessionReducer = SessionFeature()
            assertEquals(state, sessionReducer.reduce(state, SessionFeature.Action.CallButtonTapped).state)
            assertEquals(state, sessionReducer.reduce(state, SessionFeature.Action.VoiceTapped).state)
            assertEquals(state, sessionReducer.reduce(state, SessionFeature.Action.micPressBegan).state)
            assertEquals(state, sessionReducer.reduce(state, SessionFeature.Action.micTapped).state)

            // Drawer must not offer call even when sessionDetail == null.
            val homeState = HomeFeature.State(
                connection = HomeConnectionFeature.State(server = server),
                sessions = listOf(session),
                sessionDetail = null,
            )
            assertFalse(homeState.drawerOffersCall)

            // Settings must refuse pushing voice pages when VoiceAvailability == false.
            val settingsState = SettingsFeature.State(server = server)
            val pushedVoice = SettingsFeature().reduce(settingsState, SettingsFeature.Action.PagePushed(SettingsPage.Voice))
            assertTrue(pushedVoice.state.path.isEmpty())
        }
    }

    @Test
    fun fcmPushIsDisabledAndUnconfigured() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(FcmPushTokenProvider.isConfigured(app))
        var failed = false
        FcmPushTokenProvider(app).register(onToken = {}, onFailure = { failed = true })
        assertTrue(failed)
    }

    @Test
    fun mergedManifestStripsVoiceAndLanAndEnablesRtlWithoutBackup() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(app.packageName.startsWith("ai.openvibe.android"))
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertTrue((app.applicationInfo.flags and ApplicationInfo.FLAG_SUPPORTS_RTL) != 0)

        @Suppress("DEPRECATION")
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES or PackageManager.GET_ACTIVITIES,
        )
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(Manifest.permission.RECORD_AUDIO in permissions)
        assertFalse(Manifest.permission.MODIFY_AUDIO_SETTINGS in permissions)
        assertFalse("android.permission.FOREGROUND_SERVICE_MICROPHONE" in permissions)
        assertFalse("android.permission.ACCESS_LOCAL_NETWORK" in permissions)

        val services: Set<String> = pkgInfo.services
            ?.map { service: ServiceInfo -> service.name }
            ?.toSet()
            .orEmpty()
        assertFalse("ai.opencode.feature.voice.VoiceCallService" in services)
        assertFalse("ai.opencode.feature.composer.DictationRecordingService" in services)
        assertFalse("ai.opencode.feature.system.widgets.StartCallTileService" in services)

        val activities: Set<String> = pkgInfo.activities?.map { it.name }?.toSet().orEmpty()
        assertFalse("ai.opencode.feature.system.intents.BackgroundCallActivity" in activities)
    }

    @Test
    fun activitiesHonorPersianRtlLocaleWithoutLeftToRightOverride() {
        val base = RuntimeEnvironment.getApplication()
        val faConfig = Configuration(base.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("fa-IR"))
        }
        val faContext = base.createConfigurationContext(faConfig)
        assertEquals(View.LAYOUT_DIRECTION_RTL, faContext.resources.configuration.layoutDirection)

        fun attachAndCheckRtl(activity: android.app.Activity) {
            val attach = android.content.ContextWrapper::class.java
                .getDeclaredMethod("attachBaseContext", android.content.Context::class.java)
            attach.isAccessible = true
            attach.invoke(activity, faContext)
            assertEquals(View.LAYOUT_DIRECTION_RTL, activity.resources.configuration.layoutDirection)
        }

        attachAndCheckRtl(MainActivity())
        attachAndCheckRtl(ai.opencode.feature.system.share.ShareActivity())
        attachAndCheckRtl(ai.opencode.feature.system.intents.AskOpenCodeActivity())
    }
}
