package com.qq12cvhj.zhiyin.spleeter

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.qq12cvhj.zhiyin.spi.SeparationModel
import java.io.File

/**
 * LiteRT backend for the spleeter U-Net (CPU or GPU).
 *
 * The model is memory-mapped straight out of the APK (`noCompress "tflite"`),
 * so no 39 MB copy to the data directory is needed. Inference goes through
 * [TensorBuffer]s, which keeps the float arrays flat instead of boxed.
 *
 * ## Why LiteRT and not `org.tensorflow:tensorflow-lite`
 *
 * The GPU accelerator (ML Drift) is what makes this model 6x faster on a phone,
 * and it only ships with the LiteRT artifacts. Two model details matter for it:
 * the graph must not use `TRANSPOSE_CONV` v4 (the converter fuses the Keras
 * deconv bias into a fourth input, which only the CPU kernel supports), and the
 * delegate refuses to compile a graph that is split across partitions. Both are
 * handled at export time (`export/export_tflite_gpu.py`).
 */
class LiteRtModel private constructor(
    private val model: CompiledModel,
    private val environment: Environment,
    private val inputBuffer: TensorBuffer,
    private val outputBuffers: List<TensorBuffer>,
    override val instruments: List<String>,
    /** Accelerator actually in use: `"gpu"` or `"cpu"`. */
    val accelerator: String,
) : SeparationModel {

    private val nInstruments = instruments.size

    override fun run(input: FloatArray, outputs: Array<FloatArray>) {
        require(input.size == SeparationModel.SEGMENT_FLOATS) { "bad input size" }
        require(outputs.size == nInstruments) { "expected $nInstruments output arrays" }
        inputBuffer.writeFloat(input)
        model.run(listOf(inputBuffer), outputBuffers, 0)
        for (i in 0 until nInstruments) {
            outputBuffers[i].readFloat().copyInto(outputs[i])
        }
    }

    override fun close() {
        model.close()
        environment.close()
    }

    /** Which accelerator to try first. */
    enum class Mode { CPU, GPU, AUTO }

    companion object {
        fun fromAsset(
            context: Context,
            assetName: String,
            instruments: List<String>,
            threads: Int = 4,
            mode: Mode = Mode.AUTO,
        ): LiteRtModel {
            val current = Environment.create()
            val gpu = if (mode == Mode.CPU) null else try {
                CompiledModel.create(
                    context.assets, assetName, options(Mode.GPU, threads), current,
                )
            } catch (e: Throwable) {
                if (mode == Mode.GPU) {
                    current.close()
                    throw e
                }
                null
            }
            if (gpu != null) return wrap(gpu, current, instruments, "gpu")
            return wrap(
                CompiledModel.create(context.assets, assetName, options(Mode.CPU, threads), current),
                current, instruments, "cpu",
            )
        }

        fun fromFile(
            file: File,
            instruments: List<String>,
            threads: Int = 4,
            mode: Mode = Mode.AUTO,
        ): LiteRtModel {
            val current = Environment.create()
            val gpu = if (mode == Mode.CPU) null else try {
                CompiledModel.create(file.absolutePath, options(Mode.GPU, threads), current)
            } catch (e: Throwable) {
                if (mode == Mode.GPU) {
                    current.close()
                    throw e
                }
                null
            }
            if (gpu != null) return wrap(gpu, current, instruments, "gpu")
            return wrap(
                CompiledModel.create(file.absolutePath, options(Mode.CPU, threads), current),
                current, instruments, "cpu",
            )
        }

        private fun wrap(
            model: CompiledModel,
            environment: Environment,
            instruments: List<String>,
            accelerator: String,
        ): LiteRtModel = LiteRtModel(
            model = model,
            environment = environment,
            inputBuffer = model.createInputBuffers()[0],
            outputBuffers = model.createOutputBuffers(),
            instruments = instruments,
            accelerator = accelerator,
        )

        private fun options(mode: Mode, threads: Int): CompiledModel.Options =
            when (mode) {
                Mode.CPU -> CompiledModel.Options(Accelerator.CPU).apply {
                    cpuOptions = CompiledModel.CpuOptions(numThreads = threads)
                }
                // FP32 keeps the GPU result bit-comparable with the CPU path
                // (measured 130 dB agreement) for 60 ms/segment instead of
                // 42 ms; FP16 was 50 dB, i.e. audibly different artifacts.
                Mode.GPU -> CompiledModel.Options(Accelerator.GPU).apply {
                    gpuOptions = CompiledModel.GpuOptions(
                        precision = CompiledModel.GpuOptions.Precision.FP32,
                        backend = CompiledModel.GpuOptions.Backend.OPENCL,
                    )
                }
                Mode.AUTO -> options(Mode.CPU, threads)
            }
    }
}
