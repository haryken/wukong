package com.ubtrobot.mini.speech.framework.demo.directai

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.ubtrobot.mini.speech.framework.WakeupAudioPlayer
import com.ubtrobot.mini.speech.framework.demo.ActivationEyeDisplay
import com.ubtrobot.mini.speech.framework.demo.XiaozhiDns
import com.ubtrobot.mini.speech.framework.demo.XiaozhiSessionApi
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct AI (WireOS): OpenAI Realtime / Grok Voice / Gemini Live / Pipeline.
 * Mic vào = PCM 16 kHz từ DemoRecognizer; TTS ra = PCM 24 kHz.
 */
class DirectAiSessionManager(
    private val context: Context,
    private val backend: AiBackend,
    private val audioSessionId: Int,
    private val onTtsStoppedRestartMic: (() -> Unit)?,
    private val onTtsStarted: (() -> Unit)?,
    private val onFirstGreetingMicReady: (() -> Unit)?
) : XiaozhiSessionApi {

    companion object {
        private const val TAG = "DirectAiSession"
        private const val RT_RATE = 24000
        private const val MIC_RATE = 16000
        /** RMS tối thiểu coi là đang nói (không gate gửi PCM — chỉ chốt activityStart/End). */
        private const val SPEECH_RMS = 420.0
        private const val SILENCE_MS = 650L
        private const val MAX_UTTER_MS = 15_000L
        /** Mute sau ting — che echo speaker→mic, tránh activityStart giả. */
        private const val TING_MIC_MUTE_MS = 900L
        /** OpenAI/Grok: mute dài hơn — ting + residual loa dễ kích speechSeen giả. Gemini không dùng. */
        private const val TING_MIC_MUTE_OPENAI_MS = 1_200L
        /** OpenAI commit cần ≥100ms audio; dưới mức này bỏ commit (tránh buffer too small → AI tự nói). */
        private const val OPENAI_MIN_COMMIT_PCM_BYTES = 4_800 // ~150ms @16kHz s16le
        private const val WS_RECONNECT_BASE_MS = 800L
        private const val WS_RECONNECT_MAX_MS = 8_000L
        private const val WS_RECONNECT_MAX_ATTEMPTS = 8
        private const val GEMINI_LIVE_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val GROK_URL = "wss://api.x.ai/v1/realtime"
        /** Giống Xiaozhi/Otto: detect "xin chào" → server/AI tự chào. */
        private const val DETECT_GREET_TEXT = "xin chào"
        /** Im lặng → gửi detect khơi gợi (khoảng lấy từ IdleNudgeSettings). */
        private const val DETECT_NUDGE_TEXT = "hãy khơi gợi"
        private const val GREET_MIC_FALLBACK_MS = 10_000L
        /** Khi WS đứt giữa lượt user (đã activityEnd) mà chưa có TTS — gửi lại để AI trả lời. */
        private const val RECOVER_ASK_REPEAT = "xin lỗi, bạn vừa nói gì vậy? hãy trả lời lại ngắn gọn."

        fun create(
            context: Context,
            backend: AiBackend,
            audioSessionId: Int,
            onTtsStoppedRestartMic: (() -> Unit)?,
            onTtsStarted: (() -> Unit)?,
            onFirstGreetingMicReady: (() -> Unit)?
        ): XiaozhiSessionApi {
            require(AiBackend.isDirect(backend)) { "not a direct backend: $backend" }
            return DirectAiSessionManager(
                context.applicationContext,
                backend,
                audioSessionId,
                onTtsStoppedRestartMic,
                onTtsStarted,
                onFirstGreetingMicReady
            )
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val player = DirectAiPcmPlayer(RT_RATE, audioSessionId)
    private val http = OkHttpClient.Builder()
        .dns(XiaozhiDns)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var cfg: DirectAiConfig = AiBackendSettings.config()
    @Volatile private var readyCb: (() -> Unit)? = null
    @Volatile private var disposed = false
    @Volatile private var musicOnly = false
    @Volatile private var lastWakeMs = 0L
    @Volatile private var listening = false
    @Volatile private var responding = false
    @Volatile private var channelOpen = false
    @Volatile private var ws: WebSocket? = null
    @Volatile private var rtBeta = false
    @Volatile private var speechSeen = false
    @Volatile private var lastLoudMs = 0L
    @Volatile private var utterStartMs = 0L
    private val pipelineBuf = ArrayList<ByteArray>(64)
    private val pipelineLock = Any()
    private val connecting = AtomicBoolean(false)
    @Volatile private var pendingFollowUp = false
    @Volatile private var endAfterTurn = false
    /** Hàng đợi lệnh (activityStart / commit…) trước khi setupComplete — tránh mất tin → Gemini im. */
    private val pendingOut = ArrayDeque<String>(16)
    private val pendingLock = Any()
    @Volatile private var wantListen = false
    /**
     * Giống Xiaozhi `sessionClosedAwaitWake`: false từ lúc tạo session → coi đang “phiên”
     * (chặn IdleAmbient FART/DOZE). Chỉ true sau goodbye / dispose → chờ hey mini.
     */
    @Volatile private var sessionIdleAwaitWake = false
    /** Bỏ qua mic vài trăm ms sau wake/TTS — tránh ting/echo. */
    @Volatile private var ignoreMicUntilMs = 0L
    /**
     * false = client VAD (activityStart/End theo RMS).
     * Server VAD + END_SENSITIVITY_HIGH + mic liên tục hay kẹt sau ting (không STT dù PCM vẫn gửi).
     */
    private val geminiServerVad = false
    /** Đã gửi activityStart cho lượt nói hiện tại (Gemini client VAD). */
    @Volatile private var geminiActivityOpen = false
    /** Sau wake: gửi detect chào trước, chưa mở mic (giống Xiaozhi). */
    @Volatile private var pendingWakeGreet = false
    @Volatile private var greetFallbackToken = 0
    @Volatile private var ttsPcmBytesThisTurn = 0
    @Volatile private var lastMicOpenMs = 0L
    @Volatile private var pcmSentAfterMicOpen = 0
    /** Bytes PCM 16kHz đã gửi sau lần mở mic (OpenAI/Grok — chặn commit rỗng). */
    @Volatile private var pcmBytesAfterMicOpen = 0
    @Volatile private var lastRmsLogMs = 0L
    @Volatile private var wsSendFailStreak = 0
    /** Gemini stream từng mảnh chữ — gộp rồi log 1 dòng khi hết lượt. */
    private val geminiSttBuf = StringBuilder()
    private val geminiTtsBuf = StringBuilder()
    private val geminiTranscriptLock = Any()
    /** true nếu đã nhận outputTranscription → bỏ text trùng từ modelTurn. */
    @Volatile private var geminiTtsFromOutputTx = false
    @Volatile private var wsReconnectAttempts = 0
    @Volatile private var wsReconnectScheduled = false
    private var wsReconnectRunnable: Runnable? = null
    /** Fallback 2.5s sau ensureConnected — phải huỷ khi setupComplete đã mở mic. */
    private var wsReconnectFallbackRunnable: Runnable? = null
    /**
     * Đã gửi activityEnd / commit và đang chờ model trả lời.
     * Nếu WS đứt trước TTS → recover bằng STT (hoặc xin nói lại).
     */
    @Volatile private var awaitingModelResponse = false
    /** STT đã chốt (hoặc một phần) để gửi lại sau reconnect. */
    @Volatile private var pendingRecoverUtterance = ""
    /** Lần user nói (STT/speech) gần nhất — dùng đếm idle khơi gợi. */
    @Volatile private var lastUserSpokeMs = 0L
    @Volatile private var idleNudgeGeneration = 0
    private var idleNudgeRunnable: Runnable? = null
    /** Transcript TTS Realtime — bắt [emo:…] nếu model ghi text (thường dùng tool). */
    private val realtimeTtsBuf = StringBuilder()
    @Volatile private var realtimeEmotionAppliedThisTurn = false

    init {
        player.onStarted = {
            Log.i(TAG, "[$backend] TTS start (pcm=$ttsPcmBytesThisTurn B)")
            cancelIdleNudgeWatch("TTS start")
            try {
                com.ubtrobot.mini.speech.framework.demo.IdleAmbientSkillScheduler.noteCommunicating()
            } catch (_: Throwable) {
            }
            mainHandler.post { onTtsStarted?.invoke() }
        }
        player.onStopped = {
            val bytes = ttsPcmBytesThisTurn
            ttsPcmBytesThisTurn = 0
            responding = false
            openMicAfterTts("player-stop bytes=$bytes")
            mainHandler.post {
                onTtsStoppedRestartMic?.invoke()
                onFirstGreetingMicReady?.invoke()
            }
        }
        mainHandler.post {
            try {
                readyCb?.invoke()
            } catch (_: Exception) {
            }
        }
    }

    override fun getTransportLabel(): String = when (backend) {
        AiBackend.OPENAI -> "OpenAI Realtime"
        AiBackend.GROK -> "Grok Voice"
        AiBackend.GEMINI -> "Gemini Live"
        AiBackend.PIPELINE -> "Tự chọn AI"
        else -> backend.label
    }

    override fun isInFirstGreetingPhase(): Boolean = false
    override fun isPlaybackOrGreetingActive(): Boolean = player.isPlaying() || responding
    override fun isConversationActive(): Boolean =
        !sessionIdleAwaitWake ||
            wantListen || listening || responding || player.isPlaying() || pendingWakeGreet
    override fun isAcceptingServerPcm(): Boolean =
        listening && !musicOnly && !player.isPlaying() && !responding &&
            System.currentTimeMillis() >= ignoreMicUntilMs
    override fun setOnWebSocketSessionReady(callback: () -> Unit) {
        readyCb = callback
        if (channelOpen || backend == AiBackend.PIPELINE) {
            try {
                callback()
            } catch (_: Exception) {
            }
        }
    }

    override fun forceStopPlaybackForHeyMini() {
        player.forceStop()
        responding = false
    }

    override fun enterMusicOnlyMode() {
        musicOnly = true
        listening = false
        cancelIdleNudgeWatch("enter music-only")
        player.forceStop()
        closeWs("music")
    }

    override fun exitMusicOnlyMode() {
        musicOnly = false
    }

    override fun sendSyntheticWakeDetect(text: String) {
        if (musicOnly || disposed) return
        sessionIdleAwaitWake = false
        ensureConnected()
        dispatchDetectText(text.ifBlank { DETECT_GREET_TEXT })
    }

    override fun onWakeOrResumeListening(forceReconnect: Boolean) {
        if (disposed || musicOnly) return
        lastWakeMs = System.currentTimeMillis()
        sessionIdleAwaitWake = false
        cancelIdleNudgeWatch("wake")
        try {
            com.ubtrobot.mini.speech.framework.demo.IdleAmbientSkillScheduler.noteCommunicating()
        } catch (_: Throwable) {
        }
        player.forceStop()
        responding = false
        listening = false
        ttsPcmBytesThisTurn = 0
        cfg = AiBackendSettings.config()
        try {
            if (com.ubtrobot.mini.speech.framework.demo.ActivationEyeDisplay.isQrShowing()) {
                com.ubtrobot.mini.speech.framework.demo.ActivationEyeDisplay.dismissQrEyes()
            }
        } catch (_: Exception) {
        }
        // Giữ WS Direct AI nếu đang mở (tránh chậm vài giây mỗi lần chạm đầu).
        val keepWs = AiBackend.isDirect(backend) && channelOpen && ws != null
        val needNewWs = forceReconnect && !keepWs
        if (needNewWs) closeWs("wake-reconnect")
        wantListen = true
        pendingWakeGreet = true
        pcmSentAfterMicOpen = 0
        pcmBytesAfterMicOpen = 0
        // Chặn mic đến khi AI chào xong (Xiaozhi: detect trước, listen sau).
        ignoreMicUntilMs = Long.MAX_VALUE / 4
        ensureConnected()
        if (backend == AiBackend.PIPELINE || channelOpen) {
            dispatchWakeGreetIfNeeded()
        }
        Log.i(TAG, "[$backend] wake → detect \"$DETECT_GREET_TEXT\" reconnect=$needNewWs open=$channelOpen")
    }

    /** Giống Xiaozhi sendWakeWordDetected("xin chào"). */
    private fun dispatchWakeGreetIfNeeded() {
        if (!pendingWakeGreet || disposed || musicOnly) return
        pendingWakeGreet = false
        Log.i(TAG, "[$backend] đã gửi detect \"$DETECT_GREET_TEXT\" → AI tự chào")
        dispatchDetectText(DETECT_GREET_TEXT)
        scheduleGreetMicFallback()
    }

    private fun dispatchDetectText(text: String) {
        listening = false
        responding = true
        when (backend) {
            AiBackend.OPENAI, AiBackend.GROK -> sendTextDetect(text)
            AiBackend.GEMINI -> sendGeminiText(text)
            AiBackend.PIPELINE -> Thread({ runPipelineText(text) }, "pl-detect").start()
            else -> {}
        }
    }

    private fun scheduleGreetMicFallback() {
        val token = ++greetFallbackToken
        mainHandler.postDelayed({
            if (token != greetFallbackToken || disposed || !wantListen) return@postDelayed
            if (player.isPlaying() || listening) return@postDelayed
            Log.w(TAG, "[$backend] greet fallback ${GREET_MIC_FALLBACK_MS}ms → mic ON")
            openMicAfterTts("greet-fallback")
            onTtsStoppedRestartMic?.invoke()
        }, GREET_MIC_FALLBACK_MS)
    }

    private fun openMicAfterTts(reason: String) {
        if (disposed || musicOnly || endAfterTurn || !wantListen) {
            listening = false
            Log.i(TAG, "[$backend] TTS end → mic OFF ($reason)")
            return
        }
        val now = System.currentTimeMillis()
        // turnComplete hay tới sau player-stop → tránh mở mic / ting 2 lần
        if (listening && now - lastMicOpenMs < 1_200L) {
            Log.d(TAG, "[$backend] skip duplicate openMic ($reason)")
            return
        }
        lastMicOpenMs = now
        pcmSentAfterMicOpen = 0
        pcmBytesAfterMicOpen = 0
        geminiActivityOpen = false
        // Giống Xiaozhi: ting + mắt cười, rồi mới gửi PCM (mute trong lúc ting).
        val muteMs =
            if (backend == AiBackend.OPENAI || backend == AiBackend.GROK) TING_MIC_MUTE_OPENAI_MS
            else TING_MIC_MUTE_MS
        ignoreMicUntilMs = now + muteMs
        greetFallbackToken++
        Log.i(TAG, "[$backend] TTS end → mic ON + ting/smile ($reason)")
        playMicReadyCue()
        when (backend) {
            AiBackend.GEMINI, AiBackend.PIPELINE -> {
                // Client VAD: reset speechSeen + (Pipeline) xóa buf — tránh silence-end ngay sau ting.
                startListenTurn()
            }
            AiBackend.OPENAI, AiBackend.GROK -> {
                // Phải reset speechSeen — không thì mute hết là silence-end ngay (rms thấp + speechSeen cũ).
                speechSeen = false
                lastLoudMs = 0L
                utterStartMs = now
                listening = true
                sendJson(JSONObject().put("type", "input_audio_buffer.clear"))
            }
            else -> listening = true
        }
        armIdleNudgeWatch("mic sẵn sau TTS ($reason)")
    }

    /** User nói (STT thật) → reset đếm im lặng 30s. */
    private fun noteUserSpoke(sttText: String) {
        val t = sttText.trim()
        if (t.isEmpty()) return
        if (t.equals(DETECT_GREET_TEXT, ignoreCase = true) ||
            t.equals(DETECT_NUDGE_TEXT, ignoreCase = true) ||
            t.equals("hey mini", ignoreCase = true) ||
            t.equals(RECOVER_ASK_REPEAT, ignoreCase = true)
        ) {
            return
        }
        lastUserSpokeMs = System.currentTimeMillis()
        try {
            com.ubtrobot.mini.speech.framework.demo.IdleAmbientSkillScheduler.noteCommunicating()
        } catch (_: Throwable) {
        }
        armIdleNudgeWatch("user STT")
    }

    private fun cancelIdleNudgeWatch(reason: String) {
        idleNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        idleNudgeRunnable = null
        idleNudgeGeneration++
        Log.d(TAG, "[Idle] hủy đếm – $reason")
    }

    /**
     * Đếm im lặng khi session mở + mic sẵn → gửi detect khơi gợi (giống Xiaozhi).
     * Bật/tắt + số giây từ [IdleNudgeSettings] (UI bot-setting).
     */
    private fun armIdleNudgeWatch(reason: String) {
        idleNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        idleNudgeRunnable = null
        if (!com.ubtrobot.mini.speech.framework.demo.selfcontrol.IdleNudgeSettings.isEnabled()) {
            return
        }
        if (disposed || musicOnly || endAfterTurn || !wantListen) {
            return
        }
        if (backend != AiBackend.PIPELINE && !channelOpen) return
        if (player.isPlaying() || responding) return
        try {
            if (com.ubtrobot.mini.speech.framework.demo.OttoMusicPlayer.isPlaying()) return
        } catch (_: Throwable) {
        }
        val idleMs = com.ubtrobot.mini.speech.framework.demo.selfcontrol.IdleNudgeSettings.intervalMs()
        val gen = ++idleNudgeGeneration
        val r = Runnable {
            if (gen != idleNudgeGeneration || disposed || musicOnly || !wantListen) return@Runnable
            if (!com.ubtrobot.mini.speech.framework.demo.selfcontrol.IdleNudgeSettings.isEnabled()) return@Runnable
            if (backend != AiBackend.PIPELINE && !channelOpen) return@Runnable
            if (player.isPlaying() || responding) return@Runnable
            try {
                if (com.ubtrobot.mini.speech.framework.demo.OttoMusicPlayer.isPlaying()) return@Runnable
            } catch (_: Throwable) {
            }
            val sinceSpeak = System.currentTimeMillis() - lastUserSpokeMs
            if (lastUserSpokeMs != 0L && sinceSpeak < idleMs - 500L) {
                armIdleNudgeWatch("user vừa nói")
                return@Runnable
            }
            Log.i(TAG, "[Idle] ${idleMs / 1000}s không nói → detect \"$DETECT_NUDGE_TEXT\"")
            listening = false
            dispatchDetectText(DETECT_NUDGE_TEXT)
        }
        idleNudgeRunnable = r
        Log.d(TAG, "[Idle] đếm ${idleMs / 1000}s im lặng ($reason)")
        mainHandler.postDelayed(r, idleMs)
    }

    /** Ting + mắt cười — giống Xiaozhi playTingRestartMicAndFinish. */
    private fun playMicReadyCue() {
        mainHandler.post {
            try {
                ActivationEyeDisplay.showWakeupSmileEyes()
            } catch (e: Exception) {
                Log.w(TAG, "smile: ${e.message}")
            }
            try {
                WakeupAudioPlayer.get(context).play()
                Log.i(TAG, "[$backend] mic-ready ting + smile")
            } catch (e: Exception) {
                Log.w(TAG, "ting: ${e.message}")
            }
        }
    }

    override fun onNewConversationTurn() {
        if (!listening) startListenTurn()
    }

    override fun wasWakeHandledRecently(): Boolean =
        System.currentTimeMillis() - lastWakeMs < 1500L

    override fun sendPcmFrameFromJava(frame: ByteArray) {
        if (!listening || musicOnly || disposed || player.isPlaying() || responding) return
        if (System.currentTimeMillis() < ignoreMicUntilMs) return
        when (backend) {
            AiBackend.OPENAI, AiBackend.GROK -> appendRealtime(frame)
            AiBackend.GEMINI -> appendGemini(frame)
            AiBackend.PIPELINE -> appendPipeline(frame)
            else -> {}
        }
    }

    override fun isAudioChannelOpened(): Boolean =
        when (backend) {
            AiBackend.PIPELINE -> true
            else -> channelOpen
        }

    override fun recoverTalkAfterShowConfig() {
        onWakeOrResumeListening(forceReconnect = true)
    }

    override fun switchDeviceIdentity(deviceId: String, clientId: String): Boolean {
        // Direct AI không dùng Device-Id Xiaozhi.
        return true
    }

    override fun dispose() {
        disposed = true
        listening = false
        wantListen = false
        sessionIdleAwaitWake = true
        cancelIdleNudgeWatch("dispose")
        cancelWsReconnect()
        player.dispose()
        closeWs("dispose")
        readyCb = null
    }

    /** Goodbye / end tool → chờ hey mini; ambient chỉ chạy nếu không còn guard Direct AI. */
    private fun markConversationEnded(reason: String) {
        endAfterTurn = false
        wantListen = false
        listening = false
        sessionIdleAwaitWake = true
        cancelIdleNudgeWatch(reason)
        Log.i(TAG, "[$backend] conversation.end ($reason)")
    }

    private fun cancelWsReconnect() {
        wsReconnectScheduled = false
        wsReconnectAttempts = 0
        wsReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        wsReconnectRunnable = null
        wsReconnectFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        wsReconnectFallbackRunnable = null
    }

    /** WS đứt giữa chừng (abort / mạng) — giữ wantListen + STT để recover sau reconnect. */
    private fun onWsDropped(reason: String) {
        if (disposed) return
        channelOpen = false
        ws = null
        connecting.set(false)
        responding = false
        geminiActivityOpen = false
        // Giữ geminiSttBuf / pendingRecoverUtterance — cần để recover lượt nói.
        synchronized(geminiTranscriptLock) {
            geminiTtsBuf.setLength(0)
        }
        Log.w(TAG, "[$backend] WS dropped ($reason) wantListen=$wantListen awaiting=$awaitingModelResponse → reconnect")
        if (wantListen && !musicOnly && !endAfterTurn) {
            scheduleWsReconnect(reason)
        }
    }

    private fun scheduleWsReconnect(reason: String) {
        if (disposed || !wantListen || musicOnly || endAfterTurn) return
        if (wsReconnectScheduled) return
        if (wsReconnectAttempts >= WS_RECONNECT_MAX_ATTEMPTS) {
            Log.e(TAG, "[$backend] reconnect hết ${WS_RECONNECT_MAX_ATTEMPTS} lần ($reason)")
            return
        }
        wsReconnectScheduled = true
        val attempt = ++wsReconnectAttempts
        val delay = (WS_RECONNECT_BASE_MS * (1L shl (attempt - 1).coerceAtMost(3)))
            .coerceAtMost(WS_RECONNECT_MAX_MS)
        Log.i(TAG, "[$backend] reconnect #$attempt sau ${delay}ms ($reason)")
        val r = Runnable {
            wsReconnectScheduled = false
            wsReconnectRunnable = null
            if (disposed || !wantListen || musicOnly || endAfterTurn) return@Runnable
            if (channelOpen && ws != null) {
                wsReconnectAttempts = 0
                reopenMicAfterReconnect()
                return@Runnable
            }
            ensureConnected()
            // Fallback nếu setupComplete không tới — phải huỷ được (tránh double ting).
            wsReconnectFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
            val fb = Runnable {
                wsReconnectFallbackRunnable = null
                if (disposed || !wantListen) return@Runnable
                if (channelOpen) {
                    wsReconnectAttempts = 0
                    reopenMicAfterReconnect()
                } else if (wsReconnectAttempts < WS_RECONNECT_MAX_ATTEMPTS) {
                    scheduleWsReconnect("retry-after-fail")
                }
            }
            wsReconnectFallbackRunnable = fb
            mainHandler.postDelayed(fb, 2_500L)
        }
        wsReconnectRunnable = r
        mainHandler.postDelayed(r, delay)
    }

    private fun reopenMicAfterReconnect() {
        if (disposed || !wantListen || musicOnly || endAfterTurn) return
        if (player.isPlaying() || responding) return
        // Huỷ fallback 2.5s — setupComplete/reconnect đã xử lý (tránh double ting).
        wsReconnectFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        wsReconnectFallbackRunnable = null

        val recover = pendingRecoverUtterance.trim()
        if (awaitingModelResponse && recover.isNotEmpty() && backend == AiBackend.GEMINI) {
            awaitingModelResponse = false
            pendingRecoverUtterance = ""
            Log.i(TAG, "[$backend] reconnect OK → recover utterance: \"$recover\"")
            ignoreMicUntilMs = System.currentTimeMillis() + TING_MIC_MUTE_MS
            sendGeminiText(recover)
            return
        }
        if (awaitingModelResponse && recover.isEmpty() && backend == AiBackend.GEMINI) {
            awaitingModelResponse = false
            Log.i(TAG, "[$backend] reconnect OK → xin nói lại (mất STT)")
            ignoreMicUntilMs = System.currentTimeMillis() + TING_MIC_MUTE_MS
            sendGeminiText(RECOVER_ASK_REPEAT)
            return
        }
        Log.i(TAG, "[$backend] reconnect OK → mở lại mic + ting")
        openMicAfterTts("ws-reconnect")
        onTtsStoppedRestartMic?.invoke()
    }

    // ─── listen lifecycle ───────────────────────────────────────────

    private fun startListenTurn() {
        speechSeen = false
        lastLoudMs = 0L
        utterStartMs = System.currentTimeMillis()
        geminiActivityOpen = false
        pcmBytesAfterMicOpen = 0
        synchronized(pipelineLock) { pipelineBuf.clear() }
        listening = true
        when (backend) {
            AiBackend.OPENAI, AiBackend.GROK -> {
                sendJson(JSONObject().put("type", "input_audio_buffer.clear"))
            }
            AiBackend.GEMINI -> {
                // Client VAD: activityStart khi noteEnergy thấy tiếng (tránh echo ting mở sẵn).
                // Server VAD: chỉ stream PCM, không gửi activity*.
            }
            else -> {}
        }
        Log.i(TAG, "[$backend] listening (clientVad=${!geminiServerVad})")
    }

    private fun endLocalUtterance(reason: String) {
        if (!listening) return
        listening = false
        Log.i(TAG, "[$backend] end utterance: $reason")
        when (backend) {
            AiBackend.GEMINI -> {
                if (!geminiServerVad && geminiActivityOpen) {
                    geminiActivityOpen = false
                    sendJson(JSONObject().put("realtimeInput", JSONObject().put("activityEnd", JSONObject())))
                    Log.i(TAG, "[Gemini] activityEnd ($reason)")
                }
                // Snapshot STT để recover nếu WS đứt trước khi model trả lời.
                pendingRecoverUtterance =
                    geminiSttBuf.toString().trim().replace(Regex("\\s+"), " ")
                awaitingModelResponse = true
                responding = true
                if (speechSeen) {
                    lastUserSpokeMs = System.currentTimeMillis()
                }
                cancelIdleNudgeWatch("end utterance")
            }
            AiBackend.PIPELINE -> {
                val pcm: ByteArray
                synchronized(pipelineLock) {
                    val total = pipelineBuf.sumOf { it.size }
                    val out = ByteArray(total)
                    var o = 0
                    for (c in pipelineBuf) {
                        System.arraycopy(c, 0, out, o, c.size)
                        o += c.size
                    }
                    pipelineBuf.clear()
                    pcm = out
                }
                // Echo/ting: speechSeen cũ → silence-end với buf ngắn — đừng STT/LLM.
                if (!speechSeen || pcm.size < 3200) {
                    Log.i(
                        TAG,
                        "[PIPELINE] skip turn ($reason): speechSeen=$speechSeen pcm=${pcm.size} → nghe tiếp"
                    )
                    speechSeen = false
                    lastLoudMs = 0L
                    utterStartMs = System.currentTimeMillis()
                    listening = true
                    responding = false
                    armIdleNudgeWatch("pipeline skip short")
                } else {
                    Thread({ runPipelinePcm(pcm) }, "pl-turn").start()
                }
            }
            AiBackend.OPENAI, AiBackend.GROK -> {
                // Server VAD thường tự commit; fallback local chỉ khi đủ audio thật.
                // Tránh commit echo/ting (~64ms) → "buffer too small" → AI tự trả lời + emotion.
                val bytes = pcmBytesAfterMicOpen
                if (!speechSeen || bytes < OPENAI_MIN_COMMIT_PCM_BYTES) {
                    Log.i(
                        TAG,
                        "[$backend] skip commit ($reason): speechSeen=$speechSeen pcmBytes=$bytes " +
                            "(need ≥$OPENAI_MIN_COMMIT_PCM_BYTES) → clear + nghe tiếp"
                    )
                    sendJson(JSONObject().put("type", "input_audio_buffer.clear"))
                    speechSeen = false
                    lastLoudMs = 0L
                    utterStartMs = System.currentTimeMillis()
                    pcmBytesAfterMicOpen = 0
                    listening = true
                    responding = false
                    armIdleNudgeWatch("skip empty commit")
                } else {
                    sendJson(JSONObject().put("type", "input_audio_buffer.commit"))
                    sendJson(JSONObject().put("type", "response.create"))
                    responding = true
                }
            }
            else -> {}
        }
    }

    private fun noteEnergy(frame: ByteArray) {
        val rms = PcmResampler.rms(frame)
        val now = System.currentTimeMillis()
        if (now - lastRmsLogMs >= 2000L) {
            lastRmsLogMs = now
            Log.d(TAG, "[$backend] mic rms=${"%.0f".format(rms)} speechSeen=$speechSeen actOpen=$geminiActivityOpen")
        }
        // OpenAI/Grok: server_vad + create_response — không silence-commit local
        // (ting/echo hay speechSeen giả → buffer too small → AI tự nói). Chỉ max-utterance.
        val openaiLike = backend == AiBackend.OPENAI || backend == AiBackend.GROK
        val speechThresh = if (openaiLike) SPEECH_RMS * 1.35 else SPEECH_RMS
        if (rms >= speechThresh) {
            if (!speechSeen && backend == AiBackend.GEMINI && !geminiServerVad && !geminiActivityOpen) {
                geminiActivityOpen = true
                sendJson(JSONObject().put("realtimeInput", JSONObject().put("activityStart", JSONObject())))
                Log.i(TAG, "[Gemini] activityStart rms=${"%.0f".format(rms)}")
            }
            speechSeen = true
            lastLoudMs = now
        } else if (!openaiLike && speechSeen && lastLoudMs > 0 && now - lastLoudMs >= SILENCE_MS) {
            endLocalUtterance("silence")
            return
        }
        if (speechSeen && now - utterStartMs >= MAX_UTTER_MS) {
            endLocalUtterance("max")
        }
    }

    // ─── OpenAI / Grok Realtime ─────────────────────────────────────

    private fun appendRealtime(frame: ByteArray) {
        val pcm24 = PcmResampler.resampleS16(frame, MIC_RATE, RT_RATE)
        val b64 = Base64.encodeToString(pcm24, Base64.NO_WRAP)
        sendJson(JSONObject().put("type", "input_audio_buffer.append").put("audio", b64))
        pcmBytesAfterMicOpen += frame.size
        // Server VAD; vẫn theo dõi silence để fallback commit.
        noteEnergy(frame)
    }

    private fun sendTextDetect(text: String) {
        listening = false
        responding = true
        val item = JSONObject()
            .put("type", "message")
            .put("role", "user")
            .put("content", JSONArray().put(
                JSONObject().put("type", "input_text").put("text", text)
            ))
        sendJson(JSONObject().put("type", "conversation.item.create").put("item", item))
        sendJson(JSONObject().put("type", "response.create"))
    }

    private fun realtimeUrl(): String {
        return if (backend == AiBackend.GROK) {
            "$GROK_URL?model=${java.net.URLEncoder.encode(cfg.grokModel, "UTF-8")}"
        } else {
            var base = cfg.baseUrl
            when {
                base.startsWith("https://") -> base = "wss://" + base.removePrefix("https://")
                base.startsWith("http://") -> base = "ws://" + base.removePrefix("http://")
            }
            base.trimEnd('/') + "/realtime?model=" + java.net.URLEncoder.encode(cfg.realtimeModel, "UTF-8")
        }
    }

    private fun realtimeKey(): String =
        if (backend == AiBackend.GROK) cfg.xaiApiKey else cfg.apiKey

    private fun systemInstructions(): String {
        val base = cfg.instructionsOrDefault()
        // OpenAI/Grok Realtime: server TTS đọc text tokens → cấm [emo:] / đọc tên emotion.
        // Gemini/Pipeline: PROMPT_HINT (tag fallback) — client strip trước TTS.
        val emoHint =
            if (backend == AiBackend.OPENAI || backend == AiBackend.GROK) {
                DirectAiEmotion.PROMPT_HINT_REALTIME
            } else {
                DirectAiEmotion.PROMPT_HINT
            }
        return base +
            " You are chatting by voice with a person next to an Alpha Mini robot. " +
            "When the session starts or you hear the user after a wake, greet briefly once " +
            "(e.g. ask what they need) then listen. " +
            "Default: talk back briefly in the user's language. " +
            emoHint + " " +
            "Exception: self.emotion.show is encouraged every spoken turn (not a \"robot action\" request). " +
            "If you also need a robot action (jump/walk/sit…), call self.emotion.show FIRST, then the action tool. " +
            "Only call other tools when the user clearly asks for a robot action " +
            "(walk, sit, dance, play music, take photo, show settings/QR, etc.). " +
            "Never call show_config_page / hide_config_page unless the user explicitly asks to open/close " +
            "settings, QR, or the config page. Never open QR as a greeting. " +
            "After a tool runs, confirm briefly in speech. Use self.conversation.end on goodbye."
    }

    private fun realtimeSessionUpdate(): JSONObject {
        val instructions = systemInstructions()
        val tools = DirectAiTools.realtimeTools()
        if (backend == AiBackend.GROK) {
            val input = JSONObject().put(
                "format",
                JSONObject().put("type", "audio/pcm").put("rate", RT_RATE)
            )
            cfg.sttLanguage()?.let {
                input.put("transcription", JSONObject().put("language_hint", it))
            }
            return JSONObject()
                .put("type", "session.update")
                .put(
                    "session",
                    JSONObject()
                        .put("instructions", instructions)
                        .put("voice", cfg.grokVoice)
                        .put("reasoning", JSONObject().put("effort", "none"))
                        .put(
                            "turn_detection",
                            JSONObject()
                                .put("type", "server_vad")
                                .put("threshold", 0.5)
                                .put("prefix_padding_ms", 300)
                                .put("silence_duration_ms", 700)
                        )
                        .put(
                            "audio",
                            JSONObject()
                                .put("input", input)
                                .put(
                                    "output",
                                    JSONObject().put(
                                        "format",
                                        JSONObject().put("type", "audio/pcm").put("rate", RT_RATE)
                                    )
                                )
                        )
                        .put("tools", tools)
                )
        }
        rtBeta = cfg.realtimeModel.contains("preview", ignoreCase = true)
        val turn = JSONObject()
            .put("type", "server_vad")
            .put("threshold", 0.5)
            .put("prefix_padding_ms", 300)
            .put("silence_duration_ms", 700)
            .put("create_response", true)
            .put("interrupt_response", false)
        val transcription = JSONObject().put("model", cfg.sttModel)
        cfg.sttLanguage()?.let { transcription.put("language", it) }
        val session = if (rtBeta) {
            JSONObject()
                .put("modalities", JSONArray().put("audio").put("text"))
                .put("instructions", instructions)
                .put("voice", cfg.voice)
                .put("input_audio_format", "pcm16")
                .put("output_audio_format", "pcm16")
                .put("input_audio_transcription", transcription)
                .put("turn_detection", turn)
                .put("tools", tools)
                .put("tool_choice", "auto")
        } else {
            JSONObject()
                .put("type", "realtime")
                .put("instructions", instructions)
                .put("output_modalities", JSONArray().put("audio"))
                .put(
                    "audio",
                    JSONObject()
                        .put(
                            "input",
                            JSONObject()
                                .put("format", JSONObject().put("type", "audio/pcm").put("rate", RT_RATE))
                                .put("transcription", transcription)
                                .put("turn_detection", turn)
                        )
                        .put(
                            "output",
                            JSONObject()
                                .put("format", JSONObject().put("type", "audio/pcm").put("rate", RT_RATE))
                                .put("voice", cfg.voice)
                        )
                )
                .put("tools", tools)
                .put("tool_choice", "auto")
        }
        return JSONObject().put("type", "session.update").put("session", session)
    }

    // ─── Gemini Live ────────────────────────────────────────────────

    private fun appendGemini(frame: ByteArray) {
        if (!channelOpen) return
        // Luôn stream PCM. Client VAD chốt lượt bằng activityStart/End (không gate bỏ frame).
        val b64 = Base64.encodeToString(frame, Base64.NO_WRAP)
        val audio = JSONObject()
            .put("data", b64)
            .put("mimeType", "audio/pcm;rate=16000")
        sendJson(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)))
        pcmSentAfterMicOpen++
        if (pcmSentAfterMicOpen == 1) {
            Log.i(TAG, "[Gemini] mic→server first PCM frame ${frame.size}B")
        } else if (pcmSentAfterMicOpen % 50 == 0) {
            Log.i(TAG, "[Gemini] mic→server frames=$pcmSentAfterMicOpen")
        }
        if (!geminiServerVad) noteEnergy(frame)
    }

    private fun sendGeminiText(text: String) {
        listening = false
        responding = true
        Log.i(TAG, "[Gemini] clientContent text=\"$text\"")
        val parts = JSONArray().put(JSONObject().put("text", text))
        val turns = JSONArray().put(JSONObject().put("role", "user").put("parts", parts))
        sendJson(JSONObject().put("clientContent", JSONObject().put("turns", turns).put("turnComplete", true)))
    }

    private fun geminiSetup(): JSONObject {
        val gen = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", cfg.geminiLiveVoice.ifBlank { "Kore" })
                    )
                )
            )
            // Tắt thinking — tránh log/phát "**Interpreting Ambiguity**" làm nhiễu hội thoại.
            .put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        // thinkingBudget=0: model không dump thought text.
        var modelId = cfg.geminiLiveModel.removePrefix("models/").trim()
        if (modelId.isEmpty() ||
            modelId.contains("preview-native-audio-dialog") ||
            modelId == "gemini-2.5-flash-preview-native-audio-dialog"
        ) {
            modelId = "gemini-2.5-flash-native-audio-preview-12-2025"
        }
        val model = "models/$modelId"
        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", DirectAiTools.geminiFunctionDecls())
        )
        val setup = JSONObject()
            .put("model", model)
            .put("generationConfig", gen)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstructions())))
            )
            .put("tools", tools)
            .put("outputAudioTranscription", JSONObject())
            .put("inputAudioTranscription", JSONObject().also { ia ->
                cfg.sttLanguage()?.let { lang ->
                    ia.put("languageCodes", JSONArray().put(lang))
                }
            })
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
        // Server VAD: kết thúc câu nhanh hơn (tránh chờ 10–30s mới STT).
        if (geminiServerVad) {
            setup.put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("disabled", false)
                        .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                        .put("prefixPaddingMs", 200)
                        .put("silenceDurationMs", 700)
                )
            )
        } else {
            setup.put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject().put("disabled", true)
                )
            )
        }
        Log.i(TAG, "[Gemini] setup model=$model")
        return JSONObject().put("setup", setup)
    }

    // ─── Pipeline ───────────────────────────────────────────────────

    private fun appendPipeline(frame: ByteArray) {
        synchronized(pipelineLock) {
            var total = pipelineBuf.sumOf { it.size }
            if (total + frame.size < 32000 * 30) {
                pipelineBuf.add(frame.copyOf())
            }
        }
        noteEnergy(frame)
    }

    private fun runPipelineText(text: String) {
        responding = true
        try {
            val reply = PipelineHttp.chatWithTools(cfg, text) { name, args ->
                val r = DirectAiTools.execute(name, args)
                if (r.end) endAfterTurn = true
                r.output
            }
            if (reply.isNotBlank()) {
                val speak = DirectAiEmotion.applyFromTaggedSpeech(reply)
                Log.i(TAG, "pipeline LLM: \"${speak.take(80)}\"")
                val pcm = PipelineHttp.tts(cfg, speak)
                if (pcm != null && pcm.isNotEmpty()) player.write(pcm)
            }
        } catch (e: Exception) {
            Log.e(TAG, "pipeline text: ${e.message}")
        } finally {
            responding = false
            if (endAfterTurn) {
                markConversationEnded("pipeline-text")
            }
            if (!player.isPlaying()) {
                mainHandler.post { onTtsStoppedRestartMic?.invoke() }
            }
        }
    }

    private fun runPipelinePcm(pcm16k: ByteArray) {
        responding = true
        try {
            if (pcm16k.size < 3200) {
                Log.i(TAG, "pipeline: utterance too short")
                return
            }
            val text = PipelineHttp.transcribe(cfg, pcm16k)
            Log.i(TAG, "pipeline STT: \"$text\"")
            if (text.isBlank()) return
            val reply = PipelineHttp.chatWithTools(cfg, text) { name, args ->
                val r = DirectAiTools.execute(name, args)
                if (r.end) endAfterTurn = true
                r.output
            }
            if (reply.isBlank()) return
            val speak = DirectAiEmotion.applyFromTaggedSpeech(reply)
            Log.i(TAG, "pipeline LLM: \"${speak.take(80)}\"")
            val out = PipelineHttp.tts(cfg, speak) ?: return
            player.write(out)
        } catch (e: Exception) {
            Log.e(TAG, "pipeline: ${e.message}", e)
        } finally {
            responding = false
            if (endAfterTurn) {
                markConversationEnded("pipeline-pcm")
            }
            if (!player.isPlaying()) {
                mainHandler.post { onTtsStoppedRestartMic?.invoke() }
            }
        }
    }

    // ─── WebSocket connect ──────────────────────────────────────────

    private fun ensureConnected() {
        if (backend == AiBackend.PIPELINE) {
            channelOpen = true
            return
        }
        if (ws != null && channelOpen) return
        if (!connecting.compareAndSet(false, true)) return
        cfg = AiBackendSettings.config()
        val key = when (backend) {
            AiBackend.GEMINI -> cfg.geminiApiKey
            AiBackend.GROK -> cfg.xaiApiKey
            else -> cfg.apiKey
        }
        if (key.isBlank()) {
            Log.e(TAG, "[$backend] missing API key")
            connecting.set(false)
            return
        }
        val url = if (backend == AiBackend.GEMINI) GEMINI_LIVE_URL else realtimeUrl()
        val reqBuilder = Request.Builder().url(url)
        when (backend) {
            AiBackend.GEMINI -> reqBuilder.header("x-goog-api-key", key)
            else -> {
                reqBuilder.header("Authorization", "Bearer $key")
                if (backend == AiBackend.OPENAI && cfg.realtimeModel.contains("preview", ignoreCase = true)) {
                    reqBuilder.header("OpenAI-Beta", "realtime=v1")
                }
            }
        }
        Log.i(TAG, "[$backend] dial $url")
        ws = http.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connecting.set(false)
                when (backend) {
                    AiBackend.GEMINI -> sendJson(geminiSetup(), bootstrap = true)
                    AiBackend.OPENAI, AiBackend.GROK -> sendJson(realtimeSessionUpdate(), bootstrap = true)
                    else -> {}
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerText(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerText(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                channelOpen = false
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                channelOpen = false
                val wasOurs = ws === webSocket
                if (wasOurs) ws = null
                Log.i(TAG, "[$backend] ws closed $code $reason")
                // closeWs() đã null ws trước close → wasOurs=false → không reconnect khi dispose.
                if (wasOurs) onWsDropped("closed:$code")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connecting.set(false)
                channelOpen = false
                val wasOurs = ws === webSocket
                if (wasOurs) ws = null
                val body = try {
                    response?.body()?.string()?.take(240)
                } catch (_: Exception) {
                    null
                }
                Log.e(TAG, "[$backend] ws fail: ${t.message} http=${response?.code()} $body")
                if (wasOurs) onWsDropped("fail:${t.message}")
            }
        })
    }

    private fun handleServerText(text: String) {
        val j = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        when (backend) {
            AiBackend.GEMINI -> handleGemini(j)
            AiBackend.OPENAI, AiBackend.GROK -> handleRealtime(j)
            else -> {}
        }
    }

    private fun handleRealtime(j: JSONObject) {
        when (j.optString("type")) {
            "session.updated" -> {
                channelOpen = true
                Log.i(TAG, "[$backend] session ready (tools=${DirectAiTools.realtimeTools().length()})")
                flushPending()
                if (pendingWakeGreet) {
                    dispatchWakeGreetIfNeeded()
                } else if (wantListen && !responding) {
                    startListenTurn()
                }
                mainHandler.post {
                    try {
                        readyCb?.invoke()
                    } catch (_: Exception) {
                    }
                }
            }
            "input_audio_buffer.speech_stopped" -> {
                listening = false
                responding = true
                lastUserSpokeMs = System.currentTimeMillis()
                cancelIdleNudgeWatch("realtime speech_stopped")
            }
            "response.output_audio.delta", "response.audio.delta" -> {
                val b64 = j.optString("delta").ifBlank { j.optString("audio") }
                if (b64.isNotBlank()) {
                    val pcm = Base64.decode(b64, Base64.DEFAULT)
                    if (pcm.isNotEmpty()) player.write(pcm)
                }
            }
            "response.audio_transcript.delta",
            "response.output_audio_transcript.delta",
            "response.output_text.delta",
            "response.text.delta" -> {
                val d = j.optString("delta").ifBlank { j.optString("text") }
                if (d.isNotEmpty()) {
                    realtimeTtsBuf.append(d)
                    maybeApplyRealtimeTaggedEmotion()
                }
            }
            "response.created", "response.output_item.added" -> {
                // lượt mới — cho phép emotion tag / tool lại
                if (j.optString("type") == "response.created") {
                    realtimeTtsBuf.setLength(0)
                    realtimeEmotionAppliedThisTurn = false
                }
            }
            "response.function_call_arguments.done" -> {
                val callId = j.optString("call_id")
                val name = j.optString("name")
                val args = j.optString("arguments")
                Thread({
                    val r = DirectAiTools.execute(name, args)
                    if (r.end) endAfterTurn = true
                    sendJson(
                        JSONObject()
                            .put("type", "conversation.item.create")
                            .put(
                                "item",
                                JSONObject()
                                    .put("type", "function_call_output")
                                    .put("call_id", callId)
                                    .put("output", r.output)
                            )
                    )
                    if (!r.end || !player.isPlaying()) {
                        pendingFollowUp = true
                    }
                }, "rt-tool").start()
            }
            "response.done" -> {
                maybeApplyRealtimeTaggedEmotion()
                realtimeTtsBuf.setLength(0)
                responding = false
                if (pendingFollowUp && !endAfterTurn) {
                    pendingFollowUp = false
                    responding = true
                    sendJson(JSONObject().put("type", "response.create"))
                } else {
                    listening = false
                    pendingFollowUp = false
                    if (endAfterTurn) {
                        markConversationEnded("realtime-done")
                    }
                }
            }
            "error" -> {
                val err = j.optJSONObject("error")
                val code = err?.optString("code").orEmpty()
                val msg = err?.optString("message").orEmpty()
                if (code == "response_cancel_not_active" || code == "conversation_already_has_active_response") {
                    return
                }
                Log.e(TAG, "[$backend] error: ${msg.ifBlank { j.toString() }}")
                // Commit rỗng sau ting/echo — đừng kẹt responding; clear + nghe lại.
                if (msg.contains("buffer too small", ignoreCase = true) ||
                    code.contains("buffer", ignoreCase = true)
                ) {
                    responding = false
                    speechSeen = false
                    lastLoudMs = 0L
                    pcmBytesAfterMicOpen = 0
                    sendJson(JSONObject().put("type", "input_audio_buffer.clear"))
                    if (wantListen && !disposed && !musicOnly && !endAfterTurn) {
                        listening = true
                        utterStartMs = System.currentTimeMillis()
                        armIdleNudgeWatch("recover buffer-too-small")
                    }
                }
            }
        }
    }

    private fun handleGemini(j: JSONObject) {
        if (j.has("setupComplete")) {
            channelOpen = true
            wsReconnectAttempts = 0
            cancelWsReconnect()
            Log.i(TAG, "[Gemini] session ready (tools=${DirectAiTools.geminiFunctionDecls().length()})")
            flushPending()
            if (pendingWakeGreet) {
                dispatchWakeGreetIfNeeded()
            } else if (wantListen && !responding) {
                // Chỉ reopenMic — tránh startListenTurn + reopen = double ting.
                reopenMicAfterReconnect()
            }
            mainHandler.post {
                try {
                    readyCb?.invoke()
                } catch (_: Exception) {
                }
            }
            return
        }
        if (j.has("goAway") || j.has("error")) {
            Log.e(TAG, "[Gemini] server: ${j.toString().take(300)}")
            return
        }
        // Tool calls from Gemini Live
        val toolCall = j.optJSONObject("toolCall")
        if (toolCall != null) {
            val calls = toolCall.optJSONArray("functionCalls") ?: return
            Thread({
                val responses = JSONArray()
                var end = false
                for (i in 0 until calls.length()) {
                    val c = calls.optJSONObject(i) ?: continue
                    val id = c.optString("id")
                    val name = c.optString("name")
                    val args = c.optJSONObject("args")?.toString() ?: "{}"
                    val r = DirectAiTools.execute(name, args)
                    if (r.end) end = true
                    responses.put(
                        JSONObject()
                            .put("id", id)
                            .put("name", name)
                            .put("response", JSONObject().put("result", r.output))
                    )
                }
                sendJson(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)))
                if (end) {
                    endAfterTurn = true
                    listening = false
                }
            }, "gl-tool").start()
            return
        }
        val sc = j.optJSONObject("serverContent") ?: return
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            appendGeminiTranscript(stt = true, chunk = it)
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            if (!isGeminiThoughtText(it)) {
                geminiTtsFromOutputTx = true
                appendGeminiTranscript(stt = false, chunk = it)
                // Tag [emo:…] nếu model ghi kèm text — map sớm (tool vẫn là chính).
                val snap = synchronized(geminiTranscriptLock) { geminiTtsBuf.toString() }
                val emo = DirectAiEmotion.parseAndStrip(snap).emotion
                if (!emo.isNullOrBlank()) DirectAiEmotion.apply(emo, forceFromTool = true)
            }
        }
        if (sc.optBoolean("interrupted")) {
            flushGeminiTranscripts("interrupted")
            // Echo mic hay kích interrupt — chỉ dừng TTS, mở mic sau mute ngắn (không restart HAL).
            player.forceStop()
            responding = false
            geminiActivityOpen = false
            if (wantListen) {
                startListenTurn()
                ignoreMicUntilMs = System.currentTimeMillis() + TING_MIC_MUTE_MS
            }
            return
        }
        val mt = sc.optJSONObject("modelTurn")
        if (mt != null) {
            val parts = mt.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    if (p.optBoolean("thought", false)) continue
                    val text = p.optString("text")
                    if (text.isNotEmpty()) {
                        if (isGeminiThoughtText(text)) {
                            Log.d(TAG, "[Gemini] skip thought (${text.trim().take(36)}…)")
                        } else if (!geminiTtsFromOutputTx) {
                            // Fallback khi model không gửi outputTranscription.
                            appendGeminiTranscript(stt = false, chunk = text)
                        }
                    }
                    val inline = p.optJSONObject("inlineData") ?: continue
                    val data = inline.optString("data")
                    if (data.isBlank()) continue
                    val pcm = Base64.decode(data, Base64.DEFAULT)
                    if (pcm.isEmpty()) continue
                    val mime = inline.optString("mimeType")
                    val hz = parsePcmRate(mime, RT_RATE)
                    if (geminiActivityOpen) {
                        geminiActivityOpen = false
                        sendJson(JSONObject().put("realtimeInput", JSONObject().put("activityEnd", JSONObject())))
                    }
                    responding = true
                    listening = false
                    awaitingModelResponse = false
                    pendingRecoverUtterance = ""
                    ttsPcmBytesThisTurn += pcm.size
                    if (ttsPcmBytesThisTurn == pcm.size) {
                        Log.i(TAG, "[Gemini] TTS pcm first chunk ${pcm.size}B mime=$mime rate=$hz")
                    }
                    player.write(pcm, hz)
                }
            }
        }
        if (sc.optBoolean("generationComplete") || sc.optBoolean("turnComplete")) {
            val gen = sc.optBoolean("generationComplete")
            val turn = sc.optBoolean("turnComplete")
            flushGeminiTranscripts(if (turn) "turnComplete" else "genComplete")
            Log.i(
                TAG,
                "[Gemini] turnComplete=$turn genComplete=$gen ttsBytes=$ttsPcmBytesThisTurn playing=${player.isPlaying()}"
            )
            // Báo player: hết stream → drain rồi onStopped → mở mic
            if (gen || turn) {
                player.markStreamEnded()
            }
            if (endAfterTurn) {
                markConversationEnded("gemini-turn")
            } else if (!player.isPlaying() && ttsPcmBytesThisTurn == 0 && !listening) {
                // Không có audio (chỉ text) — mở mic; bỏ qua nếu player-stop đã mở
                responding = false
                openMicAfterTts("no-audio-turn")
            }
        }
    }

    /** Gemini đẩy transcription từng token — gom buffer, log 1 dòng khi hết lượt. */
    private fun appendGeminiTranscript(stt: Boolean, chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(geminiTranscriptLock) {
            val buf = if (stt) geminiSttBuf else geminiTtsBuf
            // Token có thể đã có khoảng trắng đầu; nếu không và buffer chưa trống thì chèn space.
            if (buf.isNotEmpty() && !chunk.first().isWhitespace() && !buf.last().isWhitespace()) {
                buf.append(' ')
            }
            buf.append(chunk)
        }
    }

    private fun flushGeminiTranscripts(reason: String) {
        val stt: String
        val tts: String
        synchronized(geminiTranscriptLock) {
            stt = geminiSttBuf.toString().trim().replace(Regex("\\s+"), " ")
            tts = geminiTtsBuf.toString().trim().replace(Regex("\\s+"), " ")
            geminiSttBuf.setLength(0)
            geminiTtsBuf.setLength(0)
        }
        geminiTtsFromOutputTx = false
        if (stt.isNotEmpty()) {
            Log.i(TAG, "[Gemini] STT: \"$stt\"")
            noteUserSpoke(stt)
        }
        if (tts.isNotEmpty()) {
            val cleaned = DirectAiEmotion.applyFromTaggedSpeech(tts)
            Log.i(TAG, "[Gemini] TTS-text: \"$cleaned\"")
        }
    }

    private fun maybeApplyRealtimeTaggedEmotion() {
        if (realtimeEmotionAppliedThisTurn) return
        val raw = realtimeTtsBuf.toString()
        if (raw.isBlank()) return
        val p = DirectAiEmotion.parseAndStrip(raw)
        if (p.emotion.isNullOrBlank()) return
        realtimeEmotionAppliedThisTurn = true
        DirectAiEmotion.apply(p.emotion, forceFromTool = true)
        if (DirectAiEmotion.isEmotionOnlySpill(raw)) {
            Log.w(TAG, "[$backend] transcript emotion-spill (prompt should prevent speak): \"${raw.trim().take(40)}\"")
        }
    }

    private fun isGeminiThoughtText(text: String): Boolean {
        val t = text.trim()
        if (t.startsWith("**")) return true
        val lower = t.lowercase()
        return lower.contains("interpreting") ||
            lower.contains("clarifying") ||
            lower.contains("acknowledging") ||
            lower.contains("seeking clarification") ||
            lower.contains("grappling with")
    }

    private fun parsePcmRate(mime: String?, fallback: Int): Int {
        if (mime.isNullOrBlank()) return fallback
        val m = Regex("""rate\s*=\s*(\d+)""", RegexOption.IGNORE_CASE).find(mime)
        val hz = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return fallback
        return if (hz in 8000..48000) hz else fallback
    }

    private fun isAudioPayload(obj: JSONObject): Boolean {
        val ri = obj.optJSONObject("realtimeInput")
        if (ri != null && ri.has("audio")) return true
        val t = obj.optString("type")
        return t == "input_audio_buffer.append"
    }

    private fun sendJson(obj: JSONObject, bootstrap: Boolean = false) {
        val payload = obj.toString()
        val s = ws
        if (bootstrap && s != null) {
            try {
                if (!s.send(payload)) Log.w(TAG, "send bootstrap: WS queue full")
            } catch (e: Exception) {
                Log.w(TAG, "send bootstrap: ${e.message}")
            }
            return
        }
        if (s == null || !channelOpen) {
            if (isAudioPayload(obj)) return
            if (s == null) ensureConnected()
            synchronized(pendingLock) {
                if (pendingOut.size < 48) pendingOut.addLast(payload)
            }
            return
        }
        try {
            if (!s.send(payload)) {
                wsSendFailStreak++
                if (wsSendFailStreak == 1 || wsSendFailStreak % 25 == 0) {
                    Log.w(TAG, "WS send queue full (drop×$wsSendFailStreak) – PCM/TTS có thể mất")
                }
            } else {
                wsSendFailStreak = 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "send: ${e.message}")
        }
    }

    private fun flushPending() {
        val s = ws ?: return
        synchronized(pendingLock) {
            while (pendingOut.isNotEmpty()) {
                try {
                    s.send(pendingOut.removeFirst())
                } catch (e: Exception) {
                    Log.w(TAG, "flush: ${e.message}")
                    break
                }
            }
        }
    }

    private fun closeWs(reason: String) {
        // Đóng chủ động (dispose / forceReconnect) — không schedule reconnect từ onClosed.
        cancelWsReconnect()
        val s = ws
        ws = null
        channelOpen = false
        connecting.set(false)
        synchronized(pendingLock) { pendingOut.clear() }
        try {
            s?.close(1000, reason)
        } catch (_: Exception) {
        }
    }
}
