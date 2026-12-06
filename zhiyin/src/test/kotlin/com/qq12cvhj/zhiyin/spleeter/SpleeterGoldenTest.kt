package com.qq12cvhj.zhiyin.spleeter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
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
 * Compares the Kotlin pipeline against the reference tensors produced by the
 * Python implementation (`export/ref_pipeline.py`), which itself was verified
 * against the official TensorFlow graph (SDR > 100 dB).
 */
class SpleeterGoldenTest {

    private val meta = Golden.meta("meta.json")
    private val instruments = listOf("vocals", "accompaniment")
    private val audio: StereoAudio by lazy {
        StereoAudio.fromInterleaved(Golden.floats("input.f32"))
    }

    @Test
    fun `frame and segment count match reference`() {
        val n = meta.getValue("n_samples").toInt()
        val engine = SpleeterEngine(GoldenModel(emptyMap(), instruments))
        assertTrue(
            "frames: ${engine.frameCount(n)} vs ${meta.getValue("n_frames")}",
            engine.frameCount(n) == meta.getValue("n_frames").toInt(),
        )
        assertTrue(
            "segments: ${engine.segmentCount(n)} vs ${meta.getValue("n_seg")}",
            engine.segmentCount(n) == meta.getValue("n_seg").toInt(),
        )
    }

    @Test
    fun `stft magnitude matches reference`() {
        val engine = SpleeterEngine(GoldenModel(emptyMap(), instruments))
        val expected = Golden.floats("seg_in.f32")
        val segFloats = SeparationModel.SEGMENT_FLOATS
        val nSeg = expected.size / segFloats
        for (s in 0 until nSeg) {
            val actual = engine.segmentMagnitude(audio, s)
            var ref = FloatArray(segFloats)
            System.arraycopy(expected, s * segFloats, ref, 0, segFloats)
            val sdr = Golden.sdr(ref, actual)
            val maxDiff = Golden.maxAbsDiff(ref, actual)
            println("segment $s: STFT SDR=$sdr dB maxDiff=$maxDiff")
            assertTrue("STFT mismatch on segment $s: SDR=$sdr", sdr > 80.0)
        }
    }

    @Test
    fun `streaming output is bit identical to in-memory output`() {
        val segments = LinkedHashMap<String, FloatArray>()
        instruments.forEach { segments[it] = Golden.floats("seg_out_$it.f32") }

        val inMemory = SpleeterEngine(GoldenModel(segments, instruments)).use {
            it.separate(audio)
        }

        val sink = InMemoryStemSink(instruments.size, audio.frames)
        SpleeterEngine(GoldenModel(segments, instruments)).use {
            it.separateStreaming(InMemoryPcmSource(audio), sink)
        }

        instruments.forEachIndexed { i, name ->
            val a = inMemory.getValue(name)
            val b = sink.stems[i]
            var diff = 0f
            for (k in a.indices) diff = maxOf(diff, kotlin.math.abs(a[k] - b[k]))
            println("$name: streaming vs in-memory maxDiff=$diff")
            assertTrue("$name differs (maxDiff=$diff)", diff == 0f)
        }
    }

    @Test
    fun `wav file streaming matches in-memory within 16 bit`() {
        val segments = LinkedHashMap<String, FloatArray>()
        instruments.forEach { segments[it] = Golden.floats("seg_out_$it.f32") }
        val inMemory = SpleeterEngine(GoldenModel(segments, instruments)).use { it.separate(audio) }

        val dir = kotlin.io.path.createTempDirectory("stems").toFile()
        val files = instruments.map { File(dir, "$it.wav") }
        val sink = WavStemSink(files)
        SpleeterEngine(GoldenModel(segments, instruments)).use {
            it.separateStreaming(InMemoryPcmSource(audio), sink)
        }
        sink.finish()

        val source = WavFilePcmSource(files[0])
        assertEquals(audio.frames, source.frames)
        val got = FloatArray(audio.frames * 2)
        source.read(0, audio.frames, got)
        val ref = inMemory.getValue(instruments[0])
        var diff = 0f
        for (i in ref.indices) diff = maxOf(diff, kotlin.math.abs(ref[i] - got[i]))
        println("wav roundtrip maxDiff=$diff")
        assertTrue("wav roundtrip error too large: $diff", diff < 1e-4f)
        source.close()
    }

    @Test
    fun `end to end separation matches reference`() {
        val segments = LinkedHashMap<String, FloatArray>()
        instruments.forEach { segments[it] = Golden.floats("seg_out_$it.f32") }

        val engine = SpleeterEngine(GoldenModel(segments, instruments))
        val stems = engine.separate(audio)

        for (name in instruments) {
            val expected = Golden.floats("expect_$name.f32")
            val actual = stems.getValue(name)
            assertTrue("size mismatch", expected.size == actual.size)
            val sdr = Golden.sdr(expected, actual)
            val maxDiff = Golden.maxAbsDiff(expected, actual)
            var peak = 0f
            actual.forEach { peak = maxOf(peak, Math.abs(it)) }
            println("$name: SDR=$sdr dB maxDiff=$maxDiff peak=$peak")
            assertTrue("$name mismatch: SDR=$sdr dB", sdr > 80.0)
            assertTrue("$name produced non-finite samples", actual.all { it.isFinite() })
        }
    }
}
