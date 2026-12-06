package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qq12cvhj.zhiyin.Accelerator
import com.qq12cvhj.zhiyin.Stage
import com.qq12cvhj.zhiyin.Zhiyin
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.sqrt

/**
 * End-to-end extraction on the bundled 3.5 minute track, CPU against GPU.
 *
 * Not part of the published test suite: it exists to justify the accelerator
 * defaults claimed in the README, and to prove the GPU path produces the same
 * audio as the CPU path.
 */
@RunWith(AndroidJUnit4::class)
class ExtractBenchTest {

    private val tag = "ExtractBench"
    private val track = "musics/Another Day - Monday Kiz.mp3"

    private fun sample(): File {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val f = File(ctx.cacheDir, "long.mp3")
        if (!f.exists()) ctx.assets.open(track).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private class Result(val ms: Long, val stages: List<String>, val pcm: FloatArray)

    private fun extract(acc: Accelerator, out: File): Result {
        val stages = ArrayList<String>()
        val t0 = System.currentTimeMillis()
        val ok = Zhiyin.extract(
            sample().absolutePath, out.absolutePath,
            accelerator = acc,
        ) { stage, p ->
            if (stage == Stage.DONE) stages.add("%s@%dms".format(stage, System.currentTimeMillis() - t0))
            else if (p == 0f || p >= 1f) stages.add("%s:%.0f%%@%dms".format(stage, p * 100, System.currentTimeMillis() - t0))
        }
        val ms = System.currentTimeMillis() - t0
        assertTrue("extract($acc) failed", ok)
        return Result(ms, stages, readWav(out))
    }

    /** Reads a 16-bit WAV into mono-summed floats; enough to compare two runs. */
    private fun readWav(f: File): FloatArray {
        val b = f.readBytes()
        val ch = (b[22].toInt() and 0xff) or ((b[23].toInt() and 0xff) shl 8)
        var off = 44
        val n = (b.size - off) / 2
        val out = FloatArray(n / ch)
        var j = 0
        var i = 0
        while (i + 2 * ch <= n * 2 && j < out.size) {
            var sum = 0
            for (c in 0 until ch) {
                val lo = b[off + i].toInt() and 0xff
                val hi = b[off + i + 1].toInt()
                sum += (hi shl 8) or lo
                i += 2
            }
            out[j++] = sum.toFloat() / ch / 32768f
        }
        return out
    }

    private fun rms(x: FloatArray): Double = sqrt(x.sumOf { (it.toDouble()) * it } / x.size)

    private fun case(acc: Accelerator) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val cpu = extract(Accelerator.CPU, File(ctx.filesDir, "long-cpu.wav"))
        val gpu = extract(acc, File(ctx.filesDir, "long-gpu.wav"))

        var peak = 0f
        for (i in minOf(cpu.pcm.size, gpu.pcm.size) - 1 downTo 0) {
            val d = kotlin.math.abs(cpu.pcm[i] - gpu.pcm[i])
            if (d > peak) peak = d
        }
        Log.i(tag, "cpu ${cpu.ms}ms rms=${"%.5f".format(rms(cpu.pcm))} ${cpu.stages}")
        Log.i(tag, "gpu ${gpu.ms}ms rms=${"%.5f".format(rms(gpu.pcm))} ${gpu.stages}")
        Log.i(
            tag,
            "speedup ${"%.2f".format(cpu.ms.toDouble() / gpu.ms)}x, " +
                    "frames ${cpu.pcm.size}, peak sample diff ${"%.5f".format(peak)}",
        )
        assertTrue("gpu output empty", gpu.pcm.size > cpu.pcm.size / 2)
        assertTrue("gpu and cpu diverged: $peak", peak < 0.01f)
    }

    @Test
    fun cpuVsGpu() = case(Accelerator.GPU)
}
