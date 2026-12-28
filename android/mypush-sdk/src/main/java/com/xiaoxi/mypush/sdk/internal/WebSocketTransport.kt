package com.xiaoxi.mypush.sdk.internal

import com.xiaoxi.mypush.sdk.ConnectionState
import com.xiaoxi.mypush.sdk.MyPushMessage
import com.xiaoxi.mypush.sdk.WSFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Persistent WebSocket transport with:
 * - Generation-guarded connection state machine (eliminating `newWebSocket` callback races)
 * - Automatic HMAC registration and replay of unacknowledged messages on connect
 * - Immediate `{"type":"ack"}` frame reply for every incoming push frame (isolated from host callback errors)
 * - Adaptive application-level ping/pong heartbeat + idle/pong watchdog + OkHttp transport pingInterval
 * - Jittered retries, respecting server overload hints even across network-change callbacks
 */
internal class WebSocketTransport(
    private val apiClient: PushApiClient,
    private val store: DeviceStore,
    private val tokenProvider: suspend () -> String?,
    private val onMessage: (MyPushMessage) -> Unit,
    private val onStateChanged: (ConnectionState) -> Unit = {},
    private val onConnected: () -> Unit = {},
    private val onRevoked: () -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val randomDouble: () -> Double = { Random.nextDouble() },
    private val initialBackoffMs: Long = INITIAL_BACKOFF_MS,
    private val heartbeatIntervalMsOverride: Long? = null,
    private val idleTimeoutMsOverride: Long? = null,
    private val webSocketFactory: (OkHttpClient, Request, WebSocketListener) -> WebSocket = { client, req, listener ->
        client.newWebSocket(req, listener)
    },
) : PushTransport {

    override val name: String = "wss-remote-messaging"

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val stateLock = Any()
    private val connectionId = AtomicLong(0L)
    private var currentGeneration: Long = 0L
    private var connectingGeneration: Long = 0L
    private var activeWs: WebSocket? = null
    private var currentState: ConnectionState = ConnectionState.DISCONNECTED
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var backoffMs: Long = initialBackoffMs
    private var connectedAtMs: Long = 0L

    private val lastInboundAtMs = AtomicLong(0L)
    private val lastPingSentAtMs = AtomicLong(0L)
    private val lastRttMs = AtomicLong(0L)

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        synchronized(stateLock) {
            backoffMs = initialBackoffMs
        }
        connectInternal()
    }

    override fun stop() {
        running.set(false)
        val wsToClose: WebSocket?
        synchronized(stateLock) {
            currentGeneration = connectionId.incrementAndGet()
            connectingGeneration = 0L
            reconnectJob?.cancel()
            reconnectJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            wsToClose = activeWs
            activeWs = null
            currentState = ConnectionState.DISCONNECTED
        }
        try {
            wsToClose?.close(1000, "sdk stopped")
        } catch (_: Throwable) {
        }
        notifyState(ConnectionState.DISCONNECTED)
    }

    fun close() {
        stop()
        scope.cancel()
    }

    override fun reconnectNow() {
        synchronized(stateLock) {
            // A Wi-Fi restoration may notify the entire fleet at once. Do
            // not let redundant callbacks override an existing Retry-After.
            if (!running.get() || reconnectJob?.isActive == true) return
            val gen = currentGeneration
            val waitMs = 250L + (randomDouble().coerceIn(0.0, 1.0) * 1_750L).toLong()
            reconnectJob = scope.launch {
                delay(waitMs)
                connectInternal(expectedGen = gen)
            }
        }
    }

    internal fun isConnectedOrConnecting(): Boolean = synchronized(stateLock) {
        currentState == ConnectionState.CONNECTED || currentState == ConnectionState.CONNECTING
    }

    internal fun lastInboundAtMs(): Long = lastInboundAtMs.get()

    internal fun lastRttMs(): Long = lastRttMs.get()

    private fun isCurrentGeneration(gen: Long): Boolean = synchronized(stateLock) {
        running.get() && currentGeneration == gen
    }

    private fun notifyState(state: ConnectionState) {
        runCatching { onStateChanged(state) }.getOrElse { }
    }

    private fun connectInternal(expectedGen: Long? = null) {
        val gen: Long
        val prevWs: WebSocket?
        synchronized(stateLock) {
            if (!running.get()) return
            if (expectedGen != null && currentGeneration != expectedGen) return
            gen = connectionId.incrementAndGet()
            currentGeneration = gen
            connectingGeneration = gen
            prevWs = activeWs
            activeWs = null
            reconnectJob?.cancel()
            reconnectJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            currentState = ConnectionState.CONNECTING
        }
        try {
            prevWs?.cancel()
        } catch (_: Throwable) {
        }
        notifyState(ConnectionState.CONNECTING)

        scope.launch {
            if (!isCurrentGeneration(gen)) return@launch
            val tokenResult = runCatching { tokenProvider() }
            val err = tokenResult.exceptionOrNull()
            if (err is PushApiException && err.isDeviceRevoked) {
                handleRevoked(gen)
                return@launch
            }
            val token = tokenResult.getOrNull()
            if (token.isNullOrBlank()) {
                val disconnectGen = transitionToDisconnected(gen) ?: return@launch
                scheduleReconnect(disconnectGen)
                return@launch
            }
            if (!isCurrentGeneration(gen)) return@launch

            val pingSec = store.heartbeatSec().coerceIn(15, 60).toLong()
            val wsClient = apiClient.httpClient.newBuilder()
                .pingInterval(pingSec, TimeUnit.SECONDS)
                .build()
            val req = apiClient.buildWebSocketRequest(token, sinceSeq = 0L)
            val listener = createListener(gen)

            val created = runCatching { webSocketFactory(wsClient, req, listener) }.getOrElse {
                val disconnectGen = transitionToDisconnected(gen) ?: return@launch
                scheduleReconnect(disconnectGen)
                return@launch
            }

            var shouldCancelCreated = false
            synchronized(stateLock) {
                if (running.get() && currentGeneration == gen && connectingGeneration == gen) {
                    activeWs = created
                } else {
                    shouldCancelCreated = true
                }
            }
            if (shouldCancelCreated) {
                runCatching { created.cancel() }.getOrElse { }
            }
        }
    }

    private fun createListener(gen: Long): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val accepted = synchronized(stateLock) {
                if (!running.get() || currentGeneration != gen) {
                    false
                } else {
                    activeWs = webSocket
                    connectedAtMs = nowMs()
                    currentState = ConnectionState.CONNECTED
                    true
                }
            }
            if (!accepted) {
                runCatching { webSocket.cancel() }.getOrElse { }
                return
            }
            lastInboundAtMs.set(nowMs())
            lastPingSentAtMs.set(0L)
            notifyState(ConnectionState.CONNECTED)
            startHeartbeat(gen, webSocket)
            scope.launch {
                runCatching { onConnected() }.getOrElse { }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrentGeneration(gen)) return
            val receivedAt = nowMs()
            lastInboundAtMs.set(receivedAt)
            val frame = runCatching { apiClient.json.decodeFromString<WSFrame>(text) }.getOrNull()
                ?: return
            when (frame.type) {
                "ping" -> {
                    val pong = apiClient.json.encodeToString(
                        WSFrame(type = "pong", ts = receivedAt),
                    )
                    val pingResult = runCatching { webSocket.send(pong) }
                    if (pingResult.isFailure) return
                }
                "pong" -> {
                    val sentAt = lastPingSentAtMs.get()
                    if (sentAt > 0L) {
                        val rtt = (receivedAt - sentAt).coerceAtLeast(1L)
                        lastRttMs.set(rtt)
                    }
                }
                "push" -> {
                    val payload = frame.payload ?: return
                    val effective = payload.copy(
                        seq = payload.seq.takeIf { it > 0L } ?: frame.seq,
                        msgId = payload.msgId.ifBlank { frame.msgId },
                    )
                    if (effective.msgId.isBlank()) return
                    // ACK denotes SDK receipt, independently of notification permission.
                    runCatching { onMessage(effective) }.getOrElse { }
                    // v0.1 interprets a nonzero frame seq as a cumulative ACK.
                    val ackFrame = WSFrame(type = "ack", msgId = effective.msgId, ts = nowMs())
                    val queued = runCatching {
                        webSocket.send(apiClient.json.encodeToString(ackFrame))
                    }.getOrDefault(false)
                    if (!queued) webSocket.cancel()
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!isCurrentGeneration(gen)) return
            lastInboundAtMs.set(nowMs())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try {
                webSocket.close(1000, null)
            } catch (_: Throwable) {
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val disconnectGen = transitionToDisconnected(gen) ?: return
            if (code == 1008) {
                // Policy violation (revoked/expired device token): clear token so next connect re-registers
                store.clearDeviceAuth()
            }
            scheduleReconnect(disconnectGen)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val statusCode = response?.code ?: 0
            val errorBody = runCatching { response?.peekBody(4096)?.string().orEmpty() }.getOrDefault("")
            if (statusCode == 403 && PushApiClient.parseApiError(403, errorBody).isDeviceRevoked) {
                handleRevoked(gen)
                return
            }
            val disconnectGen = transitionToDisconnected(gen) ?: return
            if (statusCode == 401) {
                store.clearDeviceAuth()
            }
            val retryAfter = if (statusCode == 503 || statusCode == 429) response?.header("Retry-After") else null
            scheduleReconnect(disconnectGen, retryAfter)
        }
    }

    private fun transitionToDisconnected(gen: Long): Long? {
        val nextGen = synchronized(stateLock) {
            if (currentGeneration != gen) return null
            // A successful HTTP upgrade followed by immediate disconnect
            // must not reset exponential backoff on every attempt.
            if (currentState == ConnectionState.CONNECTED && nowMs() - connectedAtMs >= STABLE_CONNECTION_MS) {
                backoffMs = initialBackoffMs
            }
            val advanced = connectionId.incrementAndGet()
            currentGeneration = advanced
            connectingGeneration = 0L
            activeWs = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            currentState = ConnectionState.DISCONNECTED
            advanced
        }
        notifyState(ConnectionState.DISCONNECTED)
        return nextGen
    }

    private fun handleRevoked(gen: Long) {
        val wsToClose: WebSocket?
        val accepted = synchronized(stateLock) {
            if (currentGeneration != gen || !running.get()) return
            running.set(false)
            currentGeneration = connectionId.incrementAndGet()
            connectingGeneration = 0L
            reconnectJob?.cancel()
            reconnectJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            wsToClose = activeWs
            activeWs = null
            currentState = ConnectionState.DISCONNECTED
            true
        }
        if (!accepted) return
        try {
            wsToClose?.cancel()
        } catch (_: Throwable) {
        }
        store.clearDeviceAuth(clearDeviceId = true)
        notifyState(ConnectionState.DISCONNECTED)
        runCatching { onRevoked() }.getOrElse { }
    }

    private fun triggerWatchdogReconnect(gen: Long, ws: WebSocket) {
        val disconnectGen = transitionToDisconnected(gen) ?: return
        try {
            ws.cancel()
        } catch (_: Throwable) {
        }
        scheduleReconnect(disconnectGen)
    }

    private fun startHeartbeat(gen: Long, ws: WebSocket) {
        val hbSec = store.heartbeatSec().coerceIn(15, 300)
        val intervalMs = heartbeatIntervalMsOverride ?: (hbSec.toLong() * 1000L)
        val idleTimeoutMs = idleTimeoutMsOverride ?: computeIdleTimeoutMs(hbSec)

        val job = scope.launch {
            while (isActive && isCurrentGeneration(gen)) {
                delay(intervalMs)
                if (!isActive || !isCurrentGeneration(gen)) break

                val now = nowMs()
                val idleMs = now - lastInboundAtMs.get()
                if (idleMs > idleTimeoutMs) {
                    triggerWatchdogReconnect(gen, ws)
                    break
                }

                lastPingSentAtMs.set(now)
                val ping = apiClient.json.encodeToString(
                    WSFrame(type = "ping", ts = now),
                )
                val sent = runCatching { ws.send(ping) }.getOrDefault(false)
                if (!sent) {
                    triggerWatchdogReconnect(gen, ws)
                    break
                }
            }
        }

        synchronized(stateLock) {
            if (running.get() && currentGeneration == gen) {
                heartbeatJob?.cancel()
                heartbeatJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun scheduleReconnect(expectedGen: Long, retryAfter: String? = null) {
        val waitMs: Long
        synchronized(stateLock) {
            if (!running.get() || currentGeneration != expectedGen) return
            reconnectJob?.cancel()
            waitMs = computeReconnectDelayMs(backoffMs, retryAfter, randomDouble())
            backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
            reconnectJob = scope.launch {
                delay(waitMs)
                if (running.get()) {
                    connectInternal(expectedGen = expectedGen)
                }
            }
        }
    }

    companion object {
        private const val STABLE_CONNECTION_MS = 30_000L

        internal fun computeReconnectDelayMs(baseMs: Long, retryAfter: String?, randomFraction: Double): Long {
            val local = computeJitteredDelayMs(baseMs, randomFraction)
            val seconds = retryAfter?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: return local
            // The server emits delta-seconds. Bound untrusted proxy values
            // before multiplication, then spread clients beyond the floor.
            val floor = seconds.coerceAtMost(60L) * 1_000L
            return maxOf(local, floor + (randomFraction.coerceIn(0.0, 1.0) * 1_000L).toLong())
        }

        internal const val INITIAL_BACKOFF_MS = 2_000L
        internal const val MAX_BACKOFF_MS = 60_000L
        internal const val MIN_IDLE_TIMEOUT_MS = 45_000L

        internal fun computeIdleTimeoutMs(heartbeatSec: Int): Long {
            val clampedSec = heartbeatSec.coerceIn(15, 300).toLong()
            return maxOf((clampedSec * 2L + 15L) * 1000L, MIN_IDLE_TIMEOUT_MS)
        }

        /**
         * Applies ±25% uniform jitter around [baseBackoffMs].
         * [randomFraction] in `[0.0, 1.0]` maps linearly to `[0.75, 1.25]`.
         */
        internal fun computeJitteredDelayMs(
            baseBackoffMs: Long,
            randomFraction: Double = Random.nextDouble(),
        ): Long {
            val clamped = randomFraction.coerceIn(0.0, 1.0)
            val factor = 0.75 + clamped * 0.50
            return (baseBackoffMs * factor).toLong().coerceAtLeast(1L)
        }
    }
}
