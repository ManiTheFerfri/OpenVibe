// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.service

import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineLifecycleSnapshot
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import android.app.ForegroundServiceStartNotAllowedException
import android.app.InvalidForegroundServiceTypeException
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Zone-1 API 33–37 `specialUse` Foreground Service (`STOP_WITH_TASK = false`, `START_STICKY`)
 * enforcing `< 50 ms` synchronous `startForeground()`, explicit `ForegroundServiceStartNotAllowedException`
 * recovery fallback (`RT-14`), heartbeat-renewed 10-minute WakeLock/WiFiLock, and 5-minute
 * background idle auto-shutdown (Section 1.7).
 */
class EngineForegroundService : Service() {
    inner class LocalBinder : Binder() {
        fun getService(): EngineForegroundService = this@EngineForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val lockGuard = Any()
    private var telemetryController: TelemetryNotificationController? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiLockAcquiredElapsedMs: Long = 0L
    private var heartbeatJob: Job? = null
    private var observeJob: Job? = null

    var isAppInForeground: Boolean
        get() = EngineControlBridge.isAppInForeground
        set(value) {
            EngineControlBridge.isAppInForeground = value
        }

    override fun onCreate() {
        super.onCreate()
        EngineControlBridge.setForegroundServiceActive(true)
        telemetryController = TelemetryNotificationController(this)
        telemetryController?.ensureChannelsCreated()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = telemetryController ?: TelemetryNotificationController(this).also {
            telemetryController = it
            it.ensureChannelsCreated()
        }
        val snapshot = EngineControlBridge.lifecycleRepository?.snapshot?.value ?: EngineLifecycleSnapshot()
        val initialNotification = controller.buildLiveNotification(snapshot)

        if (!startForegroundSafe(controller, initialNotification)) {
            return START_NOT_STICKY
        }

        if (intent?.action == EngineControlBridge.ACTION_RUN_POST_UPDATE_MIGRATION) {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    EngineControlBridge.postUpdateMigrationHandler?.invoke()
                } catch (err: Throwable) {
                    Log.e(TAG, "Post-update migration handler failed", err)
                    controller.postMigrationFailedNotification(err.message ?: err.javaClass.simpleName)
                }
            }
        }

        if (observeJob == null) {
            startLifecycleObservation(controller)
        }
        if (heartbeatJob == null) {
            startHeartbeatMonitor()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        EngineControlBridge.setForegroundServiceActive(false)
        observeJob?.cancel()
        heartbeatJob?.cancel()
        releaseLocksQuietly()
        serviceScope.cancel()
        super.onDestroy()
    }

    internal fun startForegroundSafe(
        controller: TelemetryNotificationController,
        notification: Notification,
    ): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForegroundApi34(controller, notification)
        } else {
            startForeground(TelemetryNotificationController.TELEMETRY_NOTIFICATION_ID, notification)
            true
        }
    } catch (err: ForegroundServiceStartNotAllowedException) {
        Log.w(TAG, "Foreground service start blocked by OS", err)
        controller.postFgsStartBlockedNotification()
        stopSelf()
        false
    } catch (err: SecurityException) {
        Log.e(TAG, "Foreground service start denied by SecurityException", err)
        controller.postFgsStartBlockedNotification()
        stopSelf()
        false
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun startForegroundApi34(
        controller: TelemetryNotificationController,
        notification: Notification,
    ): Boolean = try {
        ServiceCompat.startForeground(
            this,
            TelemetryNotificationController.TELEMETRY_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        true
    } catch (err: InvalidForegroundServiceTypeException) {
        Log.e(TAG, "Foreground service start rejected due to invalid type", err)
        controller.postFgsStartBlockedNotification()
        stopSelf()
        false
    }

    private fun startLifecycleObservation(controller: TelemetryNotificationController) {
        val repo = EngineControlBridge.lifecycleRepository ?: return
        observeJob = serviceScope.launch {
            repo.snapshot.collectLatest { snap ->
                val needLocks = snap.runtimeState.holdsWakeLock || snap.isFlushingPostTurnSafSync
                if (needLocks) {
                    acquireOrRenewLocks()
                } else {
                    releaseLocksQuietly()
                }
                controller.postOrUpdateLiveNotification(snap)
            }
        }
    }

    private fun startHeartbeatMonitor() {
        heartbeatJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(EngineLifecycleRepository.WAKELOCK_RENEW_INTERVAL_MS)
                val repo = EngineControlBridge.lifecycleRepository ?: continue
                val snap = repo.snapshot.value
                val hasActiveCalls = EngineControlBridge.isTurnActiveProvider?.invoke() == true
                if (snap.runtimeState.holdsWakeLock || snap.isFlushingPostTurnSafSync || hasActiveCalls) {
                    acquireOrRenewLocks()
                } else if (
                    repo.shouldAutoStopBackgroundIdleService(
                        isAppInForeground = EngineControlBridge.isAppInForeground,
                        hasActiveInFlightCalls = false,
                    )
                ) {
                    releaseLocksQuietly()
                    repo.transitionState(EngineRuntimeState.SHUTTING_DOWN)
                    repo.transitionState(EngineRuntimeState.STOPPED)
                    ServiceCompat.stopForeground(this@EngineForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    break
                }
            }
        }
    }

    private fun acquireOrRenewLocks() {
        synchronized(lockGuard) {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null) {
                val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                    setReferenceCounted(false)
                    wakeLock = this
                }
                wl.acquire(EngineLifecycleRepository.WAKELOCK_LEASE_CEILING_MS)
            }
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            if (wm != null) {
                @Suppress("DEPRECATION")
                val wfl = wifiLock ?: wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WIFILOCK_TAG).apply {
                    setReferenceCounted(false)
                    wifiLock = this
                }
                val now = SystemClock.elapsedRealtime()
                if (wfl.isHeld && wifiLockAcquiredElapsedMs > 0L &&
                    (now - wifiLockAcquiredElapsedMs) >= EngineLifecycleRepository.WAKELOCK_LEASE_CEILING_MS
                ) {
                    runCatching { wfl.release() }
                    wifiLockAcquiredElapsedMs = 0L
                }
                if (!wfl.isHeld) {
                    runCatching {
                        wfl.acquire()
                        wifiLockAcquiredElapsedMs = now
                    }
                }
            }
        }
    }

    private fun releaseLocksQuietly() {
        synchronized(lockGuard) {
            wakeLock?.let { wl ->
                if (wl.isHeld) {
                    runCatching { wl.release() }
                }
            }
            wifiLock?.let { wfl ->
                if (wfl.isHeld) {
                    runCatching { wfl.release() }
                }
            }
            wifiLockAcquiredElapsedMs = 0L
        }
    }

    companion object {
        private const val TAG = "EngineForegroundService"
        private const val WAKELOCK_TAG = "OpenVibe::AgentTurnWakeLock"
        private const val WIFILOCK_TAG = "OpenVibe::AgentTurnWifiLock"

        fun startServiceIntent(context: Context): Intent =
            Intent(context, EngineForegroundService::class.java)
    }
}
