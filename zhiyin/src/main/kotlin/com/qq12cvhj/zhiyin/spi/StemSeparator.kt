package com.qq12cvhj.zhiyin.spi

import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink
import com.qq12cvhj.zhiyin.audio.StereoAudio
import java.io.Closeable

/**
 * A pluggable "how do I split this song" implementation.
 *
 * The contract is deliberately waveform-in / waveform-out: Spleeter consumes a
 * magnitude spectrogram that the caller has to compute, while Demucs / MDX take
 * raw audio and do their own STFT internally. Keeping the SPI at the waveform
 * level lets every backend live behind the same interface.
 *
 * Implementations are expected to be reusable (call [separate] many times) and
 * must be closed to release native resources.
 */
interface StemSeparator : Closeable {

    /** Stable identifier, e.g. "spleeter-2stems". */
    val id: String

    /** Human readable name for UI. */
    val displayName: String

    /** What this backend produces. */
    val stems: List<Stem>

    /**
     * Splits [audio] (44.1 kHz stereo) into stems.
     *
     * @param progress called with 0f..1f; must be cheap and thread safe.
     * @return stem id -> interleaved stereo samples.
     */
    fun separate(audio: StereoAudio, progress: (Float) -> Unit = {}): Map<String, FloatArray>

    /**
     * Streaming variant: reads through [PcmSource] and pushes finished samples
     * into [StemSink]. Backends that can process segment by segment should
     * override this; the default materialises the whole track and calls
     * [separate], so it is correct but not memory friendly.
     */
    fun separateTo(source: PcmSource, sink: StemSink, progress: (Float) -> Unit = {}) {
        val audio = StereoAudio(FloatArray(source.frames), FloatArray(source.frames))
        val chunk = FloatArray(4096 * 2)
        var pos = 0
        while (pos < source.frames) {
            val count = minOf(4096, source.frames - pos)
            source.read(pos, count, chunk)
            for (i in 0 until count) {
                audio.left[pos + i] = chunk[2 * i]
                audio.right[pos + i] = chunk[2 * i + 1]
            }
            pos += count
        }
        val stems = separate(audio, progress)
        stems.values.forEachIndexed { index, samples ->
            var written = 0
            while (written < source.frames) {
                val count = minOf(4096, source.frames - written)
                sink.write(index, written, samples, written, count)
                written += count
            }
        }
    }

    override fun close() {}
}
