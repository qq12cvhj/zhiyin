package com.qq12cvhj.zhiyin.audio

/** Planar stereo audio, 44.1 kHz, float samples in [-1, 1]. */
class StereoAudio(val left: FloatArray, val right: FloatArray) {

    init {
        require(left.size == right.size) { "channel length mismatch" }
    }

    val frames: Int get() = left.size

    fun interleaved(): FloatArray {
        val out = FloatArray(frames * 2)
        for (i in 0 until frames) {
            out[2 * i] = left[i]
            out[2 * i + 1] = right[i]
        }
        return out
    }

    companion object {
        fun fromInterleaved(data: FloatArray): StereoAudio {
            val frames = data.size / 2
            val l = FloatArray(frames)
            val r = FloatArray(frames)
            for (i in 0 until frames) {
                l[i] = data[2 * i]
                r[i] = data[2 * i + 1]
            }
            return StereoAudio(l, r)
        }

        fun silence(frames: Int) = StereoAudio(FloatArray(frames), FloatArray(frames))

        /** PCM16 interleaved -> stereo floats. */
        fun fromPcm16(data: ShortArray): StereoAudio {
            val frames = data.size / 2
            val l = FloatArray(frames)
            val r = FloatArray(frames)
            for (i in 0 until frames) {
                l[i] = data[2 * i] / 32768f
                r[i] = data[2 * i + 1] / 32768f
            }
            return StereoAudio(l, r)
        }
    }
}
