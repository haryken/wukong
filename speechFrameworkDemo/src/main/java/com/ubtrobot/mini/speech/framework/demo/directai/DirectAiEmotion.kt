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

    // Android ICU regex: không dùng `[:=]` (ICU hiểu `[:` là POSIX class) hay dash Unicode trong `[...]`.
    /** `[emo:happy]` / `[emotion: thinking]` — bỏ khỏi câu nói TTS. */
    private val TAG_RE =
        Regex("""(?i)\[\s*(?:emo|emotion)\s*(?::|=)\s*([a-zA-Z0-9_]+)\s*\]""")
    private val SPILL_PREFIX_RE =
        Regex("""(?i)^\s*(?:emo(?:tion)?\s*(?::|=)?\s*)([a-zA-Z_]{3,20})\b\s*(?:,|\.|:|-|\u2013|\u2014)?\s*""")
    private val SPILL_WORD_RE =
        Regex("""(?i)^\s*([a-zA-Z_]{3,20})\s*(?:,|\.|:|-|\u2013|\u2014)\s+""")
    private val MULTI_SPACE_RE = Regex("""\s{2,}""")

    private val KNOWN_EMOTIONS =
        setOf(
            "happy", "greeting", "sad", "thinking", "surprised", "loving", "funny",
            "confused", "angry", "sleepy", "scared", "cool", "wave", "kissy", "hug",
            "embarrassed", "neutral", "laughing", "crying"
        )

    data class Parsed(val cleanText: String, val emotion: String?)

    fun parseAndStrip(text: String): Parsed {
        if (text.isBlank()) return Parsed(text, null)
        return try {
            parseAndStripUnsafe(text)
        } catch (t: Throwable) {
            Log.w(TAG, "parseAndStrip: ${t.message}")
            Parsed(text, null)
        }
    }

    private fun parseAndStripUnsafe(text: String): Parsed {
        var emotion: String? = null
        var clean = TAG_RE.replace(text) { m ->
            if (emotion == null) emotion = m.groupValues[1].trim().lowercase()
            ""
        }
        // Spill không bracket: "emo happy …" / "emotion: thinking …" đầu câu
        clean = SPILL_PREFIX_RE.replace(clean) { m ->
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
            clean = SPILL_WORD_RE.replace(clean) { m ->
                val w = m.groupValues[1].lowercase()
                if (w in KNOWN_EMOTIONS) {
                    emotion = w
                    ""
                } else {
                    m.value
                }
            }
        }
        clean = clean.replace(MULTI_SPACE_RE, " ").trim()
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

    /** Gemini Live native audio: không có tool emotion — robot tự suy biểu cảm từ transcript. */
    const val PROMPT_HINT_GEMINI =
        "Speak naturally and expressively. Never say emotion labels or bracket tags aloud; " +
            "the robot shows its facial expression automatically from your words."

    private val INFER_RULES: List<Pair<String, List<String>>> =
        listOf(
            "sad" to listOf("buồn", "tiếc", "xin lỗi", "sorry", "chia buồn"),
            "confused" to listOf("không hiểu", "chưa hiểu", "không nghe rõ", "chưa rõ"),
            "laughing" to listOf("haha", "hihi", "hehe", "buồn cười"),
            "surprised" to listOf("wow", "thật sao", "thật à", "ngạc nhiên", "trời ơi"),
            "loving" to listOf("yêu", "thương", "love"),
            "thinking" to listOf("để mình nghĩ", "để tôi nghĩ", "hmm", "ừm", "suy nghĩ"),
            "greeting" to listOf("xin chào", "chào bạn", "chào", "hello", "tạm biệt", "bye")
        )

    /** Gemini: map nhanh biểu cảm từ câu thoại (thay tool self.emotion.show). */
    fun inferFromSpeech(text: String): String {
        val t = text.lowercase()
        for ((emo, keys) in INFER_RULES) {
            if (keys.any { t.contains(it) }) return emo
        }
        return "happy"
    }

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
