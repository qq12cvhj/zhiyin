package com.qq12cvhj.zhiyin.spleeter

import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink
import com.qq12cvhj.zhiyin.audio.StereoAudio
import com.qq12cvhj.zhiyin.spi.Stem
import com.qq12cvhj.zhiyin.spi.StemSeparator

/**
 * Spleeter 2stems (vocals / accompaniment) running on TFLite CPU.
 *
 * Numbers are measured on a Galaxy S24 Ultra: ~333 ms per 11.9 s segment for the
 * model, ~20x realtime for the whole pipeline (STFT + model + iSTFT).
 */
class SpleeterSeparator(
    private val model: LiteRtModel,
    threads: Int = 4,
) : StemSeparator {

    private val engine = SpleeterEngine(model, threads)

    override val id = ID
    override val displayName = "Spleeter 2stems"
    override val stems = listOf(Stem.VOCALS, Stem.ACCOMPANIMENT)

    override fun separate(audio: StereoAudio, progress: (Float) -> Unit): Map<String, FloatArray> =
        engine.separate(audio, progress)

    /** True streaming: constant memory regardless of track length. */
    override fun separateTo(source: PcmSource, sink: StemSink, progress: (Float) -> Unit) =
        engine.separateStreaming(source, sink, progress)

    override fun close() {
        engine.close()
    }

    companion object {
        const val ID = "spleeter-2stems"
        const val ASSET = "spleeter_2stems_f16.tflite"
    }
}