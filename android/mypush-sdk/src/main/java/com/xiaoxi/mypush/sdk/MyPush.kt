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
import com.xiaoxi.mypush.sdk.internal.PushApiException
import com.xiaoxi.mypush.sdk.internal.PushTransport
import com.xiaoxi.mypush.sdk.internal.SharedPrefsKeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
    private const val MAX_PULL_PAGES = 10
    private const val PULL_PAGE_LIMIT = 50

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val revoked = AtomicBoolean(false)
    private val configVersionCounter = AtomicLong(0L)
    private val metadataMutationSeq = AtomicLong(0L)
    private val registerMutex = Mutex()
    private val pullMutex = Mutex()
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
    private var diagnosticsProvider: () -> MyPushDiagnostics.Report = {
        val ctx = appContext
        if (ctx != null) {
            MyPushDiagnostics.check(ctx, config?.defaultChannelId)
        } else {
            MyPushDiagnostics.Report(
                notificationsEnabled = true,
                postNotificationPermissionGranted = true,
                batteryUnrestricted = false,
                lockscreenPublic = true,
                manufacturer = Build.MANUFACTURER.orEmpty(),
            )
        }
    }

    @Volatile
    private var currentState: ConnectionState = ConnectionState.DISCONNECTED

    internal fun configVersion(): Long = configVersionCounter.get()

    internal fun isDeviceRevoked(): Boolean = revoked.get()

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
        this.diagnosticsProvider = { MyPushDiagnostics.check(ctx, config.defaultChannelId) }
        if (listener != null) {
            listenerRef.set(listener)
        }
        revoked.set(false)
        configVersionCounter.incrementAndGet()
        initialized.set(true)
    }

    /**
     * Pure-JVM test injection helper (avoids Android Context / SharedPreferences in unit tests).
     */
    internal fun initForTesting(
        config: MyPushConfig,
        store: DeviceStore,
        apiClient: PushApiClient,
        listener: MyPushListener? = null,
        diagnostics: MyPushDiagnostics.Report = MyPushDiagnostics.Report(
            notificationsEnabled = true,
            postNotificationPermissionGranted = true,
            batteryUnrestricted = true,
            lockscreenPublic = true,
            manufacturer = "TestOEM",
        ),
    ) {
        config.validate()
        store.saveConfig(config)
        appContext = null
        this.config = config
        this.store = store
        this.apiClient = apiClient
        this.renderer = null
        this.diagnosticsProvider = { diagnostics }
        listenerRef.set(listener)
        revoked.set(false)
        started.set(false)
        currentState = ConnectionState.DISCONNECTED
        configVersionCounter.incrementAndGet()
        initialized.set(true)
    }

    internal fun resetForTesting() {
        appContext = null
        config = null
        store = null
        apiClient = null
        renderer = null
        listenerRef.set(null)
        revoked.set(false)
        started.set(false)
        currentState = ConnectionState.DISCONNECTED
        initialized.set(false)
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
        revoked.set(false)
        started.set(true)
        store?.setServiceEnabled(true)

        // Start foreground remoteMessaging service when configured; stop it if switched to PULL_ONLY
        if (cfg.keepAliveMode == KeepAliveMode.REMOTE_MESSAGING_FGS) {
            val intent = Intent(ctx, MyPushService::class.java)
            try {
                ContextCompat.startForegroundService(ctx, intent)
            } catch (_: Throwable) {
                // If Android 14+ restricts background FGS start during boot, WorkManager still guarantees delivery.
            }
        } else {
            runSafely { ctx.stopService(Intent(ctx, MyPushService::class.java)) }
        }

        // Schedule or cancel periodic WorkManager offline pull fallback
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
        } else {
            WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC_WORK_NAME)
        }
        extraTransports.forEach { runSafely { it.start() } }
    }

    /**
     * Stops the foreground service and cancels periodic WorkManager sync.
     */
    fun stop() {
        val ctx = appContext ?: return
        started.set(false)
        store?.setServiceEnabled(false)
        runSafely { ctx.stopService(Intent(ctx, MyPushService::class.java)) }
        runSafely { WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC_WORK_NAME) }
        extraTransports.forEach { runSafely { it.stop() } }
        notifyConnectionState(ConnectionState.DISCONNECTED)
    }

    /**
     * Binds a user/account alias (e.g. "admin") so servers can target pushes by alias.
     */
    fun bindAlias(alias: String) {
        val clean = alias.trim()
        val st = store ?: return
        metadataMutationSeq.incrementAndGet()
        st.setAlias(clean)
        st.setMetadataDirty(true)
        scope.launch {
            runSafely { syncMetadata() }
        }
    }

    /**
     * Sets device tags (e.g. listOf("prod", "ops")) for tag-based targeting.
     */
    fun setTags(tags: List<String>) {
        val cleaned = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val st = store ?: return
        metadataMutationSeq.incrementAndGet()
        st.setTags(cleaned)
        st.setMetadataDirty(true)
        scope.launch {
            runSafely { syncMetadata() }
        }
    }

    /**
     * Triggers an immediate one-shot HTTP /pull + /ack sync (useful on app foreground resume).
     */
    fun syncNow() {
        scope.launch {
            runSafely { pullAndProcessOffline() }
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
    fun diagnose(context: Context): MyPushDiagnostics.Report =
        MyPushDiagnostics.check(context, config?.defaultChannelId)

    internal fun onTransportConnected() {
        val st = store ?: return
        if (st.isMetadataDirty()) {
            scope.launch {
                runSafely { syncMetadata() }
            }
        }
    }

    internal fun handleDeviceRevoked() {
        revoked.set(true)
        started.set(false)
        store?.clearDeviceAuth(clearDeviceId = true)
        store?.setServiceEnabled(false)
        appContext?.let { ctx ->
            runSafely { ctx.stopService(Intent(ctx, MyPushService::class.java)) }
            runSafely { WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC_WORK_NAME) }
        }
        extraTransports.forEach { runSafely { it.stop() } }
        notifyConnectionState(ConnectionState.DISCONNECTED)
    }

    internal suspend fun ensureRegistered(context: Context? = appContext): Pair<String, String>? {
        return try {
            ensureRegisteredOrThrow(context)
        } catch (e: PushApiException) {
            if (e.isDeviceRevoked) {
                handleDeviceRevoked()
                null
            } else {
                throw e
            }
        }
    }

    internal suspend fun ensureRegisteredOrThrow(context: Context? = appContext): Pair<String, String>? {
        if (revoked.get()) return null
        if (context != null && !ensureRestored(context)) return null
        val cfg = config ?: return null
        val st = store ?: return null
        val api = apiClient ?: return null

        return registerMutex.withLock {
            if (revoked.get()) return@withLock null
            val existingId = st.deviceId()
            val existingTok = st.deviceToken()
            if (existingId.isNotBlank() && existingTok.isNotBlank()) {
                return@withLock existingId to existingTok
            }

            val seqBefore = metadataMutationSeq.get()
            val diag = diagnosticsProvider()
            val res = try {
                api.register(
                    appId = cfg.appId,
                    clientKey = cfg.clientKey,
                    installId = st.getOrCreateInstallId(),
                    alias = st.alias(),
                    tags = st.tags(),
                    manufacturer = Build.MANUFACTURER.orEmpty(),
                    model = Build.MODEL.orEmpty(),
                    osVersion = currentOsVersion(),
                    sdkVersion = BuildConfig.SDK_VERSION,
                    batteryUnrestricted = diag.batteryUnrestricted,
                    lockscreenPublic = diag.lockscreenPublic,
                )
            } catch (e: PushApiException) {
                if (e.isDeviceRevoked) {
                    handleDeviceRevoked()
                }
                throw e
            }
            st.saveRegistration(res.deviceId, res.deviceToken, res.lastSeq, res.heartbeatSec)
            if (metadataMutationSeq.get() == seqBefore) {
                st.setMetadataDirty(false)
            }
            runSafely { listenerRef.get()?.onRegistered(res.deviceId) }
            res.deviceId to res.deviceToken
        }
    }

    private suspend fun <T> withDeviceAuthRetry(block: suspend (token: String) -> T): T? {
        if (revoked.get()) return null
        val st = store ?: return null
        val (_, token) = ensureRegistered(appContext) ?: return null
        return try {
            block(token)
        } catch (e: PushApiException) {
            when {
                e.isDeviceRevoked -> {
                    handleDeviceRevoked()
                    null
                }
                e.isUnauthorized -> {
                    st.clearDeviceAuth()
                    val (_, refreshedToken) = ensureRegistered(appContext) ?: return null
                    try {
                        block(refreshedToken)
                    } catch (retryErr: PushApiException) {
                        if (retryErr.isDeviceRevoked) {
                            handleDeviceRevoked()
                            null
                        } else {
                            throw retryErr
                        }
                    }
                }
                else -> throw e
            }
        }
    }

    internal suspend fun syncMetadata(): Boolean {
        if (revoked.get()) return false
        val st = store ?: return false
        val api = apiClient ?: return false
        val seqBefore = metadataMutationSeq.get()
        val diag = diagnosticsProvider()

        val ok = withDeviceAuthRetry { token ->
            api.updateDevice(
                deviceToken = token,
                req = SDKUpdateDeviceRequest(
                    alias = st.alias(),
                    tags = st.tags(),
                    osVersion = currentOsVersion(),
                    batteryUnrestricted = diag.batteryUnrestricted,
                    lockscreenPublic = diag.lockscreenPublic,
                    sdkVersion = BuildConfig.SDK_VERSION,
                ),
            )
            true
        } ?: false

        if (ok && metadataMutationSeq.get() == seqBefore) {
            st.setMetadataDirty(false)
        }
        return ok
    }

    // A live push may overtake a delayed message. lastSeq is telemetry only.
    // Start at zero even on v0.1 servers, which still apply a cursor filter.
    internal suspend fun pullAndProcessOffline(): Int = syncOfflinePages().processed

    internal data class OfflineSync(val processed: Int = 0, val more: Boolean = false)

    internal suspend fun syncOfflinePages(): OfflineSync = pullMutex.withLock {
        if (revoked.get()) return OfflineSync()
        val st = store ?: return OfflineSync()
        val api = apiClient ?: return OfflineSync()

        if (st.isMetadataDirty()) {
            runSafely { syncMetadata() }
            if (revoked.get()) return OfflineSync()
        }

        var processed = 0
        for (page in 0 until MAX_PULL_PAGES) {
            val pulled = withDeviceAuthRetry { token ->
                api.pull(token, sinceSeq = 0L, limit = PULL_PAGE_LIMIT)
            } ?: break
            if (pulled.messages.isEmpty()) break

            val device = st.deviceId()
            val ids = pulled.messages.map { msg ->
                check(msg.msgId.isNotBlank()) { "Missing inbox message ID" }
                handleIncomingMessage(msg, advanceSeq = false)
                // Re-ACK duplicates when the previous response was lost.
                msg.msgId
            }
            val acked = withDeviceAuthRetry { token ->
                if (st.deviceId() != device) return@withDeviceAuthRetry false
                api.ack(token, ids)
                true
            } ?: break
            if (!acked || st.deviceId() != device) break
            st.updateLastSeq(pulled.messages.maxOf { it.seq })
            processed += ids.size
            if (!(pulled.hasMore ?: (ids.size >= PULL_PAGE_LIMIT))) break
            if (page == MAX_PULL_PAGES - 1) return OfflineSync(processed, more = true)
        }
        OfflineSync(processed)
    }

    internal fun handleIncomingMessage(msg: MyPushMessage, advanceSeq: Boolean = true): Boolean {
        val st = store ?: return false
        if (advanceSeq) st.updateLastSeq(msg.seq)
        // A new acceptance may legitimately reuse an event ID after the server's
        // idempotency window. Only a redelivery of the same message is a duplicate.
        val dedupKey = if (msg.msgId.isNotBlank()) "msg:${msg.msgId}" else msg.eventId
        if (dedupKey.isNotBlank() && !st.markEventSeenIfNew(dedupKey)) {
            return false // Already displayed within 24h dedup window
        }
        val consumed = runCatching {
            listenerRef.get()?.onMessageReceived(msg) ?: false
        }.getOrDefault(false)
        if (!consumed && config?.autoShowNotification == true) {
            runSafely { renderer?.show(msg) }
        }
        return true
    }

    internal fun notifyNotificationClicked(msg: MyPushMessage) {
        runSafely { listenerRef.get()?.onNotificationClicked(msg) }
    }

    internal fun notifyConnectionState(state: ConnectionState) {
        if (currentState != state) {
            currentState = state
            runSafely { listenerRef.get()?.onConnectionStateChanged(state) }
        }
    }

    private inline fun runSafely(block: () -> Any?) {
        try {
            block().let { }
        } catch (_: Throwable) {
            // Isolate host callbacks and best-effort OS calls
        }
    }

    private fun currentOsVersion(): String {
        val release = Build.VERSION.RELEASE.orEmpty()
        return if (Build.VERSION.SDK_INT > 0) {
            "Android $release (API ${Build.VERSION.SDK_INT})"
        } else {
            "Android $release".trim()
        }
    }
}
