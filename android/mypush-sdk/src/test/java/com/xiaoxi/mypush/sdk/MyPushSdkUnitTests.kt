package com.xiaoxi.mypush.sdk

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import com.xiaoxi.mypush.sdk.internal.DeviceStore
import com.xiaoxi.mypush.sdk.internal.KeyValueStore
import com.xiaoxi.mypush.sdk.internal.MyPushDiagnostics
import com.xiaoxi.mypush.sdk.internal.MyPushOemHelper
import com.xiaoxi.mypush.sdk.internal.NotificationRenderer
import com.xiaoxi.mypush.sdk.internal.PushApiClient
import com.xiaoxi.mypush.sdk.internal.PushApiException
import com.xiaoxi.mypush.sdk.internal.WebSocketTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private class InMemoryKV : KeyValueStore {
    private val map = mutableMapOf<String, Any>()
    override fun getString(key: String, default: String): String = map[key] as? String ?: default
    override fun putString(key: String, value: String) { map[key] = value }
    override fun getLong(key: String, default: Long): Long = map[key] as? Long ?: default
    override fun putLong(key: String, value: Long) { map[key] = value }
    override fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
    override fun putInt(key: String, value: Int) { map[key] = value }
    override fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
    override fun putBoolean(key: String, value: Boolean) { map[key] = value }
}

private class TestDeepLinkActivity : Activity()

private class FakeWebSocket(private val req: Request) : WebSocket {
    val cancelled = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    val sentTexts = CopyOnWriteArrayList<String>()

    override fun request(): Request = req
    override fun queueSize(): Long = 0L
    override fun send(text: String): Boolean {
        sentTexts.add(text)
        return !cancelled.get() && !closed.get()
    }
    override fun send(bytes: ByteString): Boolean = !cancelled.get() && !closed.get()
    override fun close(code: Int, reason: String?): Boolean {
        closed.set(true)
        return true
    }
    override fun cancel() {
        cancelled.set(true)
    }
}

class MyPushSdkUnitTests {

    private val testJson = Json { ignoreUnknownKeys = true }

    @After
    fun tearDown() {
        MyPush.resetForTesting()
    }

    @Test
    fun configValidationRejectsInvalidInputs() {
        val valid = MyPushConfig(
            serverUrl = "https://push.example.com/",
            appId = "app_demo",
            clientKey = "mpc_1234",
        )
        valid.validate()
        assertEquals("https://push.example.com", valid.normalizedServerUrl())

        val bad = runCatching {
            MyPushConfig(serverUrl = "ftp://bad", appId = "app_demo", clientKey = "mpc_1").validate()
        }
        assertTrue(bad.isFailure)
    }

    @Test
    fun hmacSignatureAndRegisterAndPullAckWorkEndToEnd() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"device_id":"dev_100","device_token":"mpd_secret_tok","last_seq":5,"heartbeat_sec":30}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"messages":[{"seq":6,"msg_id":"msg_a","event_id":"evt_a","app_id":"app_demo","title":"锁屏测试","body":"WorkManager 补拉到达","priority":"high"}],"latest_seq":6,"has_more":false}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"acked":1}"""),
        )
        server.start()
        try {
            val api = PushApiClient(server.url("/").toString())
            val ts = 1797400000L
            val reg = api.register(
                appId = "app_demo",
                clientKey = "mpc_unit_key",
                installId = "inst_42",
                alias = "admin",
                timestampSec = ts,
            )
            assertEquals("dev_100", reg.deviceId)
            assertEquals("mpd_secret_tok", reg.deviceToken)
            assertEquals(30, reg.heartbeatSec)

            val recordedReg = server.takeRequest()
            assertEquals("/api/v1/sdk/register", recordedReg.path)
            val expectedSig = PushApiClient.signRegister("mpc_unit_key", "app_demo", "inst_42", ts)
            assertEquals(64, expectedSig.length)
            assertTrue(recordedReg.body.readUtf8().contains(expectedSig))

            val pull = api.pull(reg.deviceToken, sinceSeq = 5L)
            assertEquals(1, pull.messages.size)
            assertEquals("锁屏测试", pull.messages[0].title)
            assertEquals(6L, pull.latestSeq)
            assertEquals(false, pull.hasMore)

            api.ack(reg.deviceToken, listOf("msg_a"))
            val pullReq = server.takeRequest()
            assertEquals("Bearer mpd_secret_tok", pullReq.getHeader("Authorization"))
            val ackReq = server.takeRequest()
            assertEquals("/api/v1/sdk/ack", ackReq.path)
            val ackBody = ackReq.body.readUtf8()
            assertTrue(ackBody.contains("msg_a"))
            assertFalse(ackBody.contains("max_seq"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun goldenHmacVectorMatchesGoServerByteForByteAndTrimsClientKey() {
        val cleanSig = PushApiClient.signRegister(
            clientKey = "mpc_golden_key",
            appId = "app_golden",
            installId = "inst_golden",
            timestampSec = 1797400000L,
        )
        assertEquals("a94c0de22ae4b6b181aee8bc86e782813c9e9a4956fb70af6318c21efa259e77", cleanSig)

        val paddedSig = PushApiClient.signRegister(
            clientKey = "  mpc_golden_key \n\t ",
            appId = " app_golden ",
            installId = " inst_golden ",
            timestampSec = 1797400000L,
        )
        assertEquals(cleanSig, paddedSig)
    }

    @Test
    fun pushApiClientSendsOsVersionInUpdateDeviceAndDistinguishes401Vs403Vs500() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"dev_1"}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"code":"unauthorized","message":"invalid device token"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"code":"device_revoked","message":"device was revoked by admin"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"code":"store_error","message":"sqlite busy"}"""),
        )
        server.start()
        try {
            val api = PushApiClient(server.url("/").toString())
            api.updateDevice(
                deviceToken = "mpd_tok_1",
                req = SDKUpdateDeviceRequest(
                    alias = "ops",
                    tags = listOf("prod", "android"),
                    osVersion = "Android 15 (API 35)",
                    sdkVersion = "0.1.0",
                    batteryUnrestricted = true,
                    lockscreenPublic = true,
                ),
            )
            val updateReq = server.takeRequest()
            val updateBody = updateReq.body.readUtf8()
            assertEquals("PATCH", updateReq.method)
            assertEquals("/api/v1/sdk/device", updateReq.path)
            assertTrue("expected os_version in payload: $updateBody", updateBody.contains(""""os_version":"Android 15 (API 35)""""))

            val err401 = runCatching { api.pull("mpd_expired", 0L) }.exceptionOrNull() as? PushApiException
            assertNotNull(err401)
            assertEquals(401, err401!!.statusCode)
            assertTrue(err401.isUnauthorized)
            assertFalse(err401.isDeviceRevoked)

            val err403 = runCatching { api.ack("mpd_revoked", listOf("m1")) }.exceptionOrNull() as? PushApiException
            assertNotNull(err403)
            assertEquals(403, err403!!.statusCode)
            assertEquals("device_revoked", err403.errorCode)
            assertTrue(err403.isDeviceRevoked)
            assertFalse(err403.isUnauthorized)

            val err500 = runCatching { api.updateDevice("mpd_tok_1", SDKUpdateDeviceRequest(alias = "ops")) }
                .exceptionOrNull() as? PushApiException
            assertNotNull(err500)
            assertEquals(500, err500!!.statusCode)
            assertFalse(err500.isUnauthorized)
            assertFalse(err500.isDeviceRevoked)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deviceStoreRoundTripsFullConfigAndResetsSeqOnNewDeviceId() {
        val kv = InMemoryKV()
        val store = DeviceStore(kv)
        val original = MyPushConfig(
            serverUrl = "https://push.corp.local:8443/",
            appId = "app_full",
            clientKey = "mpc_full_key",
            keepAliveMode = KeepAliveMode.PULL_ONLY,
            autoStartOnBoot = false,
            workManagerFallbackMinutes = 30L,
            foregroundNotificationTitle = "Custom FG Title",
            foregroundNotificationText = "Custom FG Body",
            defaultChannelId = "custom_high",
            defaultChannelName = "Custom High",
            urgentChannelId = "custom_urgent",
            urgentChannelName = "Custom Urgent",
            notificationIconRes = 12345,
            deepLinkActivityClass = TestDeepLinkActivity::class.java,
            autoShowNotification = false,
            normalChannelId = "custom_normal",
            normalChannelName = "Custom Normal",
        )
        store.saveConfig(original)
        store.setAlias("alice")
        store.setTags(listOf("ops", "vip"))
        val installId = store.getOrCreateInstallId()

        val loaded = store.loadConfig()
        assertNotNull(loaded)
        assertEquals(original.copy(serverUrl = "https://push.corp.local:8443"), loaded)
        assertEquals("alice", store.alias())
        assertEquals(listOf("ops", "vip"), store.tags())

        // Registration + seq watermark behavior
        store.saveRegistration("dev_A", "tok_A1", serverLastSeq = 100L, heartbeatSec = 30)
        assertEquals(100L, store.lastSeq())
        store.updateLastSeq(120L)
        assertEquals(120L, store.lastSeq())

        // 401 re-auth clears token while preserving installId, deviceId, and config
        store.clearDeviceAuth()
        assertEquals("", store.deviceToken())
        assertEquals("dev_A", store.deviceId())
        assertEquals(installId, store.getOrCreateInstallId())
        assertNotNull(store.loadConfig())

        // Re-registering the SAME deviceId keeps monotonic local lastSeq
        store.saveRegistration("dev_A", "tok_A2", serverLastSeq = 110L, heartbeatSec = 35)
        assertEquals(120L, store.lastSeq())
        assertEquals(35, store.heartbeatSec())

        // Server DB reset -> NEW deviceId resets lastSeq cleanly to server's lastSeq (0)
        store.clearDeviceAuth()
        store.saveRegistration("dev_B", "tok_B1", serverLastSeq = 0L, heartbeatSec = 45)
        assertEquals("dev_B", store.deviceId())
        assertEquals(0L, store.lastSeq())
    }

    @Test
    fun deviceStoreDedupJsonHandlesSpecialCharsCapacity1000And24hExpiryPruning() {
        var fakeNow = 10_000_000L
        val kv = InMemoryKV()
        val store = DeviceStore(kv) { fakeNow }

        // Special characters including ';', ':', quotes, backslash, newline, emoji
        val trickyId = "evt;semi:colon\"quote\\slash\nline🎉"
        assertTrue(store.markEventSeenIfNew(trickyId))
        assertFalse(store.markEventSeenIfNew(trickyId))
        assertTrue("dedup ring must be stored as JSON object", kv.getString("dedup_ring").startsWith("{"))

        // Capacity >200 up to 1,000 entries
        for (i in 1..1_050) {
            fakeNow += 1L
            assertTrue(store.markEventSeenIfNew("evt_$i"))
        }
        assertEquals(DeviceStore.MAX_DEDUP_ENTRIES, store.dedupEntryCount())
        // Oldest entries (trickyId and evt_1..evt_50) evicted
        assertTrue(store.markEventSeenIfNew("evt_1"))
        // Recent entry still deduplicated
        assertFalse(store.markEventSeenIfNew("evt_1050"))

        // Advance past 24h window -> all prior entries expire and are pruned on read/write
        fakeNow += 25L * 60L * 60L * 1000L
        assertEquals(0, store.dedupEntryCount())
        assertTrue(store.markEventSeenIfNew("evt_1050"))
        assertEquals(1, store.dedupEntryCount())

        // Legacy ';'-delimited ring migrates cleanly to JSON while pruning expired entries
        val legacyKv = InMemoryKV()
        val freshTs = fakeNow - 1_000L
        val staleTs = fakeNow - 26L * 60L * 60L * 1000L
        legacyKv.putString("dedup_ring", "legacy_old:$staleTs;legacy_fresh:$freshTs")
        val legacyStore = DeviceStore(legacyKv) { fakeNow }
        assertFalse(legacyStore.markEventSeenIfNew("legacy_fresh"))
        assertTrue("legacy ring should migrate to JSON on read", legacyKv.getString("dedup_ring").startsWith("{"))
        assertTrue(legacyStore.markEventSeenIfNew("legacy_old"))
    }

    @Test
    fun webSocketTransportReceivesPushAndSendsImmediateAck() {
        val server = MockWebServer()
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        val ackLatch = CountDownLatch(1)
        val msgLatch = CountDownLatch(1)
        val receivedAck = AtomicReference<String>("")
        val receivedMsg = AtomicReference<MyPushMessage?>(null)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets.add(webSocket)
                    webSocket.send("""{"type":"welcome","message":"dev_ws_1"}""")
                    webSocket.send(
                        """{"type":"push","seq":12,"msg_id":"msg_ws_12","payload":{"seq":12,"msg_id":"msg_ws_12","event_id":"evt_ws_12","app_id":"app_demo","title":"会话已完成","body":"vivo 锁屏直达测试","priority":"urgent"}}""",
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains(""""type":"ack"""")) {
                        receivedAck.set(text)
                        ackLatch.countDown()
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()
        var transport: WebSocketTransport? = null
        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_ws_1", "mpd_ws_tok", 10L, 30)
            val api = PushApiClient(server.url("/").toString())
            val wsTransport = WebSocketTransport(
                apiClient = api,
                store = store,
                tokenProvider = { store.deviceToken() },
                onMessage = { msg ->
                    store.updateLastSeq(msg.seq)
                    receivedMsg.set(msg)
                    msgLatch.countDown()
                },
            )
            transport = wsTransport
            wsTransport.start()
            assertTrue("expected push message over WebSocket", msgLatch.await(5, TimeUnit.SECONDS))
            assertTrue("expected immediate ACK frame from SDK", ackLatch.await(5, TimeUnit.SECONDS))

            val msg = receivedMsg.get()!!
            assertEquals("会话已完成", msg.title)
            assertEquals(12L, store.lastSeq())
            val ackFrame = testJson.decodeFromString<WSFrame>(receivedAck.get())
            assertEquals("ack", ackFrame.type)
            assertEquals(0L, ackFrame.seq)
            assertEquals("msg_ws_12", ackFrame.msgId)
        } finally {
            transport?.close()
            serverSockets.forEach { ws -> try { ws.cancel() } catch (_: Throwable) {} }
            server.shutdown()
        }
    }

    @Test
    fun webSocketTransportIsolatesThrowingHostListenerAndStillSendsAck() {
        val server = MockWebServer()
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        val ackCount = CountDownLatch(2)
        val receivedAcks = CopyOnWriteArrayList<String>()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets.add(webSocket)
                    webSocket.send(
                        """{"type":"push","seq":21,"msg_id":"msg_boom_1","payload":{"seq":21,"msg_id":"msg_boom_1","event_id":"evt_21","title":"First","body":"Boom"}}""",
                    )
                    webSocket.send(
                        """{"type":"push","seq":22,"msg_id":"msg_ok_2","payload":{"seq":22,"msg_id":"msg_ok_2","event_id":"evt_22","title":"Second","body":"Alive"}}""",
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains(""""type":"ack"""")) {
                        receivedAcks.add(text)
                        ackCount.countDown()
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()
        var transport: WebSocketTransport? = null
        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_ws_err", "mpd_tok", 20L, 30)
            val api = PushApiClient(server.url("/").toString())
            val wsTransport = WebSocketTransport(
                apiClient = api,
                store = store,
                tokenProvider = { store.deviceToken() },
                onMessage = { msg ->
                    if (msg.msgId == "msg_boom_1") {
                        error("Simulated uncaught host app exception")
                    }
                },
            )
            transport = wsTransport
            wsTransport.start()
            assertTrue("expected both ACK frames despite host exception", ackCount.await(5, TimeUnit.SECONDS))
            assertTrue(receivedAcks.any { it.contains("msg_boom_1") })
            assertTrue(receivedAcks.any { it.contains("msg_ok_2") })
        } finally {
            transport?.close()
            serverSockets.forEach { ws -> try { ws.cancel() } catch (_: Throwable) {} }
            server.shutdown()
        }
    }

    @Test
    fun overloadBackoffSurvivesNetworkCallbacksAndPreservesAuth() {
        assertEquals(2_000L, WebSocketTransport.computeReconnectDelayMs(2_000, "invalid", 0.5))
        assertEquals(2_000L, WebSocketTransport.computeReconnectDelayMs(2_000, "-1", 0.5))
        assertEquals(4_500L, WebSocketTransport.computeReconnectDelayMs(2_000, " 4 ", 0.5))
        assertEquals(8_000L, WebSocketTransport.computeReconnectDelayMs(8_000, "4", 0.5))
        assertEquals(61_000L, WebSocketTransport.computeReconnectDelayMs(2_000, Long.MAX_VALUE.toString(), 1.0))

        val store = DeviceStore(InMemoryKV())
        store.saveRegistration("dev_busy", "mpd_busy", 0L, 30)
        val busy = CountDownLatch(1)
        val retried = CountDownLatch(1)
        val attempts = AtomicInteger()
        val transport = WebSocketTransport(
            apiClient = PushApiClient("https://push.example.com"),
            store = store,
            tokenProvider = { store.deviceToken() },
            onMessage = {},
            initialBackoffMs = 10L,
            randomDouble = { 0.0 },
            webSocketFactory = { _, req, listener ->
                val ws = FakeWebSocket(req)
                if (attempts.incrementAndGet() == 1) {
                    val response = Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(503).message("Busy").header("Retry-After", "1").build()
                    listener.onFailure(ws, IOException("upgrade refused"), response)
                    busy.countDown()
                } else {
                    retried.countDown()
                }
                ws
            },
        )
        try {
            transport.start()
            assertTrue(busy.await(3, TimeUnit.SECONDS))
            repeat(3) { transport.reconnectNow() }
            assertFalse(retried.await(500, TimeUnit.MILLISECONDS))
            assertTrue(retried.await(3, TimeUnit.SECONDS))
            assertEquals(2, attempts.get())
            assertEquals("mpd_busy", store.deviceToken())
        } finally {
            transport.close()
        }
    }

    @Test
    fun offlineSyncYieldsAndResumesAfterTenConfirmedPages() = runBlocking {
        val server = MockWebServer()
        for (i in 1..11) {
            server.enqueue(MockResponse().setBody(
                """{"messages":[{"seq":$i,"msg_id":"m$i","title":"T","body":"B"}],"latest_seq":$i,"has_more":${i < 11}}""",
            ))
            server.enqueue(MockResponse().setBody("""{"acked":1}"""))
        }
        server.start()
        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_backlog", "mpd_backlog", 0L, 30)
            MyPush.initForTesting(
                config = MyPushConfig(server.url("/").toString(), "app_demo", "mpc_key"),
                store = store,
                apiClient = PushApiClient(server.url("/").toString()),
            )
            assertEquals(MyPush.OfflineSync(10, more = true), MyPush.syncOfflinePages())
            assertEquals(20, server.requestCount)
            assertEquals(10L, store.lastSeq())
            assertEquals(MyPush.OfflineSync(1), MyPush.syncOfflinePages())
            assertEquals(11L, store.lastSeq())
            assertEquals(22, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webSocketTransportPreventsDeadlockWhenOnFailureFiresBeforeNewWebSocketReturns() {
        val store = DeviceStore(InMemoryKV())
        store.saveRegistration("dev_race", "mpd_race_tok", 0L, 30)
        val api = PushApiClient("https://push.example.com")

        val attempt = AtomicInteger(0)
        val firstWsRef = AtomicReference<FakeWebSocket?>(null)
        val firstListenerRef = AtomicReference<WebSocketListener?>(null)
        val secondConnectedLatch = CountDownLatch(1)
        val states = CopyOnWriteArrayList<ConnectionState>()

        val transport = WebSocketTransport(
            apiClient = api,
            store = store,
            tokenProvider = { store.deviceToken() },
            onMessage = {},
            onStateChanged = { st ->
                states.add(st)
                if (st == ConnectionState.CONNECTED) {
                    secondConnectedLatch.countDown()
                }
            },
            initialBackoffMs = 30L,
            randomDouble = { 0.5 },
            webSocketFactory = { _, req, listener ->
                val n = attempt.incrementAndGet()
                val ws = FakeWebSocket(req)
                if (n == 1) {
                    firstWsRef.set(ws)
                    firstListenerRef.set(listener)
                    // Simulate race: onFailure fires BEFORE newWebSocket returns!
                    listener.onFailure(ws, IOException("immediate connect failure"), null)
                } else {
                    // Attempt 2: onOpen fires synchronously before returning as well
                    val resp = Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .build()
                    listener.onOpen(ws, resp)
                }
                ws
            },
        )

        transport.start()
        assertTrue(
            "expected reconnect attempt 2 to succeed without deadlocking",
            secondConnectedLatch.await(3, TimeUnit.SECONDS),
        )
        assertEquals(2, attempt.get())
        assertTrue("first failed socket should be cancelled cleanly", firstWsRef.get()!!.cancelled.get())
        assertTrue(transport.isConnectedOrConnecting())

        // Stale onClosed from attempt 1 must NOT tear down attempt 2
        firstListenerRef.get()!!.onClosed(firstWsRef.get()!!, 1006, "stale close")
        assertTrue("stale callback from gen 1 must not disconnect gen 2", transport.isConnectedOrConnecting())
        transport.close()
    }

    @Test
    fun webSocketTransportHandlesPongRttAndIdleWatchdogTriggersReconnect() {
        // Verify watchdog formula
        assertEquals(45_000L, WebSocketTransport.computeIdleTimeoutMs(15))
        assertEquals(75_000L, WebSocketTransport.computeIdleTimeoutMs(30))
        assertEquals(105_000L, WebSocketTransport.computeIdleTimeoutMs(45))

        // Verify ±25% backoff jitter math
        assertEquals(1_500L, WebSocketTransport.computeJitteredDelayMs(2_000L, 0.0))
        assertEquals(2_000L, WebSocketTransport.computeJitteredDelayMs(2_000L, 0.5))
        assertEquals(2_500L, WebSocketTransport.computeJitteredDelayMs(2_000L, 1.0))
        assertEquals(45_000L, WebSocketTransport.computeJitteredDelayMs(60_000L, 0.0))
        assertEquals(75_000L, WebSocketTransport.computeJitteredDelayMs(60_000L, 1.0))
        repeat(100) {
            val d = WebSocketTransport.computeJitteredDelayMs(2_000L)
            assertTrue("jittered delay $d out of [1500, 2500]", d in 1_500L..2_500L)
        }

        // End-to-end pong RTT + idle watchdog reconnect over real MockWebServer
        val server = MockWebServer()
        val serverSockets = CopyOnWriteArrayList<WebSocket>()
        val pongReceivedByClientLatch = CountDownLatch(1)
        val reconnectedSecondSocketLatch = CountDownLatch(1)
        val socketCount = AtomicInteger(0)

        // Socket 1: replies to FIRST ping with pong, then goes silent so idle watchdog triggers reconnect!
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                private val pingsSeen = AtomicInteger(0)
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets.add(webSocket)
                    socketCount.incrementAndGet()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains(""""type":"ping"""") && pingsSeen.incrementAndGet() == 1) {
                        webSocket.send("""{"type":"pong","ts":${System.currentTimeMillis()}}""")
                        pongReceivedByClientLatch.countDown()
                    }
                    // Subsequent pings intentionally ignored -> triggers idle watchdog!
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        // Socket 2: opened by watchdog reconnect
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets.add(webSocket)
                    socketCount.incrementAndGet()
                    reconnectedSecondSocketLatch.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()
        var transport: WebSocketTransport? = null
        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_watchdog", "mpd_wd_tok", 0L, 30)
            val api = PushApiClient(server.url("/").toString())
            val wsTransport = WebSocketTransport(
                apiClient = api,
                store = store,
                tokenProvider = { store.deviceToken() },
                onMessage = {},
                initialBackoffMs = 40L,
                heartbeatIntervalMsOverride = 60L,
                idleTimeoutMsOverride = 130L,
                randomDouble = { 0.5 },
            )
            transport = wsTransport
            wsTransport.start()
            assertTrue("expected first ping/pong exchange", pongReceivedByClientLatch.await(3, TimeUnit.SECONDS))
            assertTrue(
                "expected idle watchdog to cancel stale socket and reconnect",
                reconnectedSecondSocketLatch.await(5, TimeUnit.SECONDS),
            )
            assertTrue("expected RTT recorded from pong", wsTransport.lastRttMs() >= 1L)
            assertTrue("expected at least 2 WS connections", socketCount.get() >= 2)
        } finally {
            transport?.close()
            serverSockets.forEach { ws -> try { ws.cancel() } catch (_: Throwable) {} }
            server.shutdown()
        }
    }

    @Test
    fun webSocketTransportStopsRetryingOn403DeviceRevoked() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"code":"device_revoked","message":"device revoked"}"""),
        )
        server.start()
        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_rev", "mpd_rev_tok", 5L, 30)
            val api = PushApiClient(server.url("/").toString())
            val revokedLatch = CountDownLatch(1)
            val tokenCalls = AtomicInteger(0)

            val transport = WebSocketTransport(
                apiClient = api,
                store = store,
                tokenProvider = {
                    tokenCalls.incrementAndGet()
                    store.deviceToken()
                },
                onMessage = {},
                onRevoked = { revokedLatch.countDown() },
                initialBackoffMs = 30L,
            )
            transport.start()
            assertTrue("expected onRevoked callback on 403 device_revoked", revokedLatch.await(3, TimeUnit.SECONDS))
            Thread.sleep(150L)
            assertEquals("must stop retrying after device_revoked", 1, tokenCalls.get())
            assertEquals("", store.deviceToken())
            assertEquals("", store.deviceId())
            transport.close()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun notificationExtrasAppIdSentAtRoundTripDiagnosticsAndOemHelpers() {
        val msg = MyPushMessage(
            seq = 99L,
            msgId = "msg_99",
            eventId = "evt_99",
            eventType = "deploy.done",
            appId = "app_prod",
            title = "构建完成",
            body = "Release v1.2.3 已上线",
            priority = "high",
            deepLink = "mypush://deploy/99",
            extras = mapOf(
                "env" to "prod",
                "note" to "semi;colon:\"quoted\"\nline",
                "cn" to "中文透传字段",
            ),
            sentAt = 1797400123L,
        )

        val serialized = NotificationRenderer.serializeToExtras(msg)
        val restored = NotificationRenderer.deserializeFromExtras(
            getString = { k -> serialized[k] as? String },
            getLong = { k, def -> (serialized[k] as? Long) ?: def },
        )
        assertEquals(msg, restored)

        // Empty/non-push intent extras return null
        val emptyRestored = NotificationRenderer.deserializeFromExtras(
            getString = { null },
            getLong = { _, def -> def },
        )
        assertNull(emptyRestored)

        // Malformed extras JSON degrades safely to emptyMap()
        assertEquals(emptyMap<String, String>(), NotificationRenderer.decodeExtras("{bad json"))
        assertEquals(emptyMap<String, String>(), NotificationRenderer.decodeExtras(null))

        // Priority -> channel separation (normal=IMPORTANCE_DEFAULT, high=default/IMPORTANCE_HIGH, urgent=IMPORTANCE_HIGH)
        val cfg = MyPushConfig("https://push.example.com", "app_demo", "mpc_key")
        assertEquals(NotificationRenderer.CHANNEL_NORMAL, NotificationRenderer.resolveChannelId(cfg, "normal"))
        assertEquals(NotificationRenderer.CHANNEL_NORMAL, NotificationRenderer.resolveChannelId(cfg, ""))
        assertEquals(NotificationRenderer.CHANNEL_DEFAULT, NotificationRenderer.resolveChannelId(cfg, "high"))
        assertEquals(NotificationRenderer.CHANNEL_URGENT, NotificationRenderer.resolveChannelId(cfg, "urgent"))

        // Diagnostics channel lockscreen readiness accuracy
        assertFalse(MyPushDiagnostics.isChannelLockscreenReady(false, NotificationManager.IMPORTANCE_HIGH, Notification.VISIBILITY_PUBLIC))
        assertFalse(MyPushDiagnostics.isChannelLockscreenReady(true, NotificationManager.IMPORTANCE_LOW, Notification.VISIBILITY_PUBLIC))
        assertFalse(MyPushDiagnostics.isChannelLockscreenReady(true, NotificationManager.IMPORTANCE_HIGH, Notification.VISIBILITY_SECRET))
        assertFalse(MyPushDiagnostics.isChannelLockscreenReady(true, NotificationManager.IMPORTANCE_HIGH, Notification.VISIBILITY_PRIVATE))
        assertTrue(MyPushDiagnostics.isChannelLockscreenReady(true, NotificationManager.IMPORTANCE_HIGH, Notification.VISIBILITY_PUBLIC))
        assertTrue(MyPushDiagnostics.isChannelLockscreenReady(true, NotificationManager.IMPORTANCE_DEFAULT, -1000))

        // OEM helpers: vivo, Honor MagicOS, Samsung OneUI
        val vivoTargets = MyPushOemHelper.autoStartCandidates("vivo")
        assertTrue(vivoTargets.any { it.pkg == "com.vivo.permissionmanager" })
        assertTrue(vivoTargets.any { it.pkg == "com.iqoo.secure" })

        val honorTargets = MyPushOemHelper.autoStartCandidates("HONOR")
        assertTrue(honorTargets.first().pkg == "com.hihonor.systemmanager")
        assertTrue(honorTargets.any { it.pkg == "com.huawei.systemmanager" })

        val samsungTargets = MyPushOemHelper.autoStartCandidates("Samsung")
        assertTrue(samsungTargets.any { it.pkg == "com.samsung.android.lool" })
    }

    @Test
    fun myPushPullPaginationAdvancesLastSeqOnlyAfterAckSucceeds() = runBlocking {
        val server = MockWebServer()
        // Page 1: seq 1..2, has_more=true -> ACK succeeds
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"messages":[{"seq":1,"msg_id":"m1","event_id":"e1","title":"T1","body":"B1"},{"seq":2,"msg_id":"m2","event_id":"e2","title":"T2","body":"B2"}],"latest_seq":3,"has_more":true}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"acked":2}"""))
        // Page 2: seq 3, has_more=false -> ACK FAILS with 500!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"messages":[{"seq":3,"msg_id":"m3","event_id":"e3","title":"T3","body":"B3"}],"latest_seq":3,"has_more":false}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"code":"store_error","message":"db busy"}"""))
        // Retry sync: pulls seq 3 again -> ACK succeeds!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"messages":[{"seq":3,"msg_id":"m3","event_id":"e3","title":"T3","body":"B3"}],"latest_seq":3,"has_more":false}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"acked":1}"""))
        server.start()

        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_page", "mpd_page_tok", 0L, 30)
            val delivered = CopyOnWriteArrayList<MyPushMessage>()
            MyPush.initForTesting(
                config = MyPushConfig(server.url("/").toString(), "app_demo", "mpc_key"),
                store = store,
                apiClient = PushApiClient(server.url("/").toString()),
                listener = object : MyPushListener {
                    override fun onMessageReceived(message: MyPushMessage): Boolean {
                        delivered.add(message)
                        return true
                    }
                },
            )

            // First sync: page 1 succeeds (seq->2), page 2 ack fails -> lastSeq MUST remain 2!
            val firstSync = runCatching { MyPush.pullAndProcessOffline() }
            assertTrue("expected exception when page 2 ack fails", firstSync.isFailure)
            assertEquals("lastSeq must stay at 2 until page 2 ACK succeeds", 2L, store.lastSeq())
            assertEquals(listOf("m1", "m2", "m3"), delivered.map { it.msgId })

            // Verify requests sent: pull pending -> ack IDs -> pull remaining -> ack fails
            assertEquals("/api/v1/sdk/pull?since_seq=0&limit=50", server.takeRequest().path)
            assertEquals("/api/v1/sdk/ack", server.takeRequest().path)
            assertEquals("/api/v1/sdk/pull?since_seq=0&limit=50", server.takeRequest().path)
            assertEquals("/api/v1/sdk/ack", server.takeRequest().path)

            // Second sync retries pending IDs, dedup prevents duplicate delivery, ACK succeeds -> lastSeq=3!
            val count = MyPush.pullAndProcessOffline()
            assertEquals(1, count)
            assertEquals(3L, store.lastSeq())
            assertEquals("m3 must be deduplicated on retry", 3, delivered.size)
            assertEquals("/api/v1/sdk/pull?since_seq=0&limit=50", server.takeRequest().path)
            assertEquals("/api/v1/sdk/ack", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun messageDedupAllowsReusedEventIdButDropsRedelivery() {
        val config = MyPushConfig("https://example.test", "app_demo", "mpc_key")
        val store = DeviceStore(InMemoryKV())
        MyPush.initForTesting(
            config = config,
            store = store,
            apiClient = PushApiClient(config.serverUrl),
            listener = object : MyPushListener {
                override fun onMessageReceived(message: MyPushMessage) = true
            },
        )
        val first = MyPushMessage(seq = 1, msgId = "first", eventId = "reused")
        val second = first.copy(seq = 2, msgId = "second")
        assertTrue(MyPush.handleIncomingMessage(first))
        assertFalse(MyPush.handleIncomingMessage(first))
        assertTrue(MyPush.handleIncomingMessage(second))
        assertFalse(MyPush.handleIncomingMessage(second))
    }

    @Test
    fun olderDelayedMessagesAreReceivedAndReAckedBelowLiveSequence() = runBlocking {
        val server = MockWebServer()
        repeat(2) {
            server.enqueue(MockResponse().setBody(
                """{"messages":[{"seq":1,"msg_id":"early","event_id":"quiet"}],"latest_seq":20,"has_more":false}""",
            ))
            server.enqueue(MockResponse().setBody("""{"acked":1}"""))
        }
        server.start()
        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("device", "token", 0L, 30)
            val delivered = mutableListOf<String>()
            MyPush.initForTesting(
                config = MyPushConfig(server.url("/").toString(), "app_demo", "mpc_key"),
                store = store,
                apiClient = PushApiClient(server.url("/").toString()),
                listener = object : MyPushListener {
                    override fun onMessageReceived(message: MyPushMessage): Boolean {
                        delivered.add(message.msgId)
                        return true
                    }
                },
            )
            MyPush.handleIncomingMessage(MyPushMessage(seq = 10, msgId = "live", eventId = "urgent"))
            repeat(2) {
                assertEquals(1, MyPush.pullAndProcessOffline())
                assertEquals("/api/v1/sdk/pull?since_seq=0&limit=50", server.takeRequest().path)
                assertEquals("""{"msg_ids":["early"]}""", server.takeRequest().body.readUtf8())
            }
            assertEquals(listOf("live", "early"), delivered)
            assertEquals(10L, store.lastSeq())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun myPushHandles401ReRegisterMetadataDirtyRetryAnd403Revoked() = runBlocking {
        val server = MockWebServer()
        // 1. syncMetadata -> 401 -> register -> retry updateDevice 200
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":"unauthorized","message":"expired"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"device_id":"dev_1","device_token":"mpd_tok_v2","last_seq":5,"heartbeat_sec":30}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"dev_1"}"""))
        // 2. pull -> 401 -> register (new device_id!) -> retry pull 200
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":"unauthorized","message":"expired"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"device_id":"dev_2","device_token":"mpd_tok_v3","last_seq":0,"heartbeat_sec":30}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"messages":[{"seq":1,"msg_id":"m_fresh","event_id":"e_fresh","title":"Fresh","body":"OK"}],"latest_seq":1,"has_more":false}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"acked":1}"""))
        // 3. Next pull -> 403 device_revoked
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"code":"device_revoked","message":"revoked"}""",
            ),
        )
        server.start()

        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_1", "mpd_tok_v1", 5L, 30)
            store.setAlias("ops")
            store.setTags(listOf("prod"))
            store.setMetadataDirty(true)

            val states = CopyOnWriteArrayList<ConnectionState>()
            MyPush.initForTesting(
                config = MyPushConfig(
                    serverUrl = server.url("/").toString(),
                    appId = "app_demo",
                    clientKey = "mpc_key",
                    keepAliveMode = KeepAliveMode.PULL_ONLY,
                ),
                store = store,
                apiClient = PushApiClient(server.url("/").toString()),
                listener = object : MyPushListener {
                    override fun onConnectionStateChanged(state: ConnectionState) {
                        states.add(state)
                    }
                },
            )
            MyPush.notifyConnectionState(ConnectionState.CONNECTED)

            // Step 1: metadataDirty sync hits 401, re-registers, succeeds, clears dirty flag
            assertTrue(MyPush.syncMetadata())
            assertFalse("metadataDirty should clear after successful sync", store.isMetadataDirty())
            assertEquals("mpd_tok_v2", store.deviceToken())
            assertEquals("/api/v1/sdk/device", server.takeRequest().path)
            assertEquals("/api/v1/sdk/register", server.takeRequest().path)
            val retriedUpdate = server.takeRequest()
            assertEquals("/api/v1/sdk/device", retriedUpdate.path)
            assertEquals("Bearer mpd_tok_v2", retriedUpdate.getHeader("Authorization"))
            assertTrue(retriedUpdate.body.readUtf8().contains(""""os_version":"""))

            // Step 2: pull hits 401, re-registers under new device_id (resetting seq to 0), retries pull + ack
            val pulled = MyPush.pullAndProcessOffline()
            assertEquals(1, pulled)
            assertEquals("dev_2", store.deviceId())
            assertEquals("mpd_tok_v3", store.deviceToken())
            assertEquals(1L, store.lastSeq())
            assertEquals("/api/v1/sdk/pull?since_seq=0&limit=50", server.takeRequest().path)
            assertEquals("/api/v1/sdk/register", server.takeRequest().path)
            assertEquals("/api/v1/sdk/pull?since_seq=0&limit=50", server.takeRequest().path)
            assertEquals("/api/v1/sdk/ack", server.takeRequest().path)

            // Step 3: pull hits 403 device_revoked -> stops retrying, clears auth, notifies DISCONNECTED
            val countAfterRevoke = MyPush.pullAndProcessOffline()
            assertEquals(0, countAfterRevoke)
            assertTrue(MyPush.isDeviceRevoked())
            assertEquals("", store.deviceToken())
            assertEquals(ConnectionState.DISCONNECTED, MyPush.connectionState())
            assertTrue(states.contains(ConnectionState.DISCONNECTED))
            assertEquals("/api/v1/sdk/pull?since_seq=0&limit=50", server.takeRequest().path)

            // Step 4: subsequent pull makes ZERO network requests because device is revoked
            assertEquals(0, MyPush.pullAndProcessOffline())
            assertEquals(8, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
