package com.xiaoxi.mypush.sdk.internal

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

/**
 * One-click settings shortcuts tailored for vivo OriginOS / iQOO, Xiaomi HyperOS/MIUI,
 * Honor MagicOS, Huawei HarmonyOS/EMUI, OPPO/OnePlus/Realme ColorOS, Samsung OneUI,
 * and standard Android 14/15 devices.
 */
object MyPushOemHelper {

    data class OemTarget(val pkg: String, val cls: String)

    /**
     * Returns candidate OEM background-autostart / high-power management activities for [manufacturer].
     */
    fun autoStartCandidates(manufacturer: String = Build.MANUFACTURER.orEmpty()): List<OemTarget> {
        val m = manufacturer.lowercase()
        return when {
            m.contains("vivo") || m.contains("iqoo") -> listOf(
                OemTarget("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                OemTarget("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                OemTarget("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                OemTarget("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"),
            )
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> listOf(
                OemTarget("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            )
            m.contains("honor") -> listOf(
                OemTarget("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                OemTarget("com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity"),
                OemTarget("com.hihonor.systemmanager", "com.hihonor.systemmanager.power.ui.HwPowerManagerActivity"),
                OemTarget("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                OemTarget("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            )
            m.contains("huawei") -> listOf(
                OemTarget("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                OemTarget("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
                OemTarget("com.huawei.systemmanager", "com.huawei.systemmanager.power.ui.HwPowerManagerActivity"),
            )
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") -> listOf(
                OemTarget("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                OemTarget("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
                OemTarget("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
            )
            m.contains("samsung") -> listOf(
                OemTarget("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                OemTarget("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
                OemTarget("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.battery.BatteryActivity"),
                OemTarget("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            )
            else -> emptyList()
        }
    }

    /**
     * Opens the Android system battery optimization whitelist prompt (falls back to battery list or App Details).
     */
    fun openBatteryOptimizationSettings(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val alreadyIgnoring = runCatching {
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        }.getOrDefault(false)
        val hasDirectPermission = runCatching {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!alreadyIgnoring && hasDirectPermission) {
            val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStart(context, direct)) return true
        }

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStart(context, listIntent)) return true

        return openAppDetailsSettings(context)
    }

    /**
     * Opens the manufacturer-specific background high-power / autostart whitelist screen (e.g. vivo OriginOS,
     * Honor MagicOS, Samsung OneUI).
     */
    fun openOemAutoStartSettings(context: Context): Boolean {
        for (target in autoStartCandidates()) {
            val intent = Intent().apply {
                component = ComponentName(target.pkg, target.cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStart(context, intent)) return true
        }
        return openBatteryOptimizationSettings(context)
    }

    /**
     * Opens this app's Android system notification settings screen (to verify lock-screen visibility).
     */
    fun openNotificationSettings(context: Context): Boolean {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return tryStart(context, intent) || openAppDetailsSettings(context)
    }

    fun openAppDetailsSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStart(context, intent)
    }

    private fun tryStart(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
