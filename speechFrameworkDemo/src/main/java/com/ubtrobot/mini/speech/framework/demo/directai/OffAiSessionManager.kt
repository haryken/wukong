package com.ubtrobot.mini.speech.framework.demo.directai

import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.XiaozhiSessionApi

/**
 * Tắt AI cloud (tương đương chọn Vosk trên WireOS): wake vẫn chạy, không gửi mic lên server.
 */
class OffAiSessionManager : XiaozhiSessionApi {
    companion object {
        private const val TAG = "OffAiSession"
    }

    @Volatile private var readyCb: (() -> Unit)? = null
    @Volatile private var lastWakeMs = 0L

    override fun getTransportLabel(): String = "Off (local)"
    override fun isInFirstGreetingPhase(): Boolean = false
    override fun isPlaybackOrGreetingActive(): Boolean = false
    override fun isConversationActive(): Boolean = false
    override fun isAcceptingServerPcm(): Boolean = false
    override fun setOnWebSocketSessionReady(callback: () -> Unit) {
        readyCb = callback
        try {
            callback()
        } catch (_: Exception) {
        }
    }
    override fun forceStopPlaybackForHeyMini() {}
    override fun enterMusicOnlyMode() {}
    override fun exitMusicOnlyMode() {}
    override fun sendSyntheticWakeDetect(text: String) {
        Log.i(TAG, "detect ignored (AI off): $text")
    }
    override fun onWakeOrResumeListening(forceReconnect: Boolean) {
        lastWakeMs = System.currentTimeMillis()
        Log.i(TAG, "wake — AI off, mic local only")
    }
    override fun onNewConversationTurn() {}
    override fun wasWakeHandledRecently(): Boolean =
        System.currentTimeMillis() - lastWakeMs < 1500L
    override fun sendPcmFrameFromJava(frame: ByteArray) {}
    override fun isAudioChannelOpened(): Boolean = true
    override fun recoverTalkAfterShowConfig() {}
    override fun switchDeviceIdentity(deviceId: String, clientId: String): Boolean = true
    override fun dispose() {
        readyCb = null
    }
}
