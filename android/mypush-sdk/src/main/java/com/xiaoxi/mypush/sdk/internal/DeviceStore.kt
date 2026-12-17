package com.xiaoxi.mypush.sdk.internal

import android.content.Context
import android.content.SharedPreferences
import com.xiaoxi.mypush.sdk.KeepAliveMode
import com.xiaoxi.mypush.sdk.MyPushConfig
import java.util.UUID

/**
 * Minimal key-value storage interface so [DeviceStore] can be unit-tested on pure JVM without Robolectric.
 */
internal interface KeyValueStore {
    fun getString(key: String, default: String = ""): String
    fun putString(key: String, value: String)
    fun getLong(key: String, default: Long = 0L): Long
    fun putLong(key: String, value: Long)
    fun getInt(key: String, default: Int = 0): Int
    fun putInt(key: String, value: Int)
    fun getBoolean(key: String, default: Boolean = false): Boolean
    fun putBoolean(key: String, value: Boolean)
}

internal class SharedPrefsKeyValueStore(context: Context) : KeyValueStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("mypush_sdk_store_v1", Context.MODE_PRIVATE)

    override fun getString(key: String, default: String): String = prefs.getString(key, default) ?: default
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)
    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)
    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
}

/**
 * Persists SDK registration credentials, monotonic `lastSeq` watermark, config,
 * and a 24-hour LRU deduplication ring for incoming `eventId`s.
 */
internal class DeviceStore(
    private val kv: KeyValueStore,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()

    fun getOrCreateInstallId(): String = synchronized(lock) {
        val existing = kv.getString(KEY_INSTALL_ID)
        if (existing.isNotBlank()) return existing
        val created = "inst_" + UUID.randomUUID().toString().replace("-", "")
        kv.putString(KEY_INSTALL_ID, created)
        created
    }

    fun deviceId(): String = kv.getString(KEY_DEVICE_ID)
    fun deviceToken(): String = kv.getString(KEY_DEVICE_TOKEN)
    fun lastSeq(): Long = kv.getLong(KEY_LAST_SEQ, 0L)
    fun heartbeatSec(): Int = kv.getInt(KEY_HEARTBEAT_SEC, 45).coerceIn(15, 300)
    fun alias(): String = kv.getString(KEY_ALIAS)
    fun setAlias(alias: String) = kv.putString(KEY_ALIAS, alias)

    fun tags(): List<String> = kv.getString(KEY_TAGS)
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    fun setTags(tags: List<String>) = kv.putString(KEY_TAGS, tags.joinToString(","))

    fun isServiceEnabled(): Boolean = kv.getBoolean(KEY_SERVICE_ENABLED, false)
    fun setServiceEnabled(enabled: Boolean) = kv.putBoolean(KEY_SERVICE_ENABLED, enabled)

    fun saveRegistration(deviceId: String, deviceToken: String, serverLastSeq: Long, heartbeatSec: Int) =
        synchronized(lock) {
            kv.putString(KEY_DEVICE_ID, deviceId)
            kv.putString(KEY_DEVICE_TOKEN, deviceToken)
            if (serverLastSeq > lastSeq()) {
                kv.putLong(KEY_LAST_SEQ, serverLastSeq)
            }
            if (heartbeatSec >= 15) {
                kv.putInt(KEY_HEARTBEAT_SEC, heartbeatSec)
            }
        }

    fun clearRegistration() = synchronized(lock) {
        kv.putString(KEY_DEVICE_ID, "")
        kv.putString(KEY_DEVICE_TOKEN, "")
    }

    fun updateLastSeq(seq: Long) = synchronized(lock) {
        if (seq > kv.getLong(KEY_LAST_SEQ, 0L)) {
            kv.putLong(KEY_LAST_SEQ, seq)
        }
    }

    fun saveConfig(cfg: MyPushConfig) = synchronized(lock) {
        val prevApp = kv.getString(KEY_CFG_APP_ID)
        val prevUrl = kv.getString(KEY_CFG_SERVER_URL)
        val newUrl = cfg.normalizedServerUrl()
        if (prevApp.isNotBlank() && (prevApp != cfg.appId || prevUrl != newUrl)) {
            clearRegistration()
            kv.putLong(KEY_LAST_SEQ, 0L)
        }
        kv.putString(KEY_CFG_SERVER_URL, newUrl)
        kv.putString(KEY_CFG_APP_ID, cfg.appId)
        kv.putString(KEY_CFG_CLIENT_KEY, cfg.clientKey)
        kv.putString(KEY_CFG_KEEP_ALIVE, cfg.keepAliveMode.name)
        kv.putBoolean(KEY_CFG_AUTO_BOOT, cfg.autoStartOnBoot)
        kv.putLong(KEY_CFG_WM_MIN, cfg.workManagerFallbackMinutes)
        kv.putString(KEY_CFG_FG_TITLE, cfg.foregroundNotificationTitle)
        kv.putString(KEY_CFG_FG_TEXT, cfg.foregroundNotificationText)
    }

    fun loadConfig(): MyPushConfig? = synchronized(lock) {
        val url = kv.getString(KEY_CFG_SERVER_URL)
        val appId = kv.getString(KEY_CFG_APP_ID)
        val clientKey = kv.getString(KEY_CFG_CLIENT_KEY)
        if (url.isBlank() || appId.isBlank() || clientKey.isBlank()) return null
        val mode = runCatching { KeepAliveMode.valueOf(kv.getString(KEY_CFG_KEEP_ALIVE, KeepAliveMode.REMOTE_MESSAGING_FGS.name)) }
            .getOrDefault(KeepAliveMode.REMOTE_MESSAGING_FGS)
        MyPushConfig(
            serverUrl = url,
            appId = appId,
            clientKey = clientKey,
            keepAliveMode = mode,
            autoStartOnBoot = kv.getBoolean(KEY_CFG_AUTO_BOOT, true),
            workManagerFallbackMinutes = kv.getLong(KEY_CFG_WM_MIN, 15L),
            foregroundNotificationTitle = kv.getString(KEY_CFG_FG_TITLE, "推送服务运行中"),
            foregroundNotificationText = kv.getString(KEY_CFG_FG_TEXT, "保持实时消息连接，确保锁屏及时送达"),
        )
    }

    /**
     * Records [eventId] in a bounded 24-hour dedup ring.
     * Returns `true` if this is a brand-new event (should notify), or `false` if duplicate.
     */
    fun markEventSeenIfNew(eventId: String): Boolean = synchronized(lock) {
        val clean = eventId.trim()
        if (clean.isEmpty()) return true
        val now = nowMs()
        val cutoff = now - DEDUP_WINDOW_MS
        val raw = kv.getString(KEY_DEDUP_RING)
        val entries = LinkedHashMap<String, Long>()
        if (raw.isNotBlank()) {
            for (part in raw.split(';')) {
                val sep = part.lastIndexOf(':')
                if (sep <= 0) continue
                val id = part.substring(0, sep)
                val ts = part.substring(sep + 1).toLongOrNull() ?: continue
                if (ts >= cutoff) {
                    entries[id] = ts
                }
            }
        }
        if (entries.containsKey(clean)) {
            return false
        }
        entries[clean] = now
        while (entries.size > MAX_DEDUP_ENTRIES) {
            val oldest = entries.keys.first()
            entries.remove(oldest)
        }
        val encoded = entries.entries.joinToString(";") { "${it.key}:${it.value}" }
        kv.putString(KEY_DEDUP_RING, encoded)
        true
    }

    companion object {
        private const val DEDUP_WINDOW_MS = 24L * 60L * 60L * 1000L
        private const val MAX_DEDUP_ENTRIES = 200

        private const val KEY_INSTALL_ID = "install_id"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val KEY_LAST_SEQ = "last_seq"
        private const val KEY_HEARTBEAT_SEC = "heartbeat_sec"
        private const val KEY_ALIAS = "alias"
        private const val KEY_TAGS = "tags"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_DEDUP_RING = "dedup_ring"

        private const val KEY_CFG_SERVER_URL = "cfg_server_url"
        private const val KEY_CFG_APP_ID = "cfg_app_id"
        private const val KEY_CFG_CLIENT_KEY = "cfg_client_key"
        private const val KEY_CFG_KEEP_ALIVE = "cfg_keep_alive"
        private const val KEY_CFG_AUTO_BOOT = "cfg_auto_boot"
        private const val KEY_CFG_WM_MIN = "cfg_wm_min"
        private const val KEY_CFG_FG_TITLE = "cfg_fg_title"
        private const val KEY_CFG_FG_TEXT = "cfg_fg_text"
    }
}
