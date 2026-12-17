package ai.opencode.app

import ai.opencode.core.dependencies.VoiceAvailability
import ai.opencode.core.dependencies.dependency
import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OpenVibeM01LaunchTest {
    @Test
    fun mainActivityColdLaunchesWithHardenedManifestAndVoiceDisabled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.startsWith("ai.openvibe.android"))
        assertFalse(dependency(VoiceAvailability))
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertTrue((context.applicationInfo.flags and ApplicationInfo.FLAG_SUPPORTS_RTL) != 0)

        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(
                (PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES or PackageManager.GET_ACTIVITIES).toLong(),
            ),
        )
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(Manifest.permission.RECORD_AUDIO in permissions)
        assertFalse(Manifest.permission.MODIFY_AUDIO_SETTINGS in permissions)
        assertFalse("android.permission.FOREGROUND_SERVICE_MICROPHONE" in permissions)
        assertFalse("android.permission.ACCESS_LOCAL_NETWORK" in permissions)

        val services = pkgInfo.services?.map { it.name }?.toSet().orEmpty()
        assertFalse("ai.opencode.feature.voice.VoiceCallService" in services)
        assertFalse("ai.opencode.feature.composer.DictationRecordingService" in services)
        assertFalse("ai.opencode.feature.system.widgets.StartCallTileService" in services)

        val activities = pkgInfo.activities?.map { it.name }?.toSet().orEmpty()
        assertFalse("ai.opencode.feature.system.intents.BackgroundCallActivity" in activities)

        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
            }
        }
    }
}
