package com.qq12cvhj.zhiyin.spleeter

import java.io.Closeable
import java.util.Arrays
import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink

/**
 * Streaming extraction (one 512-frame segment at a time).
 *
 * Feed interleaved float PCM at 44.1 kHz; every call returns the backing track
 * for the samples that became final (or null when nothing was ready). It uses
 * exactly the same 512-frame segments as the offline engine, so concatenating
 * everything you get back equals [SpleeterEngine.separate] over the whole
 * recording.
 *
 * Latency is one segment (~11.9 s) plus inference: the model needs the whole
 * segment as future context, that is a property of the network, not of this code.
 */
class StreamingSeparator(
    private val engine: SpleeterEngine,
    private val backgroundStems: IntArray,
) : Closeable {

    private val stride = engine.segmentStride
    private val span = engine.segmentSpan
    private val carryLen = engine.segmentCarry
    private val stemCount = engine.instruments.size

    private var pcm = FloatArray(stride * 2)
    private var bufferStart = 0     // global frame index of pcm[0]
    private var bufferFrames = 0
    private var segmentIndex = 0    // how many segments have been processed
    private var totalInput = 0
    private var closed = false

    private val segmentIn = FloatArray(span * 2)
    private val segmentOut = Array(stemCount) { FloatArray(span * 2) }
    private val carry = Array(stemCount) { FloatArray(carryLen * 2) }

    val sampleRate: Int get() = SpleeterParams.SAMPLE_RATE
    val channels: Int get() = SpleeterParams.CHANNELS
    val latencyFrames: Int get() = stride
    val latencyMs: Int get() = latencyFrames * 1000 / sampleRate

    fun write(pcmIn: FloatArray, frames: Int): FloatArray? {
        check(!closed) { "stream already finished" }
        if (frames <= 0) return null
        append(pcmIn, frames)
        totalInput += frames
        return drain(final = false)
    }

    fun finish(): FloatArray? {
        if (closed) return null
        closed = true
        return drain(final = true)
    }

    private fun append(src: FloatArray, frames: Int) {
        val need = (bufferFrames + frames) * 2
        if (need > pcm.size) {
            var size = pcm.size
            while (size < need) size *= 2
            pcm = pcm.copyOf(size)
        }
        System.arraycopy(src, 0, pcm, bufferFrames * 2, frames * 2)
        bufferFrames += frames
    }

    private fun drain(final: Boolean): FloatArray? {
        var produced: FloatArray? = null
        while (true) {
            val segStart = segmentIndex * stride - SpleeterParams.N_FFT
            val needed = segStart + span
            if (totalInput < needed) {
                if (!final || totalInput <= segStart) break
            }

            // the segment's input window starts exactly at segStart
            Arrays.fill(segmentIn, 0f)
            for (t in 0 until span) {
                val g = segStart + t
                if (g >= bufferStart && g < bufferStart + bufferFrames) {
                    val idx = (g - bufferStart) * 2
                    segmentIn[2 * t] = pcm[idx]
                    segmentIn[2 * t + 1] = pcm[idx + 1]
                }
            }
            engine.processSegment(segmentIn, segmentOut, carry)

            // final range of this segment: [max(0, segStart), segStart + stride)
            val emitStart = maxOf(0, segStart)
            val emitEnd = minOf(totalInput, segStart + stride)
            val count = emitEnd - emitStart
            if (count > 0) {
                val off = (emitStart - segStart) * 2
                val chunk = FloatArray(count * 2)
                for (s in backgroundStems) {
                    val src = segmentOut[s]
                    for (i in 0 until count * 2) chunk[i] += src[off + i]
                }
                produced = if (produced == null) chunk else concat(produced, chunk)
            }
            segmentIndex++

            // input windows never overlap: everything before segStart + stride is done
            val keepFrom = segStart + stride
            if (keepFrom > bufferStart) {
                val drop = keepFrom - bufferStart
                val keep = bufferFrames - drop
                if (keep > 0) System.arraycopy(pcm, drop * 2, pcm, 0, keep * 2)
                bufferFrames = maxOf(0, keep)
                bufferStart = keepFrom
            }
            if (final && totalInput <= segStart + stride) break
        }
        return produced
    }

    private fun concat(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }

    override fun close() {
        closed = true
        engine.close()
    }
}
