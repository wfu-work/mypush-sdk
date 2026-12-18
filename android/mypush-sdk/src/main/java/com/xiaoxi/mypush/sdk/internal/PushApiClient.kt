package com.xiaoxi.mypush.sdk.internal

import com.xiaoxi.mypush.sdk.APIErrorResponse
import com.xiaoxi.mypush.sdk.BuildConfig
import com.xiaoxi.mypush.sdk.SDKAckRequest
import com.xiaoxi.mypush.sdk.SDKPullResponse
import com.xiaoxi.mypush.sdk.SDKRegisterRequest
import com.xiaoxi.mypush.sdk.SDKRegisterResponse
import com.xiaoxi.mypush.sdk.SDKUpdateDeviceRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class PushApiException(
    val statusCode: Int,
    val errorCode: String = "",
    val apiMessage: String = "",
    val rawBody: String = "",
) : IOException(
    buildString {
        append("HTTP ").append(statusCode)
        if (errorCode.isNotBlank()) append(" [").append(errorCode).append(']')
        val detail = apiMessage.ifBlank { rawBody }
        if (detail.isNotBlank()) append(": ").append(detail)
    },
) {
    val isUnauthorized: Boolean
        get() = statusCode == 401

    val isDeviceRevoked: Boolean
        get() = statusCode == 403 && errorCode.equals("device_revoked", ignoreCase = true)

    val isForbidden: Boolean
        get() = statusCode == 403
}

internal class PushApiClient(
    baseUrl: String,
    internal val httpClient: OkHttpClient = defaultOkHttpClient(),
) {
    private val normalizedBase = baseUrl.trim().trimEnd('/')

    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    suspend fun register(
        appId: String,
        clientKey: String,
        installId: String,
        alias: String = "",
        tags: List<String> = emptyList(),
        manufacturer: String = "",
        model: String = "",
        osVersion: String = "",
        sdkVersion: String = BuildConfig.SDK_VERSION,
        batteryUnrestricted: Boolean = false,
        lockscreenPublic: Boolean = true,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
    ): SDKRegisterResponse = withContext(Dispatchers.IO) {
        val cleanAppId = appId.trim()
        val cleanClientKey = clientKey.trim()
        val cleanInstallId = installId.trim()
        val signature = signRegister(cleanClientKey, cleanAppId, cleanInstallId, timestampSec)
        val bodyObj = SDKRegisterRequest(
            appId = cleanAppId,
            clientKey = cleanClientKey,
            installId = cleanInstallId,
            timestamp = timestampSec,
            signature = signature,
            alias = alias,
            tags = tags,
            platform = "android",
            manufacturer = manufacturer,
            model = model,
            osVersion = osVersion,
            sdkVersion = sdkVersion,
            batteryUnrestricted = batteryUnrestricted,
            lockscreenPublic = lockscreenPublic,
        )
        val payload = json.encodeToString(bodyObj)
        val req = Request.Builder()
            .url("$normalizedBase/api/v1/sdk/register")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        executeJson(req)
    }

    suspend fun updateDevice(deviceToken: String, req: SDKUpdateDeviceRequest) = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(req)
        val httpReq = Request.Builder()
            .url("$normalizedBase/api/v1/sdk/device")
            .header("Authorization", "Bearer $deviceToken")
            .patch(payload.toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(httpReq).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) {
                throw parseApiError(resp.code, raw, json)
            }
        }
    }

    suspend fun pull(deviceToken: String, sinceSeq: Long, limit: Int = 50): SDKPullResponse =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("$normalizedBase/api/v1/sdk/pull?since_seq=$sinceSeq&limit=$limit")
                .header("Authorization", "Bearer $deviceToken")
                .get()
                .build()
            executeJson(req)
        }

    suspend fun ack(deviceToken: String, msgIds: List<String>) = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(SDKAckRequest(msgIds = msgIds))
        val req = Request.Builder()
            .url("$normalizedBase/api/v1/sdk/ack")
            .header("Authorization", "Bearer $deviceToken")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) {
                throw parseApiError(resp.code, raw, json)
            }
        }
    }

    fun buildWebSocketRequest(deviceToken: String, sinceSeq: Long): Request {
        val wsBase = when {
            normalizedBase.startsWith("https://") -> "wss://" + normalizedBase.removePrefix("https://")
            normalizedBase.startsWith("http://") -> "ws://" + normalizedBase.removePrefix("http://")
            else -> normalizedBase
        }
        return Request.Builder()
            .url("$wsBase/api/v1/sdk/connect?since_seq=$sinceSeq")
            .header("Authorization", "Bearer $deviceToken")
            .build()
    }

    private inline fun <reified T> executeJson(req: Request): T {
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) {
                throw parseApiError(resp.code, raw, json)
            }
            return json.decodeFromString(raw)
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val ERROR_JSON = Json { ignoreUnknownKeys = true }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS) // Required for persistent WebSocket
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        internal fun parseApiError(
            statusCode: Int,
            rawBody: String,
            codec: Json = ERROR_JSON,
        ): PushApiException {
            val parsed = runCatching { codec.decodeFromString<APIErrorResponse>(rawBody) }.getOrNull()
            return PushApiException(
                statusCode = statusCode,
                errorCode = parsed?.code.orEmpty(),
                apiMessage = parsed?.message.orEmpty(),
                rawBody = rawBody,
            )
        }

        /**
         * Matches server `auth.SignSDKRegister` + `handlers_sdk.go` trimming:
         * `HMAC-SHA256(clientKey.trim(), "${appId.trim()}\n${installId.trim()}\n$timestampSec")` encoded as lowercase hex.
         */
        fun signRegister(clientKey: String, appId: String, installId: String, timestampSec: Long): String {
            val cleanKey = clientKey.trim()
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(cleanKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val message = "${appId.trim()}\n${installId.trim()}\n$timestampSec"
            val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format("%02x", b.toInt() and 0xff))
            }
            return sb.toString()
        }
    }
}
