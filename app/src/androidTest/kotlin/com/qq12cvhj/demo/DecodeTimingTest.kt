package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qq12cvhj.zhiyin.Backend
import com.qq12cvhj.zhiyin.Zhiyin
import com.qq12cvhj.zhiyin.Stage
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DecodeTimingTest {

    @Test
    fun decodeVsSeparate() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "Another Day - Monday Kiz.mp3"
        val cached = File(ctx.cacheDir, "timing.mp3")
        if (!cached.exists()) {
            ctx.assets.open("musics/$name").use { i -> cached.outputStream().use { i.copyTo(it) } }
        }
        Log.i(TAG, "input ${cached.length() / 1_000_000} MB")

        val t0 = System.currentTimeMillis()
        var decodeMs = -1L
        var sepStart = -1L
        val out = File(ctx.filesDir, "timing-bgm.wav")
        val ok = Zhiyin.extract(cached.absolutePath, out.absolutePath, Backend.SPLEETER) { stage, _ ->
            when (stage) {
                Stage.DECODING -> if (decodeMs < 0 && System.currentTimeMillis() - t0 > 50) decodeMs = System.currentTimeMillis() - t0
                Stage.SEPARATING -> if (sepStart < 0) sepStart = System.currentTimeMillis() - t0
                else -> Unit
            }
        }
        val total = System.currentTimeMillis() - t0
        Log.i(TAG, "ok=$ok total=${total}ms decode≈${decodeMs}ms separate≈${if (sepStart > 0) total - sepStart else -1}ms")
    }

    companion object { private const val TAG = "SpleeterTiming" }
}
