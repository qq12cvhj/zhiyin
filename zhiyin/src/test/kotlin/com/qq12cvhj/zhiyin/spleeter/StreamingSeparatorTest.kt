package com.qq12cvhj.zhiyin.spleeter

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import com.qq12cvhj.zhiyin.audio.StereoAudio
import com.qq12cvhj.zhiyin.audio.InMemoryPcmSource
import com.qq12cvhj.zhiyin.audio.InMemoryStemSink
import com.qq12cvhj.zhiyin.audio.WavFilePcmSource
import com.qq12cvhj.zhiyin.audio.WavStemSink
import com.qq12cvhj.zhiyin.spi.SeparationModel
import com.qq12cvhj.zhiyin.spi.StemSeparator
import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink

/** Streaming must produce exactly the same BGM as the offline engine. */
class StreamingSeparatorTest {

    @Test
    fun `streaming matches offline`() {
        val audio = StereoAudio.fromInterleaved(Golden.floats("input.f32"))
        val segments = linkedMapOf(
            "vocals" to Golden.floats("seg_out_vocals.f32"),
            "accompaniment" to Golden.floats("seg_out_accompaniment.f32"),
        )
        val instruments = listOf("vocals", "accompaniment")

        val offline = SpleeterEngine(GoldenModel(segments, instruments)).use { engine ->
            engine.separate(audio).getValue("accompaniment")
        }

        val engine = SpleeterEngine(GoldenModel(segments, instruments))
        // background = the only non-vocal stem (index 1)
        val stream = StreamingSeparator(engine, intArrayOf(1))
        val interleaved = audio.interleaved()

        // feed in awkward chunk sizes to exercise the buffering
        val collected = ArrayList<FloatArray>()
        var pos = 0
        val chunks = intArrayOf(1000, 7000, 3, 44100, 12345)
        var ci = 0
        while (pos < audio.frames) {
            val n = minOf(chunks[ci % chunks.size], audio.frames - pos)
            val out = stream.write(interleaved.copyOfRange(pos * 2, (pos + n) * 2), n)
            if (out != null) collected.add(out)
            pos += n
            ci++
        }
        stream.finish()?.let { collected.add(it) }
        stream.close()

        val total = collected.sumOf { it.size }
        println("offline=${offline.size} streaming=$total")
        assertTrue("length mismatch: $total vs ${offline.size}", total == offline.size)

        var maxDiff = 0f
        var i = 0
        for (chunk in collected) {
            for (v in chunk) {
                maxDiff = maxOf(maxDiff, abs(v - offline[i]))
                i++
            }
        }
        println("streaming vs offline maxDiff=$maxDiff")
        assertTrue("streaming differs (maxDiff=$maxDiff)", maxDiff == 0f)
    }
}
