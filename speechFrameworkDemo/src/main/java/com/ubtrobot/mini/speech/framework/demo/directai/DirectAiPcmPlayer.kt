package com.ubtrobot.mini.speech.framework.demo.directai

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PCM s16le mono 24 kHz — **giữ một AudioTrack** (như OpusStreamPlayer).
 * Trước đây destroy track mỗi câu → HAL mic về 0 → STT rác → TTS dồn dập.
 */
class DirectAiPcmPlayer(
    private val sampleRate: Int = 24000,
    private val audioSessionId: Int = 0
) {
    companion object {
        private const val TAG = "DirectAiPcmPlayer"
        private const val TRACK_BUFFER_MULTIPLIER = 2
        private const val PLAYBACK_VOLUME = 0.9f
        private const val IDLE_STOP_MS = 500L
        /** Chờ drain buffer loa (~419ms latency trên Mini) trước khi mở mic. */
        private const val IDLE_STOP_AFTER_EOS_MS = 550L
    }

    /** Không giới hạn: Gemini đẩy audio nhanh hơn thời gian thực — bỏ chunk = nói vấp/mất chữ. */
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val endOfStream = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)
    @Volatile private var track: AudioTrack? = null
    @Volatile private var thread: Thread? = null
    @Volatile var onStarted: (() -> Unit)? = null
    @Volatile var onStopped: (() -> Unit)? = null

    fun isPlaying(): Boolean = started.get()

    fun markStreamEnded() {
        endOfStream.set(true)
    }

    fun write(pcm: ByteArray) {
        if (pcm.isEmpty() || disposed.get()) return
        endOfStream.set(false)
        ensureWorker()
        queue.offer(pcm.copyOf())
    }

    fun write(pcm: ByteArray, sourceHz: Int) {
        if (pcm.isEmpty()) return
        val hz = if (sourceHz > 0) sourceHz else sampleRate
        write(if (hz == sampleRate) pcm else PcmResampler.resampleS16(pcm, hz, sampleRate))
    }

    fun forceStop() {
        queue.clear()
        endOfStream.set(false)
        try {
            val t = track
            if (t != null && t.state == AudioTrack.STATE_INITIALIZED) {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
                t.flush()
            }
        } catch (_: Exception) {
        }
        if (started.getAndSet(false)) {
            try {
                onStopped?.invoke()
            } catch (_: Exception) {
            }
        }
    }

    fun dispose() {
        disposed.set(true)
        running.set(false)
        queue.clear()
        forceStop()
        try {
            track?.release()
        } catch (_: Exception) {
        }
        track = null
        thread = null
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let {
            if (it.state == AudioTrack.STATE_INITIALIZED) return it
            try {
                it.release()
            } catch (_: Exception) {
            }
            track = null
        }
        val channelConfig = AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "getMinBufferSize=$minBuf")
            return null
        }
        val bufferSize = (minBuf * TRACK_BUFFER_MULTIPLIER).coerceAtLeast(minBuf)
        return try {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (audioSessionId != 0) builder.setSessionId(audioSessionId)
            val t = builder.build()
            try {
                t.setVolume(PLAYBACK_VOLUME)
            } catch (_: Exception) {
            }
            track = t
            Log.i(TAG, "AudioTrack create rate=$sampleRate buffer=$bufferSize (giữ sống)")
            t
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack create: ${e.message}")
            null
        }
    }

    private fun ensureWorker() {
        if (disposed.get()) return
        if (running.get()) return
        synchronized(this) {
            if (disposed.get() || running.get()) return
            val t = ensureTrack() ?: return
            running.set(true)
            thread = Thread({
                try {
                    playLoop(t)
                } catch (e: Exception) {
                    Log.w(TAG, "play loop: ${e.message}")
                } finally {
                    running.set(false)
                    // Không release track — giữ cho câu TTS sau (tránh mic HAL = 0).
                    if (started.getAndSet(false)) {
                        try {
                            onStopped?.invoke()
                        } catch (_: Exception) {
                        }
                    }
                }
            }, "direct-ai-pcm").also { it.isDaemon = true; it.start() }
        }
    }

    private fun playLoop(t: AudioTrack) {
        if (t.state != AudioTrack.STATE_INITIALIZED) return
        try {
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
        } catch (e: Exception) {
            Log.w(TAG, "play: ${e.message}")
            return
        }
        var idleMs = 0L
        while (!disposed.get()) {
            val chunk = queue.poll(40, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (chunk == null) {
                // Còn chunk mới vừa vào queue — đừng thoát worker (race với write).
                if (!queue.isEmpty()) continue
                if (started.get()) {
                    idleMs += 40
                    val limit = if (endOfStream.get()) IDLE_STOP_AFTER_EOS_MS else IDLE_STOP_MS
                    if (idleMs >= limit) {
                        Log.i(TAG, "idle ${idleMs}ms → pause (giữ track, mở mic)")
                        try {
                            // Không flush — để loa kịp phát hết buffer (tránh cắt đuôi + mic sớm).
                            if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
                        } catch (_: Exception) {
                        }
                        break
                    }
                } else if (idleMs > 5000L) {
                    break
                } else {
                    idleMs += 40
                }
                continue
            }
            idleMs = 0L
            try {
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
            } catch (_: Exception) {
            }
            // forceStop() hạ started nhưng worker vẫn sống — câu kế tiếp phải báo start lại,
            // nếu không isPlaying()=false suốt câu và onStopped không bao giờ tới (mic không mở).
            if (started.compareAndSet(false, true)) {
                try {
                    onStarted?.invoke()
                } catch (_: Exception) {
                }
            }
            var off = 0
            while (off < chunk.size && !disposed.get()) {
                val w = t.write(chunk, off, chunk.size - off)
                if (w <= 0) break
                off += w
            }
        }
    }
}
