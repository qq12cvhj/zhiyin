# zhiyin — Android 端音源分离库

「知音」——听懂一首曲子，把人声与伴奏分开。一个 API，多种后端。

## 模块

| 模块 | 类型 | 职责 |
|---|---|---|
| `:zhiyin` | Android | 位置：门面 `com.qq12cvhj.zhiyin` / IO `com.qq12cvhj.zhiyin.audio` / 契约 `com.qq12cvhj.zhiyin.spi` / 实现 `com.qq12cvhj.zhiyin.spleeter`、`com.qq12cvhj.zhiyin.demucs` |
| `:app` | Android | Demo：曲库、实时麦克风 |

依赖方向：`app → spleeter → api → dsp`，`karaoke → api`。`api`/`dsp`/`karaoke` 不依赖
Android，可以直接在桌面 JVM 上跑单元测试。

## 用法

```kotlin
val registry = EngineRegistry(listOf(
    SpleeterFactory(context),      // TFLite, 39MB 模型
    CenterChannelFactory(),        // 零模型
))

// 按策略挑后端：QUALITY / SPEED / BALANCED
val extractor = BgmExtractor(registry.pick(EngineRegistry.Preference.QUALITY).create())

extractor.use {
    val result = it.extract(audio) { progress -> updateUi(progress) }
    // result.vocals      : FloatArray?  （人声，交错立体声）
    // result.background  : FloatArray   （BGM = 其余分轨求和）
    // result.backendId   : "spleeter-2stems"
}
```

直接要多轨也可以，不走 `BgmExtractor`：

```kotlin
registry.create("spleeter-2stems").use { sep ->
    val stems = sep.separate(audio)   // Map<stemId, FloatArray>
}
```

## 为什么接口定在「波形进、分轨出」

不同模型的边界不一样：

- **Spleeter**：吃 512×1024×2 的幅度谱，STFT 得在外面做；
- **Demucs / MDX**：吃原始波形，STFT 在模型内部（还带分段、overlap、shift 平均）。

把 SPI 定在波形层，两种都能接，调用方也不需要知道自己用的是哪种。Spleeter 的 STFT
被封装在 `:dsp` 的 `SpleeterEngine` 里，对外不可见。

## 后端能力表（真机实测，Galaxy S24 Ultra）

| id | 加速器 | 实时倍率 | 模型体积 | 质量 | 备注 |
|---|---|---|---|---|---|
| `spleeter-2stems` | CPU | ~20× | 39 MB | GOOD | 人声/伴奏两轨，SDR 130 dB vs 官方实现 |

| `demucs-v4` | CPU (ORT) | ~1.4× | 316 MB | BEST | htdemucs，4 轨（drums/bass/other/vocals），BGM = 鼓+贝斯+其他 |

注册表按 `Capabilities` 里的静态元数据选型，**不会为了探测而加载模型**。

## Demucs v4 后端（已实现）

`:demucs` 模块通过 ONNX Runtime 跑官方 htdemucs：

```kotlin
val demucs = DemucsSeparator.open(File(filesDir, "htdemucs.onnx"), threads = 4)
val factories = listOf(SpleeterFactory(context), DemucsFactory(context, modelFile))
```

- 模型：`demucs-onnx export htdemucs out/htdemucs.onnx`（316MB fp32，与 PyTorch 对拍 4e-6）
- 推理：7.8 秒一块，25% 重叠，三角权重；4 线程约 **1.4× 实时**
- 内存：分块流式，单块约 2.75MB/轨

⚠️ 体积和速度都远大于 Spleeter（240 倍差距），适合"质量优先、可以等"的场景，
并且模型必须走下载而不是打进 APK。

## 新增后端（以 Demucs v4 为例）

1. **导出 ONNX**：用 [demucs-onnx](https://github.com/StemSplit/demucs-onnx) 导
   `htdemucs.onnx`（4 stems: vocals/drums/bass/other），或参考 [demucs.cpp](https://github.com/sevagh/demucs.cpp)
   （已被 Android 应用 Music Demixer 采用，低内存 C++ 实现）。
2. 新模块 `:demucs`，依赖 `com.microsoft.onnxruntime:onnxruntime-android`。
3. 实现 `StemSeparator`：
   ```kotlin
   class DemucsSeparator(env: OrtEnvironment, session: OrtSession) : StemSeparator {
       override val stems = listOf(Stem.VOCALS, Stem.DRUMS, Stem.BASS, Stem.OTHER)
       override fun separate(audio: StereoAudio, progress: (Float) -> Unit): Map<String, FloatArray> {
           // 1. 按训练时的段长切块（Demucs 默认 7.8s），块间做 overlap
           // 2. 每块跑 session，得到 4×2×N 的波形
           // 3. 重叠相加回整首
       }
   }
   ```
4. 在 `Factory.capabilities` 里声明加速器（ORT 可挂 NNAPI / XNNPACK / QNN EP）和实测倍率。
5. App 里加一行注册即可 —— UI 会自动列出新后端。

**注意**：Demucs 不能在外部做 STFT（模型内部自带），所以千万不要复用
`SpleeterEngine`，只需要 `StereoAudio`。

## 流式处理（长音频）

默认的 `separate(audio)` 会把整首歌和所有分轨放在内存里。长音频请用流式 API：

```kotlin
val source: PcmSource = WavFilePcmSource(decodedWav)          // 或 InMemoryPcmSource
val sink = WavStemSink(listOf(File(dir, "vocals.wav"), File(dir, "bgm.wav")))
separator.separateTo(source, sink) { p -> updateProgress(p) }
sink.finish()
```

- `PcmSource`：随机访问 PCM（内存 / WAV 文件 / `ResamplingPcmSource` 包一层做重采样）
- `StemSink`：按帧偏移接收成品（`WavStemSink` 直接写文件）
- 引擎按 512 帧一段处理，只保留"还没被后续段影响"的 3072 个样本作为 carry，
  所以**峰值内存与歌曲长度无关**（约 60MB，主要是频谱缓冲）

保证：`separateTo` 的输出与 `separate` **逐位相同**（JUnit 里有对拍测试，
`streaming vs in-memory maxDiff=0.0`），写盘只多 16bit 量化（maxDiff 5.5e-5）。

## 现状与限制

- ✅ 多后端抽象、能力选型、BGM 归一化（任意后端 → 人声 + BGM）
- ✅ 纯 JVM 的 `:api`/`:dsp` 可在桌面单测（金标准对拍 137 dB）
- ✅ 流式：`separateTo` 支持常数内存（见上），App 已全链路使用
- ⚠️ 模型管理缺失：现在模型必须打进 APK；计划加 `ModelStore`（下载 + sha256 校验）
- ⚠️ GPU：Spleeter 的图在 Adreno 上两条 GPU 路径都不可用（见 PROGRESS.md），
  换 Demucs 之后值得重试（它的卷积结构更规整）
