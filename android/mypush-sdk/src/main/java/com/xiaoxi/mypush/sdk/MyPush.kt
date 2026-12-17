package com.xiaoxi.mypush.sdk

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.xiaoxi.mypush.sdk.internal.DeviceStore
import com.xiaoxi.mypush.sdk.internal.MyPushDiagnostics
import com.xiaoxi.mypush.sdk.internal.MyPushService
import com.xiaoxi.mypush.sdk.internal.NotificationRenderer
import com.xiaoxi.mypush.sdk.internal.PullSyncWorker
import com.xiaoxi.mypush.sdk.internal.PushApiClient
import com.xiaoxi.mypush.sdk.internal.PushTransport
import com.xiaoxi.mypush.sdk.internal.SharedPrefsKeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Public entrypoint for the reusable zero-GMS MyPush Android SDK.
 *
 * Typical integration in Application.onCreate():
 * ```kotlin
 * MyPush.init(this, MyPushConfig(serverUrl, appId, clientKey), listener)
 * MyPush.bindAlias("admin")
 * MyPush.start()
 * ```
 */
object MyPush {
    private const val PERIODIC_WORK_NAME = "mypush_offline_pull_worker"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val listenerRef = AtomicReference<MyPushListener?>(null)
    private val extraTransports = CopyOnWriteArrayList<PushTransport>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    internal var config: MyPushConfig? = null
        private set

    @Volatile
    internal var store: DeviceStore? = null
        private set

    @Volatile
    internal var apiClient: PushApiClient? = null
        private set

    @Volatile
    internal var renderer: NotificationRenderer? = null
        private set

    @Volatile
    private var currentState: ConnectionState = ConnectionState.DISCONNECTED

    /**
     * Initializes MyPush SDK with [config]. Safe to call from Application.onCreate().
     */
    fun init(context: Context, config: MyPushConfig, listener: MyPushListener? = null) {
        config.validate()
        val ctx = context.applicationContext
        val deviceStore = DeviceStore(SharedPrefsKeyValueStore(ctx))
        deviceStore.saveConfig(config)

        appContext = ctx
        this.config = config
        this.store = deviceStore
        this.apiClient = PushApiClient(config.normalizedServerUrl())
        this.renderer = NotificationRenderer(ctx, config)
        this.renderer?.ensureChannels()
        if (listener != null) {
            listenerRef.set(listener)
        }
        initialized.set(true)
    }

    /**
     * Restores persisted SDK config after OS boot or process restart (used by [BootReceiver] and [PullSyncWorker]).
     */
    internal fun ensureRestored(context: Context): Boolean {
        if (initialized.get() && config != null && store != null && apiClient != null) {
            return true
        }
        val ctx = context.applicationContext
        val deviceStore = DeviceStore(SharedPrefsKeyValueStore(ctx))
        val saved = deviceStore.loadConfig() ?: return false
        init(ctx, saved, listenerRef.get())
        return true
    }

    fun setListener(listener: MyPushListener?) {
        listenerRef.set(listener)
    }

    /**
     * Registers an optional pluggable transport (e.g. future OEM / FCM / UnifiedPush bridge).
     */
    fun registerTransport(transport: PushTransport) {
        extraTransports.add(transport)
    }

    /**
     * Starts the Android 14/15 `remoteMessaging` persistent WebSocket service and WorkManager fallback.
     */
    fun start() {
        val ctx = appContext ?: error("MyPush.init() must be called before start()")
        val cfg = config ?: error("MyPush.init() must be called before start()")
        started.set(true)
        store?.setServiceEnabled(true)

        // Start foreground remoteMessaging service when configured
        if (cfg.keepAliveMode == KeepAliveMode.REMOTE_MESSAGING_FGS) {
            val intent = Intent(ctx, MyPushService::class.java)
            try {
                ContextCompat.startForegroundService(ctx, intent)
            } catch (_: Throwable) {
                // If Android 14+ restricts background FGS start during boot, WorkManager still guarantees delivery.
            }
        }

        // Schedule periodic WorkManager offline pull fallback
        if (cfg.workManagerFallbackMinutes >= 15L) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<PullSyncWorker>(
                cfg.workManagerFallbackMinutes,
                TimeUnit.MINUTES,
            ).setConstraints(constraints).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }
        extraTransports.forEach { it.start() }
    }

    /**
     * Stops the foreground service and cancels periodic WorkManager sync.
     */
    fun stop() {
        val ctx = appContext ?: return
        started.set(false)
        store?.setServiceEnabled(false)
        ctx.stopService(Intent(ctx, MyPushService::class.java))
        WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC_WORK_NAME)
        extraTransports.forEach { it.stop() }
        notifyConnectionState(ConnectionState.DISCONNECTED)
    }

    /**
     * Binds a user/account alias (e.g. "admin") so servers can target pushes by alias.
     */
    fun bindAlias(alias: String) {
        val clean = alias.trim()
        val st = store ?: return
        st.setAlias(clean)
        scope.launch {
            syncMetadata()
        }
    }

    /**
     * Sets device tags (e.g. listOf("prod", "ops")) for tag-based targeting.
     */
    fun setTags(tags: List<String>) {
        val cleaned = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val st = store ?: return
        st.setTags(cleaned)
        scope.launch {
            syncMetadata()
        }
    }

    /**
     * Triggers an immediate one-shot HTTP /pull + /ack sync (useful on app foreground resume).
     */
    fun syncNow() {
        scope.launch {
            pullAndProcessOffline()
        }
    }

    fun currentDeviceId(): String? = store?.deviceId()?.takeIf { it.isNotBlank() }

    fun connectionState(): ConnectionState = currentState

    fun isStarted(): Boolean = started.get()

    /**
     * Extracts a [MyPushMessage] from a notification-launched Activity [intent] and dispatches
     * [MyPushListener.onNotificationClicked] if present. Call from `Activity.onCreate` / `onNewIntent`.
     */
    fun handleIntent(intent: Intent?): MyPushMessage? {
        val msg = NotificationRenderer.parseIntent(intent) ?: return null
        notifyNotificationClicked(msg)
        return msg
    }

    /**
     * Evaluates notification permission, battery whitelist, and lockscreen channel visibility.
     */
    fun diagnose(context: Context): MyPushDiagnostics.Report = MyPushDiagnostics.check(context)

    internal suspend fun ensureRegistered(context: Context): Pair<String, String>? {
        if (!ensureRestored(context)) return null
        val cfg = config ?: return null
        val st = store ?: return null
        val api = apiClient ?: return null

        val existingId = st.deviceId()
        val existingTok = st.deviceToken()
        if (existingId.isNotBlank() && existingTok.isNotBlank()) {
            return existingId to existingTok
        }

        val diag = MyPushDiagnostics.check(context)
        val res = api.register(
            appId = cfg.appId,
            clientKey = cfg.clientKey,
            installId = st.getOrCreateInstallId(),
            alias = st.alias(),
            tags = st.tags(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            osVersion = "Android ${Build.VERSION.RELEASE.orEmpty()} (API ${Build.VERSION.SDK_INT})",
            sdkVersion = BuildConfig.SDK_VERSION,
            batteryUnrestricted = diag.batteryUnrestricted,
            lockscreenPublic = diag.lockscreenPublic,
        )
        st.saveRegistration(res.deviceId, res.deviceToken, res.lastSeq, res.heartbeatSec)
        listenerRef.get()?.onRegistered(res.deviceId)
        return res.deviceId to res.deviceToken
    }

    internal suspend fun syncMetadata() {
        val ctx = appContext ?: return
        val st = store ?: return
        val api = apiClient ?: return
        val (_, token) = ensureRegistered(ctx) ?: return
        val diag = MyPushDiagnostics.check(ctx)
        runCatching {
            api.updateDevice(
                deviceToken = token,
                req = SDKUpdateDeviceRequest(
                    alias = st.alias(),
                    tags = st.tags(),
                    batteryUnrestricted = diag.batteryUnrestricted,
                    lockscreenPublic = diag.lockscreenPublic,
                    sdkVersion = BuildConfig.SDK_VERSION,
                ),
            )
        }
    }

    internal suspend fun pullAndProcessOffline(): Int {
        val ctx = appContext ?: return 0
        val st = store ?: return 0
        val api = apiClient ?: return 0
        val (_, token) = ensureRegistered(ctx) ?: return 0

        val pulled = api.pull(token, st.lastSeq())
        if (pulled.messages.isEmpty()) {
            if (pulled.latestSeq > st.lastSeq()) {
                st.updateLastSeq(pulled.latestSeq)
            }
            return 0
        }
        val ackIds = mutableListOf<String>()
        var maxSeq = st.lastSeq()
        for (msg in pulled.messages) {
            handleIncomingMessage(msg)
            if (msg.msgId.isNotBlank()) ackIds.add(msg.msgId)
            if (msg.seq > maxSeq) maxSeq = msg.seq
        }
        st.updateLastSeq(maxOf(maxSeq, pulled.latestSeq))
        runCatching { api.ack(token, ackIds, maxSeq) }
        return pulled.messages.size
    }

    internal fun handleIncomingMessage(msg: MyPushMessage): Boolean {
        val st = store ?: return false
        if (msg.seq > st.lastSeq()) {
            st.updateLastSeq(msg.seq)
        }
        val dedupKey = msg.eventId.ifBlank { msg.msgId }
        if (dedupKey.isNotBlank() && !st.markEventSeenIfNew(dedupKey)) {
            return false // Already displayed within 24h dedup window
        }
        val consumed = listenerRef.get()?.onMessageReceived(msg) ?: false
        if (!consumed && config?.autoShowNotification == true) {
            renderer?.show(msg)
        }
        return true
    }

    internal fun notifyNotificationClicked(msg: MyPushMessage) {
        listenerRef.get()?.onNotificationClicked(msg)
    }

    internal fun notifyConnectionState(state: ConnectionState) {
        if (currentState != state) {
            currentState = state
            listenerRef.get()?.onConnectionStateChanged(state)
        }
    }
}
