package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qq12cvhj.zhiyin.Backend
import com.qq12cvhj.zhiyin.Zhiyin
import com.qq12cvhj.zhiyin.Stage
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.sin

/** Exercises the two public entry points only. */
@RunWith(AndroidJUnit4::class)
class ZhiyinFacadeTest {

    @Test
    fun extractFile() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = File(ctx.cacheDir, "sample.mp3")
        if (!sample.exists()) {
            ctx.assets.open("sample.mp3").use { i -> sample.outputStream().use { i.copyTo(it) } }
        }
        val out = File(ctx.filesDir, "bgm-extract.wav")
        out.delete()

        val t0 = System.currentTimeMillis()
        val ok = Zhiyin.extract(sample.absolutePath, out.absolutePath)
        val ms = System.currentTimeMillis() - t0
        Log.i("SpleeterFacade", "extract: ok=$ok, ${out.length()} bytes, ${ms} ms")
        assertTrue("extract failed", ok)
        assertTrue("output empty", out.length() > 44)
    }

    @Test
    fun extractWithDemucs() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = File(ctx.cacheDir, "sample.mp3")
        val out = File(ctx.filesDir, "bgm-demucs.wav")
        out.delete()
        val stages = ArrayList<String>()
        val t0 = System.currentTimeMillis()
        val ok = Zhiyin.extract(sample.absolutePath, out.absolutePath, Backend.DEMUCS) { stage, p ->
            stages.add("%s:%.0f%%@%dms".format(stage, p * 100, System.currentTimeMillis() - t0))
        }
        val ms = System.currentTimeMillis() - t0
        Log.i("SpleeterFacade", "demucs extract: ok=$ok, ${out.length()} bytes, ${ms} ms, stages=$stages")
        assertTrue("demucs extract failed", ok)
        assertTrue("demucs output empty", out.length() > 44)
    }

    @Test
    fun streamPcm() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val stream = Zhiyin.stream()
        Log.i("SpleeterFacade", "stream latency = ${stream.latencyMs} ms, ${stream.channels} ch @ ${stream.sampleRate}")
        stream.use {
            val chunkFrames = 4096
            val chunk = FloatArray(chunkFrames * 2)
            var produced = 0
            var fed = 0
            val total = 44_100 * 30          // 30 s of a test tone
            val t0 = System.currentTimeMillis()
            while (fed < total) {
                for (i in 0 until chunkFrames) {
                    val v = 0.2f * sin(2.0 * Math.PI * 440.0 * (fed + i) / 44100.0).toFloat()
                    chunk[2 * i] = v
                    chunk[2 * i + 1] = v
                }
                val out = it.write(chunk, chunkFrames)
                if (out != null) {
                    assertTrue("non finite output", out.all { v -> v.isFinite() })
                    produced += out.size
                }
                fed += chunkFrames
            }
            it.finish()?.let { o -> produced += o.size }
            val ms = System.currentTimeMillis() - t0
            Log.i("SpleeterFacade", "stream: fed ${fed} frames, produced ${produced / 2} frames, ${ms} ms")
            assertTrue("no output produced", produced > 0)
        }
    }
}
