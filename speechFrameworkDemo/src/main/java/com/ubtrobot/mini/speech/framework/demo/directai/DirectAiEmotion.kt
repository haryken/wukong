package com.ubtrobot.mini.speech.framework.demo.directai

import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.MiniRobotActionInvoker

/**
 * Biểu cảm Direct AI — giống Xiaozhi `type:"llm" emotion`:
 * 1) Tool [self.emotion.show]
 * 2) Tag trong text `[emo:happy]` / `[emotion:sad]` (Pipeline / transcript)
 */
object DirectAiEmotion {
    private const val TAG = "DirectAiEmotion"

    /** `[emo:happy]` / `[emotion: thinking]` — bỏ khỏi câu nói TTS. */
    private val TAG_RE =
        Regex("""(?i)\[\s*(?:emo|emotion)\s*[:=]\s*([a-zA-Z0-9_]+)\s*]""")

    private val KNOWN_EMOTIONS =
        setOf(
            "happy", "greeting", "sad", "thinking", "surprised", "loving", "funny",
            "confused", "angry", "sleepy", "scared", "cool", "wave", "kissy", "hug",
            "embarrassed", "neutral", "laughing", "crying"
        )

    data class Parsed(val cleanText: String, val emotion: String?)

    fun parseAndStrip(text: String): Parsed {
        if (text.isBlank()) return Parsed(text, null)
        var emotion: String? = null
        var clean = TAG_RE.replace(text) { m ->
            if (emotion == null) emotion = m.groupValues[1].trim().lowercase()
            ""
        }
        // Spill không bracket: "emo happy …" / "emotion: thinking …" đầu câu
        clean = Regex(
            """(?i)^\s*(?:emo(?:tion)?\s*[:=]?\s*)([a-zA-Z_]{3,20})\b\s*[,.\-–—:]?\s*"""
        ).replace(clean) { m ->
            val w = m.groupValues[1].lowercase()
            if (w in KNOWN_EMOTIONS) {
                if (emotion == null) emotion = w
                ""
            } else {
                m.value
            }
        }
        // Chỉ mỗi một từ emotion đứng đầu rồi mới nói tiếp
        if (emotion == null) {
            clean = Regex("""(?i)^\s*([a-zA-Z_]{3,20})\s*[,.\-–—:]\s+""").replace(clean) { m ->
                val w = m.groupValues[1].lowercase()
                if (w in KNOWN_EMOTIONS) {
                    emotion = w
                    ""
                } else {
                    m.value
                }
            }
        }
        clean = clean.replace(Regex("""\s{2,}"""), " ").trim()
        return Parsed(clean, emotion)
    }

    @JvmStatic
    fun apply(emotion: String?) {
        apply(emotion, forceFromTool = false)
    }

    @JvmStatic
    fun apply(emotion: String?, forceFromTool: Boolean) {
        val e = emotion?.trim().orEmpty()
        if (e.isEmpty()) return
        try {
            Log.i(TAG, "apply emotion=\"$e\" force=$forceFromTool")
            MiniRobotActionInvoker.applyLlmEmotionFromServer(e, forceFromTool)
        } catch (t: Throwable) {
            Log.w(TAG, "apply \"$e\": ${t.message}")
        }
    }

    /**
     * Parse tag → map mắt/tay → trả text sạch để TTS (không đọc `[emo:…]`).
     */
    @JvmStatic
    fun applyFromTaggedSpeech(text: String): String {
        val p = parseAndStrip(text)
        // force: vẫn đổi mắt dù vừa jump/dance suppress body
        apply(p.emotion, forceFromTool = true)
        // Nếu chỉ còn tag/spill → đừng trả nguyên bản (tránh TTS đọc lại "happy")
        return p.cleanText
    }

    /** Transcript chỉ là tag / "emo happy" / một từ emotion — không có lời thoại. */
    fun isEmotionOnlySpill(text: String): Boolean {
        if (text.isBlank()) return false
        val p = parseAndStrip(text)
        return !p.emotion.isNullOrBlank() && p.cleanText.isBlank()
    }

    /**
     * Pipeline / Gemini (text→TTS client): tool trước, fallback tag `[emo:…]`
     * (client strip trước khi TTS).
     */
    const val PROMPT_HINT =
        "Expressiveness: on every spoken reply, first call tool self.emotion.show " +
            "with emotion matching your tone (happy, greeting, sad, thinking, surprised, " +
            "loving, funny, confused, angry, sleepy, scared, cool, wave, kissy, hug, " +
            "embarrassed, neutral, …) so the robot moves eyes and arms like Xiaozhi. " +
            "If you cannot call tools, prefix the reply text with [emo:happy] " +
            "(or [emotion:sad], etc.) — never read the bracket tag aloud."

    /**
     * OpenAI / Grok Realtime (server TTS từ text tokens):
     * không được ghi `[emo:…]` hay đọc tên emotion — server sẽ đọc thô ra loa.
     */
    const val PROMPT_HINT_REALTIME =
        "Expressiveness: on every spoken reply, FIRST call tool self.emotion.show " +
            "with emotion matching your tone (happy, greeting, sad, thinking, surprised, " +
            "loving, funny, confused, angry, sleepy, scared, cool, wave, kissy, hug, " +
            "embarrassed, neutral, …) so eyes/arms move. " +
            "CRITICAL for voice: NEVER write [emo:…] / [emotion:…] tags in reply text. " +
            "NEVER say emotion labels aloud (do not speak the words happy, thinking, " +
            "greeting, sad, etc. as content). Spoken audio = natural conversation only; " +
            "emotion is ONLY via the tool, never via spoken/text tags."

}
