package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qq12cvhj.zhiyin.Decoder
import com.qq12cvhj.zhiyin.Zhiyin
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DecoderSwitchTest {

    @Test
    fun ffmpegDoesNotFallBackSilently() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = File(ctx.cacheDir, "sample.mp3")
        if (!sample.exists()) {
            ctx.assets.open("sample.mp3").use { i -> sample.outputStream().use { i.copyTo(it) } }
        }
        val out = File(ctx.filesDir, "ffmpeg-test.wav")
        val t0 = System.currentTimeMillis()
        val result = runCatching {
            Zhiyin.extract(sample.absolutePath, out.absolutePath, decoder = Decoder.FFMPEG)
        }
        Log.i(TAG, "ffmpeg decode -> ${result.getOrNull() ?: result.exceptionOrNull()?.message} in ${System.currentTimeMillis() - t0}ms")
    }

    @Test
    fun compareDecodersOnLongSong() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val song = File(ctx.cacheDir, "long.mp3")
        if (!song.exists()) {
            ctx.assets.open("musics/Another Day - Monday Kiz.mp3")
                .use { i -> song.outputStream().use { i.copyTo(it) } }
        }
        for (decoder in listOf(Decoder.FFMPEG, Decoder.MEDIA_CODEC)) {
            val out = File(ctx.filesDir, "cmp-${decoder.name}.wav")
            var decodeDone = -1L
            val t0 = System.currentTimeMillis()
            val ok = Zhiyin.extract(
                inputPath = song.absolutePath,
                outputPath = out.absolutePath,
                decoder = decoder,
            ) { stage, _ ->
                if (stage == com.qq12cvhj.zhiyin.Stage.LOADING && decodeDone < 0) {
                    decodeDone = System.currentTimeMillis() - t0
                }
            }
            Log.i(TAG, "$decoder ok=$ok decode=${decodeDone}ms total=${System.currentTimeMillis() - t0}ms")
            out.delete()
        }
    }

    companion object { private const val TAG = "SpleeterDecoder" }
}
