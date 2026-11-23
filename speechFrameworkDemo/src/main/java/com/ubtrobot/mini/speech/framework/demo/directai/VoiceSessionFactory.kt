package com.ubtrobot.mini.speech.framework.demo.directai

import android.content.Context
import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.XiaozhiSessionApi

/**
 * Tạo session theo AiBackend đang chọn trên :8080.
 * Xiaozhi vẫn do DemoSpeech.createXiaozhiSessionManager() tạo (Opus/OTA).
 */
object VoiceSessionFactory {
    private const val TAG = "VoiceSessionFactory"

    fun createNonXiaozhi(
        context: Context,
        audioSessionId: Int,
        onTtsStoppedRestartMic: (() -> Unit)?,
        onTtsStarted: (() -> Unit)?,
        onFirstGreetingMicReady: (() -> Unit)?
    ): XiaozhiSessionApi? {
        AiBackendSettings.init(context)
        val b = AiBackendSettings.backend()
        return when {
            b == AiBackend.XIAOZHI -> null
            b == AiBackend.OFF -> {
                Log.i(TAG, "backend=off")
                OffAiSessionManager()
            }
            AiBackend.isDirect(b) -> {
                if (!AiBackendSettings.hasRequiredKey(b)) {
                    Log.e(TAG, "backend=$b thiếu API key — fallback Off")
                    return OffAiSessionManager()
                }
                Log.i(TAG, "backend=$b")
                DirectAiSessionManager.create(
                    context,
                    b,
                    audioSessionId,
                    onTtsStoppedRestartMic,
                    onTtsStarted,
                    onFirstGreetingMicReady
                )
            }
            else -> null
        }
    }
}
