package com.qq12cvhj.zhiyin.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads 16-bit PCM stereo WAV with random access. */
class WavFilePcmSource(file: File) : PcmSource {

    private val raf = RandomAccessFile(file, "r")
    private val dataOffset: Long
    private val dataBytes: Long

    override val frames: Int

    init {
        val header = ByteArray(44)
        raf.readFully(header)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        require(String(header, 0, 4) == "RIFF" && String(header, 8, 4) == "WAVE") {
            "not a WAV file: ${file.name}"
        }
        val channels = bb.getShort(22).toInt()
        require(channels == 2) { "expected stereo, got $channels channels" }
        val bits = bb.getShort(34).toInt()
        require(bits == 16) { "expected 16-bit PCM, got $bits" }
        dataOffset = 44L
        dataBytes = raf.length() - dataOffset
        frames = (dataBytes / 4).toInt()
        raf.seek(dataOffset)
    }

    override fun read(start: Int, count: Int, dst: FloatArray) {
        for (i in 0 until count * 2) dst[i] = 0f
        if (start >= frames || start + count <= 0) return
        val from = maxOf(0, start)
        val to = minOf(frames, start + count)
        val buf = ByteArray((to - from) * 4)
        raf.seek(dataOffset + from * 4L)
        raf.readFully(buf)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val base = (from - start) * 2
        for (i in 0 until (to - from) * 2) {
            dst[base + i] = bb.getShort() / 32768f
        }
    }

    fun close() = raf.close()
}

/** Streams 16-bit PCM stereo WAV files, one per stem. */
class WavStemSink(
    private val files: List<File>,
    private val sampleRate: Int = 44100,
) : StemSink {

    private val out = files.map { RandomAccessFile(it, "rw") }
    private val written = IntArray(files.size)
    private var dataFrames = 0

    init {
        require(files.isNotEmpty())
        out.forEach { raf ->
            raf.setLength(0)
            raf.write(ByteArray(44)) // placeholder header
        }
    }

    override fun write(stemIndex: Int, offset: Int, samples: FloatArray, fromIndex: Int, count: Int) {
        require(offset == written[stemIndex]) {
            "out-of-order write for stem $stemIndex: $offset != ${written[stemIndex]}"
        }
        val bb = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count * 2) {
            val v = samples[(fromIndex * 2) + i].coerceIn(-1f, 1f)
            bb.putShort((v * 32767f).toInt().toShort())
        }
        val raf = out[stemIndex]
        raf.seek(44L + offset * 4L)
        raf.write(bb.array())
        written[stemIndex] = offset + count
        dataFrames = maxOf(dataFrames, written[stemIndex])
    }

    /** Must be called once all segments are written. */
    fun finish(): List<File> {
        out.forEachIndexed { i, raf ->
            dataFrames = ((raf.length() - 44) / 4).toInt()
            raf.seek(0)
            raf.write(header(dataFrames))
            raf.close()
        }
        return files
    }

    private fun header(frames: Int): ByteArray {
        val dataBytes = frames * 4
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(2)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 4)
        bb.putShort(4)
        bb.putShort(16)
        bb.put("data".toByteArray())
        bb.putInt(dataBytes)
        return bb.array()
    }
}

/** Linear-interpolation resampler that stays streaming. */
class ResamplingPcmSource(
    private val delegate: PcmSource,
    private val fromRate: Int,
    private val toRate: Int,
) : PcmSource {

    override val frames: Int =
        if (fromRate == toRate) delegate.frames
        else (delegate.frames.toLong() * toRate / fromRate).toInt()

    override fun read(start: Int, count: Int, dst: FloatArray) {
        if (fromRate == toRate) {
            delegate.read(start, count, dst)
            return
        }
        val ratio = fromRate.toDouble() / toRate
        // read the input window covering this output range, plus one frame for interpolation
        val inStart = (start * ratio).toInt()
        val inEnd = ((start + count) * ratio).toInt() + 2
        val inCount = inEnd - inStart
        val input = FloatArray(inCount * 2)
        delegate.read(inStart, inCount, input)

        for (i in 0 until count) {
            val pos = (start + i) * ratio - inStart
            val i0 = pos.toInt().coerceIn(0, inCount - 1)
            val i1 = (i0 + 1).coerceIn(0, inCount - 1)
            val frac = (pos - i0).toFloat()
            for (c in 0 until 2) {
                val a = input[i0 * 2 + c]
                val b = input[i1 * 2 + c]
                dst[i * 2 + c] = a + (b - a) * frac
            }
        }
    }
}

/** Appends interleaved float samples to a 16-bit PCM WAV file. */
class WavFileWriter(
    private val file: File,
    var sampleRate: Int = 44100,
) : java.io.Closeable {

    private val raf = RandomAccessFile(file, "rw").apply {
        setLength(0)
        write(ByteArray(44))
    }
    private var frames = 0

    /** Writes already-quantised interleaved 16-bit samples (batched path). */
    fun writeShorts(shorts: ShortArray, count: Int) {
        val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(shorts, 0, count)
        raf.write(bb.array())
        frames += count / 2
    }

    fun write(samples: FloatArray, count: Int) {
        val bb = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count * 2) {
            bb.putShort((samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        raf.write(bb.array())
        frames += count
    }

    override fun close() {
        writeHeader(raf, frames, sampleRate)
        raf.close()
    }

    companion object {
        fun writeHeader(raf: RandomAccessFile, frames: Int, sampleRate: Int) {
        val dataBytes = frames * 4
        raf.seek(0)
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(2)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 4)
        bb.putShort(4)
        bb.putShort(16)
        bb.put("data".toByteArray())
        bb.putInt(dataBytes)
        raf.seek(0)
        raf.write(bb.array())
        }
    }
}
