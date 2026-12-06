package com.qq12cvhj.demo

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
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
    private lateinit var spinner: Spinner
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
    private var separateStartedAt = 0L
    private var tracks: Array<String> = emptyArray()
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        loadTracks()
    }

    private fun buildUi(): View {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "BGM 提取"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })

        backendGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val spleeter = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Spleeter 2stems · 约 15× 实时（CPU）/ 40× （GPU）"
            isChecked = true
            setOnCheckedChangeListener { _, c -> if (c) backend = Backend.SPLEETER }
        }
        val demucsAvailable = Zhiyin.isBackendAvailable(Backend.DEMUCS)
        val demucs = RadioButton(this).apply {
            id = View.generateViewId()
            text = if (demucsAvailable) "Demucs v4 · 质量更好 · 约 1.4× 实时"
                   else "Demucs v4 · 模型未安装"
            isEnabled = demucsAvailable
            setOnCheckedChangeListener { _, c -> if (c) backend = Backend.DEMUCS }
        }
        backendGroup.addView(spleeter)
        backendGroup.addView(demucs)
        root.addView(backendGroup)

        val options = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        withVocals = CheckBox(this).apply {
            text = "导出人声"
            textSize = 13f
            setTextColor(Color.DKGRAY)
        }
        useFfmpeg = CheckBox(this).apply {
            text = "FFmpeg 解码（实验）"
            textSize = 13f
            setTextColor(Color.DKGRAY)
        }
        useGpu = CheckBox(this).apply {
            text = "GPU 加速"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            isChecked = true          // Accelerator.AUTO: GPU when the device has one
        }
        options.addView(withVocals)
        options.addView(useFfmpeg)
        options.addView(useGpu)
        root.addView(options)

        root.addView(TextView(this).apply {
            text = "曲库"
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, pad / 2, 0, pad / 4)
        })

        spinner = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(spinner)

        // filler so the controls stay at the bottom
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        })

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        root.addView(progress)

        status = TextView(this).apply {
            text = "就绪"
            textSize = 13f
            setTextColor(Color.BLACK)
            setPadding(0, pad / 4, 0, pad / 4)
        }
        root.addView(status)

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val other = Button(this).apply {
            text = "其他文件"
            setOnClickListener { startActivityForResult(picker(), REQUEST_PICK) }
        }
        val realtime = Button(this).apply {
            text = "实时麦克风"
            setOnClickListener { startActivity(Intent(this@MainActivity, RealtimeActivity::class.java)) }
        }
        stop = Button(this).apply {
            text = "停止"
            isEnabled = false
            setOnClickListener { stopPlayback() }
        }
        row1.addView(other, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(realtime, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(stop, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        play = Button(this).apply {
            text = "播放 BGM"
            isEnabled = false
            setOnClickListener { playBgm() }
        }
        playVocals = Button(this).apply {
            text = "播放人声"
            isEnabled = false
            setOnClickListener { playVocals() }
        }
        row2.addView(play, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(playVocals, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row2)
        return root
    }

    private fun loadTracks() {
        tracks = assets.list("musics")?.filter { it.endsWith(".mp3", true) }?.sorted()?.toTypedArray()
            ?: emptyArray()
        val items = listOf("— 选择一首歌 —") + tracks.toList()
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, items
        )
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == 0 || busy) return
                startTrack(items[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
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
            data?.data?.let { uri -> extractFromUri(uri) }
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
        val out = File(filesDir, "bgm-${name.hashCode()}.wav")
        val selected = backend
        separateStartedAt = 0L
        ui.post {
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = true
            progress.progress = 0
            status.text = "解码中…"
        }

        val wantVocals = withVocals.isChecked
        val decoder = if (useFfmpeg.isChecked) Decoder.FFMPEG else Decoder.MEDIA_CODEC
        val accelerator = if (useGpu.isChecked) Accelerator.AUTO else Accelerator.CPU
        val vocalsOut = if (wantVocals) File(filesDir, "vocals-${name.hashCode()}.wav") else null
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
        if (ok) exportToMusic(out, "$name-bgm")
        vocalsFile?.let { exportToMusic(it, "$name-vocals") }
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

    private fun exportToMusic(src: File, name: String) {
        runCatching {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, "$name-bgm.wav")
                put(android.provider.MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, "Music/Spleeter")
                put(android.provider.MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(android.provider.MediaStore.Audio.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        }.onFailure { Log.w(TAG, "export failed", it) }
    }

    private fun playVocals() {
        val f = vocalsFile ?: return
        stopPlayback()
        player = MediaPlayer().apply {
            setDataSource(f.absolutePath)
            setOnCompletionListener { stopPlayback() }
            prepare()
            start()
        }
        stop.isEnabled = true
        status.text = "正在播放 ${f.name}"
    }

    private fun playBgm() {
        val f = bgmFile ?: return
        stopPlayback()
        player = MediaPlayer().apply {
            setDataSource(f.absolutePath)
            setOnCompletionListener { stopPlayback() }
            prepare()
            start()
        }
        stop.isEnabled = true
        status.text = "正在播放 ${f.name}"
    }

    private fun stopPlayback() {
        player?.runCatching { if (isPlaying) stop(); release() }
        player = null
        stop.isEnabled = false
    }

    private fun setBusy(busy: Boolean, message: String) {
        this.busy = busy
        spinner.isEnabled = !busy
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
