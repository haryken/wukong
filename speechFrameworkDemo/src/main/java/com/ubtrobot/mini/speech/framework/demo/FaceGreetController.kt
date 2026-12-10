package com.ubtrobot.mini.speech.framework.demo

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ubtech.utilcode.utils.Utils
import com.ubtrobot.mini.speech.framework.demo.selfcontrol.FaceGreetSettings
import com.ubtrobot.mini.speech.framework.demo.selfcontrol.SelfControlGameSpeak
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WireOS face_greet port: khi idle, [faceDetect] thấy người (arrival sau ≥60s không thấy)
 * → wake AI + detect "xin chào" → TTS chào → mở mic.
 *
 * Không dùng findFace/faceTrack (quay đầu) — chỉ poll faceDetect ngắn.
 */
object FaceGreetController {
    private const val TAG = "FaceGreet"
    private const val ABSENT_GAP_MS = 60_000L
    private const val QUIET_AFTER_TALK_MS = 30_000L
    private const val POLL_GAP_MS = 2_500L
    private const val DETECT_TIMEOUT_SEC = 3
    private const val DETECT_WAIT_MS = 5_000L
    /** Giữ slot greeting trong lúc TTS chào chạy (tránh double-trigger). */
    private const val GREETING_HOLD_MS = 12_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val started = AtomicBoolean(false)
    private val loopRunning = AtomicBoolean(false)

    @Volatile private var sessionProvider: (() -> XiaozhiSessionApi?)? = null
    @Volatile private var lastSeenMs = 0L
    @Volatile private var lastGreetMs = 0L
    @Volatile private var lastTalkMs = 0L
    @Volatile private var greeting = false
    @Volatile private var sauronOk: Boolean? = null

    fun sauronFaceApiAvailable(): Boolean {
        sauronOk?.let { return it }
        return try {
            Class.forName("com.ubtechinc.sauron.api.FaceApi")
            true.also { sauronOk = it }
        } catch (_: ClassNotFoundException) {
            false.also { sauronOk = it }
        }
    }

    fun start(sessionProvider: () -> XiaozhiSessionApi?) {
        this.sessionProvider = sessionProvider
        FaceGreetSettings.init(
            try {
                Utils.getContext().applicationContext
            } catch (_: Throwable) {
                return
            }
        )
        if (!started.compareAndSet(false, true)) {
            ensureLoop()
            return
        }
        Log.i(TAG, "start – faceDetect poll; absent=${ABSENT_GAP_MS / 1000}s quiet=${QUIET_AFTER_TALK_MS / 1000}s")
        ensureLoop()
    }

    fun stop() {
        started.set(false)
        loopRunning.set(false)
        greeting = false
        Log.i(TAG, "stopped")
    }

    fun onSettingsChanged() {
        if (!started.get()) return
        ensureLoop()
    }

    /** Gọi cùng chỗ noteCommunicating — chặn chào ngay sau wake/chat. */
    @JvmStatic
    fun noteConversation() {
        lastTalkMs = System.currentTimeMillis()
    }

    private fun ensureLoop() {
        if (!started.get()) return
        if (!FaceGreetSettings.isEnabled()) {
            loopRunning.set(false)
            Log.i(TAG, "disabled — pause poll")
            return
        }
        if (!loopRunning.compareAndSet(false, true)) return
        Thread({
            Log.i(TAG, "poll loop on (sauron=${sauronFaceApiAvailable()})")
            while (started.get() && FaceGreetSettings.isEnabled() && loopRunning.get()) {
                try {
                    pollOnce()
                } catch (t: Throwable) {
                    Log.w(TAG, "poll: ${t.message}")
                }
                try {
                    Thread.sleep(POLL_GAP_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
            loopRunning.set(false)
            Log.i(TAG, "poll loop off")
        }, "FaceGreetPoll").apply { isDaemon = true }.start()
    }

    private fun pollOnce() {
        if (greeting) return
        if (!FaceGreetSettings.isEnabled()) return
        if (busyReason() != null) return
        if (!sauronFaceApiAvailable()) return

        val found = faceDetectOnce()
        if (!found) return
        onFaceObserved()
    }

    private fun onFaceObserved() {
        val now = System.currentTimeMillis()
        val arrived = lastSeenMs == 0L || now - lastSeenMs >= ABSENT_GAP_MS
        lastSeenMs = now
        if (!arrived) return
        if (greeting) return
        if (lastTalkMs != 0L && now - lastTalkMs < QUIET_AFTER_TALK_MS) return
        val busy = busyReason()
        if (busy != null) {
            Log.d(TAG, "arrival skip ($busy)")
            return
        }
        val everyMs = FaceGreetSettings.everyMs()
        if (everyMs > 0 && lastGreetMs != 0L) {
            val left = everyMs - (now - lastGreetMs)
            if (left > 0) {
                Log.i(TAG, "arrival skip cooldown ${left / 1000}s")
                return
            }
        }
        if (!FaceGreetSettings.isEnabled()) return
        greeting = true
        Log.i(TAG, "face arrived — wake + detect xin chào")
        mainHandler.post {
            var ok = false
            try {
                noteConversation()
                IdleAmbientSkillScheduler.noteCommunicating()
                ok = DemoSpeech.triggerFaceGreetWake()
            } catch (t: Throwable) {
                Log.e(TAG, "trigger wake: ${t.message}", t)
            }
            if (ok) {
                lastGreetMs = System.currentTimeMillis()
            }
            mainHandler.postDelayed({
                greeting = false
            }, if (ok) GREETING_HOLD_MS else 500L)
        }
    }

    private fun busyReason(): String? {
        try {
            if (SelfControlGameSpeak.isSpeaking()) return "game speak"
        } catch (_: Throwable) {
        }
        try {
            if (OttoMusicPlayer.isPlaying()) return "music"
        } catch (_: Throwable) {
        }
        try {
            if (ActivationEyeDisplay.isQrShowing()) return "QR"
            if (ActivationEyeDisplay.isMusicExpressActive()) return "music eyes"
        } catch (_: Throwable) {
        }
        try {
            if (ExploreModeController.isActive()) return "explore"
        } catch (_: Throwable) {
        }
        val session = try {
            sessionProvider?.invoke()
        } catch (_: Throwable) {
            null
        }
        if (session != null) {
            try {
                if (session.isInFirstGreetingPhase()) return "first greeting"
                if (session.isPlaybackOrGreetingActive()) return "TTS/greet"
                if (session.wasWakeHandledRecently()) return "wake recent"
                if (session.isConversationActive()) return "conversation"
            } catch (_: Throwable) {
            }
        }
        if (lastTalkMs != 0L && System.currentTimeMillis() - lastTalkMs < QUIET_AFTER_TALK_MS) {
            return "quiet after talk"
        }
        return null
    }

    /**
     * FaceApi.faceDetect(timeoutSec) qua reflection (Sauron có thể thiếu trên APK).
     * @return true nếu có ≥1 FaceInfo
     */
    private fun faceDetectOnce(): Boolean {
        val latch = CountDownLatch(1)
        val hit = AtomicBoolean(false)
        val fail = AtomicBoolean(false)
        mainHandler.post {
            try {
                val apiCl = Class.forName("com.ubtechinc.sauron.api.FaceApi")
                val api = apiCl.getMethod("get").invoke(null)
                val listenerCl = Class.forName("com.ubtrobot.commons.ResponseListener")
                val listener = Proxy.newProxyInstance(
                    listenerCl.classLoader,
                    arrayOf(listenerCl)
                ) { _, method, args ->
                    when (method.name) {
                        "onResponseSuccess" -> {
                            val list = args?.getOrNull(0)
                            val n = when (list) {
                                is Collection<*> -> list.size
                                is Array<*> -> list.size
                                else -> if (list != null) 1 else 0
                            }
                            if (n > 0) hit.set(true)
                            latch.countDown()
                        }
                        "onFailure" -> {
                            fail.set(true)
                            latch.countDown()
                        }
                    }
                    null
                }
                apiCl.getMethod("faceDetect", Int::class.javaPrimitiveType, listenerCl)
                    .invoke(api, DETECT_TIMEOUT_SEC, listener)
            } catch (t: Throwable) {
                Log.w(TAG, "faceDetect setup: ${t.message}")
                sauronOk = false
                fail.set(true)
                latch.countDown()
            }
        }
        return try {
            if (!latch.await(DETECT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                Log.d(TAG, "faceDetect timeout wait")
                false
            } else {
                hit.get()
            }
        } catch (_: InterruptedException) {
            false
        }
    }
}
