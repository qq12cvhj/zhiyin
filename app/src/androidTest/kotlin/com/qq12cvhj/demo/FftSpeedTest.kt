package com.qq12cvhj.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.jtransforms.fft.FloatFFT_1D
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch

/** How fast is the JTransforms 4096-point real FFT on this device? */
@RunWith(AndroidJUnit4::class)
class FftSpeedTest {

    private fun time(n: Int, threads: Int, poolSize: Int): Double {
        val fft = FloatFFT_1D(n.toLong())
        val buf = FloatArray(n)
        val pool = if (poolSize > 1) Executors.newFixedThreadPool(poolSize) else null
        val reps = 512
        fun run() {
            if (pool == null) {
                repeat(reps) { for (i in 0 until n) buf[i] = (i % 7).toFloat(); fft.realForward(buf) }
            } else {
                val latch = CountDownLatch(poolSize)
                for (w in 0 until poolSize) pool.execute {
                    val local = FloatArray(n)
                    for (f in w until reps step poolSize) {
                        for (i in 0 until n) local[i] = ((f + i) % 7).toFloat()
                        fft.realForward(local)
                    }
                    latch.countDown()
                }
                latch.await()
            }
        }
        repeat(3) { run() }
        val t0 = System.nanoTime()
        val iterations = 5
        repeat(iterations) { run() }
        val perCall = (System.nanoTime() - t0) / 1e3 / (iterations * reps)
        pool?.shutdown()
        return perCall
    }

    @Test
    fun fftThroughput() {
        Log.i("FftSpeed", "n=4096 1 thread:  ${"%.1f".format(time(4096, 0, 1))} us/fft")
        Log.i("FftSpeed", "n=4096 4 threads: ${"%.1f".format(time(4096, 0, 4))} us/fft (4 concurrent)")
        Log.i("FftSpeed", "n=2048 1 thread:  ${"%.1f".format(time(2048, 0, 1))} us/fft")
    }
}
