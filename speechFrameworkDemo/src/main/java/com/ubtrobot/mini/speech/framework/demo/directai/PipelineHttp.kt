package com.ubtrobot.mini.speech.framework.demo.directai

import android.util.Base64
import android.util.Log
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Mode B (WireOS pipeline): STT → LLM → TTS qua HTTP OpenAI-compatible.
 */
object PipelineHttp {
    private const val TAG = "PipelineHttp"
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val JSON = MediaType.parse("application/json; charset=utf-8")

    fun transcribe(cfg: DirectAiConfig, pcm16k: ByteArray): String {
        val wav = pcmToWav(pcm16k, 16000)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file", "audio.wav",
                RequestBody.create(MediaType.parse("audio/wav"), wav)
            )
            .addFormDataPart("model", cfg.sttModel)
            .apply {
                cfg.sttLanguage()?.let { addFormDataPart("language", it) }
            }
            .build()
        val url = cfg.sttBase() + "/audio/transcriptions"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cfg.sttKey()}")
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val t = resp.body()?.string().orEmpty()
            if (!resp.isSuccessful) throw RuntimeException("STT ${resp.code()}: ${t.take(200)}")
            val j = JSONObject(t)
            return j.optString("text").trim()
        }
    }

    fun chat(cfg: DirectAiConfig, userText: String): String =
        chatWithTools(cfg, userText, null)

    /**
     * Chat + vòng tool (Self-Control). [onTool] nhận tên OpenAI (`self__otto__sit`) và args JSON.
     */
    fun chatWithTools(
        cfg: DirectAiConfig,
        userText: String,
        onTool: ((name: String, argsJson: String) -> String)?
    ): String {
        val msgs = JSONArray()
            .put(
                JSONObject().put("role", "system").put(
                    "content",
                    cfg.instructionsOrDefault() +
                        " You control an Alpha Mini robot via tools (self.otto.*, camera, music, self.emotion.show…). " +
                        DirectAiEmotion.PROMPT_HINT +
                        " Call other tools when asked."
                )
            )
            .put(JSONObject().put("role", "user").put("content", userText))
        val tools = if (onTool != null) DirectAiTools.chatTools() else null
        var lastText = ""
        repeat(4) {
            val payload = JSONObject()
                .put("model", cfg.llmModel)
                .put("messages", msgs)
                .put("temperature", 0.7)
            if (tools != null && tools.length() > 0) {
                payload.put("tools", tools)
                payload.put("tool_choice", "auto")
            }
            val url = cfg.llmBase() + "/chat/completions"
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${cfg.llmKey()}")
                .header("Content-Type", "application/json")
                .post(RequestBody.create(JSON, payload.toString()))
                .build()
            val j = http.newCall(req).execute().use { resp ->
                val t = resp.body()?.string().orEmpty()
                if (!resp.isSuccessful) throw RuntimeException("LLM ${resp.code()}: ${t.take(200)}")
                JSONObject(t)
            }
            val msg = j.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: return lastText
            lastText = msg.optString("content").trim()
            val toolCalls = msg.optJSONArray("tool_calls")
            msgs.put(msg)
            if (onTool == null || toolCalls == null || toolCalls.length() == 0) {
                return lastText
            }
            for (i in 0 until toolCalls.length()) {
                val tc = toolCalls.optJSONObject(i) ?: continue
                val id = tc.optString("id")
                val fn = tc.optJSONObject("function") ?: continue
                val name = fn.optString("name")
                val args = fn.optString("arguments", "{}")
                val out = onTool(name, args)
                msgs.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", id)
                        .put("content", out)
                )
            }
        }
        return lastText
    }

    fun tts(cfg: DirectAiConfig, text: String): ByteArray? {
        return when (cfg.ttsEngine.lowercase()) {
            "gemini" -> ttsGemini(cfg, text)
            "google" -> ttsGoogleTranslate(text, cfg.language)
            else -> ttsOpenAi(cfg, text)
        }
    }

    private fun ttsOpenAi(cfg: DirectAiConfig, text: String): ByteArray? {
        val payload = JSONObject()
            .put("model", cfg.ttsModel)
            .put("input", text)
            .put("voice", cfg.voice)
            .put("response_format", "pcm")
        val url = cfg.baseUrl.trimEnd('/') + "/audio/speech"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cfg.apiKey}")
            .post(RequestBody.create(JSON, payload.toString()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.e(TAG, "TTS ${resp.code()}: ${resp.body()?.string()?.take(200)}")
                return null
            }
            val pcm24 = resp.body()?.bytes() ?: return null
            // OpenAI PCM is 24 kHz; player expects 24 kHz — OK.
            return pcm24
        }
    }

    private fun ttsGemini(cfg: DirectAiConfig, text: String): ByteArray? {
        val key = cfg.geminiApiKey.ifBlank { return null }
        val model = cfg.geminiTtsModel
        val url =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", cfg.geminiVoice)
                            )
                        )
                    )
            )
        val req = Request.Builder()
            .url(url)
            .post(RequestBody.create(JSON, payload.toString()))
            .build()
        http.newCall(req).execute().use { resp ->
            val t = resp.body()?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.e(TAG, "Gemini TTS ${resp.code()}: ${t.take(200)}")
                return null
            }
            val j = JSONObject(t)
            val parts = j.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return null
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val data = inline.optString("data")
                if (data.isNotBlank()) {
                    val raw = Base64.decode(data, Base64.DEFAULT)
                    // Often 24 kHz PCM.
                    return raw
                }
            }
            return null
        }
    }

    /** Fallback free TTS (mp3) — decode not available without MediaCodec; skip if heavy.
     *  Returns null so caller can fall back; kept as stub for language hint. */
    private fun ttsGoogleTranslate(text: String, lang: String): ByteArray? {
        Log.w(TAG, "google TTS engine not fully wired on Android — use openai/gemini")
        return null
    }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteArrayOutputStream(44 + pcm.size)
        val channels = 1
        val bits = 16
        val byteRate = sampleRate * channels * bits / 8
        out.write("RIFF".toByteArray())
        out.write(intLE(36 + pcm.size))
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        out.write(intLE(16))
        out.write(shortLE(1))
        out.write(shortLE(channels))
        out.write(intLE(sampleRate))
        out.write(intLE(byteRate))
        out.write(shortLE(channels * bits / 8))
        out.write(shortLE(bits))
        out.write("data".toByteArray())
        out.write(intLE(pcm.size))
        out.write(pcm)
        return out.toByteArray()
    }

    private fun intLE(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun shortLE(v: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
}
