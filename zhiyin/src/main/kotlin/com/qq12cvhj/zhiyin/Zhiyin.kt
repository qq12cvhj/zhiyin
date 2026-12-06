package com.qq12cvhj.zhiyin

import android.content.Context
import com.qq12cvhj.zhiyin.spi.StemRouter
import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.ResamplingPcmSource
import com.qq12cvhj.zhiyin.spleeter.SpleeterEngine
import com.qq12cvhj.zhiyin.audio.StemSink
import com.qq12cvhj.zhiyin.spleeter.StreamingSeparator
import com.qq12cvhj.zhiyin.audio.WavFilePcmSource
import com.qq12cvhj.zhiyin.audio.WavStemSink
import com.qq12cvhj.zhiyin.internal.AudioDecoder
import com.qq12cvhj.zhiyin.spleeter.LiteRtModel
import com.qq12cvhj.zhiyin.spleeter.SpleeterSeparator
import java.io.Closeable
import java.io.File

/** Which separation model to use. */
enum class Backend {
    /** Bundled 2-stem model, ~20x realtime, 39 MB inside the APK. */
    SPLEETER,

    /** 4-stem htdemucs, better quality, ~1.4x realtime, needs the 316 MB model. */
    DEMUCS,
}

/** Which compute unit runs the model. */
enum class Accelerator {
    /** GPU when the device has a working delegate, else CPU. */
    AUTO,

    /** Always CPU: slower but lowest power, and no GPU warm-up. */
    CPU,

    /** Force GPU; throws instead of silently falling back. */
    GPU,
}

/** Which decoder turns the input file into PCM. */
enum class Decoder {
    /** Platform MediaCodec, works for everything Android can play. */
    MEDIA_CODEC,

    /** FFmpeg (RxFFmpeg). No fallback: if it fails the extraction fails. */
    FFMPEG,
}

/** Stage of an offline extraction. */
enum class Stage { DECODING, LOADING, SEPARATING, DONE }

/** Receives [fraction] in 0..1 for the current [stage]. */
fun interface ProgressListener {
    fun onProgress(stage: Stage, fraction: Float)
}

/**
 * The whole public API of the library.
 *
 * Two entry points:
 *  - [extract]: offline, file in / stem files out
 *  - [stream]: live, PCM chunks in / BGM chunks out
 *
 * Everything else (models, DSP, backends) is internal.
 */
object Zhiyin {

    private const val MODEL_ASSET = "spleeter_2stems_f16.tflite"
    private const val BACKGROUND_STEM = 1   // Spleeter: 0 = vocals, 1 = accompaniment

    @Volatile
    private var appContext: Context? = null

    internal fun attach(context: Context) {
        appContext = context.applicationContext
    }

    private fun requireContext(): Context =
        appContext ?: error("Stems is not initialised; is the library manifest merged?")

    /**
     * Extracts stems of [inputPath] (any format Android can decode).
     *
     * @param outputPath where the backing track is written (16-bit WAV)
     * @param vocalsOutputPath when non-null, the isolated vocal is written there too
     * @param accelerator compute unit for the model; [Accelerator.CPU] for comparison
     * @return true when the file was written
     */
    fun extract(
        inputPath: String,
        outputPath: String,
        backend: Backend = Backend.SPLEETER,
        decoder: Decoder = Decoder.MEDIA_CODEC,
        vocalsOutputPath: String? = null,
        accelerator: Accelerator = Accelerator.AUTO,
        listener: ProgressListener? = null,
    ): Boolean {
        val context = requireContext()
        val input = File(inputPath)
        require(input.isFile) { "input not found: $inputPath" }

        val temp = File(context.cacheDir, "stems-src.wav")
        try {
            listener?.onProgress(Stage.DECODING, 0f)
            val (_, rate) = AudioDecoder.decodeFileToWav(
                inputPath, temp,
                if (decoder == Decoder.FFMPEG) AudioDecoder.Decoder.FFMPEG
                else AudioDecoder.Decoder.MEDIA_CODEC,
            )
            listener?.onProgress(Stage.DECODING, 1f)

            val raw = WavFilePcmSource(temp)
            try {
            val source: PcmSource =
                if (rate == 44_100) raw else ResamplingPcmSource(raw, rate, 44_100)

            val output = File(outputPath).apply { parentFile?.mkdirs() }
            val bgmSink = WavStemSink(listOf(output))
            val vocalsFile = vocalsOutputPath?.let { File(it).apply { parentFile?.mkdirs() } }
            val vocalsSink: StemSink =
                vocalsFile?.let { WavStemSink(listOf(it)) } ?: DiscardSink

            listener?.onProgress(Stage.LOADING, 0f)
            val separator = newSeparator(context, backend, accelerator)
            listener?.onProgress(Stage.SEPARATING, 0f)

            val router = StemRouter(separator.stems.map { it.id }, vocalsSink, bgmSink)
            try {
                separator.separateTo(source, router) { p ->
                    listener?.onProgress(Stage.SEPARATING, p)
                }
            } finally {
                separator.close()
            }

            bgmSink.finish()
            (vocalsSink as? WavStemSink)?.finish()

            val ok = output.length() > 44
            listener?.onProgress(Stage.DONE, 1f)
            return ok
            } finally {
                raw.close()
            }
        } finally {
            temp.delete()
        }
    }

    /**
     * Opens a live BGM stream. Feed interleaved stereo float PCM at 44.1 kHz;
     * every [ZhiyinStream.write] returns the BGM for whatever became final.
     */
    fun stream(accelerator: Accelerator = Accelerator.AUTO): ZhiyinStream {
        val context = requireContext()
        val model = newModel(context, accelerator)
        val engine = SpleeterEngine(model, threads = 4)
        return ZhiyinStream(
            StreamingSeparator(engine, intArrayOf(BACKGROUND_STEM)),
            model.accelerator,
        )
    }

    /** True when [backend] can run (its model is available). */
    fun isBackendAvailable(backend: Backend): Boolean = when (backend) {
        Backend.SPLEETER -> true
        Backend.DEMUCS -> appContext?.let { demucsModel(it).isFile } ?: false
    }

    private fun newModel(context: Context, accelerator: Accelerator) =
        LiteRtModel.fromAsset(
            context, MODEL_ASSET, listOf("vocals", "accompaniment"),
            threads = 4, mode = accelerator.toMode(),
        )

    private fun Accelerator.toMode(): LiteRtModel.Mode = when (this) {
        Accelerator.AUTO -> LiteRtModel.Mode.AUTO
        Accelerator.CPU -> LiteRtModel.Mode.CPU
        Accelerator.GPU -> LiteRtModel.Mode.GPU
    }

    private fun newSeparator(context: Context, backend: Backend, accelerator: Accelerator) = when (backend) {
        Backend.SPLEETER -> SpleeterSeparator(newModel(context, accelerator))
        Backend.DEMUCS -> {
            val model = demucsModel(context)
            require(model.isFile) { "Demucs model missing: ${model.absolutePath}" }
            com.qq12cvhj.zhiyin.demucs.DemucsSeparator.open(model, threads = 4)
        }
    }

    /** Conventional location; the host app is expected to download/copy it there. */
    private fun demucsModel(context: Context) = File(context.filesDir, "htdemucs.onnx")
}

/** Writes nothing: used when only the backing track is wanted. */
private object DiscardSink : StemSink {
    override fun write(stemIndex: Int, offset: Int, samples: FloatArray, fromIndex: Int, count: Int) = Unit
}

/**
 * Live BGM stream.
 *
 * Feed PCM with [write]; it returns the BGM chunk for the samples that are
 * final, or null when not enough audio has arrived yet. Call [finish] at the
 * end to flush the tail. Latency is one model window (~11.9 s).
 */
class ZhiyinStream internal constructor(
    private val core: StreamingSeparator,
    /** Compute unit actually in use: `"gpu"` or `"cpu"` (AUTO may fall back). */
    val accelerator: String,
) : Closeable {

    val sampleRate: Int get() = core.sampleRate
    val channels: Int get() = core.channels

    /** Algorithmic latency in milliseconds (one 512-frame segment). */
    val latencyMs: Int get() = core.latencyMs

    /**
     * @param pcm interleaved stereo, [frames] * 2 floats
     * @param frames number of stereo frames in [pcm]
     * @return interleaved BGM for the frames that became final, or null
     */
    fun write(pcm: FloatArray, frames: Int): FloatArray? = core.write(pcm, frames)

    /** Flushes the remaining tail (zero padded). */
    fun finish(): FloatArray? = core.finish()

    override fun close() = core.close()
}
