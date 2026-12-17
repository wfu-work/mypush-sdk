package com.xiaoxi.mypush.sdk.internal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.xiaoxi.mypush.sdk.MyPushConfig
import com.xiaoxi.mypush.sdk.MyPushMessage
import com.xiaoxi.mypush.sdk.R
import java.util.concurrent.atomic.AtomicInteger

/**
 * Renders Android 8–15 notifications with explicit lock-screen visibility
 * (`Notification.VISIBILITY_PUBLIC` on both channel and builder) and `IMPORTANCE_HIGH`
 * for high/urgent messages so locked vivo/OriginOS/Android 15 devices light up immediately.
 */
internal class NotificationRenderer(
    private val context: Context,
    private val config: MyPushConfig,
) {
    private val idCounter = AtomicInteger(2000)

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val fgChannel = NotificationChannel(
            CHANNEL_FOREGROUND,
            "推送长连保活服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "用于维持 MyPush 私有推送实时连接，静默无提示音"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }

        val defaultChannel = NotificationChannel(
            config.defaultChannelId.ifBlank { CHANNEL_DEFAULT },
            config.defaultChannelName,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "普通与高优先级推送消息（支持锁屏亮屏提醒）"
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        val urgentChannel = NotificationChannel(
            config.urgentChannelId.ifBlank { CHANNEL_URGENT },
            config.urgentChannelName,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "紧急告警与需立即审批消息（锁屏高优穿透）"
            enableVibration(true)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setAllowBubbles(true)
            }
        }

        nm.createNotificationChannels(listOf(fgChannel, defaultChannel, urgentChannel))
    }

    fun buildForegroundNotification(): Notification {
        ensureChannels()
        val smallIcon = resolveSmallIcon()
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentPi = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                100,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        return NotificationCompat.Builder(context, CHANNEL_FOREGROUND)
            .setSmallIcon(smallIcon)
            .setContentTitle(config.foregroundNotificationTitle)
            .setContentText(config.foregroundNotificationText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .apply { if (contentPi != null) setContentIntent(contentPi) }
            .build()
    }

    fun show(msg: MyPushMessage) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        ensureChannels()

        val isUrgent = msg.priority.equals("urgent", ignoreCase = true)
        val isHigh = isUrgent || msg.priority.equals("high", ignoreCase = true)
        val channelId = if (isUrgent) {
            config.urgentChannelId.ifBlank { CHANNEL_URGENT }
        } else {
            config.defaultChannelId.ifBlank { CHANNEL_DEFAULT }
        }
        val notifId = if (msg.msgId.isNotBlank()) msg.msgId.hashCode() else idCounter.incrementAndGet()

        val tapIntent = buildTapIntent(msg)
        val tapPi = tapIntent?.let {
            PendingIntent.getActivity(
                context,
                notifId,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val notif = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(resolveSmallIcon())
            .setContentTitle(msg.title.ifBlank { "新消息提醒" })
            .setContentText(msg.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg.body))
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(if (isUrgent) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (isHigh) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .apply {
                if (tapPi != null) setContentIntent(tapPi)
                if (msg.sentAt > 0L) setWhen(msg.sentAt * 1000L)
            }
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notif)
        }
    }

    private fun resolveSmallIcon(): Int {
        if (config.notificationIconRes != 0) return config.notificationIconRes
        return R.drawable.ic_mypush_status
    }

    private fun buildTapIntent(msg: MyPushMessage): Intent? {
        fun attachExtras(intent: Intent): Intent = intent.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_MSG_ID, msg.msgId)
            putExtra(EXTRA_EVENT_ID, msg.eventId)
            putExtra(EXTRA_EVENT_TYPE, msg.eventType)
            putExtra(EXTRA_TITLE, msg.title)
            putExtra(EXTRA_BODY, msg.body)
            putExtra(EXTRA_PRIORITY, msg.priority)
            putExtra(EXTRA_DEEP_LINK, msg.deepLink)
            putExtra(EXTRA_SEQ, msg.seq)
        }

        config.deepLinkActivityClass?.let { cls ->
            val explicit = Intent(context, cls).apply {
                if (msg.deepLink.isNotBlank()) {
                    action = Intent.ACTION_VIEW
                    data = Uri.parse(msg.deepLink)
                }
            }
            return attachExtras(explicit)
        }
        if (msg.deepLink.isNotBlank()) {
            val deepIntent = Intent(Intent.ACTION_VIEW, Uri.parse(msg.deepLink)).apply {
                setPackage(context.packageName)
            }
            if (deepIntent.resolveActivity(context.packageManager) != null) {
                return attachExtras(deepIntent)
            }
        }
        return context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { attachExtras(it) }
    }

    companion object {
        const val FOREGROUND_NOTIFICATION_ID = 10901
        const val CHANNEL_FOREGROUND = "mypush_foreground_service"
        const val CHANNEL_DEFAULT = "mypush_messages_high"
        const val CHANNEL_URGENT = "mypush_messages_urgent"

        const val EXTRA_MSG_ID = "com.xiaoxi.mypush.EXTRA_MSG_ID"
        const val EXTRA_EVENT_ID = "com.xiaoxi.mypush.EXTRA_EVENT_ID"
        const val EXTRA_EVENT_TYPE = "com.xiaoxi.mypush.EXTRA_EVENT_TYPE"
        const val EXTRA_TITLE = "com.xiaoxi.mypush.EXTRA_TITLE"
        const val EXTRA_BODY = "com.xiaoxi.mypush.EXTRA_BODY"
        const val EXTRA_PRIORITY = "com.xiaoxi.mypush.EXTRA_PRIORITY"
        const val EXTRA_DEEP_LINK = "com.xiaoxi.mypush.EXTRA_DEEP_LINK"
        const val EXTRA_SEQ = "com.xiaoxi.mypush.EXTRA_SEQ"

        fun parseIntent(intent: Intent?): MyPushMessage? {
            if (intent == null) return null
            val msgId = intent.getStringExtra(EXTRA_MSG_ID).orEmpty()
            val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
            val deepLink = intent.getStringExtra(EXTRA_DEEP_LINK).orEmpty()
            if (msgId.isBlank() && title.isBlank() && deepLink.isBlank()) return null
            return MyPushMessage(
                seq = intent.getLongExtra(EXTRA_SEQ, 0L),
                msgId = msgId,
                eventId = intent.getStringExtra(EXTRA_EVENT_ID).orEmpty(),
                eventType = intent.getStringExtra(EXTRA_EVENT_TYPE).orEmpty(),
                title = title,
                body = intent.getStringExtra(EXTRA_BODY).orEmpty(),
                priority = intent.getStringExtra(EXTRA_PRIORITY).orEmpty().ifBlank { "normal" },
                deepLink = deepLink,
            )
        }
    }
}
