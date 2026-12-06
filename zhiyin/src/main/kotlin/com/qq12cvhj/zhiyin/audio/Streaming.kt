package com.qq12cvhj.zhiyin.audio

/** Random access to interleaved stereo float PCM. */
interface PcmSource {
    /** Total number of frames (samples per channel). */
    val frames: Int

    /**
     * Fills [dst] with `count * 2` interleaved floats starting at frame [start].
     * Samples outside `[0, frames)` must be written as 0.
     */
    fun read(start: Int, count: Int, dst: FloatArray)
}

/** Sink that receives finished output samples of one stem. */
interface StemSink {
    /**
     * @param stemIndex index into `StemSeparator.stems`
     * @param offset frame offset in the output timeline
     * @param samples interleaved stereo, only the first `count * 2` entries are valid
     */
    fun write(stemIndex: Int, offset: Int, samples: FloatArray, fromIndex: Int, count: Int)
}

/** [PcmSource] backed by an in-memory [StereoAudio]. */
class InMemoryPcmSource(private val audio: StereoAudio) : PcmSource {
    override val frames: Int get() = audio.frames

    override fun read(start: Int, count: Int, dst: FloatArray) {
        for (i in 0 until count) {
            val g = start + i
            if (g in 0 until audio.frames) {
                dst[2 * i] = audio.left[g]
                dst[2 * i + 1] = audio.right[g]
            } else {
                dst[2 * i] = 0f
                dst[2 * i + 1] = 0f
            }
        }
    }
}

/** [StemSink] that concatenates everything into full-length arrays. */
class InMemoryStemSink(private val stemCount: Int, private val frames: Int) : StemSink {
    val stems: Array<FloatArray> = Array(stemCount) { FloatArray(frames * 2) }

    override fun write(
        stemIndex: Int,
        offset: Int,
        samples: FloatArray,
        fromIndex: Int,
        count: Int,
    ) {
        System.arraycopy(samples, fromIndex * 2, stems[stemIndex], offset * 2, count * 2)
    }
}
