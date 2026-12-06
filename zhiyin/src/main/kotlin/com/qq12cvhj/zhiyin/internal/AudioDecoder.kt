package com.qq12cvhj.zhiyin.internal

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.qq12cvhj.zhiyin.audio.WavFileWriter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes any container/codec Android can play into a 16-bit stereo WAV at the
 * source sample rate. The separation stage resamples if needed.
 *
 * The loop caches the output format (querying it per buffer is a JNI round trip)
 * and batches PCM writes, which matters on long tracks.
 */
internal object AudioDecoder {

    private const val TAG = "SpleeterDecode"

    /** How to turn the container into PCM. */
    enum class Decoder { MEDIA_CODEC, FFMPEG }

    fun decodeToWav(context: Context, uri: Uri, out: File): Pair<Int, Int> {
        val extractor = MediaExtractor()
        val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: error("无法打开音频: $uri")
        afd.use {
            extractor.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
        }
        return decodeToWav(extractor, out)
    }

    /**
     * @throws IllegalStateException when FFmpeg was requested and failed; there
     *   is deliberately no silent fallback in that case.
     */
    fun decodeFileToWav(
        path: String,
        out: File,
        decoder: Decoder = Decoder.MEDIA_CODEC,
    ): Pair<Int, Int> {
        out.parentFile?.mkdirs()
        if (decoder == Decoder.FFMPEG) {
            return decodeWithFfmpeg(path, out)
                ?: error("FFmpeg 解码失败（详见 logcat: SpleeterDecode）")
        }
        val extractor = MediaExtractor()
        extractor.setDataSource(path)
        return decodeToWav(extractor, out)
    }

    private val noopListener = object : io.microshow.rxffmpeg.RxFFmpegInvoke.IFFmpegListener {
        override fun onFinish() = Unit
        override fun onProgress(progress: Int, pts: Long) = Unit
        override fun onCancel() = Unit
        override fun onError(message: String?) {
            Log.e(TAG, "ffmpeg error: $message")
        }
    }

    /**
     * Bulk decode through FFmpeg (single pass, chunked reads).
     *
     * MediaCodec needs one MediaExtractor sample per frame which costs ~0.7 ms
     * per MP3 frame on some devices; FFmpeg reads whole chunks instead and also
     * resamples to 44.1 kHz with swresample.
     *
     * @return (frames, sampleRate) or null when ffmpeg failed for this file.
     */
    private fun decodeWithFfmpeg(path: String, out: File): Pair<Int, Int>? {
        val start = System.currentTimeMillis()
        val cmd = arrayOf(
            "-y",
            "-i", path,
            "-vn",
            "-f", "wav",
            "-acodec", "pcm_s16le",
            "-ac", "2",
            "-ar", "44100",
            out.absolutePath,
        )
        Log.i(TAG, "ffmpeg cmd: ${cmd.joinToString(" ")}")
        val code = runCatching {
            io.microshow.rxffmpeg.RxFFmpegInvoke.getInstance().runCommand(cmd, noopListener)
        }.getOrElse {
            Log.w(TAG, "ffmpeg threw", it)
            return null
        }
        val ms = System.currentTimeMillis() - start
        if (code != 0 || !out.exists() || out.length() <= 44) {
            Log.w(TAG, "ffmpeg failed code=$code size=${out.length()}")
            return null
        }
        val frames = ((out.length() - 44) / 4).toInt()
        Log.i(TAG, "ffmpeg decode: $frames frames in ${ms}ms")
        return frames to 44_100
    }

    private fun decodeToWav(extractor: MediaExtractor, out: File): Pair<Int, Int> {
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                trackIndex = i
                format = f
                break
            }
        }
        require(trackIndex >= 0 && format != null) { "文件里没有音频轨" }
        extractor.selectTrack(trackIndex)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val codec = MediaCodec.createDecoderByType(mime)
        Log.i(TAG, "mime=$mime decoder=${codec.name}")
        codec.configure(format, null, null, 0)
        codec.start()

        var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val writer = WavFileWriter(out, 48000)
        val info = MediaCodec.BufferInfo()

        // batched PCM conversion: decode -> shorts here -> one write per batch
        val batchShorts = ShortArray(1 shl 16)
        var batchCount = 0
        val floats = FloatArray(1 shl 16)

        var inputDone = false
        var outputDone = false
        var outFormatCached: MediaFormat? = null
        var buffers = 0
        var tDequeue = 0L
        var tConvert = 0L
        var tWrite = 0L

        fun flushBatch() {
            if (batchCount == 0) return
            val t0 = System.nanoTime()
            writer.writeShorts(batchShorts, batchCount)
            tWrite += System.nanoTime() - t0
            batchCount = 0
        }

        /** Worst case: a mono 16-bit buffer expands to `byteSize` shorts when upmixed. */
        fun ensureRoom(byteSize: Int) {
            if (batchCount + byteSize > batchShorts.size) flushBatch()
        }

        while (!outputDone) {
            // pack many compressed samples into one input buffer: per-sample
            // readSampleData/advance calls dominate the decode time otherwise
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(5_000)
                if (inIndex >= 0) {
                    val buf = codec.getInputBuffer(inIndex)!!
                    buf.clear()
                    var total = 0
                    var lastPts = 0L
                    var flags = 0
                    // always take at least one sample, then keep filling while it fits
                    while (true) {
                        val sampleSize = extractor.sampleSize
                        if (sampleSize < 0) {
                            flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            inputDone = true
                            break
                        }
                        if (total > 0 && total + sampleSize > buf.capacity()) break
                        val size = extractor.readSampleData(buf, total)
                        if (size < 0) {
                            flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            inputDone = true
                            break
                        }
                        total += size
                        lastPts = extractor.sampleTime
                        extractor.advance()
                    }
                    if (total > 0) {
                        codec.queueInputBuffer(inIndex, 0, total, lastPts, flags)
                    } else {
                        // nothing read: give the buffer back and stop spinning
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    }
                }
            }

            // drain everything the codec is ready to give us
            while (true) {
                val tq = System.nanoTime()
                val outIndex = codec.dequeueOutputBuffer(info, 0)
                tDequeue += System.nanoTime() - tq
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFormatCached = codec.outputFormat
                    sampleRate = outFormatCached!!.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = outFormatCached!!.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    continue
                }
                if (outIndex < 0) continue
                if (info.size > 0) {
                    buffers++
                    val tc = System.nanoTime()
                    val fmt = outFormatCached ?: codec.outputFormat.also { outFormatCached = it }
                    sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val buf = codec.getOutputBuffer(outIndex)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    ensureRoom(info.size)
                    batchCount = pcmToStereoShorts(buf, fmt, channels, floats, batchShorts, batchCount)
                    tConvert += System.nanoTime() - tc
                    if (batchCount >= batchShorts.size - 4096) flushBatch()
                }
                codec.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    outputDone = true
                    break
                }
            }
            if (inputDone && !outputDone) {
                val tq = System.nanoTime()
                val outIndex = codec.dequeueOutputBuffer(info, 5_000)
                tDequeue += System.nanoTime() - tq
                if (outIndex >= 0) {
                    if (info.size > 0) {
                        buffers++
                        val fmt = outFormatCached ?: codec.outputFormat.also { outFormatCached = it }
                        val buf = codec.getOutputBuffer(outIndex)!!
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        ensureRoom(info.size)
                        batchCount = pcmToStereoShorts(buf, fmt, channels, floats, batchShorts, batchCount)
                        if (batchCount >= batchShorts.size - 4096) flushBatch()
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        }
        flushBatch()

        Log.i(TAG, "buffers=$buffers dequeue=${tDequeue / 1_000_000}ms convert=${tConvert / 1_000_000}ms write=${tWrite / 1_000_000}ms")

        codec.stop()
        codec.release()
        extractor.release()
        writer.sampleRate = sampleRate
        writer.close()
        val frames = ((out.length() - 44) / 4).toInt()
        return frames to sampleRate
    }

    /**
     * Converts one decoded buffer into interleaved 16-bit stereo, appending after
     * [shortOffset] entries. Returns the new entry count.
     */
    private fun pcmToStereoShorts(
        buf: ByteBuffer,
        fmt: MediaFormat,
        channels: Int,
        floats: FloatArray,
        dst: ShortArray,
        shortOffset: Int,
    ): Int {
        buf.order(ByteOrder.nativeOrder())
        val encoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING, ENCODING_PCM_16BIT)
        var n = 0
        when (encoding) {
            ENCODING_PCM_16BIT -> {
                val s = buf.asShortBuffer()
                val frames = s.remaining() / channels
                for (f in 0 until frames) {
                    val l = s.get(f * channels)
                    val r = if (channels > 1) s.get(f * channels + 1) else l
                    dst[shortOffset + 2 * f] = l
                    dst[shortOffset + 2 * f + 1] = r
                }
                n = frames * 2
            }
            ENCODING_PCM_FLOAT -> {
                val fl = buf.asFloatBuffer()
                val frames = fl.remaining() / channels
                for (f in 0 until frames) {
                    val l = fl.get(f * channels)
                    val r = if (channels > 1) fl.get(f * channels + 1) else l
                    dst[shortOffset + 2 * f] = (l.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                    dst[shortOffset + 2 * f + 1] = (r.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                }
                n = frames * 2
            }
        }
        return shortOffset + n
    }

    private const val ENCODING_PCM_16BIT = 2
    private const val ENCODING_PCM_FLOAT = 4
}
