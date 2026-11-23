package com.ubtrobot.mini.speech.framework.demo.selfcontrol

import android.content.Context
import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.XiaozhiActivationStore
import com.ubtrobot.mini.speech.framework.demo.XiaozhiDeviceIdentityStore
import com.ubtrobot.mini.speech.framework.demo.XiaozhiDns
import com.ubtrobot.mini.speech.framework.demo.XiaozhiOtaActivationCoordinator
import com.ubtrobot.mini.speech.framework.demo.XiaozhiOtaClient
import info.dourok.voicebot.data.model.DummyDataGenerator
import info.dourok.voicebot.data.model.toJson
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Self-Control :8080 — mã kích hoạt Xiaozhi.
 * WireOS generate_code: 1 lần POST OTA → trả mã 6 số ngay (không chờ /activate).
 */
object SelfControlPairing {
    private const val TAG = "SelfControlPairing"
    private const val OTA_URL = "https://api.tenclass.net/xiaozhi/ota/"

    /** Client OTA ngắn — UI không đứng > ~12s */
    private val fastOtaHttp: OkHttpClient = OkHttpClient.Builder()
        .dns(XiaozhiDns)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /**
     * Nhanh như WireOS: POST OTA một lần với MAC/client đã biết.
     * [deviceIdOverride]/[clientIdOverride] tránh đọc prefs chưa commit.
     */
    fun generateCode(
        context: Context,
        deviceIdOverride: String? = null,
        clientIdOverride: String? = null
    ): JSONObject {
        val ctx = context.applicationContext
        XiaozhiActivationStore.init(ctx)

        val id = XiaozhiDeviceIdentityStore.getOrCreate(ctx)
        val deviceId = SelfControlPresets.normalizeMac(
            deviceIdOverride?.takeIf { it.isNotBlank() } ?: id.deviceId
        )
        val clientId = (clientIdOverride?.trim()?.takeIf { it.isNotEmpty() } ?: id.clientId)

        // Đồng bộ snapshot ngay (commit) trước OTA
        if (deviceId.isNotBlank()) {
            XiaozhiDeviceIdentityStore.updateDeviceIdSnapshot(ctx, deviceId)
        }
        if (clientId.isNotBlank() && clientId != id.clientId) {
            XiaozhiDeviceIdentityStore.setClientId(ctx, clientId)
        }

        val base = JSONObject()
            .put("success", true)
            .put("status", "success")
            .put("device_id", deviceId)
            .put("client_id", clientId)

        return try {
            val client = XiaozhiOtaClient(ctx, deviceId, clientId, fastOtaHttp)
            val info = DummyDataGenerator.generate(deviceId, clientId).toJson().toString()
            if (!client.checkVersionBlocking(OTA_URL, info)) {
                return base.put("success", false)
                    .put("status", "error")
                    .put("error", "Không gọi được server Xiaozhi (timeout/Wi‑Fi) — thử lại")
            }
            val act = client.otaResult?.activation
            if (act == null || act.code.isEmpty()) {
                XiaozhiActivationStore.markActivated()
                return base.put("paired", true).put("code", "")
            }
            XiaozhiActivationStore.clearActivated()
            try {
                XiaozhiOtaActivationCoordinator.bindClient(client)
                XiaozhiOtaActivationCoordinator.startPollIfNeeded("web generate_code")
            } catch (e: Exception) {
                Log.w(TAG, "poll bind: ${e.message}")
            }
            Log.i(TAG, "generateCode Device-Id=$deviceId code=${act.code}")
            base.put("paired", false)
                .put("code", act.code)
                .put("message", act.message ?: "")
        } catch (e: Exception) {
            Log.w(TAG, "generateCode: ${e.message}", e)
            base.put("success", false)
                .put("status", "error")
                .put("error", e.message ?: "fail")
        }
    }

    fun check(context: Context): JSONObject {
        // Dùng cùng đường nhanh — không activateBlocking
        return generateCode(context)
    }
}
