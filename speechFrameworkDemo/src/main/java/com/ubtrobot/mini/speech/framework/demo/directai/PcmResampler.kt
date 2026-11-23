package com.ubtrobot.mini.speech.framework.demo.directai

import java.nio.ByteBuffer
import java.nio.ByteOrder

object PcmResampler {
    /** Linear resample s16le mono. */
    fun resampleS16(pcm: ByteArray, fromHz: Int, toHz: Int): ByteArray {
        if (fromHz == toHz || pcm.isEmpty()) return pcm
        val inSamples = pcm.size / 2
        val outSamples = (inSamples.toLong() * toHz / fromHz).toInt().coerceAtLeast(1)
        val out = ByteArray(outSamples * 2)
        val inBuf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until outSamples) {
            val src = i.toDouble() * (inSamples - 1).coerceAtLeast(1) / (outSamples - 1).coerceAtLeast(1)
            val i0 = src.toInt().coerceIn(0, inSamples - 1)
            val i1 = (i0 + 1).coerceAtMost(inSamples - 1)
            val frac = (src - i0).toFloat()
            val s0 = inBuf.get(i0).toInt()
            val s1 = inBuf.get(i1).toInt()
            outBuf.put(i, ((s0 + (s1 - s0) * frac).toInt()).toShort())
        }
        return out
    }

    fun rms(pcm: ByteArray): Double {
        if (pcm.size < 2) return 0.0
        val n = pcm.size / 2
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toInt()
            sum += s.toDouble() * s
            i += 2
        }
        return Math.sqrt(sum / n)
    }
}
