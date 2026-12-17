package com.xiaoxi.mypush.sdk

import com.xiaoxi.mypush.sdk.internal.DeviceStore
import com.xiaoxi.mypush.sdk.internal.KeyValueStore
import com.xiaoxi.mypush.sdk.internal.MyPushOemHelper
import com.xiaoxi.mypush.sdk.internal.PushApiClient
import com.xiaoxi.mypush.sdk.internal.WebSocketTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

class MyPushSdkUnitTests {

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
                .setBody("""{"messages":[{"seq":6,"msg_id":"msg_a","event_id":"evt_a","app_id":"app_demo","title":"锁屏测试","body":"WorkManager 补拉到达","priority":"high"}],"latest_seq":6}"""),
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

            api.ack(reg.deviceToken, listOf("msg_a"), 6L)
            val pullReq = server.takeRequest()
            assertEquals("Bearer mpd_secret_tok", pullReq.getHeader("Authorization"))
            val ackReq = server.takeRequest()
            assertEquals("/api/v1/sdk/ack", ackReq.path)
            assertTrue(ackReq.body.readUtf8().contains("msg_a"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webSocketTransportReceivesPushAndSendsImmediateAck() {
        val server = MockWebServer()
        val ackLatch = CountDownLatch(1)
        val msgLatch = CountDownLatch(1)
        val receivedAck = AtomicReference<String>("")
        val receivedMsg = AtomicReference<MyPushMessage?>(null)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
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
            }),
        )
        server.start()
        try {
            val store = DeviceStore(InMemoryKV())
            store.saveRegistration("dev_ws_1", "mpd_ws_tok", 10L, 30)
            val api = PushApiClient(server.url("/").toString())
            val transport = WebSocketTransport(
                apiClient = api,
                store = store,
                tokenProvider = { store.deviceToken() },
                onMessage = { msg ->
                    store.updateLastSeq(msg.seq)
                    receivedMsg.set(msg)
                    msgLatch.countDown()
                },
            )
            transport.start()
            assertTrue("expected push message over WebSocket", msgLatch.await(5, TimeUnit.SECONDS))
            assertTrue("expected immediate ACK frame from SDK", ackLatch.await(5, TimeUnit.SECONDS))

            val msg = receivedMsg.get()!!
            assertEquals("会话已完成", msg.title)
            assertEquals(12L, store.lastSeq())
            val ackFrame = Json { ignoreUnknownKeys = true }.decodeFromString<WSFrame>(receivedAck.get())
            assertEquals("ack", ackFrame.type)
            assertEquals(12L, ackFrame.seq)
            assertEquals("msg_ws_12", ackFrame.msgId)
            transport.close()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deviceStoreDeduplicates24hEventsAndSupportsVivoOemHelper() {
        var fakeNow = 1_000_000L
        val store = DeviceStore(InMemoryKV()) { fakeNow }

        assertTrue(store.markEventSeenIfNew("evt_dup_1"))
        assertFalse(store.markEventSeenIfNew("evt_dup_1"))
        assertTrue(store.markEventSeenIfNew("evt_dup_2"))

        // Advance past 24h window -> evt_dup_1 allowed again
        fakeNow += 25L * 60L * 60L * 1000L
        assertTrue(store.markEventSeenIfNew("evt_dup_1"))

        val vivoTargets = MyPushOemHelper.autoStartCandidates("vivo")
        assertTrue(vivoTargets.any { it.pkg == "com.vivo.permissionmanager" })
        assertTrue(vivoTargets.any { it.pkg == "com.iqoo.secure" })
    }

    @Test
    fun goldenHmacVectorMatchesGoServerByteForByte() {
        val sig = PushApiClient.signRegister(
            clientKey = "mpc_golden_key",
            appId = "app_golden",
            installId = "inst_golden",
            timestampSec = 1797400000L,
        )
        assertEquals("a94c0de22ae4b6b181aee8bc86e782813c9e9a4956fb70af6318c21efa259e77", sig)
    }
}
