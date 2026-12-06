# zhiyin · 公共 API

对外只有 **两个入口**，其余（模型、DSP、后端）全部 internal。

```kotlin
dependency: implementation("com.qq12cvhj.zhiyin:zhiyin")
```

无需初始化：库通过 ContentProvider 自动拿到 Application Context。

---

## 1. 离线：文件 → BGM 文件

```kotlin
object Zhiyin {
    /**
     * 提取 [inputPath] 的伴奏，写到 [outputPath]（16bit WAV，44.1kHz 立体声）。
     * 输入支持 Android 能解码的任意格式（mp3/aac/flac/wav/m4a…）。
     * @return 成功与否
     */
    fun extract(inputPath: String, outputPath: String): Boolean
}
```

```kotlin
val ok = Zhiyin.extract("/sdcard/Music/song.mp3", "/sdcard/Music/song-bgm.wav")

// 需要人声时多传一个路径（可为 null）
val ok2 = Zhiyin.extract(
    inputPath = "/sdcard/Music/song.mp3",
    outputPath = "/sdcard/Music/song-bgm.wav",
    vocalsOutputPath = "/sdcard/Music/song-vocals.wav",
)
```

内部流程（不可见）：`MediaCodec 解码 → 重采样到 44.1k → 流式 STFT/U-Net/掩码/iSTFT → 写 WAV`，
峰值内存与歌曲长度无关（约 60MB）。

---

## 2. 流式：PCM 进，PCM 出

```kotlin
object Zhiyin {
    fun stream(): ZhiyinStream
}

class ZhiyinStream : Closeable {
    val sampleRate: Int      // 44100
    val channels: Int        // 2
    val latencyMs: Int       // 11888（一个 512 帧窗口）

    /**
     * 喂入 [frames] 帧交错立体声 float PCM（长度 frames*2）。
     * @return 本次变成"确定"的 BGM 样本（交错立体声）；还没有则返回 null
     */
    fun write(pcm: FloatArray, frames: Int): FloatArray?

    /** 结束输入，吐出剩下的一段（尾部补零）。 */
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
        s.write(buf, n)?.let { bgm -> player.write(bgm) }   // 可能为 null
    }
    s.finish()?.let { player.write(it) }
}
```

### 为什么是 float32 / 交错 / 44.1k

| 选择 | 原因 |
|---|---|
| **float32** | 和 Spleeter 内部精度一致，省一次转换；`AudioRecord` 在 API 21+ 支持 `ENCODING_PCM_FLOAT` |
| **交错** | 和 `AudioRecord` / `AudioTrack` / `MediaCodec` 的原生布局一致，方便直接对拷 |
| **44.1k** | Spleeter 训练采样率，库内部不做重采样（麦克风若是 48k，调用方需先重采样，或用离线版） |
| **chunk 返回 null** | 前 11.9 秒没有完整窗口，必然拿不到输出；调用方按"有就写、没有就丢"处理 |

### 延迟与保证

- **延迟 = 一个 512 帧窗口 ≈ 11.9 秒**（模型需要整段作为未来上下文，这是网络结构决定的）
- 实测吞吐：30 秒音频喂完耗时 2.77 秒（约 **10.8× 实时**），持续运行有余量
- **输出与离线版逐位相同**：分段顺序、窗口、重叠相加完全一致（JVM 测试 `maxDiff = 0.0`）

---

## 内部结构（不对外，仅备查）

```
:zhiyin    唯一的库模块
  com.qq12cvhj.zhiyin            门面：Stems / ZhiyinStream / Backend / Decoder / Stage
  com.qq12cvhj.zhiyin.audio      数据与 IO：StereoAudio / PcmSource / StemSink / WAV / 重采样
  com.qq12cvhj.zhiyin.spi        契约：StemSeparator / SeparationModel / Stem / StemRouter
  com.qq12cvhj.zhiyin.spleeter   实现：SpleeterEngine / SpleeterParams / LiteRtModel / SpleeterSeparator
  com.qq12cvhj.zhiyin.demucs     实现：DemucsSeparator
  com.qq12cvhj.zhiyin.internal   平台胶水：AudioDecoder（MediaCodec/FFmpeg）、ZhiyinInitializer

:app      Demo（曲库 / 实时麦克风）
```

默认后端是 Spleeter 2stems（39MB 模型打进库里，开箱即用）。
Demucs v4 已实现且更高质量（4 轨），但模型 316MB、速度 1.4× 实时，需要模型管理，暂未暴露。

---

## 3. 进度回调（可选第三参数）

```kotlin
enum class Stage { DECODING, SEPARATING, DONE }

fun interface ProgressListener { fun onProgress(stage: Stage, fraction: Float) }

Zhiyin.extract(inputPath, outputPath, listener)   // listener 可省略
```

实测准确性（3 分钟音频，SM-S9280）：

| 项 | 数值 |
|---|---|
| 总耗时 | 13.3 s |
| 解码 | 2.0 s（15%） |
| 分离 | 9.9 s（75%） |
| 段数 | 16（每段约 620 ms） |
| **进度与实际耗时最大偏差** | **6.3%** |

偏差来源：每段耗时不完全均匀（调度/降频导致 0–687 ms 波动）。
进度按"段"跳变，因此长音频是台阶式前进，短音频可能只有 1–2 步。
