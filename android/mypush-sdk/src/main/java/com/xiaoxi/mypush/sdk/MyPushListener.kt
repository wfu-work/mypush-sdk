package com.xiaoxi.mypush.sdk

/**
 * Callback interface implemented by host Android applications to observe push lifecycle events.
 */
interface MyPushListener {
    /**
     * Called on every unique message delivered via WebSocket or WorkManager offline pull.
     *
     * Return `true` if the host application handled the message in the foreground and wants
     * to suppress the system notification banner; return `false` (default) to let MyPush
     * render the `VISIBILITY_PUBLIC` lock-screen notification automatically.
     */
    fun onMessageReceived(message: MyPushMessage): Boolean {
        onMessageArrived(message)
        return false
    }

    /**
     * Legacy convenience hook invoked by the default [onMessageReceived] implementation.
     */
    fun onMessageArrived(message: MyPushMessage) {}

    /**
     * Called when the user taps a notification rendered by MyPush and the launch Intent is passed to [MyPush.handleIntent].
     */
    fun onNotificationClicked(message: MyPushMessage) {}

    /**
     * Called whenever the WebSocket persistent channel changes connection state.
     */
    fun onConnectionStateChanged(state: ConnectionState) {}

    /**
     * Called after successful HMAC registration or token refresh.
     */
    fun onRegistered(deviceId: String) {}
}
