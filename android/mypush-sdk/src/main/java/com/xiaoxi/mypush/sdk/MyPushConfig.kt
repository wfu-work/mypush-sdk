package com.xiaoxi.mypush.sdk

import android.app.Activity
import androidx.annotation.DrawableRes

/**
 * Controls how the SDK maintains background delivery connectivity.
 */
enum class KeepAliveMode {
    /**
     * Runs an Android 14/15 `FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING` persistent WebSocket
     * channel (exempt from Android 15's 6-hour dataSync limit) plus WorkManager fallback.
     */
    REMOTE_MESSAGING_FGS,

    /**
     * Uses periodic WorkManager `/api/v1/sdk/pull` only (no persistent foreground notification).
     */
    PULL_ONLY,
}

/**
 * Configuration passed to [MyPush.init].
 *
 * Android clients ONLY carry [appId] + [clientKey] (scoped to device registration and stream
 * subscription). Never embed server-side AppSecret inside an Android APK.
 */
data class MyPushConfig(
    val serverUrl: String,
    val appId: String,
    val clientKey: String,
    val keepAliveMode: KeepAliveMode = KeepAliveMode.REMOTE_MESSAGING_FGS,
    val autoStartOnBoot: Boolean = true,
    val workManagerFallbackMinutes: Long = 15L,
    val foregroundNotificationTitle: String = "推送服务运行中",
    val foregroundNotificationText: String = "保持实时消息连接，确保锁屏及时送达",
    val defaultChannelId: String = "mypush_messages_high",
    val defaultChannelName: String = "消息通知",
    val urgentChannelId: String = "mypush_messages_urgent",
    val urgentChannelName: String = "紧急提醒",
    @DrawableRes val notificationIconRes: Int = 0,
    val deepLinkActivityClass: Class<out Activity>? = null,
    val autoShowNotification: Boolean = true,
    val normalChannelId: String = "mypush_messages_normal",
    val normalChannelName: String = "普通通知",
) {
    fun normalizedServerUrl(): String = serverUrl.trim().trimEnd('/')

    fun validate() {
        require(normalizedServerUrl().startsWith("http://") || normalizedServerUrl().startsWith("https://")) {
            "MyPushConfig.serverUrl must start with http:// or https://"
        }
        require(appId.isNotBlank()) { "MyPushConfig.appId must not be blank" }
        require(clientKey.isNotBlank()) { "MyPushConfig.clientKey must not be blank" }
        require(workManagerFallbackMinutes == 0L || workManagerFallbackMinutes >= 15L) {
            "workManagerFallbackMinutes must be 0 (disabled) or >= 15"
        }
    }
}
