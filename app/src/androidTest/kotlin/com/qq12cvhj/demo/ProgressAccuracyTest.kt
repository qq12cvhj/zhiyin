package com.qq12cvhj.demo

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qq12cvhj.zhiyin.Zhiyin
import com.qq12cvhj.zhiyin.Stage
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin

/** Measures how well the reported progress tracks wall clock time. */
@RunWith(AndroidJUnit4::class)
class ProgressAccuracyTest {

    private fun writeSineWav(file: File, seconds: Int, rate: Int = 44100) {
        val frames = seconds * rate
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            raf.write(ByteArray(44))
            val buf = ByteBuffer.allocate(rate * 4).order(ByteOrder.LITTLE_ENDIAN)
            var written = 0
            while (written < frames) {
                buf.clear()
                for (i in 0 until rate) {
                    val n = written + i
                    val v = (0.15 * sin(2 * Math.PI * 220.0 * n / rate) +
                             0.10 * sin(2 * Math.PI * 660.0 * n / rate)).toFloat()
                    val s = (v.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                    buf.putShort(s); buf.putShort(s)
                }
                raf.write(buf.array())
                written += rate
            }
            val dataBytes = frames * 4
            raf.seek(0)
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt(36 + dataBytes); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(2)
            h.putInt(rate); h.putInt(rate * 4); h.putShort(4); h.putShort(16)
            h.put("data".toByteArray()); h.putInt(dataBytes)
            raf.seek(0); raf.write(h.array())
        }
    }

    @Test
    fun progressTracksWallClock() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = File(ctx.cacheDir, "progress-test.wav")
        if (!wav.exists()) writeSineWav(wav, 180)
        val out = File(ctx.filesDir, "progress-test-bgm.wav")

        val events = ArrayList<Triple<Stage, Float, Long>>()
        val t0 = SystemClock.elapsedRealtime()
        val ok = Zhiyin.extract(wav.absolutePath, out.absolutePath) { stage, fraction ->
            synchronized(events) { events.add(Triple(stage, fraction, SystemClock.elapsedRealtime() - t0)) }
        }
        val totalMs = SystemClock.elapsedRealtime() - t0
        assertTrue("extract failed", ok)

        val decodeEnd = events.lastOrNull { it.first == Stage.DECODING }?.third ?: 0
        val sep = events.filter { it.first == Stage.SEPARATING }
        val sepStart = sep.firstOrNull()?.third ?: decodeEnd
        val sepEnd = sep.last().third
        val sepDuration = (sepEnd - sepStart).coerceAtLeast(1)

        Log.i(TAG, "total ${totalMs}ms = decode ${decodeEnd}ms + separate ${sepDuration}ms")
        Log.i(TAG, "segments reported: ${sep.size}")

        var maxErr = 0f
        var prevT = sepStart
        val deltas = ArrayList<Long>()
        for ((_, f, t) in sep) {
            val expected = (t - sepStart).toFloat() / sepDuration
            maxErr = maxOf(maxErr, abs(f - expected))
            deltas.add(t - prevT)
            prevT = t
        }
        Log.i(TAG, "progress vs wall clock: max deviation = ${"%.1f".format(maxErr * 100)}%")
        val minD = deltas.min(); val maxD = deltas.max()
        Log.i(TAG, "per-segment time: min ${minD}ms, max ${maxD}ms, first ${deltas.first()}ms, last ${deltas.last()}ms")
    }

    companion object { private const val TAG = "SpleeterProgress" }
}
