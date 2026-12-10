package com.ubtrobot.mini.speech.framework.demo.directai

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Port WireOS `listenvad.SpeechGate` — PCM 16 kHz s16le mono.
 * Trả lời “đã bắt đầu nói chưa” / im bao lâu sau khi nói.
 */
internal class GeminiSpeechGate {
    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = SAMPLE_RATE / 50 // 20ms
        /** Bỏ ~300ms đầu (ting / đuôi TTS). */
        private const val IGNORE_HEAD_SAMPLES = SAMPLE_RATE * 3 / 10
        private const val MIN_RMS = 200.0
        private const val FLOOR_RATIO = 4.0
        private const val FLOOR_RISE = 1.002
        /** ~200ms tiếng (20ms/frame) — tiếng gõ/cạch ngắn không mở lượt; 300ms bỏ sót giọng nhỏ/ngắt quãng. */
        private const val HOT_FRAMES = 10
        private const val TALK_FLOOR_RATIO = 2.5
        private const val TALK_MIN_RMS = 150.0
        private const val TALK_PEAK_RATIO = 0.12
        private const val TALK_RUN_FRAMES = 3
    }

    private var pending = ByteArray(0)
    private var samples = 0
    private var floor = 0.0
    private var peak = 0.0
    private var hot = 0
    var started: Boolean = false
        private set
    private var quiet = 0
    private var voice = 0.0
    private var talkRun = 0
    private var minRms = MIN_RMS

    fun reset() {
        pending = ByteArray(0)
        samples = 0
        floor = 0.0
        peak = 0.0
        hot = 0
        started = false
        quiet = 0
        voice = 0.0
        talkRun = 0
        minRms = MIN_RMS
    }

    fun feed(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val merged = ByteArray(pending.size + pcm.size)
        System.arraycopy(pending, 0, merged, 0, pending.size)
        System.arraycopy(pcm, 0, merged, pending.size, pcm.size)
        pending = merged
        val n = FRAME_SAMPLES * 2
        var off = 0
        while (pending.size - off >= n) {
            val frame = pending.copyOfRange(off, off + n)
            off += n
            frame(frame)
        }
        if (off > 0) {
            pending = if (off >= pending.size) ByteArray(0) else pending.copyOfRange(off, pending.size)
        }
    }

    /** Log chẩn đoán khi mic mở lâu mà chưa started. Đọc peak xong thì reset để đo theo từng khoảng. */
    fun debugStatsAndResetPeak(): String {
        val floorMin = if (minRms <= 0) MIN_RMS else minRms
        val s = "floor=${floor.toInt()} peak=${peak.toInt()} need>${max(floor * FLOOR_RATIO, floorMin).toInt()} hot=$hot/$HOT_FRAMES"
        peak = 0.0
        return s
    }

    /** Im lặng kể từ khi speech bắt đầu (0 nếu chưa nói / đang nói). */
    fun silenceAfterSpeechMs(): Long {
        if (!started) return 0L
        return quiet.toLong() * 1000L / SAMPLE_RATE
    }

    private fun talkThreshold(): Double =
        max(max(floor * TALK_FLOOR_RATIO, TALK_MIN_RMS), voice * TALK_PEAK_RATIO)

    private fun frame(b: ByteArray) {
        val count = b.size / 2
        if (count <= 0) return
        var sum = 0.0
        var i = 0
        while (i + 1 < b.size) {
            val s = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toInt()
            sum += s.toDouble() * s
            i += 2
        }
        val rms = sqrt(sum / count)
        samples += count

        if (floor == 0.0 || rms < floor) {
            floor = rms
        } else {
            floor *= FLOOR_RISE
        }

        if (started) {
            if (rms > voice) voice = rms
            if (rms > talkThreshold()) {
                talkRun++
                if (talkRun >= TALK_RUN_FRAMES) {
                    quiet = 0
                    return
                }
            } else {
                talkRun = 0
            }
            quiet += count
            return
        }
        if (samples <= IGNORE_HEAD_SAMPLES) return
        if (rms > peak) peak = rms
        val floorMin = if (minRms <= 0) MIN_RMS else minRms
        if (rms > max(floor * FLOOR_RATIO, floorMin)) {
            hot++
        } else if (hot > 0) {
            hot--
        }
        if (hot >= HOT_FRAMES) {
            started = true
            voice = peak
        }
    }
}
