// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine

import ai.openvibe.android.engine.permissions.OemBatteryRescueRouter
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import ai.openvibe.android.engine.runtime.ProcessTreeSupervisor
import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.engine.service.EngineControlBroadcastReceiver
import ai.openvibe.android.engine.service.EngineControlCommandHandler
import ai.openvibe.android.engine.service.EngineForegroundService
import ai.openvibe.android.engine.service.TelemetryNotificationController
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class M08ForegroundServiceInstrumentedTest {
    @Test
    fun startsSpecialUseForegroundServiceAndEnforcesStaleTurnHaltAndRedactionOnRealAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = EngineLifecycleRepository()
        EngineControlBridge.resetForTest()
        EngineControlBridge.lifecycleRepository = repo
        repo.beginBootstrapForProject("proj-m08-avd", "OpenVibeDemo")
        repo.startTurn(turnUuid = "turn-avd-live", sessionId = "sess-avd", filesLockedCount = 2)

        val latch = CountDownLatch(1)
        var boundService: EngineForegroundService? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                boundService = (service as? EngineForegroundService.LocalBinder)?.getService()
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundService = null
            }
        }

        val svcIntent = EngineForegroundService.startServiceIntent(context)
        context.startForegroundService(svcIntent)
        assertTrue(context.bindService(svcIntent, conn, Context.BIND_AUTO_CREATE))
        assertTrue("EngineForegroundService failed to bind within 5s", latch.await(5, TimeUnit.SECONDS))
        assertNotNull(boundService)

        try {
            // Verify real NotificationManager channels on API 33 and API 35
            val nm = context.getSystemService(NotificationManager::class.java)!!
            assertNotNull(nm.getNotificationChannel(TelemetryNotificationController.CHANNEL_LIVE_TELEMETRY))
            assertNotNull(nm.getNotificationChannel(TelemetryNotificationController.CHANNEL_CRITICAL_ALERTS))

            // Verify lock-screen privacy redaction on live Notification object
            val notif = TelemetryNotificationController(context).buildLiveNotification(
                repo.snapshot.value,
                redactOnLockscreen = true,
            )
            assertEquals(Notification.VISIBILITY_PRIVATE, notif.visibility)
            assertNotNull(notif.publicVersion)
            assertFalse(
                notif.publicVersion.extras.getString(Notification.EXTRA_TITLE).orEmpty().contains("OpenVibeDemo"),
            )

            // Verify stale vs active turn Halt broadcast handling & < 2500ms settlement
            val haltStartMs = System.currentTimeMillis()
            val receiver = EngineControlBroadcastReceiver()
            var handledActiveHalt = false
            val haltDone = CountDownLatch(1)
            EngineControlBridge.commandHandler = object : EngineControlCommandHandler {
                override fun onHaltAgent(turnUuid: String?) {
                    handledActiveHalt = turnUuid == "turn-avd-live"
                    haltDone.countDown()
                }
                override fun onRetryFrozenTurn(turnUuid: String?) {}
                override fun onAbortFrozenTurn(turnUuid: String?) {}
                override fun onApprovePermission(turnUuid: String?) {}
                override fun onRejectPermission(turnUuid: String?) {}
                override fun onShutdownEngineIdle() {}
            }

            receiver.onReceive(
                context,
                Intent(TelemetryNotificationController.ACTION_HALT_AGENT)
                    .putExtra(TelemetryNotificationController.EXTRA_TURN_UUID, "stale-old-turn"),
            )
            assertEquals(1, EngineControlBridge.ignoredStaleIntentsCount)
            assertFalse(handledActiveHalt)

            receiver.onReceive(
                context,
                Intent(TelemetryNotificationController.ACTION_HALT_AGENT)
                    .putExtra(TelemetryNotificationController.EXTRA_TURN_UUID, "turn-avd-live"),
            )
            assertTrue(haltDone.await(1, TimeUnit.SECONDS))
            assertTrue(handledActiveHalt)

            // Real halt settlement under <= 2500ms hard deadline (even with live child process!)
            val sleeper = ProcessBuilder("/system/bin/sleep", "30").start()
            val sleepPid = ProcessTreeSupervisor(context.filesDir).discoverDirectProotPid(sleeper)
            assertTrue(sleepPid > 1)
            assertTrue(repo.haltActiveTurn(requestedTurnUuid = "turn-avd-live", opencodePid = sleepPid))
            val haltElapsedMs = System.currentTimeMillis() - haltStartMs
            assertTrue("Halt exceeded 2500ms deadline: ${haltElapsedMs}ms", haltElapsedMs <= 2_500L)
            assertEquals(EngineRuntimeState.READY_IDLE, repo.snapshot.value.runtimeState)
            sleeper.destroyForcibly()

            // Verify OemBatteryRescueRouter resolves fallback cleanly on AOSP/Google AVD
            val rescue = OemBatteryRescueRouter.resolveOemRescueTarget(context)
            assertNotNull(rescue.resolvedIntent.action ?: rescue.resolvedIntent.component)
        } finally {
            EngineControlBridge.commandHandler = null
            EngineControlBridge.lifecycleRepository = null
            runCatching { context.unbindService(conn) }
            context.stopService(svcIntent)
        }
    }
}
