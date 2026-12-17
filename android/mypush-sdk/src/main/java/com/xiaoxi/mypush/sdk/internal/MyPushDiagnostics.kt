package com.xiaoxi.mypush.sdk.internal

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.xiaoxi.mypush.sdk.MyPush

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

    @JvmOverloads
    fun check(context: Context, channelId: String? = null): Report {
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

        val targetChannelId = channelId?.takeIf { it.isNotBlank() }
            ?: MyPush.config?.defaultChannelId?.takeIf { it.isNotBlank() }
            ?: runCatching { DeviceStore(SharedPrefsKeyValueStore(ctx)).loadConfig()?.defaultChannelId }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            ?: NotificationRenderer.CHANNEL_DEFAULT

        var lockscreenPublic = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = nm?.getNotificationChannel(targetChannelId)
            lockscreenPublic = isChannelLockscreenReady(
                channelExists = ch != null,
                importance = ch?.importance ?: NotificationManager.IMPORTANCE_NONE,
                lockscreenVisibility = ch?.lockscreenVisibility ?: Notification.VISIBILITY_SECRET,
            )
        }

        return Report(
            notificationsEnabled = notificationsEnabled,
            postNotificationPermissionGranted = postPerm,
            batteryUnrestricted = batteryUnrestricted,
            lockscreenPublic = lockscreenPublic,
            manufacturer = Build.MANUFACTURER.orEmpty(),
        )
    }

    internal fun isChannelLockscreenReady(
        channelExists: Boolean,
        importance: Int,
        lockscreenVisibility: Int,
    ): Boolean {
        if (!channelExists) return false
        if (importance < NotificationManager.IMPORTANCE_DEFAULT) return false
        return lockscreenVisibility != Notification.VISIBILITY_SECRET &&
            lockscreenVisibility != Notification.VISIBILITY_PRIVATE
    }
}
