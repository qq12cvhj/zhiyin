package com.qq12cvhj.zhiyin.spleeter

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.qq12cvhj.zhiyin.audio.StereoAudio
import com.qq12cvhj.zhiyin.audio.InMemoryPcmSource
import com.qq12cvhj.zhiyin.audio.InMemoryStemSink
import com.qq12cvhj.zhiyin.audio.WavFilePcmSource
import com.qq12cvhj.zhiyin.audio.WavStemSink
import com.qq12cvhj.zhiyin.spi.SeparationModel
import com.qq12cvhj.zhiyin.spi.StemSeparator
import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink

/** Loads the reference tensors dumped by `export/dump_golden.py`. */
object Golden {

    fun dir(): File = File(
        System.getProperty("golden.dir") ?: error("golden.dir system property is not set")
    )

    fun floats(name: String): FloatArray {
        val bytes = File(dir(), name).readBytes()
        require(bytes.size % 4 == 0)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(bytes.size / 4)
        bb.asFloatBuffer().get(out)
        return out
    }

    fun meta(name: String): Map<String, String> {
        val text = File(dir(), name).readText()
        return Regex("\"(\\w+)\"\\s*:\\s*(\"[^\"]*\"|[0-9.]+)").findAll(text)
            .associate { m -> m.groupValues[1] to m.groupValues[2].trim('"') }
    }

    fun sdr(ref: FloatArray, est: FloatArray): Double {
        require(ref.size == est.size)
        var num = 0.0
        var den = 0.0
        for (i in ref.indices) {
            val r = ref[i].toDouble()
            val e = est[i].toDouble()
            num += r * r
            val d = r - e
            den += d * d
        }
        return 10.0 * Math.log10(num / (den + 1e-12))
    }

    fun maxAbsDiff(a: FloatArray, b: FloatArray): Float {
        var m = 0f
        for (i in a.indices) m = maxOf(m, Math.abs(a[i] - b[i]))
        return m
    }
}

/** Replays the model outputs that were recorded on the Python side. */
class GoldenModel(
    private val segments: Map<String, FloatArray>,
    override val instruments: List<String>,
) : SeparationModel {
    private var index = 0

    override fun run(input: FloatArray, outputs: Array<FloatArray>) {
        instruments.forEachIndexed { i, name ->
            val src = segments.getValue(name)
            System.arraycopy(
                src, index * SeparationModel.SEGMENT_FLOATS,
                outputs[i], 0,
                SeparationModel.SEGMENT_FLOATS,
            )
        }
        index++
    }
}
