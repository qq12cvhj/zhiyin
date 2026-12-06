# API 参考

[English](API.md) | **简体中文**

对外只有 **两个入口**，其余（模型、DSP、后端）全部 internal。

```kotlin
implementation("com.qq12cvhj:zhiyin:0.1.0")
```

无需初始化：库通过清单里的 `ContentProvider` 自动拿到 Application Context。

---

## 1. 离线：文件进，分轨出

```kotlin
object Zhiyin {
    fun extract(
        inputPath: String,
        outputPath: String,
        backend: Backend = Backend.SPLEETER,
        decoder: Decoder = Decoder.MEDIA_CODEC,
        vocalsOutputPath: String? = null,
        accelerator: Accelerator = Accelerator.AUTO,
        listener: ProgressListener? = null,
    ): Boolean
}
```

| 参数 | 含义 |
|---|---|
| `inputPath` | Android 能解码的任意文件（mp3 / aac / flac / wav / m4a …） |
| `outputPath` | 伴奏，写成 16bit WAV、44.1kHz 立体声 |
| `backend` | `SPLEETER`（2 轨，模型内置）或 `DEMUCS`（4 轨，需外部模型） |
| `decoder` | `MEDIA_CODEC`（系统解码器）或 `FFMPEG`（失败不兜底，直接报错） |
| `vocalsOutputPath` | 可选：同时把人声写到这里 |
| `listener` | 可选进度回调（见 §4） |

```kotlin
val ok = Zhiyin.extract("/sdcard/Music/song.mp3", "/sdcard/Music/song-bgm.wav")

val ok2 = Zhiyin.extract(
    inputPath = "/sdcard/Music/song.mp3",
    outputPath = "/sdcard/Music/song-bgm.wav",
    vocalsOutputPath = "/sdcard/Music/song-vocals.wav",
)
```

内部流程：`解码 → 重采样到 44.1k → 流式 STFT / U-Net / 掩码 / iSTFT → 写 WAV`，
峰值内存与歌曲长度无关（约 60MB）。

---

## 2. 流式：PCM 进，PCM 出

```kotlin
object Zhiyin {
    fun stream(accelerator: Accelerator = Accelerator.AUTO): ZhiyinStream
}

class ZhiyinStream : Closeable {
    val sampleRate: Int   // 44100
    val channels: Int     // 2
    val latencyMs: Int        // 约 11888，一个 512 帧窗口
    val accelerator: String   // "gpu" 或 "cpu"，AUTO 实际选中的

    /** 喂入 [frames] 帧立体声（frames*2 个 float）。
     *  返回本次"已确定"的 BGM，还没凑够窗口时返回 null。 */
    fun write(pcm: FloatArray, frames: Int): FloatArray?

    /** 结束输入，吐出最后一段（尾部补零）。 */
    fun finish(): FloatArray?

    override fun close()
}
```

```kotlin
Zhiyin.stream().use { s ->
    audioRecord.startRecording()
    val buf = FloatArray(4096 * 2)
    while (recording) {
        val n = audioRecord.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING) / 2
        s.write(buf, n)?.let { bgm -> audioTrack.write(bgm, 0, bgm.size, AudioTrack.WRITE_BLOCKING) }
    }
    s.finish()?.let { audioTrack.write(it, 0, it.size, AudioTrack.WRITE_BLOCKING) }
}
```

### 为什么是 float32 / 交错 / 44.1k

| 选择 | 原因 |
|---|---|
| **float32** | 与模型内部精度一致，省一次转换；`AudioRecord` 支持 `ENCODING_PCM_FLOAT` |
| **交错** | 与 `AudioRecord` / `AudioTrack` / `MediaCodec` 的原生布局一致，可直接对拷 |
| **44.1k** | 模型训练采样率；流式接口内部不做重采样（48k 麦克风请调用方先转，或用离线接口） |
| **返回 null** | 前约 11.9 秒没有完整窗口，必然拿不到输出；调用方"有就写、没有就丢" |

### 延迟与保证

- **延迟 = 一个 512 帧窗口 ≈ 11.9 秒**。模型需要整段作为未来上下文，这是网络结构决定的。
- 实测吞吐：30 秒音频喂完耗时 2.77 秒（约 **10.8× 实时**）。
- **流式输出与离线输出逐位相同**：分段顺序、窗口、重叠相加完全一致，JVM 测试断言
  `maxDiff = 0.0`。

---

## 3. 加速器

```kotlin
enum class Accelerator { AUTO, CPU, GPU }
```

`Zhiyin.extract(..., accelerator = Accelerator.AUTO)` 和
`Zhiyin.stream(accelerator = ...)`。只有 Spleeter 后端会用到它；Demucs 走
ONNX Runtime，不受影响。

- `AUTO`（默认）—— 有可用的 GPU delegate 就用，失败自动回退 CPU。Galaxy S24
  Ultra 上单个模型段从 314 ms 降到 64 ms。
- `CPU` —— 4 线程，功耗最低，没有 GPU 预热开销（0.49 s vs 0.83 s）。
- `GPU` —— 强制 GPU，失败直接抛异常而不回退，免得基准测试悄悄测成了 CPU。

GPU 精度固定 FP32。FP16 每段快 30 ms，但和 CPU 结果只能一致到 50 dB（FP32 是
130 dB），是能听出来的差别。

---

## 4. 解码器

```kotlin
enum class Decoder { MEDIA_CODEC, FFMPEG }
```

- `MEDIA_CODEC`：系统解码器，覆盖 Android 能播的所有格式。
- `FFMPEG`：RxFFmpeg 构建。3.5 分钟的 MP3 解码 728ms（MediaCodec 为 2552ms），
  重采样走 swresample。
  **没有兜底**：FFmpeg 失败时 `extract` 直接抛异常，不会悄悄切回 MediaCodec。

---

## 5. 进度回调

```kotlin
enum class Stage { DECODING, LOADING, SEPARATING, DONE }

fun interface ProgressListener {
    fun onProgress(stage: Stage, fraction: Float)   // fraction 是当前阶段的 0..1
}
```

- `DECODING`：没有百分比（取决于编码器），建议用不确定进度条
- `LOADING`：加载模型（Demucs 首次加载约 8 秒就在这里）
- `SEPARATING`：fraction = 已处理段数 / 总段数
- `DONE`

实测准确性（3 分钟音频，Galaxy S24 Ultra）：

| 项 | 数值 |
|---|---|
| 总耗时 | 13.3 s |
| 解码 | 2.0 s（15%） |
| 分离 | 9.9 s（75%） |
| 段数 | 16（每段约 620 ms） |
| **进度与实际耗时的最大偏差** | **6.3%** |

偏差来自每段耗时不完全均匀（0–687ms，调度与降频）。进度按段跳变，短音频可能
只有一两次跳变。

---

## 6. 后端与模型放置

```kotlin
enum class Backend { SPLEETER, DEMUCS }

Zhiyin.isBackendAvailable(Backend.DEMUCS)   // ONNX 文件存在时为 true
```

| 后端 | 模型 | 分轨 | 放置位置 |
|---|---|---|---|
| `SPLEETER` | 39MB，`spleeter_2stems_f16.tflite` | 人声、伴奏 | 随库打进 APK |
| `DEMUCS` | 316MB，`htdemucs.onnx` | 鼓、贝斯、其他、人声 | `<app filesDir>/htdemucs.onnx` |

"伴奏"始终定义为"人声以外的全部"：Demucs 会把非人声的三轨求和，这一步由
`StemRouter` 对所有后端统一处理。

---

## 7. 内部结构（不对外）

```
:zhiyin    唯一的库模块
  com.qq12cvhj.zhiyin            门面：Zhiyin / ZhiyinStream / Backend / Decoder / Stage
  com.qq12cvhj.zhiyin.audio      数据与 IO：StereoAudio / PcmSource / StemSink / WAV / 重采样
  com.qq12cvhj.zhiyin.spi        契约：StemSeparator / SeparationModel / Stem / StemRouter
  com.qq12cvhj.zhiyin.spleeter   实现：SpleeterEngine / SpleeterParams / LiteRtModel
  com.qq12cvhj.zhiyin.demucs     实现：DemucsSeparator
  com.qq12cvhj.zhiyin.internal   平台胶水：AudioDecoder / ZhiyinInitializer

:app       Demo：曲库选择、后端切换、实时麦克风
```
