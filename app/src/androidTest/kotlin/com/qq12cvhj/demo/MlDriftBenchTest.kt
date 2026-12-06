package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ML Drift (LiteRT GPU accelerator) experiment, mirroring GpuBenchTest.
 *
 * Correctness is checked against the f16-TFLite golden segment output, so the
 * SDR numbers are directly comparable with the legacy GL numbers logged by
 * [GpuBenchTest] (best config there: 1.8/9.6 dB, i.e. broken).
 */
@RunWith(AndroidJUnit4::class)
class MlDriftBenchTest {

    private val tag = "MlDrift"
    private val floats = 512 * 1024 * 2
    private val outs = listOf("vocals", "accompaniment")

    private fun dir(): File = InstrumentationRegistry.getInstrumentation().targetContext.filesDir

    private fun readFloats(file: File): FloatArray {
        val bytes = file.readBytes()
        val out = FloatArray(floats)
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
        return if (err == 0.0) Double.POSITIVE_INFINITY else 10.0 * Math.log10(sig / err)
    }

    private fun bench(label: String, modelFile: File, options: CompiledModel.Options, runs: Int = 5) {
        val env = Environment.create()
        val input = readFloats(File(dir(), "seg_in.f32"))
        val ref0 = readFloats(File(dir(), "seg_out_vocals.f32"))
        val ref1 = readFloats(File(dir(), "seg_out_accompaniment.f32"))

        val model = try {
            CompiledModel.create(modelFile.absolutePath, options, env)
        } catch (e: Throwable) {
            Log.w(tag, "$label: create failed: ${e.message}")
            return
        }
        try {
            val inBufs = model.createInputBuffers()
            val outBufs = model.createOutputBuffers()
            Log.i(tag, "$label: inputs=${inBufs.size} outputs=${outBufs.size}")

            fun once() {
                inBufs[0].writeFloat(input)
                model.run(inBufs, outBufs, 0)
            }

            repeat(2) { once() }
            val samples = LongArray(runs)
            for (r in 0 until runs) {
                val t0 = System.nanoTime()
                once()
                samples[r] = (System.nanoTime() - t0) / 1_000_000
            }
            once()
            val got0 = outBufs[0].readFloat()
            val got1 = outBufs[1].readFloat()
            samples.sort()
            Log.i(
                tag,
                "$label: best=${samples.first()}ms median=${samples[samples.size / 2]}ms " +
                        "sdr=${"%.1f".format(sdr(ref0, got0))}/${"%.1f".format(sdr(ref1, got1))} dB",
            )
        } finally {
            model.close()
        }
    }

    @Test
    fun litertMatrix() {
        val files = listOf(
            "f32" to File(dir(), "spleeter_2stems_f32.tflite"),
            "f16" to File(dir(), "spleeter_2stems_f16.tflite"),
            "gpu-f32" to File(dir(), "spleeter_2stems_gpu_f32.tflite"),
            "gpu-f16" to File(dir(), "spleeter_2stems_gpu_f16.tflite"),
        ).filter { it.second.exists() }

        bench("cpu4/f32", File(dir(), "spleeter_2stems_f32.tflite"), CompiledModel.Options(Accelerator.CPU).apply {
            cpuOptions = CompiledModel.CpuOptions(numThreads = 4)
        })
        val precisions = listOf(
            CompiledModel.GpuOptions.Precision.FP16,
            CompiledModel.GpuOptions.Precision.FP16_WITH_FP32_ACCUM,
            CompiledModel.GpuOptions.Precision.FP32,
        )
        for ((name, file) in files) {
            for (prec in precisions) {
                bench(
                    "gpu-$prec/$name",
                    file,
                    CompiledModel.Options(Accelerator.GPU).apply {
                        gpuOptions = CompiledModel.GpuOptions(
                            precision = prec,
                            backend = CompiledModel.GpuOptions.Backend.OPENCL,
                        )
                    },
                )
            }
        }
    }
}
