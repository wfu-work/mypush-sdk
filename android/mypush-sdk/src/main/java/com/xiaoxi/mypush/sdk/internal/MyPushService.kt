package com.xiaoxi.mypush.sdk.internal

import android.app.Notification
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
import com.xiaoxi.mypush.sdk.KeepAliveMode
import com.xiaoxi.mypush.sdk.MyPush

/**
 * Foreground push keep-alive service declaring `FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING`.
 *
 * Unlike `dataSync` (capped at 6 hours per 24h on Android 15), `remoteMessaging` is explicitly
 * exempted from the 6-hour timeout and designed for persistent WebSocket push connections.
 */
internal class MyPushService : Service() {

    @Volatile
    private var transport: WebSocketTransport? = null

    @Volatile
    private var activeConfigVersion: Long = -1L

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkLock = Any()
    private var activeNetwork: Network? = null
    private var lastReconnectAtMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        val restored = MyPush.ensureRestored(applicationContext)
        val cfg = MyPush.config
        val ongoing = if (restored && cfg != null) {
            val renderer = MyPush.renderer ?: NotificationRenderer(applicationContext, cfg)
            renderer.ensureChannels()
            renderer.buildForegroundNotification()
        } else {
            NotificationRenderer.buildFallbackForegroundNotification(applicationContext)
        }

        // Always enter foreground before any early return / stopSelf() so Android 14/15 never
        // throws ForegroundServiceDidNotStartInTimeException.
        startForegroundSafe(ongoing)

        if (!restored || cfg == null || cfg.keepAliveMode == KeepAliveMode.PULL_ONLY) {
            stopSelf()
            return
        }

        ensureTransportMatchesConfig()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!MyPush.ensureRestored(applicationContext)) {
            startForegroundSafe(NotificationRenderer.buildFallbackForegroundNotification(applicationContext))
            stopSelf()
            return START_NOT_STICKY
        }
        val cfg = MyPush.config
        if (cfg == null || cfg.keepAliveMode == KeepAliveMode.PULL_ONLY) {
            startForegroundSafe(NotificationRenderer.buildFallbackForegroundNotification(applicationContext))
            stopSelf()
            return START_NOT_STICKY
        }
        ensureTransportMatchesConfig()
        registerNetworkCallback()
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        transport?.close()
        transport = null
        activeConfigVersion = -1L
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafe(notification: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NotificationRenderer.FOREGROUND_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
                )
            } else {
                startForeground(NotificationRenderer.FOREGROUND_NOTIFICATION_ID, notification)
            }
        }.getOrElse { }
    }

    private fun ensureTransportMatchesConfig() {
        val currentVersion = MyPush.configVersion()
        val cfg = MyPush.config ?: return
        val api = MyPush.apiClient ?: return
        val st = MyPush.store ?: return

        if (transport != null && activeConfigVersion == currentVersion) {
            return
        }

        val renderer = MyPush.renderer ?: NotificationRenderer(applicationContext, cfg)
        renderer.ensureChannels()
        startForegroundSafe(renderer.buildForegroundNotification())

        transport?.close()
        val ws = WebSocketTransport(
            apiClient = api,
            store = st,
            tokenProvider = { MyPush.ensureRegisteredOrThrow(applicationContext)?.second },
            onMessage = { msg -> MyPush.handleIncomingMessage(msg) },
            onStateChanged = { state -> MyPush.notifyConnectionState(state) },
            onConnected = { MyPush.onTransportConnected() },
            onRevoked = {
                MyPush.handleDeviceRevoked()
                stopSelf()
            },
        )
        transport = ws
        activeConfigVersion = currentVersion
        ws.start()
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        synchronized(networkLock) {
            activeNetwork = runCatching { cm.activeNetwork }.getOrNull()
        }
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val ws = transport ?: return
                val now = System.currentTimeMillis()
                val shouldReconnect = synchronized(networkLock) {
                    val prev = activeNetwork
                    activeNetwork = network
                    val activeOrConnecting = ws.isConnectedOrConnecting()
                    when {
                        // Ignore redundant initial onAvailable on the same/initial network while already active
                        activeOrConnecting && (prev == null || prev == network) -> false
                        now - lastReconnectAtMs < NETWORK_RECONNECT_DEBOUNCE_MS -> false
                        else -> {
                            lastReconnectAtMs = now
                            true
                        }
                    }
                }
                if (shouldReconnect) {
                    ws.reconnectNow()
                }
            }

            override fun onLost(network: Network) {
                synchronized(networkLock) {
                    if (activeNetwork == network) {
                        activeNetwork = null
                    }
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }.getOrElse { }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }.getOrElse { }
    }

    companion object {
        private const val NETWORK_RECONNECT_DEBOUNCE_MS = 1_000L
    }
}
