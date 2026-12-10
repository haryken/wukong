package com.ubtrobot.mini.speech.framework.demo

import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.selfcontrol.SelfControlGameSpeak
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hành động ngẫu nhiên **chỉ khi không giao tiếp** (không mic/TTS/nhạc/phiên chat):
 * - Thỉnh thoảng: FART / DOZE / BURP / SNEEZE
 * - Đứng chờ đủ lâu → ngồi nghỉ + TTS tiếng Việt (không dùng skill POWER_SAVING tiếng Trung)
 *
 * Khi đang chat / backend Direct AI (OpenAI/Grok/Gemini/Pipeline): không chạy scheduler này.
 */
object IdleAmbientSkillScheduler {
    private const val TAG = "IdleAmbientSkill"
    private const val MIN_GAP_MS = 55_000L
    private const val MAX_GAP_MS = 140_000L
    private const val INITIAL_DELAY_MS = 40_000L
    private const val POWER_SAVING_AFTER_IDLE_MS = 270_000L
    private const val POWER_SAVING_COOLDOWN_MS = 600_000L
    /** Sau khi hết chat — chờ thêm rồi mới ambient. */
    private const val IDLE_GRACE_AFTER_CHAT_MS = 120_000L
    /** Skill FART/DOZE/BURP/SNEEZE chạy tối đa cỡ này — giao tiếp trong khoảng đó thì dừng skill. */
    private const val AMBIENT_SKILL_MAX_MS = 20_000L
    private const val SIT_HOLD_MS = 9_000L

    private const val VI_SIT = "Mình ngồi nghỉ một chút nhé."
    private const val VI_STAND = "Đứng dậy thôi nào."

    private val SHORT_SKILL_CANDIDATES = arrayOf(
        arrayOf("FART", "BREAK_WIND", "break_wind"),
        arrayOf("DOZE", "doze"),
        arrayOf("BURP", "burp"),
        arrayOf("SNEEZE", "sneeze")
    )

    private val random = Random()
    private val started = AtomicBoolean(false)
    private val exec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "IdleAmbientSkill").apply { isDaemon = true }
    }
    @Volatile private var future: ScheduledFuture<*>? = null
    @Volatile private var sessionProvider: (() -> XiaozhiSessionApi?)? = null
    @Volatile private var idleSinceMs = 0L
    @Volatile private var lastPowerSavingAtMs = 0L
    @Volatile private var lastCommunicatingAtMs = 0L
    @Volatile private var restInProgress = false
    @Volatile private var ambientSkillName: String? = null
    @Volatile private var ambientSkillStartMs = 0L

    fun start(sessionProvider: () -> XiaozhiSessionApi?) {
        this.sessionProvider = sessionProvider
        if (!started.compareAndSet(false, true)) {
            Log.i(TAG, "already started")
            return
        }
        Log.i(
            TAG,
            "start – ambient chỉ khi KHÔNG giao tiếp; gap ${MIN_GAP_MS / 1000}–${MAX_GAP_MS / 1000}s; " +
                "ngồi nghỉ VI sau idle ${POWER_SAVING_AFTER_IDLE_MS / 1000}s; grace sau chat ${IDLE_GRACE_AFTER_CHAT_MS / 1000}s"
        )
        scheduleNext(INITIAL_DELAY_MS)
    }

    fun stop() {
        started.set(false)
        future?.cancel(false)
        future = null
        restInProgress = false
        idleSinceMs = 0L
        Log.i(TAG, "stopped")
    }

    @JvmStatic
    fun noteCommunicating() {
        val now = System.currentTimeMillis()
        lastCommunicatingAtMs = now
        idleSinceMs = 0L
        val running = ambientSkillName
        if (running != null) {
            ambientSkillName = null
            if (now - ambientSkillStartMs < AMBIENT_SKILL_MAX_MS) {
                Log.i(TAG, "đang giao tiếp → dừng idle ambient $running")
                exec.execute {
                    try {
                        MiniRobotActionInvoker.stopIdleAmbientSkill(running)
                    } catch (t: Throwable) {
                        Log.w(TAG, "stop $running: ${t.message}")
                    }
                }
            }
        }
        try {
            FaceGreetController.noteConversation()
        } catch (_: Throwable) {
        }
    }

    private fun scheduleNext(delayMs: Long) {
        if (!started.get()) return
        future?.cancel(false)
        future = exec.schedule({
            tryTick()
            scheduleNext(nextGapMs())
        }, delayMs.coerceAtLeast(5_000L), TimeUnit.MILLISECONDS)
    }

    private fun nextGapMs(): Long {
        val span = (MAX_GAP_MS - MIN_GAP_MS).coerceAtLeast(1L)
        return MIN_GAP_MS + (random.nextLong() % span + span) % span
    }

    private fun tryTick() {
        if (!started.get()) return
        if (restInProgress) return
        if (!isIdleStandby()) {
            if (idleSinceMs != 0L) {
                Log.d(TAG, "skip ambient – đang giao tiếp / chưa idle")
            }
            idleSinceMs = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (idleSinceMs == 0L) {
            idleSinceMs = now
            Log.d(TAG, "bắt đầu đếm đứng chờ (không giao tiếp)")
        }
        val idleFor = now - idleSinceMs
        val powerReady = idleFor >= POWER_SAVING_AFTER_IDLE_MS
                && now - lastPowerSavingAtMs >= POWER_SAVING_COOLDOWN_MS

        if (powerReady) {
            if (playIdleRestVietnamese()) {
                lastPowerSavingAtMs = now
                return
            }
            Log.w(TAG, "ngồi nghỉ VI thất bại – fallback ambient ngắn")
        }

        val group = SHORT_SKILL_CANDIDATES[random.nextInt(SHORT_SKILL_CANDIDATES.size)]
        if (!tryPlayCandidates(group, "short")) {
            Log.w(TAG, "idle ambient thất bại pool=${group.joinToString("/")}")
        }
    }

    /**
     * Ngồi / đứng bằng StandUpApi (mute SFX Trung của skill POWER_SAVING) + Google TTS tiếng Việt.
     */
    private fun playIdleRestVietnamese(): Boolean {
        if (!isIdleStandby()) return false
        restInProgress = true
        try {
            MiniRobotActionInvoker.suppressLlmEmotionForRobotAction(45_000L)
            // Tắt SFX hệ thống (skill/ROM tiếng Trung khi ngồi/đứng).
            MiniRobotActionInvoker.beginTryoutSfxMute(14_000L)
            MiniRobotActionInvoker.performSitDownSync()
            SelfControlGameSpeak.speak(VI_SIT, "vi")
            Log.i(TAG, "idle rest VI → ngồi + \"$VI_SIT\"")
            exec.schedule({
                try {
                    if (!started.get()) return@schedule
                    // Nếu đã có người đánh thức / chat lại → chỉ đứng, không nói chen.
                    val stillIdle = isIdleStandby()
                    MiniRobotActionInvoker.beginTryoutSfxMute(10_000L)
                    MiniRobotActionInvoker.performStandUpSync()
                    if (stillIdle) {
                        SelfControlGameSpeak.speak(VI_STAND, "vi")
                        Log.i(TAG, "idle rest VI → đứng + \"$VI_STAND\"")
                    } else {
                        Log.i(TAG, "idle rest VI → đứng (bỏ TTS — đã có giao tiếp)")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "stand after rest: ${e.message}")
                } finally {
                    restInProgress = false
                }
            }, SIT_HOLD_MS, TimeUnit.MILLISECONDS)
            return true
        } catch (e: Exception) {
            restInProgress = false
            Log.w(TAG, "playIdleRestVietnamese: ${e.message}")
            return false
        }
    }

    private fun tryPlayCandidates(names: Array<String>, tag: String): Boolean {
        if (!isIdleStandby()) return false
        for (name in names) {
            // Wake/TTS có thể vừa tới giữa các lần thử.
            if (!isIdleStandby()) return false
            try {
                MiniRobotActionInvoker.suppressLlmEmotionForRobotAction(20_000L)
                val ok = MiniRobotActionInvoker.tryStartSkillApiOnly(name)
                if (ok) {
                    ambientSkillName = name
                    ambientSkillStartMs = System.currentTimeMillis()
                    Log.i(TAG, "idle ambient [$tag] → $name (không giao tiếp)")
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "try $name: ${e.message}")
            }
        }
        return false
    }

    /**
     * Idle = không giao tiếp: không phiên chat, không TTS/chào/wake gần, không nhạc/QR/explore,
     * và đã qua grace sau chat.
     * Direct AI: luôn coi là không idle (tránh FART/DOZE chen khi đang dùng OpenAI/Grok/Gemini/Pipeline).
     */
    private fun isIdleStandby(): Boolean {
        val now = System.currentTimeMillis()
        try {
            val b = com.ubtrobot.mini.speech.framework.demo.directai.AiBackendSettings.backend()
            if (com.ubtrobot.mini.speech.framework.demo.directai.AiBackend.isDirect(b)) {
                lastCommunicatingAtMs = now
                return false
            }
        } catch (_: Throwable) {
        }
        try {
            if (SelfControlGameSpeak.isSpeaking()) {
                lastCommunicatingAtMs = now
                return false
            }
        } catch (_: Throwable) {
        }
        try {
            if (OttoMusicPlayer.isPlaying()) {
                lastCommunicatingAtMs = now
                return false
            }
        } catch (_: Throwable) {
        }
        try {
            if (ActivationEyeDisplay.isQrShowing()) return false
            if (ActivationEyeDisplay.isMusicExpressActive()) {
                lastCommunicatingAtMs = now
                return false
            }
        } catch (_: Throwable) {
        }
        try {
            if (ExploreModeController.isActive()) {
                lastCommunicatingAtMs = now
                return false
            }
        } catch (_: Throwable) {
        }
        val session = try {
            sessionProvider?.invoke()
        } catch (_: Throwable) {
            null
        }
        if (session != null) {
            try {
                if (session.isConversationActive()
                    || session.isAudioChannelOpened()
                    || session.isPlaybackOrGreetingActive()
                    || session.wasWakeHandledRecently()
                ) {
                    lastCommunicatingAtMs = now
                    return false
                }
            } catch (_: Throwable) {
            }
        }
        if (lastCommunicatingAtMs != 0L && now - lastCommunicatingAtMs < IDLE_GRACE_AFTER_CHAT_MS) {
            return false
        }
        return true
    }
}
