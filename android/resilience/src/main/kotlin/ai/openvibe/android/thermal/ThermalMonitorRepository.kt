// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.thermal

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.thermal.ThermalMitigationDirectives
import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Canonical 3-state `ThermalDeviceState` DFSM (`Section 14.2`). */
enum class ThermalDeviceState {
    NOMINAL_COOL,
    ELEVATED_WARM_WARNING,
    CRITICAL_DANGEROUS_HEAT,
}

typealias ThermalMitigationDirectives = ai.openvibe.android.core.thermal.ThermalMitigationDirectives

data class ThermalMonitorUiSnapshot(
    val state: ThermalDeviceState = ThermalDeviceState.NOMINAL_COOL,
    val batteryTempTenthsC: Int? = null,
    val batteryHealth: Int = BatteryManager.BATTERY_HEALTH_GOOD,
    val plugged: Int = 0,
    val osThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val thermalHeadroom: Float = Float.NaN,
    val isSnoozed: Boolean = false,
    val snoozedUntilElapsedMs: Long? = null,
    val isBannerVisible: Boolean = false,
    val mitigationDirectives: ThermalMitigationDirectives = ThermalMitigationDirectives.NOMINAL,
)

/**
 * Hysteretic API 33+ thermal monitor fusing `Intent.ACTION_BATTERY_CHANGED`,
 * `PowerManager.addThermalStatusListener`, and `PowerManager.getThermalHeadroom(10)`
 * with Schmitt-trigger hysteresis, snooze-break protection, and actionable Critical
 * self-mitigation (`Section 6.3`, `M14`, `TC-23`).
 */
class ThermalMonitorRepository(
    context: Context? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val headroomForecastSeconds: Int = HEADROOM_FORECAST_SECONDS,
    private val listenerExecutor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenVibe-ThermalMonitor").apply { isDaemon = true }
    },
    private val onCacheTrimRequested: (() -> Unit)? = null,
    private val mitigationSink: (ThermalMitigationDirectives) -> Unit = ThermalMitigationRegistry::update,
) {
    private val appContext: Context? = context?.applicationContext ?: context
    private val stateLock = Any()

    private val _thermalState = MutableStateFlow(ThermalDeviceState.NOMINAL_COOL)
    val thermalState: StateFlow<ThermalDeviceState> = _thermalState.asStateFlow()

    private val _mitigationDirectives = MutableStateFlow(ThermalMitigationDirectives.NOMINAL)
    val mitigationDirectives: StateFlow<ThermalMitigationDirectives> = _mitigationDirectives.asStateFlow()

    private val _uiSnapshot = MutableStateFlow(ThermalMonitorUiSnapshot())
    val uiSnapshot: StateFlow<ThermalMonitorUiSnapshot> = _uiSnapshot.asStateFlow()

    private var started: Boolean = false
    private var powerManager: PowerManager? = null
    private var thermalStatusListener: PowerManager.OnThermalStatusChangedListener? = null
    private var batteryReceiver: BroadcastReceiver? = null

    private var lastValidTempTenthsC: Int? = null
    private var lastBatteryHealth: Int = BatteryManager.BATTERY_HEALTH_GOOD
    private var lastPlugged: Int = 0
    private var lastOsThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var lastThermalHeadroom: Float = Float.NaN

    private var snoozedForState: ThermalDeviceState? = null
    private var snoozedUntilElapsedMs: Long? = null
    private var snoozedAtTempTenthsC: Int? = null
    private var snoozedAtOsThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE

    val isRegistered: Boolean
        get() = synchronized(stateLock) { started }

    /**
     * Dynamically registers `ACTION_BATTERY_CHANGED` (`RECEIVER_NOT_EXPORTED`) and
     * `PowerManager.addThermalStatusListener` while `MainActivity` is `STARTED` or
     * `EngineForegroundService` is active.
     */
    fun start() {
        val ctx = appContext ?: return
        synchronized(stateLock) {
            if (started) return
            started = true

            val pm = ctx.getSystemService(PowerManager::class.java)
            powerManager = pm
            if (pm != null) {
                runCatching { pm.currentThermalStatus }.getOrNull()?.let { status ->
                    lastOsThermalStatus = status
                }
                runCatching { pm.getThermalHeadroom(headroomForecastSeconds) }.getOrNull()?.let { headroom ->
                    lastThermalHeadroom = normalizeHeadroom(headroom)
                }
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    onOsThermalStatusChanged(status)
                }
                thermalStatusListener = listener
                runCatching { pm.addThermalStatusListener(listenerExecutor, listener) }
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    handleBatteryIntent(intent)
                }
            }
            batteryReceiver = receiver
            val stickyIntent = ContextCompat.registerReceiver(
                ctx,
                receiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            if (stickyIntent != null) {
                handleBatteryIntentLocked(stickyIntent)
            }
            evaluateLocked()
        }
    }

    fun stop() {
        val ctx = appContext
        synchronized(stateLock) {
            if (!started) return
            started = false

            batteryReceiver?.let { receiver ->
                if (ctx != null) {
                    runCatching { ctx.unregisterReceiver(receiver) }
                }
            }
            batteryReceiver = null

            val pm = powerManager
            val listener = thermalStatusListener
            if (pm != null && listener != null) {
                runCatching { pm.removeThermalStatusListener(listener) }
            }
            thermalStatusListener = null
            powerManager = null
        }
    }

    fun handleBatteryIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_BATTERY_CHANGED) return
        synchronized(stateLock) {
            handleBatteryIntentLocked(intent)
            sampleHeadroomLocked()
            evaluateLocked()
        }
    }

    fun onBatteryChanged(
        tempTenthsC: Int?,
        batteryHealth: Int = lastBatteryHealth,
        plugged: Int = lastPlugged,
    ) {
        synchronized(stateLock) {
            if (tempTenthsC != null && tempTenthsC in MIN_VALID_TEMP_TENTHS_C..MAX_VALID_TEMP_TENTHS_C) {
                lastValidTempTenthsC = tempTenthsC
            }
            if (batteryHealth >= 0) {
                lastBatteryHealth = batteryHealth
            }
            if (plugged >= 0) {
                lastPlugged = plugged
            }
            evaluateLocked()
        }
    }

    fun onOsThermalStatusChanged(status: Int) {
        synchronized(stateLock) {
            if (status >= 0) {
                lastOsThermalStatus = status
            }
            sampleHeadroomLocked()
            evaluateLocked()
        }
    }

    fun onThermalHeadroomSampled(headroom: Float) {
        synchronized(stateLock) {
            lastThermalHeadroom = normalizeHeadroom(headroom)
            evaluateLocked()
        }
    }

    fun snoozeCurrentAdvisory(currentState: ThermalDeviceState = _thermalState.value) {
        synchronized(stateLock) {
            val activeState = _thermalState.value
            if (activeState == ThermalDeviceState.NOMINAL_COOL || currentState == ThermalDeviceState.NOMINAL_COOL) {
                clearSnoozeLocked()
                evaluateLocked()
                return
            }
            val durationMs = when (activeState) {
                ThermalDeviceState.ELEVATED_WARM_WARNING -> ELEVATED_SNOOZE_MS
                ThermalDeviceState.CRITICAL_DANGEROUS_HEAT -> CRITICAL_SNOOZE_MS
                ThermalDeviceState.NOMINAL_COOL -> 0L
            }
            if (durationMs > 0L) {
                snoozedForState = activeState
                snoozedUntilElapsedMs = clock.elapsedRealtime() + durationMs
                snoozedAtTempTenthsC = lastValidTempTenthsC
                snoozedAtOsThermalStatus = lastOsThermalStatus
            }
            evaluateLocked()
        }
    }

    fun refreshSnoozeState() {
        synchronized(stateLock) {
            evaluateLocked()
        }
    }

    private fun handleBatteryIntentLocked(intent: Intent) {
        val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (rawTemp in MIN_VALID_TEMP_TENTHS_C..MAX_VALID_TEMP_TENTHS_C) {
            lastValidTempTenthsC = rawTemp
        }
        val health = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)
        if (health >= 0) {
            lastBatteryHealth = health
        }
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        if (plugged >= 0) {
            lastPlugged = plugged
        }
    }

    private fun sampleHeadroomLocked() {
        val pm = powerManager ?: return
        runCatching { pm.getThermalHeadroom(headroomForecastSeconds) }.getOrNull()?.let { headroom ->
            lastThermalHeadroom = normalizeHeadroom(headroom)
        }
    }

    private fun evaluateLocked() {
        val prevState = _thermalState.value
        val temp = lastValidTempTenthsC
        val isHealthOverheat = lastBatteryHealth == BatteryManager.BATTERY_HEALTH_OVERHEAT
        val isOsCritical = lastOsThermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL
        val isOsSevere = lastOsThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val isTempCritical = temp != null && temp >= THERMAL_CRIT_TENTHS_C
        val isTempElevated = temp != null && temp >= THERMAL_WARN_TENTHS_C
        val isHeadroomHigh = !lastThermalHeadroom.isNaN() && lastThermalHeadroom >= HEADROOM_WARN_THRESHOLD
        val isHeadroomClear = lastThermalHeadroom.isNaN() || lastThermalHeadroom < HEADROOM_CLEAR_THRESHOLD

        var nextState = prevState
        if (isTempCritical || isHealthOverheat || isOsCritical) {
            nextState = ThermalDeviceState.CRITICAL_DANGEROUS_HEAT
        } else {
            if (nextState == ThermalDeviceState.CRITICAL_DANGEROUS_HEAT) {
                val canStepDownFromCritical =
                    (temp == null || temp <= THERMAL_STEP_DOWN_TENTHS_C) &&
                        !isHealthOverheat &&
                        !isOsCritical
                if (canStepDownFromCritical) {
                    nextState = ThermalDeviceState.ELEVATED_WARM_WARNING
                }
            }
            if (nextState == ThermalDeviceState.ELEVATED_WARM_WARNING) {
                val canClearToNominal =
                    (temp == null || temp <= THERMAL_CLEAR_TENTHS_C) &&
                        !isOsSevere &&
                        isHeadroomClear
                if (canClearToNominal) {
                    nextState = ThermalDeviceState.NOMINAL_COOL
                }
            } else if (nextState == ThermalDeviceState.NOMINAL_COOL) {
                if (isTempElevated || isOsSevere || isHeadroomHigh) {
                    nextState = ThermalDeviceState.ELEVATED_WARM_WARNING
                }
            }
        }

        // Update snooze validity & check break conditions
        val nowElapsed = clock.elapsedRealtime()
        val snoozeTarget = snoozedForState
        val snoozeDeadline = snoozedUntilElapsedMs
        if (snoozeTarget != null && snoozeDeadline != null) {
            val expired = nowElapsed >= snoozeDeadline
            val cleared = nextState == ThermalDeviceState.NOMINAL_COOL
            val escalatedState = snoozeTarget == ThermalDeviceState.ELEVATED_WARM_WARNING &&
                nextState == ThermalDeviceState.CRITICAL_DANGEROUS_HEAT
            val escalatedOs = lastOsThermalStatus > snoozedAtOsThermalStatus
            val tempBase = snoozedAtTempTenthsC
            val criticalTempRise = snoozeTarget == ThermalDeviceState.CRITICAL_DANGEROUS_HEAT &&
                tempBase != null &&
                temp != null &&
                (temp - tempBase) >= CRITICAL_SNOOZE_BREAK_DELTA_TENTHS
            if (expired || cleared || escalatedState || escalatedOs || criticalTempRise) {
                clearSnoozeLocked()
            }
        }

        val activeSnoozeUntil = snoozedUntilElapsedMs
        val isSnoozed = activeSnoozeUntil != null && nowElapsed < activeSnoozeUntil
        val isBannerVisible = nextState != ThermalDeviceState.NOMINAL_COOL && !isSnoozed

        val directives = if (nextState == ThermalDeviceState.CRITICAL_DANGEROUS_HEAT) {
            ThermalMitigationDirectives.CRITICAL
        } else {
            ThermalMitigationDirectives.NOMINAL
        }

        _thermalState.value = nextState
        if (_mitigationDirectives.value != directives) {
            _mitigationDirectives.value = directives
            mitigationSink(directives)
        }
        if (prevState != ThermalDeviceState.CRITICAL_DANGEROUS_HEAT &&
            nextState == ThermalDeviceState.CRITICAL_DANGEROUS_HEAT
        ) {
            onCacheTrimRequested?.invoke()
        }

        _uiSnapshot.value = ThermalMonitorUiSnapshot(
            state = nextState,
            batteryTempTenthsC = temp,
            batteryHealth = lastBatteryHealth,
            plugged = lastPlugged,
            osThermalStatus = lastOsThermalStatus,
            thermalHeadroom = lastThermalHeadroom,
            isSnoozed = isSnoozed,
            snoozedUntilElapsedMs = activeSnoozeUntil,
            isBannerVisible = isBannerVisible,
            mitigationDirectives = directives,
        )
    }

    private fun clearSnoozeLocked() {
        snoozedForState = null
        snoozedUntilElapsedMs = null
        snoozedAtTempTenthsC = null
        snoozedAtOsThermalStatus = PowerManager.THERMAL_STATUS_NONE
    }

    private fun normalizeHeadroom(raw: Float): Float =
        if (raw.isNaN() || raw <= 0f) Float.NaN else raw

    companion object Key : DependencyKey<ThermalMonitorRepository> {
        override val liveValue: ThermalMonitorRepository by lazy {
            ThermalMonitorRepository(
                context = dependency(AppContext),
                onCacheTrimRequested = { ThermalMitigationRegistry.requestCacheTrim() },
            )
        }
        override val testValue: ThermalMonitorRepository get() = ThermalMonitorRepository(context = null)

        const val MIN_VALID_TEMP_TENTHS_C: Int = -200
        const val MAX_VALID_TEMP_TENTHS_C: Int = 850

        const val THERMAL_WARN_TENTHS_C: Int = 430
        const val THERMAL_CRIT_TENTHS_C: Int = 460
        const val THERMAL_STEP_DOWN_TENTHS_C: Int = 440
        const val THERMAL_CLEAR_TENTHS_C: Int = 405

        const val HEADROOM_WARN_THRESHOLD: Float = 0.95f
        const val HEADROOM_CLEAR_THRESHOLD: Float = 0.85f
        const val HEADROOM_FORECAST_SECONDS: Int = 10

        const val ELEVATED_SNOOZE_MS: Long = 15L * 60L * 1_000L
        const val CRITICAL_SNOOZE_MS: Long = 10L * 60L * 1_000L
        const val CRITICAL_SNOOZE_BREAK_DELTA_TENTHS: Int = 20
    }
}
