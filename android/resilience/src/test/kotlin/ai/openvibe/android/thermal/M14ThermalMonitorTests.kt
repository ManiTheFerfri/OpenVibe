// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.thermal

import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.core.time.TestMonotonicClock
import android.os.BatteryManager
import android.os.PowerManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class M14ThermalMonitorTests {

    @Before
    fun setUp() {
        ThermalMitigationRegistry.reset()
    }

    @After
    fun tearDown() {
        ThermalMitigationRegistry.reset()
    }

    @Test
    fun tc23SchmittTriggerSequenceOsCriticalHoldAndMitigationWork() {
        val clock = TestMonotonicClock()
        var cacheTrimCalls = 0
        val repo = ThermalMonitorRepository(
            context = null,
            clock = clock,
            onCacheTrimRequested = { cacheTrimCalls++ },
        )

        // 410 -> NOMINAL_COOL
        repo.onBatteryChanged(tempTenthsC = 410)
        assertEquals(ThermalDeviceState.NOMINAL_COOL, repo.thermalState.value)
        assertFalse(repo.uiSnapshot.value.isBannerVisible)
        assertFalse(ThermalMitigationRegistry.directives.value.pauseBackgroundInboundSafSync)

        // 432 -> ELEVATED_WARM_WARNING
        repo.onBatteryChanged(tempTenthsC = 432)
        assertEquals(ThermalDeviceState.ELEVATED_WARM_WARNING, repo.thermalState.value)
        assertTrue(repo.uiSnapshot.value.isBannerVisible)
        assertFalse(repo.mitigationDirectives.value.pauseBackgroundInboundSafSync)
        assertEquals(0, cacheTrimCalls)

        // 427 -> holds ELEVATED_WARM_WARNING (clear threshold is <= 405)
        repo.onBatteryChanged(tempTenthsC = 427)
        assertEquals(ThermalDeviceState.ELEVATED_WARM_WARNING, repo.thermalState.value)

        // 465 -> CRITICAL_DANGEROUS_HEAT + self-mitigation
        repo.onBatteryChanged(tempTenthsC = 465)
        assertEquals(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT, repo.thermalState.value)
        assertEquals(1, cacheTrimCalls)
        val critical = repo.mitigationDirectives.value
        assertTrue(critical.pauseBackgroundInboundSafSync)
        assertTrue(critical.trimUiImageAndDiffCaches)
        assertEquals("1", critical.guestEnvOverrides["OPENVIBE_MAX_TEST_WORKERS"])
        assertEquals(15, critical.throttleTerminalFps)
        assertEquals(critical, ThermalMitigationRegistry.directives.value)

        // 445 -> holds CRITICAL_DANGEROUS_HEAT (step-down threshold is <= 440)
        repo.onBatteryChanged(tempTenthsC = 445)
        assertEquals(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT, repo.thermalState.value)

        // THERMAL_STATUS_CRITICAL holds CRITICAL even when temp drops to 438 and 404
        repo.onOsThermalStatusChanged(PowerManager.THERMAL_STATUS_CRITICAL)
        repo.onBatteryChanged(tempTenthsC = 438)
        assertEquals(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT, repo.thermalState.value)
        repo.onBatteryChanged(tempTenthsC = 404)
        assertEquals(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT, repo.thermalState.value)
        assertTrue(ThermalMitigationRegistry.directives.value.pauseBackgroundInboundSafSync)

        // Once osThermalStatus drops below CRITICAL at 438, steps down to ELEVATED (not NOMINAL)
        repo.onBatteryChanged(tempTenthsC = 438)
        repo.onOsThermalStatusChanged(PowerManager.THERMAL_STATUS_MODERATE)
        assertEquals(ThermalDeviceState.ELEVATED_WARM_WARNING, repo.thermalState.value)
        assertFalse(repo.mitigationDirectives.value.pauseBackgroundInboundSafSync)
        assertTrue(repo.mitigationDirectives.value.guestEnvOverrides.isEmpty())

        // 404 -> clears to NOMINAL_COOL
        repo.onBatteryChanged(tempTenthsC = 404)
        assertEquals(ThermalDeviceState.NOMINAL_COOL, repo.thermalState.value)
        assertFalse(repo.uiSnapshot.value.isBannerVisible)
        assertEquals(ThermalMitigationDirectives.NOMINAL, ThermalMitigationRegistry.directives.value)
    }

    @Test
    fun rejectsCorruptedBatteryReadingsAndFusesOverheatAndHeadroom() {
        val repo = ThermalMonitorRepository(context = null)

        repo.onBatteryChanged(tempTenthsC = 390)
        // Out-of-range readings (< -200 or > 850) must be rejected without changing stored temp
        repo.onBatteryChanged(tempTenthsC = -250)
        repo.onBatteryChanged(tempTenthsC = 900)
        assertEquals(390, repo.uiSnapshot.value.batteryTempTenthsC)
        assertEquals(ThermalDeviceState.NOMINAL_COOL, repo.thermalState.value)

        // Headroom <= 0 or NaN ignored; >= 0.95f triggers ELEVATED; holds until < 0.85f
        repo.onThermalHeadroomSampled(-1.0f)
        assertEquals(ThermalDeviceState.NOMINAL_COOL, repo.thermalState.value)
        assertTrue(repo.uiSnapshot.value.thermalHeadroom.isNaN())

        repo.onThermalHeadroomSampled(0.95f)
        assertEquals(ThermalDeviceState.ELEVATED_WARM_WARNING, repo.thermalState.value)

        repo.onThermalHeadroomSampled(0.86f)
        assertEquals(ThermalDeviceState.ELEVATED_WARM_WARNING, repo.thermalState.value)

        repo.onThermalHeadroomSampled(0.84f)
        assertEquals(ThermalDeviceState.NOMINAL_COOL, repo.thermalState.value)

        // BATTERY_HEALTH_OVERHEAT triggers CRITICAL even at cool 38.0C and holds until cleared
        repo.onBatteryChanged(tempTenthsC = 380, batteryHealth = BatteryManager.BATTERY_HEALTH_OVERHEAT)
        assertEquals(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT, repo.thermalState.value)
        repo.onBatteryChanged(tempTenthsC = 380, batteryHealth = BatteryManager.BATTERY_HEALTH_GOOD)
        assertEquals(ThermalDeviceState.NOMINAL_COOL, repo.thermalState.value)
    }

    @Test
    fun snoozeExpiryAndCriticalTwentyTenthsRiseBreakPolicyWork() {
        val clock = TestMonotonicClock()
        val repo = ThermalMonitorRepository(context = null, clock = clock)

        // Elevated snooze = 15 minutes (900_000 ms)
        repo.onBatteryChanged(tempTenthsC = 435)
        assertTrue(repo.uiSnapshot.value.isBannerVisible)
        repo.snoozeCurrentAdvisory(ThermalDeviceState.ELEVATED_WARM_WARNING)
        assertTrue(repo.uiSnapshot.value.isSnoozed)
        assertFalse(repo.uiSnapshot.value.isBannerVisible)

        clock.advanceBy(899_999L)
        repo.refreshSnoozeState()
        assertTrue(repo.uiSnapshot.value.isSnoozed)

        clock.advanceBy(1L)
        repo.refreshSnoozeState()
        assertFalse(repo.uiSnapshot.value.isSnoozed)
        assertTrue(repo.uiSnapshot.value.isBannerVisible)
        assertNull(repo.uiSnapshot.value.snoozedUntilElapsedMs)

        // Escalation from ELEVATED snooze to CRITICAL immediately breaks snooze
        repo.snoozeCurrentAdvisory(ThermalDeviceState.ELEVATED_WARM_WARNING)
        assertTrue(repo.uiSnapshot.value.isSnoozed)
        repo.onBatteryChanged(tempTenthsC = 460)
        assertEquals(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT, repo.thermalState.value)
        assertFalse(repo.uiSnapshot.value.isSnoozed)
        assertTrue(repo.uiSnapshot.value.isBannerVisible)

        // CRITICAL snooze = 10 minutes (600_000 ms), broken on +20 tenths (+2.0C) rise
        repo.snoozeCurrentAdvisory(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT)
        assertTrue(repo.uiSnapshot.value.isSnoozed)
        assertFalse(repo.uiSnapshot.value.isBannerVisible)

        // +19 tenths keeps snooze intact
        repo.onBatteryChanged(tempTenthsC = 479)
        assertTrue(repo.uiSnapshot.value.isSnoozed)

        // +20 tenths (460 -> 480) breaks snooze immediately
        repo.onBatteryChanged(tempTenthsC = 480)
        assertFalse(repo.uiSnapshot.value.isSnoozed)
        assertTrue(repo.uiSnapshot.value.isBannerVisible)
    }

    @Test
    fun criticalTransitionSignalsCacheTrimRegistryAndIdempotentRegistryReset() {
        val repo = ThermalMonitorRepository(
            context = null,
            onCacheTrimRequested = { ThermalMitigationRegistry.requestCacheTrim() },
        )
        assertEquals(0L, ThermalMitigationRegistry.cacheTrimRequests.value)
        repo.onBatteryChanged(tempTenthsC = 465)
        assertEquals(1L, ThermalMitigationRegistry.cacheTrimRequests.value)
        repo.onBatteryChanged(tempTenthsC = 470) // remains CRITICAL -> no redundant trim storm
        assertEquals(1L, ThermalMitigationRegistry.cacheTrimRequests.value)
    }
}
