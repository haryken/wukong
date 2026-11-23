package com.ubtrobot.mini.speech.framework.demo

import android.content.Context
import android.util.Log

/**
 * Facade Xiaozhi — delegate WebSocket hoặc MQTT tùy [XiaozhiTransportPreference].
 * Logic WebSocket: [XiaozhiWebSocketSessionManager]. Logic MQTT: [XiaozhiMqttSessionManager].
 */
class XiaozhiSessionManager private constructor(
    private val delegate: XiaozhiSessionApi
) : XiaozhiSessionApi {

    companion object {
        private const val TAG = "XiaozhiSessionManager"

        const val SAMPLE_RATE = XiaozhiWebSocketSessionManager.SAMPLE_RATE
        const val TTS_SAMPLE_RATE = XiaozhiWebSocketSessionManager.TTS_SAMPLE_RATE
        const val TTS_PLAYBACK_SAMPLE_RATE = 44100
        const val CHANNELS = XiaozhiWebSocketSessionManager.CHANNELS
        const val FRAME_MS = XiaozhiWebSocketSessionManager.FRAME_MS
        const val PCM_GAIN_CONCENTUS = XiaozhiWebSocketSessionManager.PCM_GAIN_CONCENTUS

        @Volatile
        private var suppressServerPcmForSkillUntilMs = 0L
        @Volatile
        private var refreshSessionAfterNextTtsStop = false

        @JvmStatic
        fun noteRobotSkillPcmSuppress(durationMs: Long, reason: String) {
            if (durationMs <= 0) return
            val until = System.currentTimeMillis() + durationMs
            if (until > suppressServerPcmForSkillUntilMs) {
                suppressServerPcmForSkillUntilMs = until
                refreshSessionAfterNextTtsStop = true
                Log.i(TAG, "[Skill] chặn PCM server ~${durationMs / 1000}s ($reason)")
            }
        }

        fun create(
            context: Context,
            deviceId: String,
            clientId: String,
            encoder: IOpusEncoder,
            decoder: IOpusDecoder,
            pcmGain: Float,
            usesNativeOpus: Boolean,
            onTtsStoppedRestartMic: (() -> Unit)?,
            audioSessionId: Int,
            onTtsStarted: (() -> Unit)?,
            onFirstGreetingMicReady: (() -> Unit)?,
            transport: XiaozhiTransportType,
            websocketUrl: String,
            accessToken: String,
            mqttConfig: XiaozhiMqttConfig?
        ): XiaozhiSessionManager? {
            val api: XiaozhiSessionApi = when (transport) {
                XiaozhiTransportType.WEBSOCKET -> XiaozhiWebSocketSessionManager(
                    context,
                    deviceId,
                    clientId,
                    websocketUrl,
                    accessToken,
                    encoder,
                    decoder,
                    pcmGain,
                    onTtsStoppedRestartMic,
                    audioSessionId,
                    onTtsStarted,
                    onFirstGreetingMicReady,
                    usesNativeOpus
                )
                XiaozhiTransportType.MQTT -> {
                    val cfg = mqttConfig ?: run {
                        Log.e(TAG, "MQTT transport nhưng chưa có mqtt config từ OTA")
                        return null
                    }
                    XiaozhiMqttSessionManager(
                        context,
                        deviceId,
                        clientId,
                        cfg,
                        encoder,
                        decoder,
                        pcmGain,
                        onTtsStoppedRestartMic,
                        audioSessionId,
                        onTtsStarted,
                        onFirstGreetingMicReady,
                        usesNativeOpus
                    )
                }
            }
            return XiaozhiSessionManager(api)
        }
    }

    override fun getTransportLabel(): String = delegate.getTransportLabel()
    override fun isInFirstGreetingPhase(): Boolean = delegate.isInFirstGreetingPhase()
    override fun isPlaybackOrGreetingActive(): Boolean = delegate.isPlaybackOrGreetingActive()
    override fun isConversationActive(): Boolean = delegate.isConversationActive()
    override fun isAcceptingServerPcm(): Boolean = delegate.isAcceptingServerPcm()
    override fun setOnWebSocketSessionReady(callback: () -> Unit) = delegate.setOnWebSocketSessionReady(callback)
    override fun forceStopPlaybackForHeyMini() = delegate.forceStopPlaybackForHeyMini()
    override fun enterMusicOnlyMode() = delegate.enterMusicOnlyMode()
    override fun exitMusicOnlyMode() = delegate.exitMusicOnlyMode()
    override fun sendSyntheticWakeDetect(text: String) = delegate.sendSyntheticWakeDetect(text)
    override fun onWakeOrResumeListening(forceReconnect: Boolean) =
        delegate.onWakeOrResumeListening(forceReconnect)
    override fun onNewConversationTurn() = delegate.onNewConversationTurn()
    override fun wasWakeHandledRecently(): Boolean = delegate.wasWakeHandledRecently()
    override fun sendPcmFrameFromJava(frame: ByteArray) = delegate.sendPcmFrameFromJava(frame)
    override fun isAudioChannelOpened(): Boolean = delegate.isAudioChannelOpened()
    override fun recoverTalkAfterShowConfig() = delegate.recoverTalkAfterShowConfig()
    override fun switchDeviceIdentity(deviceId: String, clientId: String): Boolean =
        delegate.switchDeviceIdentity(deviceId, clientId)
    override fun dispose() = delegate.dispose()
}
