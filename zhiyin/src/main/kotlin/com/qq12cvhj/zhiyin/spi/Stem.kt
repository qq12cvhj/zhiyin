package com.qq12cvhj.zhiyin.spi

/** A separated track produced by a [StemSeparator]. */
data class Stem(val id: String, val label: String) {
    companion object {
        val VOCALS = Stem("vocals", "人声")
        val ACCOMPANIMENT = Stem("accompaniment", "伴奏")
        val DRUMS = Stem("drums", "鼓")
        val BASS = Stem("bass", "贝斯")
        val OTHER = Stem("other", "其他")
        val PIANO = Stem("piano", "钢琴")
    }
}
