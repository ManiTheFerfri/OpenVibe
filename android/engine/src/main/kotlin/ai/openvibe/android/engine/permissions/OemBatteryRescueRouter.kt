// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.permissions

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.Locale

data class OemBatteryRescueTarget(
    val vendorFamily: String,
    val resolvedIntent: Intent,
    val isVendorSpecific: Boolean,
)

/**
 * Coordinates runtime `POST_NOTIFICATIONS`, standard `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`,
 * and 5-OEM vendor background-killer rescue routing with safe `ACTION_APPLICATION_DETAILS_SETTINGS`
 * fallback (Section 1.8 & 1.10.2).
 */
object OemBatteryRescueRouter {
    fun hasPostNotificationsPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun buildRequestIgnoreBatteryOptimizationsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    fun buildAppDetailsFallbackIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun resolveOemRescueTarget(
        context: Context,
        manufacturerOverride: String = Build.MANUFACTURER.orEmpty(),
    ): OemBatteryRescueTarget {
        val mfg = manufacturerOverride.lowercase(Locale.ROOT)
        val candidates = vendorComponentsForManufacturer(mfg)
        val pm = context.packageManager

        for (comp in candidates) {
            val intent = Intent().apply {
                component = comp
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = runCatching {
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrNull()
            if (resolved != null) {
                return OemBatteryRescueTarget(
                    vendorFamily = vendorFamilyForManufacturer(mfg),
                    resolvedIntent = intent,
                    isVendorSpecific = true,
                )
            }
        }

        return OemBatteryRescueTarget(
            vendorFamily = vendorFamilyForManufacturer(mfg),
            resolvedIntent = buildAppDetailsFallbackIntent(context),
            isVendorSpecific = false,
        )
    }

    fun vendorFamilyForManufacturer(manufacturerLower: String): String = when {
        manufacturerLower.contains("xiaomi") || manufacturerLower.contains("redmi") || manufacturerLower.contains("poco") -> "Xiaomi/HyperOS"
        manufacturerLower.contains("oppo") || manufacturerLower.contains("realme") || manufacturerLower.contains("oneplus") -> "Oppo/Realme/OnePlus"
        manufacturerLower.contains("samsung") -> "Samsung"
        manufacturerLower.contains("vivo") || manufacturerLower.contains("iqoo") -> "Vivo/iQOO"
        manufacturerLower.contains("huawei") || manufacturerLower.contains("honor") -> "Huawei/Honor"
        else -> "Generic"
    }

    fun vendorComponentsForManufacturer(manufacturerLower: String): List<ComponentName> = when {
        manufacturerLower.contains("xiaomi") || manufacturerLower.contains("redmi") || manufacturerLower.contains("poco") -> listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"),
        )
        manufacturerLower.contains("oppo") || manufacturerLower.contains("realme") || manufacturerLower.contains("oneplus") -> listOf(
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerControlActivity"),
            ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
        )
        manufacturerLower.contains("samsung") -> listOf(
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            ComponentName("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        )
        manufacturerLower.contains("vivo") || manufacturerLower.contains("iqoo") -> listOf(
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        )
        manufacturerLower.contains("huawei") || manufacturerLower.contains("honor") -> listOf(
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        )
        else -> emptyList()
    }
}
