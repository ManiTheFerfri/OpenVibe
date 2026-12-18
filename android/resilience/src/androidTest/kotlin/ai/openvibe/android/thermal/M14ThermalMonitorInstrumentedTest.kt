// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.thermal

import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import android.content.Intent
import android.os.BatteryManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M14ThermalMonitorInstrumentedTest {

    @After
    fun tearDown() {
        ThermalMitigationRegistry.reset()
    }

    @Test
    fun registersRealNotExportedReceiverAndPowerManagerThermalListenerWithoutSecurityException() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = ThermalMonitorRepository(context = context)

        repo.start()
        assertTrue(repo.isRegistered)

        try {
            val criticalIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(BatteryManager.EXTRA_TEMPERATURE, 465)
                putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
                putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
            }
            repo.handleBatteryIntent(criticalIntent)
            assertEquals(ThermalDeviceState.CRITICAL_DANGEROUS_HEAT, repo.thermalState.value)
            assertTrue(ThermalMitigationRegistry.directives.value.pauseBackgroundInboundSafSync)
            assertEquals("1", ThermalMitigationRegistry.directives.value.guestEnvOverrides["OPENVIBE_MAX_TEST_WORKERS"])

            val coolIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(BatteryManager.EXTRA_TEMPERATURE, 390)
                putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
                putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            }
            repo.handleBatteryIntent(coolIntent)
            assertEquals(ThermalDeviceState.NOMINAL_COOL, repo.thermalState.value)
            assertFalse(ThermalMitigationRegistry.directives.value.pauseBackgroundInboundSafSync)
        } finally {
            repo.stop()
            repo.stop() // idempotent cleanup
            assertFalse(repo.isRegistered)
        }
    }
}
