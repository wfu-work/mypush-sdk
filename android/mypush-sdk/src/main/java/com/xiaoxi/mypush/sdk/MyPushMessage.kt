package com.xiaoxi.mypush.sdk

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A push notification delivered to this Android device via live WebSocket or offline pull.
 */
@Serializable
data class MyPushMessage(
    @SerialName("seq") val seq: Long = 0L,
    @SerialName("msg_id") val msgId: String = "",
    @SerialName("event_id") val eventId: String = "",
    @SerialName("event_type") val eventType: String = "",
    @SerialName("app_id") val appId: String = "",
    @SerialName("title") val title: String = "",
    @SerialName("body") val body: String = "",
    @SerialName("priority") val priority: String = "normal",
    @SerialName("deep_link") val deepLink: String = "",
    @SerialName("extras") val extras: Map<String, String> = emptyMap(),
    @SerialName("sent_at") val sentAt: Long = 0L,
)

@Serializable
internal data class WSFrame(
    @SerialName("type") val type: String,
    @SerialName("seq") val seq: Long = 0L,
    @SerialName("msg_id") val msgId: String = "",
    @SerialName("payload") val payload: MyPushMessage? = null,
    @SerialName("ts") val ts: Long = 0L,
    @SerialName("message") val message: String = "",
)

@Serializable
internal data class SDKRegisterRequest(
    @SerialName("app_id") val appId: String,
    @SerialName("client_key") val clientKey: String,
    @SerialName("install_id") val installId: String,
    @SerialName("timestamp") val timestamp: Long,
    @SerialName("signature") val signature: String,
    @SerialName("alias") val alias: String = "",
    @SerialName("tags") val tags: List<String> = emptyList(),
    @SerialName("platform") val platform: String = "android",
    @SerialName("manufacturer") val manufacturer: String = "",
    @SerialName("model") val model: String = "",
    @SerialName("os_version") val osVersion: String = "",
    @SerialName("sdk_version") val sdkVersion: String = "",
    @SerialName("battery_unrestricted") val batteryUnrestricted: Boolean = false,
    @SerialName("lockscreen_public") val lockscreenPublic: Boolean = true,
)

@Serializable
internal data class SDKRegisterResponse(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_token") val deviceToken: String,
    @SerialName("last_seq") val lastSeq: Long = 0L,
    @SerialName("heartbeat_sec") val heartbeatSec: Int = 45,
)

@Serializable
internal data class SDKUpdateDeviceRequest(
    @SerialName("alias") val alias: String? = null,
    @SerialName("tags") val tags: List<String>? = null,
    @SerialName("os_version") val osVersion: String? = null,
    @SerialName("battery_unrestricted") val batteryUnrestricted: Boolean? = null,
    @SerialName("lockscreen_public") val lockscreenPublic: Boolean? = null,
    @SerialName("sdk_version") val sdkVersion: String? = null,
)

@Serializable
internal data class SDKPullResponse(
    @SerialName("messages") val messages: List<MyPushMessage> = emptyList(),
    @SerialName("latest_seq") val latestSeq: Long = 0L,
    @SerialName("has_more") val hasMore: Boolean? = null,
)

@Serializable
internal data class APIErrorResponse(
    @SerialName("code") val code: String = "",
    @SerialName("message") val message: String = "",
)

@Serializable
internal data class SDKAckRequest(
    @SerialName("msg_ids") val msgIds: List<String> = emptyList(),
    @SerialName("max_seq") val maxSeq: Long = 0L,
)

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}
