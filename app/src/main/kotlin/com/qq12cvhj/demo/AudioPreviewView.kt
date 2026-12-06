package com.qq12cvhj.demo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Waveform on top, spectrogram ("flame") below, for one stem.
 *
 * Both are derived from a mono float array; everything is computed once per
 * (width, height) and cached, so a rotation or a re-layout does not redo the FFTs.
 */
class AudioPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var samples = FloatArray(0)
    private var sampleRate = 44_100

    private var spectrum: Bitmap? = null
    private var computedWidth = -1
    private var computedHeight = -1

    /** Playback position in 0..1, null when not playing. */
    private var waveDb = FloatArray(0)
    private var wavePeakDb = -120f

    private var playhead: Float? = null
    private var playheadActive = false
    private var dragFraction: Float? = null
    private var dragAt = 0L

    /** Called with 0..1 when the user taps or drags on the chart. */
    var onSeek: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(
            this@AudioPreviewView, com.google.android.material.R.attr.colorPrimary,
            Color.WHITE,
        )
        strokeWidth = max(1f, 1.1f * density)
    }
    private val midlinePaint = Paint().apply {
        color = MaterialColors.getColor(
            this@AudioPreviewView, com.google.android.material.R.attr.colorOutlineVariant,
            Color.GRAY,
        )
        strokeWidth = max(1f, 0.8f * density)
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(
            this@AudioPreviewView, com.google.android.material.R.attr.colorPrimary,
            Color.WHITE,
        )
        strokeWidth = max(1f, 1.6f * density)
    }
    private val playheadIdlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(
            this@AudioPreviewView, com.google.android.material.R.attr.colorOnSurfaceVariant,
            Color.GRAY,
        )
        alpha = 90
        strokeWidth = max(1f, 1.1f * density)
    }
    private val playheadHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        alpha = 140
        strokeWidth = max(2f, 3.4f * density)
    }
    private val dragPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(
            this@AudioPreviewView, com.google.android.material.R.attr.colorTertiary,
            Color.WHITE,
        )
        strokeWidth = max(1f, 2.2f * density)
    }

    /** @param mono mono samples in [-1, 1] */
    fun setSamples(mono: FloatArray, sampleRate: Int = 44_100) {
        samples = mono
        dragFraction = null
        this.sampleRate = sampleRate
        spectrum?.recycle()
        spectrum = null
        computedWidth = -1
        computedHeight = -1
        invalidate()
    }

    /** Duration of the clip in seconds, 0 when empty. */
    val durationSeconds: Double get() = samples.size.toDouble() / sampleRate

    /**
     * @param fraction 0..1, or null to hide the playhead
     * @param active true for the stem that is actually playing
     */
    fun setPlayhead(fraction: Float?, active: Boolean = false) {
        // the cards below re-layout while playing; a drag that never got its UP
        // would otherwise leave a line stuck on the chart
        if (dragFraction != null &&
            android.os.SystemClock.uptimeMillis() - dragAt > 1000
        ) {
            dragFraction = null
        }
        if (playhead == fraction && playheadActive == active) return
        playhead = fraction
        playheadActive = active
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (samples.isEmpty()) return false
        val f = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragFraction = f
                dragAt = android.os.SystemClock.uptimeMillis()
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                dragFraction = f
                dragAt = android.os.SystemClock.uptimeMillis()
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val target = dragFraction
                dragFraction = null
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP && target != null) {
                    onSeek?.invoke(target)
                    performClick()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w < 4 || h < 8 || samples.isEmpty()) return
        if (w != computedWidth || h != computedHeight) compute(w, h)

        val waveH = (h * WAVE_SHARE).toInt().coerceAtLeast(8)
        val specTop = waveH.toFloat() + 4 * density
        val specH = (h - specTop).coerceAtLeast(4f)

        drawWaveform(canvas, w, waveH)
        spectrum?.let { bmp ->
            canvas.drawBitmap(
                bmp, null,
                RectF(0f, specTop, w.toFloat(), specTop + specH),
                bitmapPaint,
            )
        }

        playhead?.let { f ->
            val x = (f * w).coerceIn(0f, w.toFloat())
            val paint = if (playheadActive) playheadPaint else playheadIdlePaint
            canvas.drawLine(x, 0f, x, h.toFloat(), playheadHaloPaint)
            canvas.drawLine(x, 0f, x, h.toFloat(), paint)
        }
        dragFraction?.let { f ->
            val x = (f * w).coerceIn(0f, w.toFloat())
            canvas.drawLine(x, 0f, x, h.toFloat(), dragPaint)
        }
    }

    private fun drawWaveform(canvas: Canvas, w: Int, waveH: Int) {
        val n = samples.size
        val mid = waveH / 2f
        canvas.drawLine(0f, mid, w.toFloat(), mid, midlinePaint)
        if (waveDb.size != w) return
        // 60 dB window ending at this clip's own loudest column, so a quiet
        // vocal stem still shows structure next to a loud backing track
        val floorDb = wavePeakDb - WAVE_DB_RANGE
        for (x in 0 until w) {
            val a = ((waveDb[x] - floorDb) / WAVE_DB_RANGE).coerceIn(0f, 1f) * mid * 0.95f
            canvas.drawLine(x.toFloat(), mid - a, x.toFloat(), mid + a, wavePaint)
        }
    }

    /**
     * Linear amplitude is useless for a mastered mix, so map it through a 50 dB
     * log scale.
     */
    private fun envelope(v: Float): Float {
        val a = abs(v)
        if (a < 1e-5f) return 0f
        val db = 20f * log10(a)
        return ((db + 50f) / 50f).coerceIn(0f, 1f)
    }

    /** One FFT per pixel column, then a log-frequency heat map. */
    private fun compute(w: Int, h: Int) {
        computedWidth = w
        computedHeight = h
        spectrum?.recycle()

        val waveH = (h * WAVE_SHARE).toInt()
        val specTop = waveH + (4 * density).toInt()
        val rows = (h - specTop).coerceAtLeast(4)

        val n = samples.size
        val fftSize = 512
        val bins = fftSize / 2
        val re = FloatArray(fftSize)
        val im = FloatArray(fftSize)
        val window = FloatArray(fftSize) {
            (0.5 - 0.5 * cos(2.0 * PI * it / (fftSize - 1))).toFloat()
        }

        // magnitudes in dB, and the global peak for normalisation
        val power = FloatArray(rows * w)
        waveDb = FloatArray(w)
        wavePeakDb = -120f
        var peakDb = -120f
        val stride = (n.toDouble() / w).coerceAtLeast(1.0)

        for (x in 0 until w) {
            val center = (x * stride).toInt()
            val start = (center - fftSize / 2).coerceIn(0, max(0, n - fftSize))

            // RMS envelope for the waveform, in dB, peak normalised below
            val from = (x.toLong() * n / w).toInt().coerceIn(0, n - 1)
            val to = ((x + 1).toLong() * n / w).toInt().coerceIn(from + 1, n)
            var sum = 0.0
            for (i in from until to) {
                val v = samples[i].toDouble()
                sum += v * v
            }
            val rms = sqrt(sum / (to - from)).toFloat()
            val rmsDb = if (rms > 1e-6f) 20f * log10(rms) else -120f
            waveDb[x] = rmsDb
            if (rmsDb > wavePeakDb) wavePeakDb = rmsDb
            for (i in 0 until fftSize) {
                val idx = start + i
                re[i] = if (idx < n) samples[idx] * window[i] else 0f
                im[i] = 0f
            }
            fft(re, im)
            for (row in 0 until rows) {
                // row 0 is the bottom: log-spaced bin index
                val frac = if (rows > 1) row.toDouble() / (rows - 1) else 0.0
                val bin = (bins - 1).toDouble().pow(frac).toInt().coerceIn(1, bins - 1)
                val mag = sqrt(re[bin] * re[bin] + im[bin] * im[bin]) / fftSize
                val db = 20f * log10(max(mag, 1e-7f))
                power[row * w + x] = db
                if (db > peakDb) peakDb = db
            }
        }

        val floor = if (peakDb > -119f) peakDb - 60f else -80f
        val pixels = IntArray(w * rows)
        for (row in 0 until rows) {
            for (x in 0 until w) {
                val t = ((power[row * w + x] - floor) / (peakDb - floor)).coerceIn(0f, 1f)
                // the bitmap is top-down, the data is bottom-up
                pixels[(rows - 1 - row) * w + x] = heat(t)
            }
        }
        spectrum = Bitmap.createBitmap(w, rows, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, rows)
        }
    }

    /** Cheap iterative radix-2 Cooley-Tukey. */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f
                var ci = 0f
                for (k in 0 until len / 2) {
                    val ar = re[i + k]
                    val ai = im[i + k]
                    val br = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val bi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ar + br
                    im[i + k] = ai + bi
                    re[i + k + len / 2] = ar - br
                    im[i + k + len / 2] = ai - bi
                    val nr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** 0 → near black, 1 → yellow, through violet/orange (a "flame" ramp). */
    private fun heat(t: Float): Int {
        val stops = HEAT
        var i = 0
        while (i < stops.size - 2 && t > stops[i + 1].first) i++
        val (p0, c0) = stops[i]
        val (p1, c1) = stops[i + 1]
        val k = if (p1 > p0) ((t - p0) / (p1 - p0)).coerceIn(0f, 1f) else 0f
        val r = ((c0 shr 16 and 0xFF) + ((c1 shr 16 and 0xFF) - (c0 shr 16 and 0xFF)) * k).toInt()
        val g = ((c0 shr 8 and 0xFF) + ((c1 shr 8 and 0xFF) - (c0 shr 8 and 0xFF)) * k).toInt()
        val b = ((c0 and 0xFF) + ((c1 and 0xFF) - (c0 and 0xFF)) * k).toInt()
        return 0xFF shl 24 or (r shl 16) or (g shl 8) or b
    }

    private companion object {
        const val WAVE_SHARE = 0.32f

        /** dB window of the waveform envelope, from this clip's own peak down. */
        const val WAVE_DB_RANGE = 30f
        val HEAT = listOf(
            0.00f to 0xFF0E0E14.toInt(),
            0.20f to 0xFF2B1055.toInt(),
            0.40f to 0xFF7B1E7A.toInt(),
            0.60f to 0xFFD1495B.toInt(),
            0.80f to 0xFFF08A24.toInt(),
            1.00f to 0xFFFFE066.toInt(),
        )
    }
}
