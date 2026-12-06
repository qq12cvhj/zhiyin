package com.qq12cvhj.zhiyin.spleeter

import android.content.Context
import com.qq12cvhj.zhiyin.spi.SeparationModel
import com.qq12cvhj.zhiyin.spleeter.SpleeterParams
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * TFLite backend for the spleeter U-Net (CPU or GPU).
 *
 * The model is memory-mapped straight out of the APK (`noCompress "tflite"`),
 * so no 39 MB copy to the data directory is needed. Inference uses direct
 * [ByteBuffer]s to avoid allocating a boxed 4-D float array per call.
 */
class LiteRtModel private constructor(
    private val interpreter: Interpreter,
    private val gpuDelegate: GpuDelegate?,
    override val instruments: List<String>,
) : SeparationModel {

    private val nInstruments = instruments.size
    private val bytesPerSegment = SeparationModel.SEGMENT_FLOATS * 4

    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(bytesPerSegment).order(ByteOrder.nativeOrder())
    private val outputBuffers: Array<ByteBuffer> = Array(nInstruments) {
        ByteBuffer.allocateDirect(bytesPerSegment).order(ByteOrder.nativeOrder())
    }

    /** Accelerator actually in use: "gpu" or "cpu". */
    val accelerator: String = if (gpuDelegate != null) "gpu" else "cpu"

    override fun run(input: FloatArray, outputs: Array<FloatArray>) {
        require(input.size == SeparationModel.SEGMENT_FLOATS) { "bad input size" }
        inputBuffer.rewind()
        inputBuffer.asFloatBuffer().put(input)

        val targets = HashMap<Int, Any>(nInstruments)
        for (i in 0 until nInstruments) {
            outputBuffers[i].rewind()
            targets[i] = outputBuffers[i]
        }
        interpreter.runForMultipleInputsOutputs(arrayOf<Any>(inputBuffer), targets)

        for (i in 0 until nInstruments) {
            outputBuffers[i].rewind()
            outputBuffers[i].asFloatBuffer().get(outputs[i])
        }
    }

    override fun close() {
        interpreter.close()
        gpuDelegate?.close()
    }

    companion object {
        val INPUT_SHAPE = intArrayOf(
            1, SpleeterParams.SEGMENT_FRAMES, SpleeterParams.MODEL_BINS, SpleeterParams.CHANNELS
        )

        fun fromAsset(
            context: Context,
            assetName: String,
            instruments: List<String>,
            threads: Int = 4,
            useXnnpack: Boolean = false,
            useGpu: Boolean = false,
        ): LiteRtModel =
            create(loadMapped(context, assetName), instruments, threads, useXnnpack, useGpu)

        fun fromFile(
            file: java.io.File,
            instruments: List<String>,
            threads: Int = 4,
            useXnnpack: Boolean = false,
            useGpu: Boolean = false,
        ): LiteRtModel =
            create(mapFile(file), instruments, threads, useXnnpack, useGpu)

        fun mapFile(file: java.io.File): MappedByteBuffer =
            FileInputStream(file).use { stream ->
                stream.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
            }

        fun create(
            model: MappedByteBuffer,
            instruments: List<String>,
            threads: Int = 4,
            useXnnpack: Boolean = false,
            useGpu: Boolean = false,
        ): LiteRtModel {
            if (useGpu) {
                // the delegate may be unsupported: fall back to CPU instead of failing
                var delegate: GpuDelegate? = null
                runCatching { delegate = GpuDelegate() }
                    .onFailure { android.util.Log.w("LiteRtModel", "GpuDelegate() failed", it) }
                if (delegate != null) {
                    val withGpu = runCatching {
                        Interpreter(
                            model,
                            Interpreter.Options().apply {
                                addDelegate(delegate)
                                setNumThreads(threads)
                            },
                        )
                    }.onFailure {
                        android.util.Log.w("LiteRtModel", "Interpreter(gpu) failed", it)
                    }.getOrNull()
                    if (withGpu != null) return LiteRtModel(withGpu, delegate, instruments)
                    runCatching { delegate!!.close() }
                    model.rewind()
                }
            }
            val interpreter = Interpreter(
                model,
                Interpreter.Options().apply {
                    setNumThreads(threads)
                    // Measured on Galaxy S24 Ultra: XNNPACK 938 ms/segment vs
                    // TFLite's own kernels 333 ms/segment for this model.
                    setUseXNNPACK(useXnnpack)
                },
            )
            return LiteRtModel(interpreter, null, instruments)
        }

        fun loadMapped(context: Context, assetName: String): MappedByteBuffer {
            context.assets.openFd(assetName).use { afd ->
                FileInputStream(afd.fileDescriptor).use { stream ->
                    return stream.channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        afd.startOffset,
                        afd.declaredLength,
                    )
                }
            }
        }
    }
}
