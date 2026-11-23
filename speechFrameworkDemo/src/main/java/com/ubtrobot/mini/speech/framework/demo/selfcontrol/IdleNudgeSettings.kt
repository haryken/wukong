package com.ubtrobot.mini.speech.framework.demo.selfcontrol

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * Khơi gợi khi im lặng (Xiaozhi + Direct AI).
 * UI bot-setting: bật/tắt + chỉnh số giây.
 */
object IdleNudgeSettings {
    private const val TAG = "IdleNudgeSettings"
    private const val DEFAULT_SEC = 30
    private const val MIN_SEC = 10
    private const val MAX_SEC = 180

    fun init(context: Context) {
        SelfControlStore.init(context)
    }

    fun isEnabled(): Boolean = SelfControlStore.isIdleNudgeEnabled()

    fun setEnabled(on: Boolean) {
        SelfControlStore.setIdleNudgeEnabled(on)
        Log.i(TAG, "idle_nudge_enabled=$on")
    }

    /** Khoảng im lặng trước khi gửi "hãy khơi gợi". */
    fun intervalMs(): Long = SelfControlStore.getIdleNudgeSec().toLong() * 1000L

    fun intervalSec(): Int = SelfControlStore.getIdleNudgeSec()

    fun setIntervalSec(sec: Int) {
        val s = sec.coerceIn(MIN_SEC, MAX_SEC)
        SelfControlStore.setIdleNudgeSec(s)
        Log.i(TAG, "idle_nudge_sec=$s")
    }

    fun statusJson(): JSONObject =
        JSONObject()
            .put("success", true)
            .put("idle_nudge_enabled", isEnabled())
            .put("idle_nudge_sec", intervalSec())
            .put("min_sec", MIN_SEC)
            .put("max_sec", MAX_SEC)
            .put("default_sec", DEFAULT_SEC)

    fun applyPostJson(body: JSONObject): JSONObject {
        if (body.has("idle_nudge_enabled")) {
            setEnabled(body.optBoolean("idle_nudge_enabled", true))
        }
        if (body.has("idle_nudge_sec")) {
            setIntervalSec(body.optInt("idle_nudge_sec", DEFAULT_SEC))
        }
        return statusJson()
    }
}
