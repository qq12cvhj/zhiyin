package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qq12cvhj.zhiyin.spi.SeparationModel
import com.qq12cvhj.zhiyin.spleeter.LiteRtModel
import com.qq12cvhj.zhiyin.spleeter.SpleeterSeparator
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Compares accelerator configurations on the same segment.
 *
 * Fixtures (pushed into the app's files dir by tools/push-gpu-fixtures.sh):
 *   spleeter_2stems_f32.tflite / spleeter_2stems_f16.tflite
 *   seg_in.f32, seg_out_{vocals,accompaniment}.f32   (segment 0 of the golden set)
 */
@RunWith(AndroidJUnit4::class)
class GpuBenchTest {

    private val tag = "GpuBench"
    private val insts = listOf("vocals", "accompaniment")

    private fun dir(): File = InstrumentationRegistry.getInstrumentation().targetContext.filesDir

    private fun readFloats(file: File, count: Int): FloatArray {
        val bytes = file.readBytes()
        check(bytes.size >= count * 4) { "${file.name}: ${bytes.size} bytes, need ${count * 4}" }
        val out = FloatArray(count)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
        return out
    }

    private fun sdr(ref: FloatArray, est: FloatArray): Double {
        var sig = 0.0
        var err = 0.0
        for (i in ref.indices) {
            val r = ref[i].toDouble()
            val d = r - est[i]
            sig += r * r
            err += d * d
        }
        if (err == 0.0) return Double.POSITIVE_INFINITY
        return 10.0 * Math.log10(sig / err)
    }

    /** Runs [runs] inferences and returns (best, mean) milliseconds. */
    private fun time(model: SeparationModel, input: FloatArray, runs: Int): Pair<Long, Long> {
        val outs = Array(model.instruments.size) { FloatArray(SeparationModel.SEGMENT_FLOATS) }
        repeat(2) { model.run(input, outs) }               // warm up
        val samples = LongArray(runs)
        for (r in 0 until runs) {
            val t0 = System.nanoTime()
            model.run(input, outs)
            samples[r] = (System.nanoTime() - t0) / 1_000_000
        }
        samples.sort()
        return samples.first() to samples[samples.size / 2]
    }

    private fun bench(label: String, mode: LiteRtModel.Mode, threads: Int, runs: Int) {
        // fixtures only exist on debuggable builds; timing works without them
        val haveFixtures = File(dir(), "seg_in.f32").exists()
        val input = if (haveFixtures) {
            readFloats(File(dir(), "seg_in.f32"), SeparationModel.SEGMENT_FLOATS)
        } else {
            FloatArray(SeparationModel.SEGMENT_FLOATS) { (it % 97).toFloat() / 97f }
        }
        val ref0 = if (haveFixtures) readFloats(File(dir(), "seg_out_vocals.f32"), SeparationModel.SEGMENT_FLOATS) else null
        val ref1 = if (haveFixtures) readFloats(File(dir(), "seg_out_accompaniment.f32"), SeparationModel.SEGMENT_FLOATS) else null

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val tCreate = System.currentTimeMillis()
        val model = runCatching {
            LiteRtModel.fromAsset(ctx, SpleeterSeparator.ASSET, insts, threads = threads, mode = mode)
        }.getOrElse {
            Log.w(tag, "$label: load failed", it)
            return
        }
        val createMs = System.currentTimeMillis() - tCreate
        val acc = model.accelerator
        val (best, med) = time(model, input, runs)
        val outs = Array(2) { FloatArray(SeparationModel.SEGMENT_FLOATS) }
        model.run(input, outs)
        val quality = if (ref0 != null && ref1 != null) {
            "sdr=${"%.1f".format(sdr(ref0, outs[0]))}/${"%.1f".format(sdr(ref1, outs[1]))} dB"
        } else {
            "sdr=n/a (no fixtures) rms=${"%.4f".format(kotlin.math.sqrt(outs[0].sumOf { (it * it).toDouble() } / outs[0].size))}"
        }
        Log.i(tag, "$label [acc=$acc] create=${createMs}ms best=${best}ms median=${med}ms $quality")
        model.close()
    }

    /** The shipped asset, through the library wrapper: CPU vs GPU. */
    @Test
    fun acceleratorMatrix() {
        bench("asset/cpu4", LiteRtModel.Mode.CPU, threads = 4, runs = 5)
        bench("asset/gpu", LiteRtModel.Mode.GPU, threads = 4, runs = 5)
    }
}
