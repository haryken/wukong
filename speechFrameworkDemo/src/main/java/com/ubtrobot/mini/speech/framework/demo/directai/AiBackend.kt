package com.ubtrobot.mini.speech.framework.demo.directai

/**
 * Các AI giao tiếp giống WireOS (:8080).
 * xiaozhi = cloud Xiaozhi; openai = Realtime; pipeline = Tự chọn AI;
 * gemini = Gemini Live; grok = xAI Voice; off = tắt cloud (tương đương Vosk/off).
 */
enum class AiBackend(val id: String, val label: String) {
    XIAOZHI("xiaozhi", "Xiaozhi"),
    PIPELINE("pipeline", "Tự chọn AI"),
    GEMINI("gemini", "Gemini Live"),
    OPENAI("openai", "OpenAI Realtime"),
    GROK("grok", "Grok Voice"),
    /** @deprecated Không còn trên UI; prefs cũ "off" → map sang [XIAOZHI]. */
    @Deprecated("Removed from UI")
    OFF("off", "Tắt AI (local)");

    companion object {
        fun fromId(raw: String?): AiBackend {
            val v = raw?.trim()?.lowercase().orEmpty()
            // Off đã bỏ khỏi UI — prefs cũ không để robot "câm".
            if (v == OFF.id) return XIAOZHI
            return values().firstOrNull { it.id == v } ?: XIAOZHI
        }

        fun isDirect(b: AiBackend): Boolean =
            b == OPENAI || b == GROK || b == GEMINI || b == PIPELINE
    }
}
