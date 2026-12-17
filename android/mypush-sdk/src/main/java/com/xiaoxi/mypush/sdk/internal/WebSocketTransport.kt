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
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Persistent WebSocket transport with:
 * - Automatic HMAC registration & `since_seq` replay on connect
 * - Immediate `{"type":"ack"}` frame reply for every incoming push frame
 * - Adaptive application-level ping/pong heartbeat
 * - Exponential backoff reconnect (2s -> 60s) and immediate network-change reconnect
 */
internal class WebSocketTransport(
    private val apiClient: PushApiClient,
    private val store: DeviceStore,
    private val tokenProvider: suspend () -> String?,
    private val onMessage: (MyPushMessage) -> Unit,
    private val onStateChanged: (ConnectionState) -> Unit = {},
) : PushTransport {

    override val name: String = "wss-remote-messaging"

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeWs = AtomicReference<WebSocket?>(null)

    @Volatile
    private var heartbeatJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var backoffMs: Long = INITIAL_BACKOFF_MS

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        backoffMs = INITIAL_BACKOFF_MS
        connectInternal()
    }

    override fun stop() {
        running.set(false)
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        activeWs.getAndSet(null)?.close(1000, "sdk stopped")
        onStateChanged(ConnectionState.DISCONNECTED)
    }

    fun close() {
        stop()
        scope.cancel()
    }

    override fun reconnectNow() {
        if (!running.get()) return
        backoffMs = INITIAL_BACKOFF_MS
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        activeWs.getAndSet(null)?.cancel()
        connectInternal()
    }

    private fun connectInternal() {
        if (!running.get()) return
        onStateChanged(ConnectionState.CONNECTING)
        scope.launch {
            val token = runCatching { tokenProvider() }.getOrNull()
            if (token.isNullOrBlank()) {
                scheduleReconnect()
                return@launch
            }
            val req = apiClient.buildWebSocketRequest(token, store.lastSeq())
            val ws = apiClient.httpClient.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    backoffMs = INITIAL_BACKOFF_MS
                    onStateChanged(ConnectionState.CONNECTED)
                    startHeartbeat(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = runCatching { apiClient.json.decodeFromString<WSFrame>(text) }.getOrNull()
                        ?: return
                    when (frame.type) {
                        "ping" -> {
                            val pong = apiClient.json.encodeToString(
                                WSFrame(type = "pong", ts = System.currentTimeMillis()),
                            )
                            webSocket.send(pong)
                        }
                        "push" -> {
                            val payload = frame.payload ?: return
                            val effective = if (payload.seq <= 0L && frame.seq > 0L) {
                                payload.copy(seq = frame.seq)
                            } else {
                                payload
                            }
                            onMessage(effective)
                            val ackFrame = WSFrame(
                                type = "ack",
                                seq = effective.seq,
                                msgId = effective.msgId.ifBlank { frame.msgId },
                                ts = System.currentTimeMillis(),
                            )
                            webSocket.send(apiClient.json.encodeToString(ackFrame))
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeWs.compareAndSet(webSocket, null)) {
                        heartbeatJob?.cancel()
                        onStateChanged(ConnectionState.DISCONNECTED)
                        if (code == 1008) {
                            // Policy violation (revoked device token): clear token so next connect re-registers
                            store.clearRegistration()
                        }
                        scheduleReconnect()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (activeWs.compareAndSet(webSocket, null)) {
                        heartbeatJob?.cancel()
                        onStateChanged(ConnectionState.DISCONNECTED)
                        if (response?.code == 401) {
                            store.clearRegistration()
                        }
                        scheduleReconnect()
                    }
                }
            })
            activeWs.getAndSet(ws)?.cancel()
        }
    }

    private fun startHeartbeat(ws: WebSocket) {
        heartbeatJob?.cancel()
        val intervalMs = store.heartbeatSec().toLong() * 1000L
        heartbeatJob = scope.launch {
            while (isActive && running.get() && activeWs.get() === ws) {
                delay(intervalMs)
                if (activeWs.get() !== ws) break
                val ping = apiClient.json.encodeToString(
                    WSFrame(type = "ping", ts = System.currentTimeMillis()),
                )
                if (!ws.send(ping)) {
                    ws.cancel()
                    break
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (!running.get()) return
        reconnectJob?.cancel()
        val wait = backoffMs
        backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
        reconnectJob = scope.launch {
            delay(wait)
            if (running.get()) {
                connectInternal()
            }
        }
    }

    companion object {
        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L
    }
}
