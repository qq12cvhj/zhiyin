package com.qq12cvhj.demo

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.Button
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import com.qq12cvhj.zhiyin.Accelerator
import com.qq12cvhj.zhiyin.Backend
import com.qq12cvhj.zhiyin.Decoder
import com.qq12cvhj.zhiyin.Zhiyin
import com.qq12cvhj.zhiyin.Stage
import java.io.File
import java.util.concurrent.Executors

/**
 * Demo of the `stems` library. Public surface used here:
 *
 *   Zhiyin.extract(inputPath, outputPath, backend, listener)
 *   Zhiyin.stream()
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var animator: ValueAnimator? = null

    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var trackSelect: android.widget.AutoCompleteTextView
    private lateinit var startSeparate: Button
    private lateinit var resultCard: android.view.View
    private lateinit var resultText: TextView
    private lateinit var previewCard: android.view.View
    private lateinit var previewVocals: AudioPreviewView
    private lateinit var previewVocalsLabel: TextView
    private lateinit var previewBgm: AudioPreviewView
    private lateinit var previewInfo: TextView
    private lateinit var useGpu: CheckBox
    private lateinit var play: Button
    private lateinit var playVocals: Button
    private lateinit var stop: Button
    private lateinit var withVocals: CheckBox
    private lateinit var useFfmpeg: CheckBox
    private lateinit var backendGroup: RadioGroup

    private var backend = Backend.SPLEETER
    private var bgmFile: File? = null
    private var vocalsFile: File? = null
    private var previewInfoBase: String = ""
    private var playingVocals = false
    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            val total = runCatching { p.duration }.getOrDefault(-1)
            if (total <= 0) return
            val fraction = (p.currentPosition.toFloat() / total).coerceIn(0f, 1f)
            previewBgm.setPlayhead(fraction, active = !playingVocals)
            previewVocals.setPlayhead(fraction, active = playingVocals)
            previewInfo.text = "%s · 播放中 %s / %s".format(
                previewInfoBase, clock(p.currentPosition), clock(total),
            )
            ui.postDelayed(this, 80)
        }
    }
    private var separateStartedAt = 0L
    private var tracks: Array<String> = emptyArray()
    private var busy = false

    /** What the start button will run: a bundled track name or a picked file. */
    private var pendingAsset: String? = null
    private var pendingUri: Uri? = null
    private var pendingLabel: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        loadTracks()
    }

    private fun bindViews() {
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        trackSelect = findViewById(R.id.trackSelect)
        startSeparate = findViewById(R.id.startSeparate)
        resultCard = findViewById(R.id.resultCard)
        resultText = findViewById(R.id.resultText)
        previewCard = findViewById(R.id.previewCard)
        previewVocals = findViewById(R.id.previewVocals)
        previewVocalsLabel = findViewById(R.id.previewVocalsLabel)
        previewBgm = findViewById(R.id.previewBgm)
        previewInfo = findViewById(R.id.previewInfo)
        useGpu = findViewById(R.id.useGpu)
        withVocals = findViewById(R.id.withVocals)
        useFfmpeg = findViewById(R.id.useFfmpeg)
        backendGroup = findViewById(R.id.backendGroup)
        play = findViewById(R.id.play)
        playVocals = findViewById(R.id.playVocals)
        stop = findViewById(R.id.stop)

        findViewById<View>(R.id.pickFile).setOnClickListener {
            startActivityForResult(picker(), REQUEST_PICK)
        }
        findViewById<View>(R.id.openRealtime).setOnClickListener {
            startActivity(Intent(this, RealtimeActivity::class.java))
        }
        startSeparate.setOnClickListener { startSelected() }
        val seek: (Float) -> Unit = { fraction ->
            val p = player
            val total = p?.let { runCatching { it.duration }.getOrDefault(-1) } ?: -1
            if (p != null && total > 0) {
                p.seekTo((fraction * total).toInt())
                previewBgm.setPlayhead(fraction, active = !playingVocals)
                previewVocals.setPlayhead(fraction, active = playingVocals)
            } else {
                status.text = "先点「播放 BGM」或「播放人声」，再点波形跳转"
            }
        }
        previewBgm.onSeek = seek
        previewVocals.onSeek = seek
        stop.setOnClickListener { stopPlayback() }
        play.setOnClickListener { playBgm() }
        playVocals.setOnClickListener { playVocals() }
        backendGroup.setOnCheckedChangeListener { _, id ->
            backend = if (id == R.id.engineDemucs) Backend.DEMUCS else Backend.SPLEETER
        }
        val demucsAvailable = Zhiyin.isBackendAvailable(Backend.DEMUCS)
        findViewById<RadioButton>(R.id.engineDemucs).isEnabled = demucsAvailable
        if (!demucsAvailable) {
            findViewById<TextView>(R.id.engineDemucsDetail).setText(R.string.engine_demucs_missing)
        }
    }

    private fun loadTracks() {
        tracks = assets.list("musics")?.filter { it.endsWith(".mp3", true) }?.sorted()?.toTypedArray()
            ?: emptyArray()
        val items = tracks.ifEmpty { arrayOf(getString(R.string.pick_track)) }
        trackSelect.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, items)
        )
        trackSelect.setText("", false)          // keep the hint visible
        trackSelect.setOnItemClickListener { _, _, position, _ ->
            if (busy) return@setOnItemClickListener
            val name = items.getOrNull(position) ?: return@setOnItemClickListener
            pendingAsset = name
            pendingUri = null
            pendingLabel = name
            startSeparate.isEnabled = true
            status.text = "已选择 $name · 点「开始分离」"
            resultCard.visibility = View.GONE
        }
    }

    private fun startTrack(name: String) {
        setBusy(true, "准备 $name …")
        executor.execute {
            try {
                val f = File(cacheDir, "track-${name.hashCode()}.mp3")
                if (!f.exists()) {
                    assets.open("musics/$name").use { i -> f.outputStream().use { i.copyTo(it) } }
                }
                runExtract(f.absolutePath, name.substringBeforeLast('.'))
            } catch (t: Throwable) {
                Log.e(TAG, "extract failed", t)
                ui.post { setBusy(false, "失败：${t.message}") }
            }
        }
    }

    private fun picker() = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "audio/*"
    }

    @Deprecated("handled in onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK && resultCode == RESULT_OK) {
            data?.data?.let { uri -> selectUri(uri) }
        }
    }

    private fun selectUri(uri: Uri) {
        val name = runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
            }
        }.getOrNull() ?: "input"
        pendingAsset = null
        pendingUri = uri
        pendingLabel = name
        trackSelect.setText(name, false)
        startSeparate.isEnabled = true
        resultCard.visibility = View.GONE
        status.text = "已选择 $name · 点「开始分离」"
    }

    /** Runs the selected track. Nothing happens until the user asks for it. */
    private fun startSelected() {
        if (busy) return
        val uri = pendingUri
        val asset = pendingAsset
        when {
            uri != null -> extractFromUri(uri)
            asset != null -> startTrack(asset)
            else -> status.text = "先选一首歌"
        }
    }

    private fun extractFromUri(uri: Uri) {
        setBusy(true, "准备中…")
        executor.execute {
            try {
                val name = contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
                } ?: "input"
                val copy = File(cacheDir, "input-${name.hashCode()}")
                contentResolver.openInputStream(uri)!!.use { input ->
                    copy.outputStream().use { input.copyTo(it) }
                }
                runExtract(copy.absolutePath, name.substringBeforeLast('.'))
            } catch (t: Throwable) {
                Log.e(TAG, "extract failed", t)
                ui.post { setBusy(false, "失败：${t.message}") }
            }
        }
    }

    private fun runExtract(inputPath: String, name: String) {
        // readable file name instead of a hash: the result card shows it
        val safe = name.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(64)
        val out = File(filesDir, "$safe-bgm.wav")
        val selected = backend
        separateStartedAt = 0L
        ui.post {
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = true
            progress.progress = 0
            previewCard.visibility = View.GONE
            status.text = "解码中…"
        }

        val wantVocals = withVocals.isChecked
        val decoder = if (useFfmpeg.isChecked) Decoder.FFMPEG else Decoder.MEDIA_CODEC
        val accelerator = if (useGpu.isChecked) Accelerator.AUTO else Accelerator.CPU
        // the vocals file also feeds the second preview chart
        val vocalsOut = if (wantVocals) File(filesDir, "$safe-vocals.wav") else null
        val t0 = System.currentTimeMillis()
        val ok = Zhiyin.extract(
            inputPath = inputPath,
            outputPath = out.absolutePath,
            backend = selected,
            decoder = decoder,
            vocalsOutputPath = vocalsOut?.absolutePath,
            accelerator = accelerator,
        ) { stage, fraction ->
            val now = SystemClock.elapsedRealtime()
            ui.post { renderProgress(stage, fraction, now) }
        }
        val ms = System.currentTimeMillis() - t0
        Log.i(TAG, "Zhiyin.extract($selected, $name) -> $ok in ${ms}ms")

        bgmFile = if (ok) out else null
        vocalsFile = if (ok && vocalsOut != null && vocalsOut.length() > 44) vocalsOut else null
        ui.post {
            animator?.cancel()
            progress.isIndeterminate = false
            progress.progress = if (ok) 100 else 0
            if (ok) {
                val secs = durationSeconds(inputPath)
                val speed = if (secs > 0) " · 约 %.0f× 实时".format(secs / (ms / 1000.0)) else ""
                setBusy(false, "完成 · %s · 用时 %.1f 秒%s · %s".format(
                    selected.name.lowercase(), ms / 1000.0, speed, name,
                ))
            } else {
                setBusy(false, "失败")
            }
            play.isEnabled = ok
            playVocals.isEnabled = vocalsFile != null
            resultCard.visibility = if (ok) View.VISIBLE else View.GONE
            if (ok) loadPreviews(out, vocalsFile)
            if (ok) {
                resultText.text = buildString {
                    append(out.name).append('\n')
                    vocalsFile?.let { append(it.name).append('\n') }
                    append("仅保存在应用私有目录，未写入公共媒体库")
                }
            }
        }
    }

    /**
     * Decodes both stems straight from the sandbox WAVs and draws them.
     *
     * Runs on the same single-thread executor as the extraction, so the UI
     * thread only ever sees the finished arrays.
     */
    private fun loadPreviews(bgm: File, vocals: File?) {
        executor.execute {
            val bgmData = runCatching { WavReader.readMono(bgm) }.getOrNull()
            val vocalsData = vocals?.let { runCatching { WavReader.readMono(it) }.getOrNull() }
            ui.post {
                val bgmClip = bgmData ?: return@post
                previewCard.visibility = View.VISIBLE
                previewBgm.setSamples(bgmClip.samples, bgmClip.sampleRate)
                val hasVocals = vocalsData != null
                previewVocalsLabel.visibility = if (hasVocals) View.VISIBLE else View.GONE
                previewVocals.visibility = if (hasVocals) View.VISIBLE else View.GONE
                vocalsData?.let { previewVocals.setSamples(it.samples, it.sampleRate) }
                previewInfoBase = buildString {
                    append("%.0f 秒".format(bgmClip.samples.size.toDouble() / bgmClip.sampleRate))
                    if (bgmClip.decimation > 1) {
                        append(" · 预览按 1/%d 降采样，频谱范围 0–%.1f kHz"
                            .format(bgmClip.decimation, bgmClip.sampleRate / 2000.0))
                    } else {
                        append(" · 频谱范围 0–%.1f kHz".format(bgmClip.sampleRate / 2000.0))
                    }
                    append(" · 波形为 30 dB 对数包络（按本轨峰值归一）")
                    if (!hasVocals) append(" · 勾选「同时导出人声」可对比人声")
                }
                previewInfo.text = previewInfoBase
            }
        }
    }

    /** Track length in seconds, for the realtime factor shown when done. */
    private fun durationSeconds(path: String): Double {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L) / 1000.0
        } catch (e: Exception) {
            0.0
        } finally {
            retriever.release()
        }
    }

    /** Smooth bar + honest stage text + ETA. */
    private fun renderProgress(stage: Stage, fraction: Float, now: Long) {
        when (stage) {
            Stage.DECODING -> {
                progress.isIndeterminate = true
                status.text = "解码中…"
            }
            Stage.LOADING -> {
                progress.isIndeterminate = true
                status.text = "加载模型…"
            }
            Stage.SEPARATING -> {
                if (separateStartedAt == 0L) separateStartedAt = now
                progress.isIndeterminate = false
                val target = (fraction * 100).toInt().coerceIn(0, 100)
                animateBarTo(target)
                val elapsed = now - separateStartedAt
                val eta = if (fraction > 0.02f) (elapsed * (1 - fraction) / fraction).toLong() else -1L
                status.text = if (eta > 0) "分离中 · $target% · 剩余约 ${eta / 1000} 秒"
                              else "分离中 · $target%"
            }
            Stage.DONE -> {
                animator?.cancel()
                progress.isIndeterminate = false
                progress.progress = 100
            }
        }
    }

    private fun animateBarTo(target: Int) {
        if (progress.progress == target) return
        animator?.cancel()
        animator = ValueAnimator.ofInt(progress.progress, target).apply {
            duration = 450
            interpolator = DecelerateInterpolator()
            addUpdateListener { progress.progress = it.animatedValue as Int }
            start()
        }
    }

    private fun playVocals() {
        val f = vocalsFile ?: return
        stopPlayback()
        playingVocals = true
        player = MediaPlayer().apply {
            setDataSource(f.absolutePath)
            setOnCompletionListener { stopPlayback() }
            prepare()
            start()
        }
        stop.isEnabled = true
        status.text = "正在播放 ${f.name}"
        ui.post(ticker)
    }

    private fun playBgm() {
        val f = bgmFile ?: return
        stopPlayback()
        playingVocals = false
        player = MediaPlayer().apply {
            setDataSource(f.absolutePath)
            setOnCompletionListener { stopPlayback() }
            prepare()
            start()
        }
        stop.isEnabled = true
        status.text = "正在播放 ${f.name}"
        ui.post(ticker)
    }

    private fun stopPlayback() {
        ui.removeCallbacks(ticker)
        player?.runCatching { if (isPlaying) stop(); release() }
        player = null
        stop.isEnabled = false
        previewBgm.setPlayhead(null)
        previewVocals.setPlayhead(null)
        if (previewInfoBase.isNotEmpty()) previewInfo.text = previewInfoBase
    }

    private fun clock(ms: Int): String =
        "%d:%02d".format(ms / 60_000, (ms / 1000) % 60)

    private fun setBusy(busy: Boolean, message: String) {
        this.busy = busy
        trackSelect.isEnabled = !busy
        startSeparate.isEnabled = !busy && pendingLabel != null
        backendGroup.isEnabled = !busy
        status.text = message
    }

    override fun onDestroy() {
        stopPlayback()
        animator?.cancel()
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SpleeterDemo"
        private const val REQUEST_PICK = 1001
    }
}
