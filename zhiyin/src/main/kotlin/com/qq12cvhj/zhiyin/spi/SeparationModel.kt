package com.qq12cvhj.zhiyin.spi

import java.io.Closeable
import com.qq12cvhj.zhiyin.spleeter.SpleeterParams

/**
 * Runs one 512-frame segment of the spleeter U-Net.
 *
 * Input  : `SEGMENT_FRAMES * MODEL_BINS * CHANNELS` floats, layout `[frame][bin][channel]`,
 *          i.e. the magnitude spectrogram of the *lower* 1024 bins.
 * Output : one array per instrument, same layout (the masked magnitude
 *          spectrogram, as produced by the "multiply" layer of the graph).
 */
interface SeparationModel : Closeable {

    /** Instrument names, in the order [run] fills the output arrays. */
    val instruments: List<String>

    /** Runs a single segment. `outputs` is preallocated, one array per instrument. */
    fun run(input: FloatArray, outputs: Array<FloatArray>)

    override fun close() {}

    companion object {
        /** Number of floats of one segment. */
        const val SEGMENT_FLOATS =
            SpleeterParams.SEGMENT_FRAMES * SpleeterParams.MODEL_BINS * SpleeterParams.CHANNELS
    }
}
