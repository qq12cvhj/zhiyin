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
 *   play thread     playQueue -> AudioTrack (WRITE_NON_BLOCKING)
 *
 * Merging capture and playback into one thread stalls the microphone for the
 * whole duration of a chunk, which is exactly what made it stutter.
 *
 * All state transitions go through [State]; only one thread may tear the
 * pipeline down at a time and the workers exit on [closing], not on the old
 * `running` flag. The playback queue is capped at two chunks and drops the
 * oldest one: a live monitor must never accumulate latency.
 */
class RealtimeActivity : Activity() {

    private enum class State { IDLE, STARTING, RUNNING, STOPPING }

    private val ui = Handler(Looper.getMainLooper())
    private var stream: ZhiyinStream? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null

    private var captureThread: Thread? = null
    private var processThread: Thread? = null
    private var playThread: Thread? = null

    private val captureQueue = LinkedBlockingQueue<FloatArray>(128)
    // two chunks max: an 8 deep queue could hold 95 s of audio, so playback
    // fell further and further behind and stop() could never drain it
    private val playQueue = LinkedBlockingQueue<FloatArray>(2)

    @Volatile private var state = State.IDLE

    /** Set before joining the workers so a blocked AudioTrack write can bail out. */
    @Volatile private var closing = false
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
        if (state != State.IDLE) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        // Creating the model costs ~0.5 s on CPU and ~0.8 s on GPU; doing it on
        // the UI thread froze the screen right after the tap.
        Log.i(TAG, "start(): state=$state gpu=${useGpu.isChecked}")
        state = State.STARTING
        startButton.isEnabled = false
        useGpu.isEnabled = false
        status.text = "初始化中…（模型 + 音频设备）"
        val accelerator = if (useGpu.isChecked) Accelerator.AUTO else Accelerator.CPU

        Thread(Runnable {
            try {
                val rate = 44_100
                val minBuf = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
                )
                if (minBuf <= 0) {
                    fail("设备不支持 44.1k float 录音（minBufferSize=$minBuf）")
                    return@Runnable
                }
                // one second of mono float: absorbs the per-segment model burst
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT,
                    maxOf(minBuf, rate * 4),
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    fail("AudioRecord 初始化失败")
                    return@Runnable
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

                val s = Zhiyin.stream(accelerator)

                record = rec
                track = tr
                stream = s
                fedFrames.set(0); producedFrames.set(0); droppedFrames.set(0)
                captureQueue.clear(); playQueue.clear()

                closing = false
                rec.startRecording()
                tr.play()
                // must be RUNNING before the workers start, or they exit at once
                state = State.RUNNING
                ui.post {
                    startButton.isEnabled = false
                    stopButton.isEnabled = true
                    status.text = "录音中 · ${s.accelerator.uppercase()} · " +
                            "等第一段（约 ${s.latencyMs / 1000} 秒）"
                }
                startCapture(rec)
                startProcessing(s)
                startPlayback(tr)
                metricsLoop()
            } catch (t: Throwable) {
                Log.e(TAG, "start failed", t)
                fail("启动失败：${t.message}")
            }
        }, "realtime-start").start()
    }

    private fun fail(message: String) {
        releaseAll()
        state = State.IDLE
        ui.post {
            startButton.isEnabled = true
            stopButton.isEnabled = false
            useGpu.isEnabled = true
            status.text = message
        }
    }

    private fun startCapture(rec: AudioRecord) {
        captureThread = Thread(Runnable {
            val mono = FloatArray(1024)
            val stereo = FloatArray(1024 * 2)
            try {
                while (state == State.RUNNING) {
                    val n = rec.read(mono, 0, mono.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) {
                        // a released or misconfigured recorder returns 0 forever;
                        // spin-free wait so the loop cannot burn a core
                        Thread.sleep(10)
                        continue
                    }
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
        }, "mic-capture").also { it.start() }
    }

    private fun startProcessing(s: ZhiyinStream) {
        processThread = Thread(Runnable {
            try {
                while (state == State.RUNNING || captureQueue.isNotEmpty()) {
                    val chunk = captureQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val bgm = s.write(chunk, chunk.size / 2)
                    if (bgm != null && bgm.isNotEmpty()) {
                        producedFrames.addAndGet((bgm.size / 2).toLong())
                        if (!playQueue.offer(bgm)) {
                            playQueue.poll()      // drop the oldest: stay live
                            playQueue.offer(bgm)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "processing failed", t)
                ui.post { status.text = "推理出错：${t.message}" }
            }
        }, "stream-process").also { it.start() }
    }

    private fun startPlayback(tr: AudioTrack) {
        playThread = Thread(Runnable {
            try {
                while (!closing) {
                    val chunk = playQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    if (chunk.isEmpty()) break
                    var off = 0
                    while (off < chunk.size && !closing) {
                        // NON_BLOCKING + a short sleep instead of WRITE_BLOCKING:
                        // a blocking write cannot be interrupted, so teardown
                        // used to release the track under it and throw
                        // "Unable to retrieve AudioTrack pointer for write()"
                        val w = tr.write(chunk, off, chunk.size - off, AudioTrack.WRITE_NON_BLOCKING)
                        if (w > 0) off += w else Thread.sleep(5)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "playback failed", t)
            }
        }, "bgm-play").also { it.start() }
    }

    private fun metricsLoop() {
        ui.postDelayed(object : Runnable {
            override fun run() {
                if (state != State.RUNNING) return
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
        // STARTING is included so a stop during model load still tears down
        Log.i(TAG, "stop(): state=$state")
        if (state != State.RUNNING && state != State.STARTING) return
        state = State.STOPPING
        closing = true
        status.text = "收尾中…"
        startButton.isEnabled = false
        stopButton.isEnabled = false

        // never join/cleanup on the UI thread: the play queue may hold ~12 s
        Thread(Runnable {
            runCatching {
                captureThread?.join(1000)
                processThread?.join(3000)
                captureThread = null
                processThread = null

                // a live monitor stops immediately: drop whatever is queued
                // (up to 24 s of stale audio) instead of playing it out. The
                // old code tried to flush the tail into an abandoned queue and
                // then released the AudioTrack under a blocked write.
                playQueue.clear()
                playThread?.join(2_000)
                playThread = null
            }.onFailure { Log.w(TAG, "stop failed", it) }

            releaseAll()

            val fed = fedFrames.get()
            val produced = producedFrames.get()
            state = State.IDLE
            ui.post {
                startButton.isEnabled = true
                stopButton.isEnabled = false
                useGpu.isEnabled = true
                status.text = "已停止 · 输入 %.1f 秒 / 输出 %.1f 秒"
                    .format(fed / 44_100.0, produced / 44_100.0)
            }
        }, "realtime-stop").start()
    }

    private fun releaseAll() {
        runCatching { record?.stop() }
        record?.runCatching { release() }
        record = null
        runCatching { stream?.close() }
        stream = null
        track?.runCatching { stop(); release() }
        track = null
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
        if (state == State.RUNNING || state == State.STARTING) stop()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SpleeterRealtime"
        private const val REQUEST_MIC = 2001
    }
}
