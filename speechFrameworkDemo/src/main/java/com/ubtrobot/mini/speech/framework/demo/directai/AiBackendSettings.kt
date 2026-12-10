package com.ubtrobot.mini.speech.framework.demo.directai

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Prefs AI giao tiếp — mirror openai.json + backend của WireOS.
 */
object AiBackendSettings {
    private const val TAG = "AiBackendSettings"
    const val ACTION_CHANGED = "com.ubtrobot.mini.speech.AI_BACKEND_CHANGED"
    private const val PREFS = "ai_backend"
    private const val KEY_BACKEND = "backend"
    private const val KEY_CFG = "openai_json"

    @Volatile private var prefs: SharedPreferences? = null
    private val lock = Any()

    fun init(ctx: Context) {
        if (prefs != null) return
        synchronized(lock) {
            if (prefs == null) {
                prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            }
        }
    }

    /** Process khác (:8080) vừa ghi file prefs — buộc đọc lại từ đĩa. */
    @Suppress("DEPRECATION")
    fun reloadFromDisk(ctx: Context) {
        synchronized(lock) {
            prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS)
        }
        Log.i(TAG, "reloadFromDisk backend=${backend().id} has_key=${hasRequiredKey()}")
    }

    private fun p(): SharedPreferences? = prefs

    fun backend(): AiBackend {
        val b = AiBackend.fromId(p()?.getString(KEY_BACKEND, AiBackend.XIAOZHI.id))
        // Migrate prefs cũ "off" → xiaozhi (một lần).
        @Suppress("DEPRECATION")
        if (p()?.getString(KEY_BACKEND, null) == AiBackend.OFF.id) {
            setBackend(AiBackend.XIAOZHI)
            return AiBackend.XIAOZHI
        }
        return b
    }

    fun setBackend(b: AiBackend) {
        @Suppress("DEPRECATION")
        val target = if (b == AiBackend.OFF) AiBackend.XIAOZHI else b
        val sp = p()
        if (sp == null) {
            Log.e(TAG, "setBackend($target) bỏ qua — prefs chưa init")
            return
        }
        // commit — applyAiBackend đọc ngay sau Save
        val ok = sp.edit().putString(KEY_BACKEND, target.id).commit()
        val read = sp.getString(KEY_BACKEND, null)
        Log.i(TAG, "setBackend → ${target.id} commit=$ok readBack=$read")
    }

    /** Báo process :speech — prefs MODE_PRIVATE không xuyên process. */
    fun notifySpeechProcess(ctx: Context?) {
        val c = ctx ?: return
        try {
            c.sendBroadcast(Intent(ACTION_CHANGED).setPackage(c.packageName))
            Log.i(TAG, "notifySpeechProcess ${backend().id}")
        } catch (e: Exception) {
            Log.w(TAG, "notifySpeechProcess: ${e.message}")
        }
    }

    fun config(): DirectAiConfig {
        val raw = p()?.getString(KEY_CFG, null)
        return DirectAiConfig.parse(raw)
    }

    fun saveConfig(cfg: DirectAiConfig) {
        p()?.edit()?.putString(KEY_CFG, cfg.toJson().toString())?.commit()
    }

    fun applyPatch(body: JSONObject): JSONObject {
        val bRaw = body.optString("backend", "").trim()
        if (bRaw.isNotEmpty()) {
            val target = AiBackend.fromId(bRaw)
            setBackend(target)
            // Đảm bảo đã ghi đúng — tránh UI/session kẹt Gemini sau khi chọn OpenAI.
            if (backend() != target) {
                Log.e(TAG, "applyPatch backend lệch: want=${target.id} got=${backend().id} — ghi lại")
                setBackend(target)
            }
        } else {
            Log.w(TAG, "applyPatch không có field backend — giữ ${backend().id}")
        }
        val cfg = config()
        val beforeOa = cfg.apiKey.takeLast(4)
        val beforeGm = cfg.geminiApiKey.takeLast(4)
        val beforeXai = cfg.xaiApiKey.takeLast(4)
        val beforeGroq = cfg.groqApiKey.takeLast(4)
        cfg.applyPatch(body)
        // Model Live cũ hay 404 — nâng lên bản hiện tại khi còn lưu tên cũ.
        val oldLive = cfg.geminiLiveModel
        if (oldLive.contains("preview-native-audio-dialog") ||
            oldLive == "gemini-2.5-flash-preview-native-audio-dialog"
        ) {
            cfg.geminiLiveModel = "gemini-2.5-flash-native-audio-preview-12-2025"
        }
        saveConfig(cfg)
        val keyTouched = buildList {
            if (body.optString("api_key").isNotBlank())
                add("openai …${cfg.apiKey.takeLast(4)} (was …$beforeOa)")
            if (body.optString("gemini_api_key").isNotBlank())
                add("gemini …${cfg.geminiApiKey.takeLast(4)} (was …$beforeGm)")
            if (body.optString("xai_api_key").isNotBlank())
                add("xai …${cfg.xaiApiKey.takeLast(4)} (was …$beforeXai)")
            if (body.optString("groq_api_key").isNotBlank())
                add("groq …${cfg.groqApiKey.takeLast(4)} (was …$beforeGroq)")
        }.joinToString(", ").ifBlank { "none (giữ key cũ)" }
        val out = statusJson()
        out.put("key_update", keyTouched)
        Log.i(
            TAG,
            "applyPatch done backend=${out.optString("backend")} has_key=${out.optBoolean("has_key")} key_update=$keyTouched"
        )
        return out
    }

    fun statusJson(): JSONObject {
        val cfg = config()
        val b = backend()
        val okKey = hasRequiredKey(b)
        val backends = JSONArray()
        for (x in AiBackend.values()) {
            @Suppress("DEPRECATION")
            if (x == AiBackend.OFF) continue
            backends.put(JSONObject().put("id", x.id).put("label", x.label))
        }
        val hint = when {
            !okKey && AiBackend.isDirect(b) ->
                "Thiếu API key — robot đang Off, không giao tiếp được. Nhập key rồi Lưu / Áp dụng lại."
            AiBackend.isDirect(b) ->
                "Đã sẵn sàng — robot gửi “xin chào” khi Áp dụng."
            else -> ""
        }
        val session = try {
            com.ubtrobot.mini.speech.framework.demo.DemoSpeech.liveVoiceSessionLabel()
        } catch (_: Exception) {
            ""
        }
        return JSONObject()
            .put("success", true)
            .put("backend", b.id)
            .put("label", b.label)
            .put("session", session)
            .put("has_key", okKey)
            .put("hint", hint)
            .put("backends", backends)
            .put("config", cfg.toPublicJson())
    }

    fun hasRequiredKey(b: AiBackend = backend()): Boolean {
        val c = config()
        return when (b) {
            AiBackend.XIAOZHI, AiBackend.OFF -> true
            AiBackend.OPENAI -> c.apiKey.isNotBlank()
            AiBackend.GROK -> c.xaiApiKey.isNotBlank()
            AiBackend.GEMINI -> c.geminiApiKey.isNotBlank()
            AiBackend.PIPELINE -> c.pipelineHasKey()
        }
    }
}

data class DirectAiConfig(
    var apiKey: String = "",
    var mode: String = "realtime",
    var baseUrl: String = "https://api.openai.com/v1",
    var realtimeModel: String = "gpt-realtime-mini",
    var sttModel: String = "gpt-4o-mini-transcribe",
    var sttBaseUrl: String = "",
    var sttApiKey: String = "",
    var llmModel: String = "gpt-4o-mini",
    var llmBaseUrl: String = "",
    var llmApiKey: String = "",
    var ttsModel: String = "gpt-4o-mini-tts",
    var ttsEngine: String = "openai",
    var edgeVoice: String = "vi-VN-HoaiMyNeural",
    var geminiApiKey: String = "",
    var groqApiKey: String = "",
    var geminiTtsModel: String = "gemini-2.5-flash-preview-tts",
    var geminiVoice: String = "Kore",
    // Model Live hiện tại (Developer API). Tên cũ *-preview-native-audio-dialog hay bị 404.
    var geminiLiveModel: String = "gemini-2.5-flash-native-audio-preview-12-2025",
    var geminiLiveVoice: String = "Kore",
    var xaiApiKey: String = "",
    var grokModel: String = "grok-voice-latest",
    var grokVoice: String = "eve",
    var voice: String = "coral",
    var language: String = "vi",
    var instructions: String = "",
    var memoryTurns: Int = 10
) {
    fun pipelineHasKey(): Boolean {
        if (apiKey.isNotBlank() || groqApiKey.isNotBlank() || geminiApiKey.isNotBlank()) return true
        if (sttApiKey.isNotBlank() || llmApiKey.isNotBlank()) return true
        return false
    }

    fun sttBase(): String = sttBaseUrl.ifBlank { baseUrl }.trimEnd('/')
    fun llmBase(): String = llmBaseUrl.ifBlank { baseUrl }.trimEnd('/')

    fun sttKey(): String = stageKey(sttBase(), sttApiKey, llmBase(), llmApiKey)
    fun llmKey(): String = stageKey(llmBase(), llmApiKey, sttBase(), sttApiKey)

    private fun stageKey(base: String, own: String, otherBase: String, otherOwn: String): String {
        val host = hostOf(base)
        when {
            base.isBlank() || host == hostOf(this.baseUrl) -> if (own.isNotBlank()) return own else return apiKey
            host.contains("groq") -> return groqApiKey.ifBlank { own.ifBlank { apiKey } }
            host.contains("generativelanguage") || host.contains("googleapis") ->
                return geminiApiKey.ifBlank { own.ifBlank { apiKey } }
            own.isNotBlank() -> return own
            otherBase.isNotBlank() && hostOf(otherBase) == host -> return otherOwn
        }
        return own.ifBlank { apiKey }
    }

    fun sttLanguage(): String? {
        val l = language.trim().lowercase()
        return when {
            l.isEmpty() || l == "auto" -> null
            else -> l.take(2)
        }
    }

    fun instructionsOrDefault(): String {
        val custom = instructions.trim()
        if (custom.isNotEmpty()) return custom
        val lang = when (language.lowercase()) {
            "en" -> "English"
            "zh" -> "Chinese"
            else -> "Vietnamese"
        }
        return "You are a friendly robot assistant. Reply briefly in $lang. " +
            "Keep answers short for spoken conversation."
    }

    fun applyPatch(body: JSONObject) {
        fun opt(key: String): String? {
            if (!body.has(key) || body.isNull(key)) return null
            return body.optString(key, null)?.trim()
        }
        opt("api_key")?.let { if (it.isNotEmpty()) apiKey = it }
        opt("mode")?.let { if (it.isNotEmpty()) mode = it }
        opt("base_url")?.let { if (it.isNotEmpty()) baseUrl = it.trimEnd('/') }
        opt("realtime_model")?.let { if (it.isNotEmpty()) realtimeModel = it }
        opt("stt_model")?.let { if (it.isNotEmpty()) sttModel = it }
        opt("stt_base_url")?.let { sttBaseUrl = it.trimEnd('/') }
        opt("stt_api_key")?.let { if (it.isNotEmpty()) sttApiKey = it }
        opt("llm_model")?.let { if (it.isNotEmpty()) llmModel = it }
        opt("llm_base_url")?.let { llmBaseUrl = it.trimEnd('/') }
        opt("llm_api_key")?.let { if (it.isNotEmpty()) llmApiKey = it }
        opt("tts_model")?.let { if (it.isNotEmpty()) ttsModel = it }
        opt("tts_engine")?.let { if (it.isNotEmpty()) ttsEngine = it }
        opt("edge_voice")?.let { if (it.isNotEmpty()) edgeVoice = it }
        opt("gemini_api_key")?.let { if (it.isNotEmpty()) geminiApiKey = it }
        opt("groq_api_key")?.let { if (it.isNotEmpty()) groqApiKey = it }
        opt("gemini_tts_model")?.let { if (it.isNotEmpty()) geminiTtsModel = it }
        opt("gemini_voice")?.let { if (it.isNotEmpty()) geminiVoice = it }
        opt("gemini_live_model")?.let { if (it.isNotEmpty()) geminiLiveModel = it }
        opt("gemini_live_voice")?.let { if (it.isNotEmpty()) geminiLiveVoice = it }
        opt("xai_api_key")?.let { if (it.isNotEmpty()) xaiApiKey = it }
        opt("grok_model")?.let { if (it.isNotEmpty()) grokModel = it }
        opt("grok_voice")?.let { if (it.isNotEmpty()) grokVoice = it }
        opt("voice")?.let { if (it.isNotEmpty()) voice = it }
        opt("language")?.let { if (it.isNotEmpty()) language = it }
        opt("instructions")?.let { instructions = it }
        if (body.has("memory_turns")) memoryTurns = body.optInt("memory_turns", memoryTurns).coerceAtLeast(0)
        // clear keys if explicitly empty string with clear_* flags
        if (body.optBoolean("clear_api_key")) apiKey = ""
        if (body.optBoolean("clear_gemini_api_key")) geminiApiKey = ""
        if (body.optBoolean("clear_xai_api_key")) xaiApiKey = ""
        if (body.optBoolean("clear_groq_api_key")) groqApiKey = ""
    }

    fun toJson(): JSONObject = JSONObject()
        .put("api_key", apiKey)
        .put("mode", mode)
        .put("base_url", baseUrl)
        .put("realtime_model", realtimeModel)
        .put("stt_model", sttModel)
        .put("stt_base_url", sttBaseUrl)
        .put("stt_api_key", sttApiKey)
        .put("llm_model", llmModel)
        .put("llm_base_url", llmBaseUrl)
        .put("llm_api_key", llmApiKey)
        .put("tts_model", ttsModel)
        .put("tts_engine", ttsEngine)
        .put("edge_voice", edgeVoice)
        .put("gemini_api_key", geminiApiKey)
        .put("groq_api_key", groqApiKey)
        .put("gemini_tts_model", geminiTtsModel)
        .put("gemini_voice", geminiVoice)
        .put("gemini_live_model", geminiLiveModel)
        .put("gemini_live_voice", geminiLiveVoice)
        .put("xai_api_key", xaiApiKey)
        .put("grok_model", grokModel)
        .put("grok_voice", grokVoice)
        .put("voice", voice)
        .put("language", language)
        .put("instructions", instructions)
        .put("memory_turns", memoryTurns)

    fun toPublicJson(): JSONObject {
        fun mask(k: String) = if (k.isBlank()) "" else "••••" + k.takeLast(4)
        return toJson()
            .put("api_key", mask(apiKey))
            .put("api_key_set", apiKey.isNotBlank())
            .put("stt_api_key", mask(sttApiKey))
            .put("stt_api_key_set", sttApiKey.isNotBlank())
            .put("llm_api_key", mask(llmApiKey))
            .put("llm_api_key_set", llmApiKey.isNotBlank())
            .put("gemini_api_key", mask(geminiApiKey))
            .put("gemini_api_key_set", geminiApiKey.isNotBlank())
            .put("groq_api_key", mask(groqApiKey))
            .put("groq_api_key_set", groqApiKey.isNotBlank())
            .put("xai_api_key", mask(xaiApiKey))
            .put("xai_api_key_set", xaiApiKey.isNotBlank())
    }

    companion object {
        fun parse(raw: String?): DirectAiConfig {
            val c = DirectAiConfig()
            if (raw.isNullOrBlank()) return c
            return try {
                val j = JSONObject(raw)
                c.applyPatch(j)
                // applyPatch skips empty keys — load blanks for base fields from raw
                if (j.has("api_key")) c.apiKey = j.optString("api_key")
                if (j.has("stt_api_key")) c.sttApiKey = j.optString("stt_api_key")
                if (j.has("llm_api_key")) c.llmApiKey = j.optString("llm_api_key")
                if (j.has("gemini_api_key")) c.geminiApiKey = j.optString("gemini_api_key")
                if (j.has("groq_api_key")) c.groqApiKey = j.optString("groq_api_key")
                if (j.has("xai_api_key")) c.xaiApiKey = j.optString("xai_api_key")
                if (j.has("stt_base_url")) c.sttBaseUrl = j.optString("stt_base_url").trimEnd('/')
                if (j.has("llm_base_url")) c.llmBaseUrl = j.optString("llm_base_url").trimEnd('/')
                if (j.has("instructions")) c.instructions = j.optString("instructions")
                c
            } catch (_: Exception) {
                DirectAiConfig()
            }
        }

        private fun hostOf(url: String): String {
            return try {
                val u = java.net.URI(url)
                (u.host ?: "").lowercase()
            } catch (_: Exception) {
                ""
            }
        }
    }
}
