package com.qq12cvhj.demo

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.qq12cvhj.zhiyin.Accelerator
import com.qq12cvhj.zhiyin.Zhiyin
import com.qq12cvhj.zhiyin.ZhiyinStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Live microphone demo (app layer only).
 *
 * Three stages on three threads, because the model works in 512-frame segments:
 *
 *   capture thread  AudioRecord -> stereo -> captureQueue
 *   process thread  captureQueue -> ZhiyinStream.write -> playQueue
 *   play thread     playQueue -> AudioTrack (WRITE_BLOCKING)
 *
 * Merging capture and playback into one thread stalls the microphone for the
 * whole duration of a chunk, which is exactly what made it stutter.
 */
class RealtimeActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private var stream: ZhiyinStream? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null

    private var captureThread: Thread? = null
    private var processThread: Thread? = null
    private var playThread: Thread? = null

    private val captureQueue = LinkedBlockingQueue<FloatArray>(128)
    private val playQueue = LinkedBlockingQueue<FloatArray>(8)

    @Volatile private var running = false
    private val fedFrames = AtomicLong()
    private val producedFrames = AtomicLong()
    private val droppedFrames = AtomicLong()

    private lateinit var status: TextView
    private lateinit var metrics: TextView
    private lateinit var useGpu: CheckBox
    private lateinit var startButton: Button
    private lateinit var stopButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    private fun buildUi(): View {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "实时麦克风提取"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
        })
        root.addView(TextView(this).apply {
            text = "采集 / 推理 / 播放 三个线程 · 延迟约 12 秒\n建议戴耳机，否则外放会被麦克风收回去"
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, pad / 4, 0, pad)
        })

        useGpu = CheckBox(this).apply {
            text = "GPU 加速（不改变延迟，只是省 CPU / 省电）"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            isChecked = true
        }
        root.addView(useGpu)

        status = TextView(this).apply {
            text = "未开始"
            textSize = 14f
            setTextColor(Color.BLACK)
            setPadding(0, pad / 2, 0, pad / 4)
        }
        root.addView(status)

        metrics = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, 0, 0, pad)
        }
        root.addView(metrics)

        startButton = Button(this).apply {
            text = "开始录音"
            setOnClickListener { start() }
        }
        stopButton = Button(this).apply {
            text = "停止"
            isEnabled = false
            setOnClickListener { stop() }
        }
        root.addView(startButton)
        root.addView(stopButton)
        return root
    }

    private fun start() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        val rate = 44_100
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBuf <= 0) {
            status.text = "设备不支持 44.1k float 录音（minBufferSize=$minBuf）"
            return
        }
        // one second of mono float: absorbs the ~0.6 s model burst per segment
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT,
            maxOf(minBuf, rate * 4),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            status.text = "AudioRecord 初始化失败"
            rec.release()
            return
        }

        val tr = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(rate * 4 * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val accelerator = if (useGpu.isChecked) Accelerator.AUTO else Accelerator.CPU
        val s = Zhiyin.stream(accelerator)
        useGpu.isEnabled = false
        stream = s
        record = rec
        track = tr
        fedFrames.set(0); producedFrames.set(0); droppedFrames.set(0)
        captureQueue.clear(); playQueue.clear()
        running = true

        rec.startRecording()
        tr.play()
        startButton.isEnabled = false
        stopButton.isEnabled = true
        status.text = "录音中 · ${s.accelerator.uppercase()} · 等第一段（约 ${s.latencyMs / 1000} 秒）"

        startCapture(rec, rate)
        startProcessing(s)
        startPlayback(tr)
        metricsLoop()
    }

    private fun startCapture(rec: AudioRecord, rate: Int) {
        captureThread = Thread {
            val mono = FloatArray(1024)
            val stereo = FloatArray(1024 * 2)
            try {
                while (running) {
                    val n = rec.read(mono, 0, mono.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) continue
                    for (i in 0 until n) {
                        val v = mono[i]
                        stereo[2 * i] = v
                        stereo[2 * i + 1] = v
                    }
                    val copy = stereo.copyOf(n * 2)
                    fedFrames.addAndGet(n.toLong())
                    if (!captureQueue.offer(copy, 200, TimeUnit.MILLISECONDS)) {
                        droppedFrames.addAndGet(n.toLong())
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "capture failed", t)
            }
        }.apply { name = "mic-capture"; start() }
    }

    private fun startProcessing(s: ZhiyinStream) {
        processThread = Thread {
            try {
                while (running || captureQueue.isNotEmpty()) {
                    val chunk = captureQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val bgm = s.write(chunk, chunk.size / 2)
                    if (bgm != null) {
                        producedFrames.addAndGet((bgm.size / 2).toLong())
                        playQueue.put(bgm)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "processing failed", t)
                ui.post { status.text = "推理出错：${t.message}" }
            }
        }.apply { name = "stream-process"; start() }
    }

    private fun startPlayback(tr: AudioTrack) {
        playThread = Thread {
            try {
                while (true) {
                    val chunk = playQueue.poll(200, TimeUnit.MILLISECONDS)
                        ?: if (running) continue else break
                    if (chunk.isEmpty()) break          // poison pill
                    var off = 0
                    while (off < chunk.size) {
                        val w = tr.write(chunk, off, chunk.size - off, AudioTrack.WRITE_BLOCKING)
                        if (w <= 0) break
                        off += w
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "playback failed", t)
            }
        }.apply { name = "bgm-play"; start() }
    }

    private fun metricsLoop() {
        ui.postDelayed(object : Runnable {
            override fun run() {
                if (!running) return
                val fed = fedFrames.get()
                val produced = producedFrames.get()
                val dropped = droppedFrames.get()
                metrics.text = "输入 %.1f 秒 · BGM %.1f 秒 · 缓冲差 %.1f 秒 · 丢弃 %.1f 秒"
                    .format(fed / 44_100.0, produced / 44_100.0,
                        (fed - produced) / 44_100.0, dropped / 44_100.0)
                ui.postDelayed(this, 250)
            }
        }, 250)
    }

    private fun stop() {
        if (!running && stream == null) return
        running = false
        status.text = "收尾中…"
        startButton.isEnabled = false
        stopButton.isEnabled = false

        // never join/cleanup on the UI thread: the play queue may hold ~12 s
        Thread {
            runCatching {
                captureThread?.join(1000)
                processThread?.join(3000)
                captureThread = null
                processThread = null

                stream?.finish()?.let { if (it.isNotEmpty()) playQueue.put(it) }
                playQueue.put(FloatArray(0))
                playThread?.join(20_000)
                playThread = null
            }.onFailure { Log.w(TAG, "stop failed", it) }

            runCatching { record?.stop() }
            record?.runCatching { release() }
            record = null
            runCatching { stream?.close() }
            stream = null
            track?.runCatching { stop(); release() }
            track = null

            val fed = fedFrames.get()
            val produced = producedFrames.get()
            ui.post {
                startButton.isEnabled = true
                stopButton.isEnabled = false
                useGpu.isEnabled = true
                status.text = "已停止 · 输入 %.1f 秒 / 输出 %.1f 秒"
                    .format(fed / 44_100.0, produced / 44_100.0)
            }
        }.apply { name = "realtime-stop"; start() }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) start()
            else Toast.makeText(this, "需要麦克风权限", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        if (running) stop()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SpleeterRealtime"
        private const val REQUEST_MIC = 2001
    }
}
