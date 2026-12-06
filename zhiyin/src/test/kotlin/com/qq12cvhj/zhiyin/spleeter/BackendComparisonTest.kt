package com.qq12cvhj.zhiyin.spleeter

import org.junit.Test
import com.qq12cvhj.zhiyin.audio.StereoAudio
import com.qq12cvhj.zhiyin.audio.InMemoryPcmSource
import com.qq12cvhj.zhiyin.audio.InMemoryStemSink
import com.qq12cvhj.zhiyin.audio.WavFilePcmSource
import com.qq12cvhj.zhiyin.audio.WavStemSink
import com.qq12cvhj.zhiyin.spi.SeparationModel
import com.qq12cvhj.zhiyin.spi.StemSeparator
import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink

/**
 * How close is each "BGM" to the reference accompaniment produced by the
 * official Spleeter implementation? Used to separate "bad backend" from
 * "same thing as Spleeter".
 */
class BackendComparisonTest {

    @Test
    fun `compare mid-side and spleeter against the reference`() {
        val audio = StereoAudio.fromInterleaved(Golden.floats("input.f32"))
        val reference = Golden.floats("expect_accompaniment.f32")

        // 1) Spleeter via the recorded model outputs
        val segments = linkedMapOf(
            "vocals" to Golden.floats("seg_out_vocals.f32"),
            "accompaniment" to Golden.floats("seg_out_accompaniment.f32"),
        )
        val spleeter = SpleeterEngine(GoldenModel(segments, listOf("vocals", "accompaniment")))
            .use { it.separate(audio) }
            .getValue("accompaniment")

        // 2) mid/side "center cancel"
        val n = audio.frames
        val midside = FloatArray(n * 2)
        for (i in 0 until n) {
            val side = (audio.left[i] - audio.right[i]) * 0.5f
            midside[2 * i] = side
            midside[2 * i + 1] = -side
        }

        println("spleeter  BGM vs reference: %.1f dB".format(Golden.sdr(reference, spleeter)))
        println("mid-side  BGM vs reference: %.1f dB".format(Golden.sdr(reference, midside)))

        // mid/side also loses almost all energy of the real accompaniment
        fun rms(a: FloatArray) = kotlin.math.sqrt(a.fold(0.0) { acc, v -> acc + v * v } / a.size)
        println("rms reference=%.4f spleeter=%.4f mid-side=%.4f".format(
            rms(reference), rms(spleeter), rms(midside)))
    }
}
