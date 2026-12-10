package com.ubtrobot.mini.speech.framework.demo

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ubtrobot.commons.Priority
import com.ubtrobot.commons.ResponseListener
import com.ubtrobot.lib.mouthledapi.MouthLedApi

/**
 * Điều khiển đèn LED miệng (UBTech Alpha Mini):
 * - Mặc định / lắng nghe / rảnh: luôn sáng trắng đứng yên ([setIdleWhite]).
 * - Khi bất kỳ AI nào đang phát audio nói chuyện: đèn trắng chớp nhịp nhanh như đang mở miệng
 *   ([onSpeakingStart]), phát xong quay lại sáng trắng đứng yên ([onSpeakingStop]).
 */
object MouthLedTalkController {
    private const val TAG = "MouthLedTalk"

    /** Màu trắng giống MouthLedImpl.turnOn: Color.argb(0, 255, 255, 255). */
    private val WHITE_COLOR: Int = Color.argb(0, 255, 255, 255)

    /** Chu kỳ chớp (ms) khi nói chuyện — nhịp vừa phải, tự nhiên. */
    private const val TALK_BREATH_MS = 600

    /** Thời lượng mỗi lần kích breath (ms); tự gia hạn nếu câu nói dài hơn. */
    private const val TALK_DURATION_MS = 60_000
    private const val TALK_RENEW_MS = 50_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var speaking = false

    private val renewRunnable: Runnable = object : Runnable {
        override fun run() {
            if (speaking) {
                applyTalkBreath()
                mainHandler.postDelayed(this, TALK_RENEW_MS)
            }
        }
    }

    private val noopListener = object : ResponseListener<Void> {
        override fun onResponseSuccess(t: Void?) {}
        override fun onFailure(errorCode: Int, errorMsg: String) {
            Log.d(TAG, "MouthLedApi fail code=$errorCode msg=$errorMsg")
        }
    }

    /** Đèn miệng sáng trắng đứng yên (khi rảnh hoặc đang lắng nghe). */
    fun setIdleWhite() {
        speaking = false
        mainHandler.removeCallbacks(renewRunnable)
        applyIdleWhite()
    }

    /** Bắt đầu phát audio nói chuyện → chớp trắng nhịp nhanh. */
    fun onSpeakingStart() {
        if (speaking) return
        speaking = true
        mainHandler.removeCallbacks(renewRunnable)
        applyTalkBreath()
        mainHandler.postDelayed(renewRunnable, TALK_RENEW_MS)
    }

    /** Dừng phát audio nói chuyện → quay về sáng trắng đứng yên. */
    fun onSpeakingStop() {
        if (!speaking) return
        speaking = false
        mainHandler.removeCallbacks(renewRunnable)
        applyIdleWhite()
    }

    private fun applyIdleWhite() {
        try {
            MouthLedApi.get().turnOn(Priority.HIGH, noopListener)
        } catch (t: Throwable) {
            Log.w(TAG, "turnOn: ${t.message}")
        }
    }

    private fun applyTalkBreath() {
        try {
            MouthLedApi.get().startBreathModel(
                WHITE_COLOR,
                TALK_BREATH_MS,
                TALK_DURATION_MS,
                Priority.HIGH,
                noopListener
            )
        } catch (t: Throwable) {
            Log.w(TAG, "startBreathModel: ${t.message}")
        }
    }
}
