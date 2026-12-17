package com.xiaoxi.mypush.sample

import android.app.Application
import android.content.Context
import com.xiaoxi.mypush.sdk.ConnectionState
import com.xiaoxi.mypush.sdk.KeepAliveMode
import com.xiaoxi.mypush.sdk.MyPush
import com.xiaoxi.mypush.sdk.MyPushConfig
import com.xiaoxi.mypush.sdk.MyPushListener
import com.xiaoxi.mypush.sdk.MyPushMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SampleUiState(
    val serverUrl: String = "http://192.168.1.10:8430",
    val appId: String = "",
    val clientKey: String = "",
    val alias: String = "admin",
    val tagsText: String = "vivo,prod",
    val suppressInForeground: Boolean = false,
    val running: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val deviceId: String = "",
    val clickedBanner: MyPushMessage? = null,
    val messages: List<MyPushMessage> = emptyList(),
    val statusNote: String = "",
)

object SampleBus {
    private val _state = MutableStateFlow(SampleUiState())
    val state: StateFlow<SampleUiState> = _state.asStateFlow()

    @Volatile
    var isAppInForeground: Boolean = false

    fun update(block: (SampleUiState) -> SampleUiState) {
        _state.update(block)
    }

    val listener: MyPushListener = object : MyPushListener {
        override fun onRegistered(deviceId: String) {
            _state.update { it.copy(deviceId = deviceId, statusNote = "设备已注册：$deviceId") }
        }

        override fun onConnectionStateChanged(state: ConnectionState) {
            _state.update { it.copy(connectionState = state) }
        }

        override fun onMessageReceived(message: MyPushMessage): Boolean {
            val shouldSuppress = isAppInForeground && _state.value.suppressInForeground
            _state.update { cur ->
                val deduped = (listOf(message) + cur.messages.filterNot { it.msgId == message.msgId && it.msgId.isNotBlank() }).take(50)
                cur.copy(
                    messages = deduped,
                    statusNote = if (shouldSuppress) "前台已静默拦截：${message.title}" else "收到新推送：${message.title}",
                )
            }
            return shouldSuppress
        }

        override fun onNotificationClicked(message: MyPushMessage) {
            _state.update { it.copy(clickedBanner = message, statusNote = "已通过通知拉起：${message.deepLink.ifBlank { message.title }}") }
        }
    }

    fun restoreOnColdStart(context: Context) {
        val prefs = context.getSharedPreferences("mypush_sample_cfg", Context.MODE_PRIVATE)
        val serverUrl = prefs.getString("server_url", "")?.trim().orEmpty()
        val appId = prefs.getString("app_id", "")?.trim().orEmpty()
        val clientKey = prefs.getString("client_key", "")?.trim().orEmpty()
        MyPush.setListener(listener)
        if (serverUrl.isNotBlank() && appId.isNotBlank() && clientKey.isNotBlank()) {
            runCatching {
                val cfg = MyPushConfig(
                    serverUrl = serverUrl,
                    appId = appId,
                    clientKey = clientKey,
                    keepAliveMode = KeepAliveMode.REMOTE_MESSAGING_FGS,
                    autoStartOnBoot = true,
                    workManagerFallbackMinutes = 15L,
                    deepLinkActivityClass = MainActivity::class.java,
                )
                MyPush.init(context, cfg, listener)
            }.getOrElse { }
        }
        loadSaved(context)
    }

    fun loadSaved(context: Context) {
        val prefs = context.getSharedPreferences("mypush_sample_cfg", Context.MODE_PRIVATE)
        _state.update {
            it.copy(
                serverUrl = prefs.getString("server_url", it.serverUrl) ?: it.serverUrl,
                appId = prefs.getString("app_id", "") ?: "",
                clientKey = prefs.getString("client_key", "") ?: "",
                alias = prefs.getString("alias", "admin") ?: "admin",
                tagsText = prefs.getString("tags", "vivo,prod") ?: "vivo,prod",
                suppressInForeground = prefs.getBoolean("suppress_fg", false),
                deviceId = MyPush.currentDeviceId().orEmpty(),
                running = MyPush.isStarted(),
                connectionState = MyPush.connectionState(),
            )
        }
    }

    fun saveAndStart(context: Context): String? {
        val cur = _state.value
        val prefs = context.getSharedPreferences("mypush_sample_cfg", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("server_url", cur.serverUrl.trim())
            .putString("app_id", cur.appId.trim())
            .putString("client_key", cur.clientKey.trim())
            .putString("alias", cur.alias.trim())
            .putString("tags", cur.tagsText.trim())
            .putBoolean("suppress_fg", cur.suppressInForeground)
            .apply()

        return runCatching {
            val cfg = MyPushConfig(
                serverUrl = cur.serverUrl.trim(),
                appId = cur.appId.trim(),
                clientKey = cur.clientKey.trim(),
                keepAliveMode = KeepAliveMode.REMOTE_MESSAGING_FGS,
                autoStartOnBoot = true,
                workManagerFallbackMinutes = 15L,
                deepLinkActivityClass = MainActivity::class.java,
            )
            MyPush.init(context, cfg, listener)
            if (cur.alias.isNotBlank()) {
                MyPush.bindAlias(cur.alias.trim())
            }
            val tags = cur.tagsText.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (tags.isNotEmpty()) {
                MyPush.setTags(tags)
            }
            MyPush.start()
            _state.update {
                it.copy(
                    running = true,
                    deviceId = MyPush.currentDeviceId().orEmpty(),
                    statusNote = "已启动 remoteMessaging 长连与 WorkManager 补拉",
                )
            }
            null
        }.getOrElse { err ->
            val msg = err.message ?: "配置无效"
            _state.update { it.copy(statusNote = "启动失败：$msg") }
            msg
        }
    }
}

class MyPushSampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SampleBus.restoreOnColdStart(this)
    }
}
