package com.qq12cvhj.zhiyin.demucs

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.qq12cvhj.zhiyin.spi.Stem
import com.qq12cvhj.zhiyin.spi.StemSeparator
import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink
import com.qq12cvhj.zhiyin.audio.StereoAudio
import java.io.File
import java.nio.FloatBuffer

/**
 * Demucs v4 (htdemucs) through ONNX Runtime.
 *
 * Replicates `demucs.apply.apply_model`: global normalisation, 7.8 s chunks with
 * 25 % overlap, triangular weighting and re-normalisation by the summed weight.
 *
 * The model is heavy: 316 MB fp32, one 7.8 s chunk costs ~1.7 s on a desktop CPU
 * (about 6x slower than Spleeter per second of audio).
 */
class DemucsSeparator(
    private val session: OrtSession,
    private val env: OrtEnvironment,
    private val threads: Int = 4,
) : StemSeparator {

    override val id = ID
    override val displayName = "Demucs v4 (htdemucs)"
    override val stems = listOf(Stem.DRUMS, Stem.BASS, Stem.OTHER, Stem.VOCALS)

    override fun separate(audio: StereoAudio, progress: (Float) -> Unit): Map<String, FloatArray> {
        val sink = com.qq12cvhj.zhiyin.audio.InMemoryStemSink(4, audio.frames)
        separateTo(com.qq12cvhj.zhiyin.audio.InMemoryPcmSource(audio), sink, progress)
        return LinkedHashMap<String, FloatArray>().apply {
            stems.forEachIndexed { i, stem -> put(stem.id, sink.stems[i]) }
        }
    }

    override fun separateTo(source: PcmSource, sink: StemSink, progress: (Float) -> Unit) {
        val n = source.frames
        if (n == 0) return

        // 1. global normalisation, like demucs does (mono reference mean/std)
        val chunkPcm = FloatArray(SEGMENT * 2)
        var sum = 0.0
        var sumSq = 0.0
        var counted = 0L
        var pos = 0
        while (pos < n) {
            val count = minOf(SEGMENT, n - pos)
            source.read(pos, count, chunkPcm)
            for (i in 0 until count) {
                val mono = (chunkPcm[2 * i] + chunkPcm[2 * i + 1]) * 0.5
                sum += mono
                sumSq += mono * mono
                counted++
            }
            pos += count
        }
        val mean = (sum / counted).toFloat()
        val std = kotlin.math.sqrt((sumSq / counted) - (sum / counted) * (sum / counted)).toFloat()
            .coerceAtLeast(1e-8f)

        // 2. overlap-add with a triangular window
        val weight = FloatArray(SEGMENT) { i ->
            if (i < SEGMENT / 2) (i + 1).toFloat() else (SEGMENT - i).toFloat()
        }
        val acc = Array(stems.size) { FloatArray(SEGMENT * 2) }
        val weightSum = FloatArray(SEGMENT)
        val carryFrames = SEGMENT - STEP
        val carry = Array(stems.size) { FloatArray(carryFrames * 2) }
        val carryWeight = FloatArray(carryFrames)

        var offset = 0
        var chunkIndex = 0
        val chunks = ((n - 1) / STEP) + 1
        while (offset < n) {
            // read chunk (zero padded at the end)
            source.read(offset, SEGMENT, chunkPcm)
            val input = FloatArray(SEGMENT * 2)
            for (i in 0 until SEGMENT) {
                input[i] = 0f
                input[SEGMENT + i] = 0f
            }
            for (i in 0 until SEGMENT) {
                input[i] = (chunkPcm[2 * i] - mean) / std
                input[SEGMENT + i] = (chunkPcm[2 * i + 1] - mean) / std
            }

            val out = runChunk(input)   // [4][2][SEGMENT]

            java.util.Arrays.fill(weightSum, 0f)
            carryWeight.copyInto(weightSum, 0)
            for (i in 0 until stems.size) {
                java.util.Arrays.fill(acc[i], 0f)
                carry[i].copyInto(acc[i], 0)
            }
            for (i in 0 until SEGMENT) weightSum[i] += weight[i]
            for (s in 0 until stems.size) {
                for (i in 0 until SEGMENT) {
                    val w = weight[i]
                    acc[s][2 * i] += out[s][2 * i] * w
                    acc[s][2 * i + 1] += out[s][2 * i + 1] * w
                }
            }

            // everything below the next chunk's offset is final
            val flushFrom = offset
            val flushTo = minOf(n, offset + STEP)
            val buf = Array(stems.size) { FloatArray((flushTo - flushFrom) * 2) }
            for (s in 0 until stems.size) {
                for (i in flushFrom until flushTo) {
                    val k = i - offset
                    val w = weightSum[k]
                    val inv = if (w > 1e-6f) 1f / w else 0f
                    buf[s][2 * (i - flushFrom)] = (acc[s][2 * k] * inv) * std + mean
                    buf[s][2 * (i - flushFrom) + 1] = (acc[s][2 * k + 1] * inv) * std + mean
                }
                sink.write(s, flushFrom, buf[s], 0, flushTo - flushFrom)
            }

            // carry the tail for the next round
            val nextOffset = offset + STEP
            val keep = nextOffset - offset
            for (s in 0 until stems.size) {
                System.arraycopy(acc[s], keep * 2, carry[s], 0, carryFrames * 2)
            }
            System.arraycopy(weightSum, keep, carryWeight, 0, carryFrames)

            offset = nextOffset
            chunkIndex++
            progress(chunkIndex.toFloat() / chunks)
        }
    }

    /**
     * Runs one raw 7.8 s chunk through ONNX (no normalisation) and returns
     * `[stem][2][SEGMENT]` interleaved samples. Exposed for tests/benchmarks.
     */
    fun runChunk(input: FloatArray): Array<FloatArray> {
        val shape = longArrayOf(1, 2, SEGMENT.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { tensor ->
            session.run(mapOf("mix" to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val value = result[0].value as Array<Array<Array<FloatArray>>>
                // value: [1][4][2][SEGMENT]
                val stemsOut = value[0]
                return Array(stems.size) { s ->
                    val channels = stemsOut[s]
                    val l = channels[0]
                    val r = channels[1]
                    FloatArray(SEGMENT * 2).also { buf ->
                        for (i in 0 until SEGMENT) {
                            buf[2 * i] = l[i]
                            buf[2 * i + 1] = r[i]
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        session.close()
    }

    companion object {
        const val ID = "demucs-v4"
        const val SEGMENT = 343980          // 7.8 s * 44100
        const val OVERLAP = 0.25f
        const val STEP = 257985             // (1 - overlap) * SEGMENT

        /** Opens the ONNX file with ONNX Runtime. */
        fun open(modelFile: File, threads: Int = 4): DemucsSeparator {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val session = env.createSession(modelFile.absolutePath, opts)
            return DemucsSeparator(session, env, threads)
        }
    }
}
