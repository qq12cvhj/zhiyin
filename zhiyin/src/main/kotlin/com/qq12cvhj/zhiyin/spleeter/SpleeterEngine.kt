package com.qq12cvhj.zhiyin.spleeter

import org.jtransforms.fft.FloatFFT_1D
import java.io.Closeable
import java.util.Arrays
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.sqrt
import com.qq12cvhj.zhiyin.spi.SeparationModel
import com.qq12cvhj.zhiyin.audio.StereoAudio
import com.qq12cvhj.zhiyin.audio.PcmSource
import com.qq12cvhj.zhiyin.audio.StemSink

/**
 * The spleeter 2stems inference pipeline (STFT -> model -> ratio masks -> iSTFT).
 *
 * Every step mirrors `spleeter/model/__init__.py` of the official implementation:
 *
 *  1. prepend [SpleeterParams.N_FFT] zeros to the waveform
 *  2. STFT with periodic hann, hop 1024, pad_end
 *  3. keep the lower [SpleeterParams.MODEL_BINS] bins of the magnitude spectrogram
 *  4. split into segments of [SpleeterParams.SEGMENT_FRAMES] frames
 *  5. run the U-Net, get one masked magnitude spectrogram per instrument
 *  6. ratio mask = (out^2 + eps/n) / (sum(out^2) + eps), zero-extended to 2049 bins
 *  7. iSTFT with overlap-add, scaled by 2/3 (spleeter's window compensation)
 *
 * Processing is done segment by segment, so memory stays O(one segment) instead of
 * O(whole song) like the old ND4J implementation.
 *
 * ## Parallelism
 *
 * The expensive part of the DSP is the FFT work. Frames are completely independent
 * there, so they are spread over [threads] workers. The overlap-add itself is kept
 * **sequential and in frame order** (see [overlapAdd]) so the floating point
 * accumulation order is identical to the single threaded version: enabling threads
 * does not change a single output sample.
 */
class SpleeterEngine(
    private val model: SeparationModel,
    // 4 is the measured sweet spot on ARM big.LITTLE (8 was slightly slower on
    // a Galaxy S24 Ultra because the extra workers land on the little cores).
    threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    /** Fuse the magnitude pass into the STFT loop (A/B switch, see the benchmark). */
    private val fuseMagnitude: Boolean = false,
) : Closeable {

    /** Number of workers used for the FFT stages. */
    val threads: Int = threads.coerceAtLeast(1)

    /** Instruments produced by the underlying model. */
    val instruments: List<String> get() = model.instruments

    private val fft = FloatFFT_1D(SpleeterParams.N_FFT.toLong())
    private val window = SpleeterParams.WINDOW

    private val specFloats =
        SpleeterParams.SEGMENT_FRAMES * SpleeterParams.SPEC_BINS * SpleeterParams.CHANNELS

    /** One inverse-transformed frame per worker slice: [frame][sample][channel]. */
    private val timeFrames = FloatArray(
        SpleeterParams.SEGMENT_FRAMES * SpleeterParams.N_FFT * SpleeterParams.CHANNELS
    )

    private val pool: ExecutorService? =
        if (this.threads > 1) Executors.newFixedThreadPool(this.threads) else null

    /** Per-phase timings of the last [separate] call, in milliseconds. */
    data class PhaseTimings(
        val stftMs: Double,
        val magnitudeMs: Double,
        val modelMs: Double,
        val maskMs: Double,
        val inverseMs: Double,
        val overlapMs: Double,
    )

    var lastTimings: PhaseTimings? = null
        private set

    fun frameCount(samples: Int): Int =
        (samples + SpleeterParams.N_FFT + SpleeterParams.HOP - 1) / SpleeterParams.HOP

    fun segmentCount(samples: Int): Int =
        (frameCount(samples) + SpleeterParams.SEGMENT_FRAMES - 1) / SpleeterParams.SEGMENT_FRAMES

    /**
     * Separates [audio] into stems.
     *
     * @return instrument name -> interleaved stereo samples, one [FloatArray] per stem.
     */
    fun separate(
        audio: StereoAudio,
        progress: (Float) -> Unit = {},
    ): Map<String, FloatArray> {
        val n = audio.frames
        val segments = segmentCount(n)
        val nInstruments = model.instruments.size

        val re = FloatArray(specFloats)
        val im = FloatArray(specFloats)
        val magnitude = FloatArray(SeparationModel.SEGMENT_FLOATS)
        val sumSq = FloatArray(SeparationModel.SEGMENT_FLOATS)
        val modelOut = Array(nInstruments) { FloatArray(SeparationModel.SEGMENT_FLOATS) }
        val output = Array(nInstruments) { FloatArray(n * 2) }

        var tStft = 0L
        var tMag = 0L
        var tModel = 0L
        var tMask = 0L
        var tInverse = 0L
        var tOverlap = 0L
        for (s in 0 until segments) {
            val startFrame = s * SpleeterParams.SEGMENT_FRAMES
            var t = System.nanoTime()
            computeSpectra(audio, startFrame, re, im, if (fuseMagnitude) magnitude else null)
            tStft += System.nanoTime() - t
            if (!fuseMagnitude) {
                t = System.nanoTime()
                fillMagnitude(re, im, magnitude)
                tMag += System.nanoTime() - t
            }
            t = System.nanoTime()
            model.run(magnitude, modelOut)
            tModel += System.nanoTime() - t
            t = System.nanoTime()
            fillSumOfSquares(modelOut, sumSq)
            tMask += System.nanoTime() - t
            for (i in 0 until nInstruments) {
                t = System.nanoTime()
                maskedInverseFrames(re, im, modelOut[i], sumSq)
                tInverse += System.nanoTime() - t
                t = System.nanoTime()
                overlapAdd(startFrame, output[i])
                tOverlap += System.nanoTime() - t
            }
            progress((s + 1).toFloat() / segments)
        }
        lastTimings = PhaseTimings(
            tStft / 1e6, tMag / 1e6, tModel / 1e6, tMask / 1e6, tInverse / 1e6, tOverlap / 1e6,
        )

        return LinkedHashMap<String, FloatArray>().apply {
            model.instruments.forEachIndexed { i, name -> put(name, output[i]) }
        }
    }

    /**
     * Same separation as [separate], but reads the input through [PcmSource] and
     * emits finished samples through [StemSink], so peak memory is O(one segment)
     * instead of O(whole song).
     *
     * The output is bit-identical to [separate]: segments are still processed in
     * order and every output sample receives its contributions in frame order.
     */
    fun separateStreaming(
        source: PcmSource,
        sink: StemSink,
        progress: (Float) -> Unit = {},
    ) {
        val n = source.frames
        val segments = segmentCount(n)
        val nInstruments = model.instruments.size
        val stride = SpleeterParams.SEGMENT_STRIDE
        val span = (SpleeterParams.SEGMENT_FRAMES - 1) * SpleeterParams.HOP + SpleeterParams.N_FFT
        val carryLength = span - stride

        val re = FloatArray(specFloats)
        val im = FloatArray(specFloats)
        val magnitude = FloatArray(SeparationModel.SEGMENT_FLOATS)
        val sumSq = FloatArray(SeparationModel.SEGMENT_FLOATS)
        val modelOut = Array(nInstruments) { FloatArray(SeparationModel.SEGMENT_FLOATS) }
        val acc = Array(nInstruments) { FloatArray(span * SpleeterParams.CHANNELS) }
        val carry = Array(nInstruments) { FloatArray(carryLength * SpleeterParams.CHANNELS) }
        val pcm = FloatArray(span * SpleeterParams.CHANNELS)
        val audio = StereoAudio(FloatArray(span), FloatArray(span))
        var tStft = 0L
        var tModel = 0L
        var tMask = 0L
        var tInverse = 0L
        var tOverlap = 0L

        for (s in 0 until segments) {
            val startFrame = s * SpleeterParams.SEGMENT_FRAMES
            val base = startFrame * SpleeterParams.HOP - SpleeterParams.N_FFT

            // load the segment's samples (negative indices are the leading zero pad)
            source.read(base, span, pcm)
            for (t in 0 until span) {
                audio.left[t] = pcm[2 * t]
                audio.right[t] = pcm[2 * t + 1]
            }

            var t = System.nanoTime()
            computeSpectraBuffered(audio, startFrame, base, re, im, magnitude)
            tStft += System.nanoTime() - t
            t = System.nanoTime()
            model.run(magnitude, modelOut)
            tModel += System.nanoTime() - t
            t = System.nanoTime()
            fillSumOfSquares(modelOut, sumSq)
            tMask += System.nanoTime() - t

            for (i in 0 until nInstruments) {
                t = System.nanoTime()
                maskedInverseFrames(re, im, modelOut[i], sumSq)
                tInverse += System.nanoTime() - t
                t = System.nanoTime()
                java.util.Arrays.fill(acc[i], 0f)
                if (s > 0) System.arraycopy(carry[i], 0, acc[i], 0, carry[i].size)
                overlapAddInto(startFrame, acc[i], base)
                tOverlap += System.nanoTime() - t
            }

            // everything below the next segment's base is final
            val flushFrom = maxOf(0, base)
            val flushTo = minOf(n, base + stride)
            if (flushTo > flushFrom) {
                for (i in 0 until nInstruments) {
                    sink.write(i, flushFrom, acc[i], flushFrom - base, flushTo - flushFrom)
                }
            }

            val nextBase = base + stride
            if (s < segments - 1) {
                val keepFrom = maxOf(0, nextBase - base)
                for (i in 0 until nInstruments) {
                    System.arraycopy(acc[i], keepFrom * 2, carry[i], 0, carryLength * 2)
                }
            } else {
                val tailFrom = maxOf(flushTo, base)
                val tailTo = minOf(n, base + span)
                if (tailTo > tailFrom) {
                    for (i in 0 until nInstruments) {
                        sink.write(i, tailFrom, acc[i], tailFrom - base, tailTo - tailFrom)
                    }
                }
            }
            progress((s + 1).toFloat() / segments)
        }
        lastTimings = PhaseTimings(
            tStft / 1e6, 0.0, tModel / 1e6, tMask / 1e6, tInverse / 1e6, tOverlap / 1e6,
        )
    }

    /** Input samples spanned by one segment's output. */
    val segmentSpan: Int get() = (SpleeterParams.SEGMENT_FRAMES - 1) * SpleeterParams.HOP +
        SpleeterParams.N_FFT

    /** Samples between consecutive segment starts. */
    val segmentStride: Int get() = SpleeterParams.SEGMENT_STRIDE

    /** Samples carried from one segment to the next (output overlap). */
    val segmentCarry: Int get() = segmentSpan - segmentStride

    /**
     * Processes exactly one segment from [samples] (interleaved stereo, [segmentSpan]
     * frames, the segment's first input sample at index 0) into [out] (same length).
     *
     * [carry] holds the previous segment's trailing [segmentCarry] samples and is
     * overwritten with this segment's trailing samples. Used by the streaming API;
     * the result is identical to what [separate] produces for the same segment.
     */
    fun processSegment(samples: FloatArray, out: Array<FloatArray>, carry: Array<FloatArray>) {
        val span = segmentSpan
        val carryLen = segmentCarry
        val re = FloatArray(specFloats)
        val im = FloatArray(specFloats)
        val magnitude = FloatArray(SeparationModel.SEGMENT_FLOATS)
        val sumSq = FloatArray(SeparationModel.SEGMENT_FLOATS)
        val modelOut = Array(model.instruments.size) { FloatArray(SeparationModel.SEGMENT_FLOATS) }

        val audio = StereoAudio(FloatArray(span), FloatArray(span))
        for (t in 0 until span) {
            audio.left[t] = samples[2 * t]
            audio.right[t] = samples[2 * t + 1]
        }

        computeSpectraBuffered(audio, 0, -SpleeterParams.N_FFT, re, im, magnitude)
        model.run(magnitude, modelOut)
        fillSumOfSquares(modelOut, sumSq)

        for (i in out.indices) {
            java.util.Arrays.fill(out[i], 0f)
            System.arraycopy(carry[i], 0, out[i], 0, carryLen * 2)
            maskedInverseFrames(re, im, modelOut[i], sumSq)
            overlapAddInto(0, out[i], -SpleeterParams.N_FFT)
            System.arraycopy(out[i], segmentStride * 2, carry[i], 0, carryLen * 2)
        }
    }

    /** Magnitude spectrogram of one segment (lower MODEL_BINS bins), for tests/diagnostics. */
    fun segmentMagnitude(audio: StereoAudio, segmentIndex: Int): FloatArray {
        val re = FloatArray(specFloats)
        val im = FloatArray(specFloats)
        val magnitude = FloatArray(SeparationModel.SEGMENT_FLOATS)
        computeSpectra(audio, segmentIndex * SpleeterParams.SEGMENT_FRAMES, re, im, magnitude)
        return magnitude
    }

    /**
     * Complex STFT of [SEGMENT_FRAMES] frames starting at global frame [startFrame].
     *
     * Frames write to disjoint slices of [re]/[im], so this is safe to parallelise
     * and gives bit-identical results.
     */
    private fun computeSpectra(
        audio: StereoAudio,
        startFrame: Int,
        re: FloatArray,
        im: FloatArray,
        magnitude: FloatArray? = null,
    ) {
        val n = audio.frames
        val bins = SpleeterParams.SPEC_BINS
        parallelOverFrames { f ->
            val buf = FloatArray(SpleeterParams.N_FFT)
            val frameStart = (startFrame + f) * SpleeterParams.HOP - SpleeterParams.N_FFT
            for (c in 0 until SpleeterParams.CHANNELS) {
                val src = if (c == 0) audio.left else audio.right
                for (t in 0 until SpleeterParams.N_FFT) {
                    val idx = frameStart + t
                    buf[t] = if (idx in 0 until n) src[idx] * window[t] else 0f
                }
                fft.realForward(buf)
                val base = (f * bins) * SpleeterParams.CHANNELS + c
                re[base] = buf[0]
                im[base] = 0f
                val nyquist = base + (bins - 1) * SpleeterParams.CHANNELS
                re[nyquist] = buf[1]
                im[nyquist] = 0f
                for (k in 1 until bins - 1) {
                    val o = base + k * SpleeterParams.CHANNELS
                    re[o] = buf[2 * k]
                    im[o] = buf[2 * k + 1]
                }
                if (magnitude != null) {
                    // fused magnitude: computed from the same values that were just
                    // stored into re/im, but while the frame is still in cache
                    val mb = (f * SpleeterParams.MODEL_BINS) * SpleeterParams.CHANNELS + c
                    magnitude[mb] = Math.abs(buf[0])
                    for (k in 1 until SpleeterParams.MODEL_BINS) {
                        val rr = buf[2 * k]
                        val ii = buf[2 * k + 1]
                        magnitude[mb + k * SpleeterParams.CHANNELS] = sqrt(rr * rr + ii * ii)
                    }
                }
            }
        }
    }

    /** |STFT| of the lower MODEL_BINS bins, layout [frame][bin][channel]. */
    private fun fillMagnitude(re: FloatArray, im: FloatArray, out: FloatArray) {
        val modelBins = SpleeterParams.MODEL_BINS
        parallelOverFrames { f ->
            for (k in 0 until modelBins) {
                for (c in 0 until SpleeterParams.CHANNELS) {
                    val s = (f * SpleeterParams.SPEC_BINS + k) * SpleeterParams.CHANNELS + c
                    val d = (f * modelBins + k) * SpleeterParams.CHANNELS + c
                    out[d] = sqrt(re[s] * re[s] + im[s] * im[s])
                }
            }
        }
    }

    /** sum_i out_i^2 + EPSILON, the denominator of every ratio mask. */
    private fun fillSumOfSquares(modelOut: Array<FloatArray>, sumSq: FloatArray) {
        val size = sumSq.size
        val workers = min(threads, size)
        if (workers <= 1) {
            accumulateSquares(modelOut, sumSq, 0, size)
            return
        }
        val latch = CountDownLatch(workers)
        for (w in 0 until workers) {
            val from = w * size / workers
            val to = (w + 1) * size / workers
            pool!!.execute {
                try {
                    accumulateSquares(modelOut, sumSq, from, to)
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
    }

    /** sum_i out_i^2 + EPSILON over [from, to); instruments are added in order. */
    private fun accumulateSquares(
        modelOut: Array<FloatArray>,
        sumSq: FloatArray,
        from: Int,
        to: Int,
    ) {
        for (e in from until to) {
            var acc = SpleeterParams.EPSILON
            for (i in modelOut.indices) {
                val v = modelOut[i][e]
                acc += v * v
            }
            sumSq[e] = acc
        }
    }

    /**
     * Same as [computeSpectra] but [audio] holds only this segment's samples:
     * `audio.left[0]` is global sample [base], frames start at `f * HOP`.
     */
    private fun computeSpectraBuffered(
        audio: StereoAudio,
        startFrame: Int,
        base: Int,
        re: FloatArray,
        im: FloatArray,
        magnitude: FloatArray?,
    ) {
        val bins = SpleeterParams.SPEC_BINS
        parallelOverFrames { f ->
            val buf = FloatArray(SpleeterParams.N_FFT)
            for (c in 0 until SpleeterParams.CHANNELS) {
                val src = if (c == 0) audio.left else audio.right
                for (t in 0 until SpleeterParams.N_FFT) {
                    buf[t] = src[f * SpleeterParams.HOP + t] * window[t]
                }
                fft.realForward(buf)
                val b = (f * bins) * SpleeterParams.CHANNELS + c
                re[b] = buf[0]
                im[b] = 0f
                val nyquist = b + (bins - 1) * SpleeterParams.CHANNELS
                re[nyquist] = buf[1]
                im[nyquist] = 0f
                for (k in 1 until bins - 1) {
                    val o = b + k * SpleeterParams.CHANNELS
                    re[o] = buf[2 * k]
                    im[o] = buf[2 * k + 1]
                }
                if (magnitude != null) {
                    val mb = (f * SpleeterParams.MODEL_BINS) * SpleeterParams.CHANNELS + c
                    magnitude[mb] = Math.abs(buf[0])
                    for (k in 1 until SpleeterParams.MODEL_BINS) {
                        val rr = buf[2 * k]
                        val ii = buf[2 * k + 1]
                        magnitude[mb + k * SpleeterParams.CHANNELS] = sqrt(rr * rr + ii * ii)
                    }
                }
            }
        }
        require(startFrame >= 0)
        require(base == startFrame * SpleeterParams.HOP - SpleeterParams.N_FFT)
    }

    /** Overlap-adds into a segment-local buffer whose index 0 is global sample [base]. */
    private fun overlapAddInto(startFrame: Int, output: FloatArray, base: Int) {
        for (f in 0 until SpleeterParams.SEGMENT_FRAMES) {
            val local = f * SpleeterParams.HOP
            val fb = f * SpleeterParams.N_FFT * SpleeterParams.CHANNELS
            for (t in 0 until SpleeterParams.N_FFT) {
                val o = (local + t) * SpleeterParams.CHANNELS
                val b = fb + t * SpleeterParams.CHANNELS
                output[o] += timeFrames[b]
                output[o + 1] += timeFrames[b + 1]
            }
        }
        require(startFrame >= 0)
        require(base == startFrame * SpleeterParams.HOP - SpleeterParams.N_FFT)
    }

    /**
     * Applies the ratio mask, inverse-transforms every frame and stores the
     * windowed time-domain frames in [timeFrames]. Frames are independent, so
     * this is the parallel part of the iSTFT.
     */
    private fun maskedInverseFrames(
        re: FloatArray,
        im: FloatArray,
        modelOut: FloatArray,
        sumSq: FloatArray,
    ) {
        val bins = SpleeterParams.SPEC_BINS
        val modelBins = SpleeterParams.MODEL_BINS
        val epsShare = SpleeterParams.EPSILON / model.instruments.size
        val scale = SpleeterParams.WINDOW_COMPENSATION

        parallelOverFrames { f ->
            val buf = FloatArray(SpleeterParams.N_FFT)
            for (c in 0 until SpleeterParams.CHANNELS) {
                Arrays.fill(buf, 0f)
                for (k in 0 until modelBins) {
                    val e = (f * modelBins + k) * SpleeterParams.CHANNELS + c
                    val v = modelOut[e]
                    val mask = (v * v + epsShare) / sumSq[e]
                    val s = (f * bins + k) * SpleeterParams.CHANNELS + c
                    buf[2 * k] = re[s] * mask
                    buf[2 * k + 1] = im[s] * mask
                }
                // bins above MODEL_BINS keep a zero mask (mask_extension = "zeros")
                fft.realInverse(buf, true)
                val base = f * SpleeterParams.N_FFT * SpleeterParams.CHANNELS + c
                for (t in 0 until SpleeterParams.N_FFT) {
                    timeFrames[base + t * SpleeterParams.CHANNELS] = buf[t] * window[t] * scale
                }
            }
        }
    }

    /**
     * Overlap-adds the frames produced by [maskedInverseFrames] into [output].
     *
     * Deliberately sequential and in frame order: this keeps the floating point
     * summation order identical to the original single threaded implementation.
     */
    private fun overlapAdd(startFrame: Int, output: FloatArray) {
        val nSamples = output.size / SpleeterParams.CHANNELS
        for (f in 0 until SpleeterParams.SEGMENT_FRAMES) {
            val sampleStart = (startFrame + f) * SpleeterParams.HOP - SpleeterParams.N_FFT
            val base = f * SpleeterParams.N_FFT * SpleeterParams.CHANNELS
            for (t in 0 until SpleeterParams.N_FFT) {
                val idx = sampleStart + t
                if (idx in 0 until nSamples) {
                    val o = idx * SpleeterParams.CHANNELS
                    val b = base + t * SpleeterParams.CHANNELS
                    output[o] += timeFrames[b]
                    output[o + 1] += timeFrames[b + 1]
                }
            }
        }
    }

    /** Runs [block] for every frame index, spread over the worker pool. */
    private inline fun parallelOverFrames(crossinline block: (Int) -> Unit) {
        val frames = SpleeterParams.SEGMENT_FRAMES
        val workers = min(threads, frames)
        if (workers <= 1) {
            for (f in 0 until frames) block(f)
            return
        }
        val latch = CountDownLatch(workers)
        var failure: Throwable? = null
        for (w in 0 until workers) {
            val from = w * frames / workers
            val to = (w + 1) * frames / workers
            pool!!.execute {
                try {
                    for (f in from until to) block(f)
                } catch (t: Throwable) {
                    synchronized(latch) { if (failure == null) failure = t }
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        failure?.let { throw it }
    }

    override fun close() {
        pool?.shutdown()
        pool?.awaitTermination(2, TimeUnit.SECONDS)
        model.close()
    }
}
