package com.ubtrobot.mini.speech.framework.demo.selfcontrol

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Khơi gợi khi im lặng (Xiaozhi + Direct AI: Gemini, OpenAI, Grok, Pipeline).
 * UI bot-setting (:8080, process :speech): bật/tắt + chỉnh số giây.
 *
 * Lưu/đọc trực tiếp file JSON trong filesDir (atomic rename) để 2 process (:speech và
 * process chính) luôn thấy thay đổi ngay lập tức — không phụ thuộc SharedPreferences
 * MODE_MULTI_PROCESS vốn dễ bị cache trên Android 7.
 */
object IdleNudgeSettings {
    private const val TAG = "IdleNudgeSettings"
    private const val DEFAULT_SEC = 30
    private const val MIN_SEC = 10
    private const val MAX_SEC = 180
    private const val FILE_NAME = "idle_nudge_settings.json"

    @Volatile private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
        SelfControlStore.init(context)
    }

    private fun settingsFile(): File? = appCtx?.let { File(it.filesDir, FILE_NAME) }

    private fun readFileJson(): JSONObject? {
        val f = settingsFile() ?: return null
        if (!f.exists()) return null
        return try {
            JSONObject(f.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "readFileJson: ${e.message}")
            null
        }
    }

    private fun writeFileJson(enabled: Boolean, sec: Int) {
        val f = settingsFile() ?: return
        try {
            val payload = JSONObject()
                .put("idle_nudge_enabled", enabled)
                .put("idle_nudge_sec", sec.coerceIn(MIN_SEC, MAX_SEC))
                .toString()
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "writeFileJson: ${e.message}")
        }
    }

    fun isEnabled(): Boolean {
        val j = readFileJson()
        if (j != null && j.has("idle_nudge_enabled")) {
            return j.optBoolean("idle_nudge_enabled", true)
        }
        return SelfControlStore.isIdleNudgeEnabled()
    }

    fun setEnabled(on: Boolean) {
        val sec = intervalSec()
        SelfControlStore.setIdleNudgeEnabled(on)
        writeFileJson(on, sec)
        Log.i(TAG, "idle_nudge_enabled=$on")
    }

    /** Khoảng im lặng trước khi gửi "hãy khơi gợi". */
    fun intervalMs(): Long = intervalSec().toLong() * 1000L

    fun intervalSec(): Int {
        val j = readFileJson()
        if (j != null && j.has("idle_nudge_sec")) {
            return j.optInt("idle_nudge_sec", DEFAULT_SEC).coerceIn(MIN_SEC, MAX_SEC)
        }
        return SelfControlStore.getIdleNudgeSec().coerceIn(MIN_SEC, MAX_SEC)
    }

    fun setIntervalSec(sec: Int) {
        val s = sec.coerceIn(MIN_SEC, MAX_SEC)
        val en = isEnabled()
        SelfControlStore.setIdleNudgeSec(s)
        writeFileJson(en, s)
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
        val nextEn = if (body.has("idle_nudge_enabled")) {
            body.optBoolean("idle_nudge_enabled", true)
        } else {
            isEnabled()
        }
        val nextSec = if (body.has("idle_nudge_sec")) {
            body.optInt("idle_nudge_sec", DEFAULT_SEC).coerceIn(MIN_SEC, MAX_SEC)
        } else {
            intervalSec()
        }
        SelfControlStore.setIdleNudgeEnabled(nextEn)
        SelfControlStore.setIdleNudgeSec(nextSec)
        writeFileJson(nextEn, nextSec)
        Log.i(TAG, "applyPostJson: idle_nudge_enabled=$nextEn idle_nudge_sec=$nextSec")
        return statusJson()
    }
}
