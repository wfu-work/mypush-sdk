package com.xiaoxi.mypush.sdk.internal

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Inspects Android 14/15 + Chinese OEM lockscreen notification & background keep-alive readiness.
 */
object MyPushDiagnostics {

    data class Report(
        val notificationsEnabled: Boolean,
        val postNotificationPermissionGranted: Boolean,
        val batteryUnrestricted: Boolean,
        val lockscreenPublic: Boolean,
        val manufacturer: String,
    ) {
        val allReady: Boolean
            get() = notificationsEnabled && postNotificationPermissionGranted && batteryUnrestricted && lockscreenPublic
    }

    fun check(context: Context): Report {
        val ctx = context.applicationContext
        val notificationsEnabled = runCatching {
            NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        }.getOrDefault(false)

        val postPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                ctx,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryUnrestricted = runCatching {
            pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
        }.getOrDefault(false)

        var lockscreenPublic = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = nm?.getNotificationChannel(NotificationRenderer.CHANNEL_DEFAULT)
            if (ch != null) {
                lockscreenPublic = ch.importance >= NotificationManager.IMPORTANCE_DEFAULT &&
                    ch.lockscreenVisibility != Notification.VISIBILITY_SECRET
            }
        }

        return Report(
            notificationsEnabled = notificationsEnabled,
            postNotificationPermissionGranted = postPerm,
            batteryUnrestricted = batteryUnrestricted,
            lockscreenPublic = lockscreenPublic,
            manufacturer = Build.MANUFACTURER.orEmpty(),
        )
    }
}
