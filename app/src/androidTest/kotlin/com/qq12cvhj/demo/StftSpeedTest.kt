package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.qq12cvhj.zhiyin.spleeter.SpleeterParams
import org.jtransforms.fft.FloatFFT_1D
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.sqrt

/** Replica of SpleeterEngine.computeSpectraBuffered, to find where its time goes. */
@RunWith(AndroidJUnit4::class)
class StftSpeedTest {

    private val n = SpleeterParams.N_FFT
    private val hop = SpleeterParams.HOP
    private val bins = SpleeterParams.SPEC_BINS
    private val modelBins = SpleeterParams.MODEL_BINS
    private val ch = SpleeterParams.CHANNELS
    private val frames = SpleeterParams.SEGMENT_FRAMES
    private val span = (frames - 1) * hop + n
    private val fft = FloatFFT_1D(n.toLong())
    private val window = SpleeterParams.WINDOW
    private val re = FloatArray(frames * bins * ch)
    private val im = FloatArray(frames * bins * ch)
    private val mag = FloatArray(frames * modelBins * ch)
    private val left = FloatArray(span) { (it % 13).toFloat() / 13f }
    private val right = FloatArray(span) { (it % 17).toFloat() / 17f }

    private fun pass(
        threads: Int,
        pool: java.util.concurrent.ExecutorService?,
        withMagnitude: Boolean,
        withCopy: Boolean,
        variant: String = "sqrt",
    ) {
        val block = { f: Int ->
            val buf = FloatArray(n)
            for (c in 0 until ch) {
                val src = if (c == 0) left else right
                for (t in 0 until n) buf[t] = src[f * hop + t] * window[t]
                fft.realForward(buf)
                if (withCopy) {
                    val b = (f * bins) * ch + c
                    re[b] = buf[0]
                    im[b] = 0f
                    val ny = b + (bins - 1) * ch
                    re[ny] = buf[1]
                    im[ny] = 0f
                    for (k in 1 until bins - 1) {
                        val o = b + k * ch
                        re[o] = buf[2 * k]
                        im[o] = buf[2 * k + 1]
                    }
                }
                if (withMagnitude) {
                    val mb = (f * modelBins) * ch + c
                    when (variant) {
                        "sumsq" -> for (k in 0 until modelBins) {
                            val rr = buf[2 * k]
                            val ii = buf[2 * k + 1]
                            mag[mb + k * ch] = rr * rr + ii * ii
                        }
                        "sqrt" -> {
                            mag[mb] = Math.abs(buf[0])
                            for (k in 1 until modelBins) {
                                val rr = buf[2 * k]
                                val ii = buf[2 * k + 1]
                                mag[mb + k * ch] = sqrt(rr * rr + ii * ii)
                            }
                        }
                        "sqrtdouble" -> {
                            mag[mb] = Math.abs(buf[0])
                            for (k in 1 until modelBins) {
                                val rr = buf[2 * k]
                                val ii = buf[2 * k + 1]
                                mag[mb + k * ch] = Math.sqrt((rr * rr + ii * ii).toDouble()).toFloat()
                            }
                        }
                        "sqrtconst" -> {
                            var v = 1f
                            for (k in 0 until modelBins) {
                                mag[mb + k * ch] = sqrt(v)
                                v += 1f
                            }
                        }
                        "sqrtclamp" -> {
                            mag[mb] = Math.abs(buf[0])
                            for (k in 1 until modelBins) {
                                val rr = buf[2 * k]
                                val ii = buf[2 * k + 1]
                                mag[mb + k * ch] = sqrt((rr * rr + ii * ii) + 1e-20f)
                            }
                        }
                        "sqrttiny" -> {
                            mag[mb] = Math.abs(buf[0])
                            for (k in 1 until modelBins) {
                                mag[mb + k * ch] = sqrt(
                                    kotlin.math.abs(buf[2 * k]) + kotlin.math.abs(buf[2 * k + 1]) + 1e-6f
                                )
                            }
                        }
                        "contig" -> {
                            val mbase = f * modelBins * ch + c
                            mag[mbase] = Math.abs(buf[0])
                            var o = mbase + ch
                            for (k in 1 until modelBins) {
                                val rr = buf[2 * k]
                                val ii = buf[2 * k + 1]
                                mag[o] = sqrt(rr * rr + ii * ii)
                                o += ch
                            }
                        }
                    }
                }
            }
        }
        if (pool == null) {
            for (f in 0 until frames) block(f)
            return
        }
        val latch = CountDownLatch(threads)
        for (w in 0 until threads) {
            val from = w * frames / threads
            val to = (w + 1) * frames / threads
            pool.execute { for (f in from until to) block(f); latch.countDown() }
        }
        latch.await()
    }

    private fun bench(label: String, threads: Int, withMagnitude: Boolean, withCopy: Boolean, variant: String = "sqrt"): Double {
        val pool = if (threads > 1) Executors.newFixedThreadPool(threads) else null
        repeat(2) { pass(threads, pool, withMagnitude, withCopy, variant) }
        val t0 = System.nanoTime()
        val reps = 5
        repeat(reps) { pass(threads, pool, withMagnitude, withCopy, variant) }
        val ms = (System.nanoTime() - t0) / 1e6 / reps
        pool?.shutdown()
        Log.i("StftSpeed", "$label: ${"%.1f".format(ms)} ms/segment")
        return ms
    }

    @Test
    fun stft() {
        bench("fft only, 4 threads", 4, false, false)
        bench("sqrt (current), 4 threads", 4, true, true, "sqrt")
        bench("sumsq only, 4 threads", 4, true, true, "sumsq")
        bench("sqrt double, 4 threads", 4, true, true, "sqrtdouble")
        bench("sqrt contiguous, 4 threads", 4, true, true, "contig")
        bench("sqrt (current), 1 thread", 1, true, true, "sqrt")
        bench("sqrt of clean values, 4 threads", 4, true, true, "sqrtconst")
        bench("sqrt + epsilon, 4 threads", 4, true, true, "sqrtclamp")
        bench("sqrt of |a|+|b|, 4 threads", 4, true, true, "sqrttiny")
    }
}
