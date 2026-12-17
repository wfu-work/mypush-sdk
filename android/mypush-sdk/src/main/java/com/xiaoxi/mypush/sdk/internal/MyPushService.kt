package com.xiaoxi.mypush.sdk.internal

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.xiaoxi.mypush.sdk.MyPush

/**
 * Foreground push keep-alive service declaring `FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING`.
 *
 * Unlike `dataSync` (capped at 6 hours per 24h on Android 15), `remoteMessaging` is explicitly
 * exempted from the 6-hour timeout and designed for persistent WebSocket push connections.
 */
internal class MyPushService : Service() {

    private var transport: WebSocketTransport? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        if (!MyPush.ensureRestored(applicationContext)) {
            stopSelf()
            return
        }
        val cfg = MyPush.config ?: return
        val renderer = MyPush.renderer ?: NotificationRenderer(applicationContext, cfg)
        renderer.ensureChannels()
        val ongoing = renderer.buildForegroundNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NotificationRenderer.FOREGROUND_NOTIFICATION_ID,
                ongoing,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            )
        } else {
            startForeground(NotificationRenderer.FOREGROUND_NOTIFICATION_ID, ongoing)
        }

        val api = MyPush.apiClient ?: return
        val st = MyPush.store ?: return
        val ws = WebSocketTransport(
            apiClient = api,
            store = st,
            tokenProvider = { MyPush.ensureRegistered(applicationContext)?.second },
            onMessage = { msg -> MyPush.handleIncomingMessage(msg) },
            onStateChanged = { state -> MyPush.notifyConnectionState(state) },
        )
        transport = ws
        ws.start()
        registerNetworkCallback(ws)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!MyPush.ensureRestored(applicationContext)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        transport?.close()
        transport = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerNetworkCallback(ws: WebSocketTransport) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                ws.reconnectNow()
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }
}
