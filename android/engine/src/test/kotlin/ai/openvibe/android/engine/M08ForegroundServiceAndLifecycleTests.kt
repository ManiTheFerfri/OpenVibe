// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine

import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.engine.permissions.OemBatteryRescueRouter
import ai.openvibe.android.engine.runtime.AgentTurnSubPhase
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.engine.service.EngineControlBroadcastReceiver
import ai.openvibe.android.engine.service.EngineTelemetryMapper
import ai.openvibe.android.engine.service.NotificationDismissRestoreReceiver
import ai.openvibe.android.engine.service.TelemetryNotificationController
import ai.opencode.server.OpenCodeServer
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M08ForegroundServiceAndLifecycleTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun dfsm14StatesProjectSwitchWd01AndHaltWorkWithinDeadline(): Unit = runBlocking {
        assertEquals(14, EngineRuntimeState.entries.size)
        val clock = TestMonotonicClock()
        val mockProc = tempDir.newFolder("m08_proc")
        val parentPid = 5000
        val childPid = 5001
        File(mockProc, "$parentPid").mkdirs()
        File(mockProc, "$parentPid/stat").writeText("$parentPid (opencode) S 1 1 1 0 -1 0 0 0 0 0 1 1 0 0 20 0 1 0 100 0 0")
        File(mockProc, "$childPid").mkdirs()
        File(mockProc, "$childPid/stat").writeText("$childPid (sleep) S $parentPid 1 1 0 -1 0 0 0 0 0 1 1 0 0 20 0 1 0 101 0 0")

        val signaled = mutableListOf<Pair<Int, Int>>()
        val repo = EngineLifecycleRepository(
            clock = clock,
            procRootDir = mockProc,
            signalSender = { pid, sig ->
                signaled += pid to sig
                // Simulate clean exit of child after first SIGTERM
                File(mockProc, "$childPid").deleteRecursively()
            },
            selfPidProvider = { 9999 },
        )

        // No pre-project warming
        try {
            repo.beginBootstrapForProject("   ")
            fail("Expected IllegalArgumentException for blank projectUuid")
        } catch (_: IllegalArgumentException) {
        }

        repo.beginBootstrapForProject("proj-a", "Payment API")
        assertEquals(EngineRuntimeState.VERIFYING_ROOTFS, repo.snapshot.value.runtimeState)
        repo.transitionState(EngineRuntimeState.READY_IDLE)

        // Project switch while READY_IDLE transitions SHUTTING_DOWN -> ALLOCATING_IPC_AND_PORTS
        var tornDown = false
        val switched = repo.switchActiveProject("proj-b", "Billing UI", onTeardownDaemon = { tornDown = true }).getOrThrow()
        assertTrue(tornDown)
        assertEquals(EngineRuntimeState.ALLOCATING_IPC_AND_PORTS, switched.runtimeState)
        assertEquals("proj-b", switched.activeProjectUuid)

        repo.transitionState(EngineRuntimeState.READY_IDLE)
        // Background idle auto-stop check (< 5m false, >= 5m true)
        assertFalse(repo.shouldAutoStopBackgroundIdleService(isAppInForeground = true))
        assertFalse(repo.shouldAutoStopBackgroundIdleService(isAppInForeground = false))
        clock.advanceBy(300_000L)
        assertTrue(repo.shouldAutoStopBackgroundIdleService(isAppInForeground = false))

        // Start turn & verify project switch blocked without confirmation
        repo.startTurn(turnUuid = "turn-1", sessionId = "sess-1", filesLockedCount = 3)
        assertTrue(repo.switchActiveProject("proj-c", confirmedIfActive = false).isFailure)

        // WD-01 quiet turn watchdog at 120s
        val turnStart = clock.elapsedRealtime()
        assertFalse(repo.evaluateQuietTurnWatchdog(turnStart, { false }) {})
        clock.advanceBy(120_000L)
        var wdSettled = false
        assertTrue(repo.evaluateQuietTurnWatchdog(turnStart, { false }) { wdSettled = true })
        assertTrue(wdSettled)
        assertEquals(EngineRuntimeState.READY_IDLE, repo.snapshot.value.runtimeState)

        // Per-turn Halt with stale turn guard + real MockWebServer POST /api/session/sess-2/interrupt
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"interrupted":true}"""))
            val localSrv = OpenCodeServer(
                url = server.url("/").toString().trimEnd('/'),
                username = "opencode",
                password = "pw1",
            )
            repo.startTurn(turnUuid = "turn-2", sessionId = "sess-2", filesLockedCount = 2)
            assertFalse("Stale turnUuid must be ignored", repo.haltActiveTurn(requestedTurnUuid = "stale-turn"))
            assertEquals(EngineRuntimeState.EXECUTING_AGENT_TURN, repo.snapshot.value.runtimeState)

            var proxyCanceled = false
            var flushed = false
            val halted = repo.haltActiveTurn(
                requestedTurnUuid = "turn-2",
                localServer = localSrv,
                opencodePid = parentPid,
                onCancelProxyCalls = { proxyCanceled = true },
                onFlushAndUnlock = { flushed = true },
            )
            assertTrue(halted)
            assertTrue(proxyCanceled)
            assertTrue(flushed)
            assertEquals(EngineRuntimeState.READY_IDLE, repo.snapshot.value.runtimeState)
            assertTrue(signaled.any { it.first == childPid })

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/session/sess-2/interrupt", recorded.path)
            assertNotNull(recorded.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun telemetryMapperRedactsAndNotificationRedactionAndStaleBroadcastsWork(): Unit = runBlocking {
        // Verify canonical 9 actions, 36-char truncation, and secret scrubbing
        assertEquals("Preparing workspace & locking files...", EngineTelemetryMapper.preparingWorkspaceAction())
        assertEquals("Thinking & planning architecture...", EngineTelemetryMapper.thinkingAction())
        assertEquals("Flushing changes to project folder...", EngineTelemetryMapper.flushingSafAction())
        assertEquals("Retrying connection (Attempt 2 • Next in 5s)...", EngineTelemetryMapper.retryingAction(2, 5))

        val (readPhase, readMsg) = EngineTelemetryMapper.mapToolCallAction("read", "/very/deep/path/ExtremelyLongKotlinFileNameExceeding36Chars.kt")
        assertEquals(AgentTurnSubPhase.READING_FILES, readPhase)
        assertTrue(readMsg.startsWith("Reading files: "))
        assertTrue(readMsg.removePrefix("Reading files: ").length <= 36)

        val (writePhase, writeMsg) = EngineTelemetryMapper.mapToolCallAction("edit", "src/App.kt")
        assertEquals(AgentTurnSubPhase.WRITING_CODE, writePhase)
        assertEquals("Writing code: App.kt", writeMsg)

        val (shPhase, shMsg) = EngineTelemetryMapper.mapToolCallAction("shell", "curl sk-secretkey1234567890 --flag")
        assertEquals(AgentTurnSubPhase.EXECUTING_SHELL, shPhase)
        assertFalse(shMsg.contains("sk-secretkey"))

        val (webPhase, webMsg) = EngineTelemetryMapper.mapToolCallAction("webfetch", "https://kotlinlang.org/docs/coroutines")
        assertEquals(AgentTurnSubPhase.WEB_RESEARCH, webPhase)
        assertEquals("Executing web research: kotlinlang.org", webMsg)

        val (subPhase, subMsg) = EngineTelemetryMapper.mapToolCallAction("subagent", "Database Debugger")
        assertEquals(AgentTurnSubPhase.REASONING, subPhase)
        assertEquals("Delegating sub-task: Database Debugger", subMsg)

        // Notification redaction, per-turn requestCode, and BroadcastReceiver stale-turn drop
        val app = RuntimeEnvironment.getApplication()
        val clock = TestMonotonicClock()
        val controller = TelemetryNotificationController(app, clock)
        val repo = EngineLifecycleRepository(clock = clock)
        EngineControlBridge.resetForTest()
        EngineControlBridge.lifecycleRepository = repo
        NotificationDismissRestoreReceiver.clearTrackedDismissalsForTest()

        repo.beginBootstrapForProject("proj-sec", "SecretCustomerRepo")
        val snap = repo.startTurn(turnUuid = "turn-live", sessionId = "s-live", filesLockedCount = 4)
        val notif = controller.buildLiveNotification(snap, redactOnLockscreen = true)
        assertEquals(Notification.VISIBILITY_PRIVATE, notif.visibility)
        assertNotNull(notif.publicVersion)
        val pubTitle = notif.publicVersion.extras.getString(Notification.EXTRA_TITLE).orEmpty()
        assertFalse("Public lockscreen notification must omit project name", pubTitle.contains("SecretCustomerRepo"))

        // Debounce check & runtime POST_NOTIFICATIONS permission gate
        assertFalse("Must not notify without POST_NOTIFICATIONS", controller.postOrUpdateLiveNotification(snap))
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(controller.postOrUpdateLiveNotification(snap))
        clock.advanceBy(100L)
        assertFalse(controller.postOrUpdateLiveNotification(snap))
        assertTrue(controller.postOrUpdateLiveNotification(snap.copy(runtimeState = EngineRuntimeState.HALTING_TURN)))

        // Stale turn broadcast ignored vs matching broadcast handled
        val receiver = EngineControlBroadcastReceiver()
        var haltedUuid: String? = null
        EngineControlBridge.commandHandler = object : ai.openvibe.android.engine.service.EngineControlCommandHandler {
            override fun onHaltAgent(turnUuid: String?) { haltedUuid = turnUuid }
            override fun onRetryFrozenTurn(turnUuid: String?) {}
            override fun onAbortFrozenTurn(turnUuid: String?) {}
            override fun onApprovePermission(turnUuid: String?) {}
            override fun onRejectPermission(turnUuid: String?) {}
            override fun onShutdownEngineIdle() {}
        }
        receiver.onReceive(
            app,
            Intent(TelemetryNotificationController.ACTION_HALT_AGENT).putExtra(
                TelemetryNotificationController.EXTRA_TURN_UUID,
                "stale-old-turn",
            ),
        )
        assertEquals(1, EngineControlBridge.ignoredStaleIntentsCount)
        assertEquals(null, haltedUuid)

        receiver.onReceive(
            app,
            Intent(TelemetryNotificationController.ACTION_HALT_AGENT).putExtra(
                TelemetryNotificationController.EXTRA_TURN_UUID,
                "turn-live",
            ),
        )
        assertEquals("turn-live", haltedUuid)

        // Ensure NotificationDismissRestoreReceiver tracks max 1 re-post per turnUuid
        val dismissRx = NotificationDismissRestoreReceiver()
        val dismissIntent = Intent(TelemetryNotificationController.ACTION_NOTIFICATION_DISMISSED).putExtra(
            TelemetryNotificationController.EXTRA_TURN_UUID,
            "turn-live",
        )
        dismissRx.onReceive(app, dismissIntent)
        dismissRx.onReceive(app, dismissIntent)
        assertEquals(setOf("turn-live"), NotificationDismissRestoreReceiver.repostedTurnUuids)

        // State transitions within <400ms bypass debounce so READY_IDLE/permission updates never strand
        assertTrue(controller.postOrUpdateLiveNotification(snap.copy(runtimeState = EngineRuntimeState.READY_IDLE, activeTurnUuid = null)))

        // Turn-scoped intent when no active turn exists is dropped as stale
        repo.transitionState(EngineRuntimeState.READY_IDLE) { it.copy(activeTurnUuid = null) }
        haltedUuid = null
        receiver.onReceive(
            app,
            Intent(TelemetryNotificationController.ACTION_HALT_AGENT).putExtra(
                TelemetryNotificationController.EXTRA_TURN_UUID,
                "turn-live",
            ),
        )
        assertEquals(2, EngineControlBridge.ignoredStaleIntentsCount)
        assertEquals(null, haltedUuid)

        // Check Android NotificationChannels in Robolectric NotificationManager
        val nm = app.getSystemService(NotificationManager::class.java)!!
        assertEquals(NotificationManager.IMPORTANCE_LOW, nm.getNotificationChannel(TelemetryNotificationController.CHANNEL_LIVE_TELEMETRY).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(TelemetryNotificationController.CHANNEL_CRITICAL_ALERTS).importance)

        // Check 5 OEM battery rescue vendor families + app details fallback
        assertEquals(2, OemBatteryRescueRouter.vendorComponentsForManufacturer("xiaomi").size)
        assertEquals(3, OemBatteryRescueRouter.vendorComponentsForManufacturer("oneplus").size)
        assertEquals(2, OemBatteryRescueRouter.vendorComponentsForManufacturer("samsung").size)
        assertEquals(1, OemBatteryRescueRouter.vendorComponentsForManufacturer("vivo").size)
        assertEquals(1, OemBatteryRescueRouter.vendorComponentsForManufacturer("huawei").size)
        val fallback = OemBatteryRescueRouter.resolveOemRescueTarget(app, "Samsung")
        assertFalse(fallback.isVendorSpecific)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, fallback.resolvedIntent.action)
    }
}
