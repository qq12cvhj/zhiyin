package com.qq12cvhj.zhiyin.spi

import com.qq12cvhj.zhiyin.audio.StemSink

/**
 * Projects any multi-stem backend onto "vocals + everything else".
 *
 * The upstream [StemSink] contract delivers one stem at a time for the same
 * offset, so this class buffers the non-vocal stems, sums them, and only then
 * forwards the background track. That lets a 4-stem backend (Demucs) and a
 * 2-stem backend (Spleeter) drive the exact same output files.
 */
class StemRouter(
    private val stemIds: List<String>,
    private val vocalsSink: StemSink,
    private val bgmSink: StemSink,
) : StemSink {

    private val vocalsIndex = stemIds.indexOf(Stem.VOCALS.id).takeIf { it >= 0 }
        ?: throw IllegalArgumentException("backend has no '${Stem.VOCALS.id}' stem: $stemIds")

    private var currentOffset = Int.MIN_VALUE
    private var received = 0
    private var count = 0
    private var background = FloatArray(0)

    override fun write(stemIndex: Int, offset: Int, samples: FloatArray, fromIndex: Int, count: Int) {
        if (offset != currentOffset) {
            currentOffset = offset
            received = 0
            this.count = count
            background = FloatArray(count * 2)
        }
        if (stemIndex == vocalsIndex) {
            vocalsSink.write(0, offset, samples, fromIndex, count)
        } else {
            for (i in 0 until count * 2) background[i] += samples[fromIndex * 2 + i]
        }
        received++
        if (received == stemIds.size) {
            bgmSink.write(0, offset, background, 0, count)
        }
    }
}
