package com.qq12cvhj.zhiyin.spleeter

import kotlin.math.PI
import kotlin.math.cos

/**
 * All constants that the official spleeter 2stems pipeline uses.
 *
 * They are *not* tunable: they have to match the checkpoint exactly, see
 * `spleeter/model/__init__.py` in the upstream repo.
 */
object SpleeterParams {
    const val SAMPLE_RATE = 44100
    const val N_FFT = 4096
    const val HOP = 1024

    /** Frames per model segment (the `T` of the config). */
    const val SEGMENT_FRAMES = 512

    /** Frequency bins fed to the model (`F` of the config). */
    const val MODEL_BINS = 1024

    /** Frequency bins of a full real STFT (N_FFT/2 + 1). */
    const val SPEC_BINS = N_FFT / 2 + 1

    const val CHANNELS = 2

    /** `separation_exponent` in the config. */
    const val SEPARATION_EXPONENT = 2.0f

    const val EPSILON = 1e-10f

    /**
     * `EstimatorSpecBuilder.WINDOW_COMPENSATION_FACTOR`.
     *
     * TF's inverse_stft does no window-sum normalisation, so a hann window at
     * 75% overlap has a reconstruction gain of exactly 1.5; spleeter cancels it
     * with 2/3. Both constants together reproduce the original waveform.
     */
    const val WINDOW_COMPENSATION = 2.0f / 3.0f

    /** Samples covered by one segment (before the trailing frame overlap). */
    const val SEGMENT_STRIDE = SEGMENT_FRAMES * HOP

    /** Periodic hann window, identical to `tf.signal.hann_window(periodic=True)`. */
    val WINDOW: FloatArray = FloatArray(N_FFT) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / N_FFT)).toFloat()
    }
}
