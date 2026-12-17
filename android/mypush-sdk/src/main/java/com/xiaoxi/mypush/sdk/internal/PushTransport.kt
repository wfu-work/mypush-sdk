package com.xiaoxi.mypush.sdk.internal

/**
 * Pluggable transport interface for MyPush Android SDK.
 *
 * The default built-in implementation is [WebSocketTransport] (persistent WSS over
 * Android 14/15 `remoteMessaging` foreground service). Future optional OEM/FCM/UnifiedPush
 * provider modules can implement this interface and register via `MyPush.registerTransport(...)`.
 */
interface PushTransport {
    val name: String
    fun start()
    fun stop()
    fun reconnectNow()
}
