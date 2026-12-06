package com.qq12cvhj.demo

import java.io.File
import java.io.RandomAccessFile

/**
 * Minimal PCM WAV reader for the preview charts.
 *
 * The library writes 16-bit stereo 44.1 kHz WAV, but the chunk walk keeps this
 * working if that ever changes (it skips unknown chunks and reads the format
 * from `fmt `). Long files are strided down to [maxSamples] so a 3.5 minute
 * track does not cost 38 MB of floats just to draw a picture.
 */
object WavReader {

    const val DEFAULT_MAX_SAMPLES = 4_000_000

    /**
     * A decimated mono view of a WAV.
     *
     * @param samples mono samples in [-1, 1]
     * @param sampleRate the *effective* rate after decimation, so `samples.size /
     *   sampleRate` is the real duration
     * @param decimation how many input frames each sample stands for (1 = none)
     */
    data class Clip(val samples: FloatArray, val sampleRate: Int, val decimation: Int)

    fun readMono(file: File, maxSamples: Int = DEFAULT_MAX_SAMPLES): Clip? {
        if (!file.isFile) return null
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 44) return null
            val head = ByteArray(12)
            raf.readFully(head)
            if (String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") return null

            var channels = 2
            var sampleRate = 44_100
            var bits = 16
            var dataOffset = -1L
            var dataLength = 0L

            val chunk = ByteArray(8)
            while (raf.filePointer + 8 <= raf.length()) {
                raf.readFully(chunk)
                val id = String(chunk, 0, 4)
                val size = le32(chunk, 4)
                val body = raf.filePointer
                when (id) {
                    "fmt " -> {
                        val fmt = ByteArray(minOf(size, 64L).toInt())
                        raf.readFully(fmt)
                        channels = le16(fmt, 2).coerceAtLeast(1)
                        sampleRate = le32(fmt, 4).toInt().takeIf { it > 0 } ?: 44_100
                        bits = le16(fmt, 14)
                    }
                    "data" -> {
                        dataOffset = body
                        dataLength = minOf(size, raf.length() - body)
                    }
                }
                raf.seek(body + size + (size and 1L))    // chunks are word aligned
            }
            if (dataOffset < 0 || bits != 16) return null

            val frameBytes = 2 * channels
            val frames = (dataLength / frameBytes).toInt()
            if (frames <= 0) return null
            val stride = maxOf(1, (frames + maxSamples - 1) / maxSamples)
            val count = (frames + stride - 1) / stride

            val out = FloatArray(count)
            val buffer = ByteArray(frameBytes * stride)
            raf.seek(dataOffset)
            var produced = 0
            while (produced < count) {
                val want = minOf(stride, count - produced) * frameBytes
                val read = raf.read(buffer, 0, want)
                if (read < frameBytes) break
                val got = read / frameBytes
                for (f in 0 until got) {
                    var sum = 0
                    for (c in 0 until channels) {
                        sum += le16(buffer, (f * channels + c) * 2)
                    }
                    out[produced++] = sum.toFloat() / channels / 32768f
                }
            }
            return if (produced > 0) {
                Clip(out.copyOf(produced), sampleRate / stride, stride)
            } else {
                null
            }
        }
    }

    private fun le16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xFF) or
                ((b[at + 1].toLong() and 0xFF) shl 8) or
                ((b[at + 2].toLong() and 0xFF) shl 16) or
                ((b[at + 3].toLong() and 0xFF) shl 24)
}
