package com.ubtrobot.mini.speech.framework.demo.selfcontrol

import android.content.Context
import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.FaceGreetController
import org.json.JSONArray
import org.json.JSONObject

/**
 * Chào khi thấy người (faceDetect) — mirror WireOS face_greet.
 * UI bot-setting: bật/tắt + khoảng cách phút giữa 2 lần chào.
 */
object FaceGreetSettings {
    private const val TAG = "FaceGreetSettings"
    const val DEFAULT_EVERY_MIN = 5
    private val EVERY_CHOICES = intArrayOf(0, 1, 2, 3, 5, 10, 15, 30, 60, 120)

    fun init(context: Context) {
        SelfControlStore.init(context)
    }

    fun isEnabled(): Boolean = SelfControlStore.isFaceGreetEnabled()

    fun setEnabled(on: Boolean) {
        SelfControlStore.setFaceGreetEnabled(on)
        Log.i(TAG, "face_greet_enabled=$on")
        try {
            FaceGreetController.onSettingsChanged()
        } catch (_: Throwable) {
        }
    }

    /**
     * Khoảng cách tối thiểu giữa 2 lần chào thành công.
     * Prefs unset → 5 phút; 0 → không chờ (vẫn cần người đi khỏi ≥60s rồi quay lại).
     */
    fun everyMin(): Int {
        val raw = SelfControlStore.getFaceGreetEveryMin()
        return if (raw < 0) DEFAULT_EVERY_MIN else raw.coerceIn(0, 120)
    }

    fun setEveryMin(min: Int) {
        val m = min.coerceIn(0, 120)
        SelfControlStore.setFaceGreetEveryMin(m)
        Log.i(TAG, "face_greet_every_min=$m")
        try {
            FaceGreetController.onSettingsChanged()
        } catch (_: Throwable) {
        }
    }

    fun everyMs(): Long = everyMin().toLong() * 60_000L

    fun statusJson(): JSONObject {
        val choices = JSONArray()
        EVERY_CHOICES.forEach { choices.put(it) }
        return JSONObject()
            .put("success", true)
            .put("face_greet_enabled", isEnabled())
            .put("face_greet_every_min", everyMin())
            .put("default_every_min", DEFAULT_EVERY_MIN)
            .put("every_choices", choices)
            .put("sauron_face_api", FaceGreetController.sauronFaceApiAvailable())
    }

    fun applyPostJson(body: JSONObject): JSONObject {
        if (body.has("face_greet_enabled")) {
            setEnabled(body.optBoolean("face_greet_enabled", false))
        }
        if (body.has("face_greet_every_min")) {
            setEveryMin(body.optInt("face_greet_every_min", DEFAULT_EVERY_MIN))
        }
        return statusJson()
    }
}
