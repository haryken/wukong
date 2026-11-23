package com.ubtrobot.mini.speech.framework.demo.selfcontrol

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ngôn ngữ âm thanh hệ thống (câu chào / tạm biệt TTS).
 *
 * Không chỉnh volume / mute STREAM_* — trước đó ensureAudioUnmuted ép to volume
 * khi đánh thức → mất mức âm lượng user đã chỉnh.
 */
object SystemSoundSettings {
    private const val TAG = "SystemSoundSettings"
    private val ALLOWED = setOf("zh", "en", "vi")

    private const val BOOT_OVERLAY_MAX_UPTIME_MS = 90_000L
    private const val BOOT_GREET_DELAY_MS = 5_000L

    private val PHRASE_BOOT = mapOf(
        "vi" to "Xin chào, mình đã sẵn sàng.",
        "en" to "Hello, I am ready.",
        "zh" to ""
    )
    private val PHRASE_SHUTDOWN = mapOf(
        "vi" to "Tạm biệt, mình tắt nguồn đây.",
        "en" to "Goodbye, shutting down now.",
        "zh" to ""
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var shuttingDown = false
    @Volatile private var bootSpoken = false

    fun init(context: Context) {
        appContext = context.applicationContext
        SelfControlStore.init(context)
    }

    fun isShuttingDown(): Boolean = shuttingDown

    fun getLang(): String {
        val raw = SelfControlStore.getSystemSoundLang()
        return if (raw in ALLOWED) raw else "zh"
    }

    fun setLang(lang: String) {
        val l = lang.trim().lowercase().let { if (it in ALLOWED) it else "zh" }
        SelfControlStore.setSystemSoundLang(l)
        Log.i(TAG, "system_sound_lang=$l")
    }

    fun statusJson(): JSONObject {
        val opts = JSONArray().put("vi").put("en").put("zh")
        return JSONObject()
            .put("success", true)
            .put("system_sound_lang", getLang())
            .put("options", opts)
            .put(
                "hint",
                "vi/en: câu chào/tạm biệt bằng TTS. Không đụng volume hệ thống."
            )
    }

    fun applyPostJson(body: JSONObject): JSONObject {
        if (body.has("system_sound_lang")) {
            setLang(body.optString("system_sound_lang", "zh"))
        }
        return statusJson()
    }

    /** API cũ — no-op (không mute / không đổi volume). */
    @Suppress("UNUSED_PARAMETER")
    fun muteBootChineseAsap(context: Context) {
        init(context)
    }

    /** API cũ — no-op. Giữ để HTTP/UI cũ không crash. */
    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    fun ensureAudioUnmuted(reason: String) {
        // Cố ý trống: không setStreamMute / setStreamVolume.
    }

    fun onAppBootReady() {
        if (shuttingDown || bootSpoken) return
        val up = SystemClock.elapsedRealtime()
        if (up > BOOT_OVERLAY_MAX_UPTIME_MS) return
        val lang = getLang()
        if (lang == "zh") return
        val text = PHRASE_BOOT[lang].orEmpty()
        if (text.isEmpty()) return
        bootSpoken = true
        Thread({
            try {
                Thread.sleep(BOOT_GREET_DELAY_MS)
                if (shuttingDown) return@Thread
                SelfControlGameSpeak.clearPending()
                val ok = SelfControlGameSpeak.speakBlocking(text, googleLang(lang), 18_000L)
                Log.i(TAG, "boot greet [$lang] ok=$ok: $text")
            } catch (e: Exception) {
                Log.w(TAG, "boot greet: ${e.message}")
            }
        }, "SysSoundBoot").start()
    }

    fun prepareShutdownOverlay(): Long {
        shuttingDown = true
        val lang = getLang()
        Log.i(TAG, "prepareShutdownOverlay lang=$lang")
        try {
            SelfControlGameSpeak.clearPending()
        } catch (_: Throwable) {
        }
        try {
            com.ubtrobot.mini.speech.framework.demo.MiniRobotActionInvoker.endTryoutSfxMuteNow()
        } catch (_: Throwable) {
        }
        if (lang == "zh") return 0L
        val text = PHRASE_SHUTDOWN[lang].orEmpty()
        if (text.isEmpty()) return 0L
        val ok = try {
            SelfControlGameSpeak.speakBlocking(text, googleLang(lang), 18_000L)
        } catch (e: Exception) {
            Log.w(TAG, "shutdown TTS: ${e.message}")
            false
        }
        Log.i(TAG, "shutdown overlay [$lang] ok=$ok: $text")
        return 400L
    }

    fun onSystemShutdownBroadcast() {
        if (shuttingDown) return
        shuttingDown = true
        val lang = getLang()
        Log.i(TAG, "onSystemShutdownBroadcast lang=$lang")
        if (lang == "zh") return
        val text = PHRASE_SHUTDOWN[lang].orEmpty()
        if (text.isEmpty()) return
        try {
            SelfControlGameSpeak.clearPending()
            com.ubtrobot.mini.speech.framework.demo.MiniRobotActionInvoker.endTryoutSfxMuteNow()
        } catch (_: Throwable) {
        }
        try {
            SelfControlGameSpeak.speakBlocking(text, googleLang(lang), 12_000L)
        } catch (e: Exception) {
            Log.w(TAG, "shutdown broadcast TTS: ${e.message}")
        }
    }

    private fun googleLang(lang: String): String = when (lang) {
        "en" -> "en"
        "vi" -> "vi"
        else -> "zh-CN"
    }
}
