# 设计说明

[English](DESIGN.md) | **简体中文**

## 一句话

`zhiyin`（知音）在**手机本地**把一首歌拆成分轨，对外只有两个函数：
`Zhiyin.extract(文件 → 文件)` 与 `Zhiyin.stream(PCM → PCM)`。

## 包结构

一个库模块，六个包，依赖单向：

```
com.qq12cvhj.zhiyin            门面      Zhiyin、ZhiyinStream、Backend、Decoder、Stage
com.qq12cvhj.zhiyin.audio      数据/IO   StereoAudio、PcmSource、StemSink、WAV、重采样
com.qq12cvhj.zhiyin.spi        契约      StemSeparator、SeparationModel、Stem、StemRouter
com.qq12cvhj.zhiyin.spleeter   后端实现  SpleeterEngine、SpleeterParams、LiteRtModel
com.qq12cvhj.zhiyin.demucs     后端实现  DemucsSeparator
com.qq12cvhj.zhiyin.internal   平台胶水  AudioDecoder（MediaCodec/FFmpeg）、初始化
```

依赖方向 `facade → spi → audio`；后端依赖 `spi` + `audio`，由门面组装。

这样切的原因：

- **`audio`** 只放"任何音频库都需要"的东西：样本缓冲、PCM 读写、WAV 编解码。不认模型。
- **`spi`** 放"后端必须实现什么"（`StemSeparator`）、"模型必须实现什么"
  （`SeparationModel`），以及"N 轨 → 人声+伴奏"的投影（`StemRouter`）。
- **`spleeter` / `demucs`** 只知道自己的模型格式和运行时（TFLite / ONNX），
  不知道 Android UI，也不知道文件选择。

## 契约定在"波形进、分轨出"

Spleeter 吃 512×1024×2 的幅度谱，STFT 必须在模型外部做；Demucs 吃原始波形，
STFT、分段、重叠都在模型内部。把 SPI 定在波形层，两者才能放在同一个接口后面，
调用方也无须知道自己用的是哪个模型。

`SeparationModel` 是更低一层的契约（频谱进、频谱出），由 TFLite / ONNX 绑定实现，
`SpleeterEngine` 驱动它。

## 处理模型

```
整曲 ──► 解码 ──► [ 每段 512 帧 ] ──► STFT ──► 模型 ──► 掩码 ──► iSTFT ──► WAV
                       ▲                                                │
                       └────────── 3072 样本 carry（重叠相加）◄──────────┘
```

分段按顺序处理，相邻段在输出上重叠 3072 个样本，作为 carry 传给下一段。因此：

- 峰值内存是 O(一段) —— 约 60MB，与歌曲长度无关；
- `ZhiyinStream` 可以无限跑；
- 流式输出与离线输出**逐位相同**（有 JVM 测试断言）。

## 后端

| 后端 | 运行时 | 模型 | 分轨 | 速度（S24 Ultra） |
|---|---|---|---|---|
| `SPLEETER` | LiteRT 2.4（CPU 或 GPU） | 39MB，2 轨 U-Net | 人声、伴奏 | CPU 约 15×、GPU 约 24× 实时 |
| `DEMUCS` | ONNX Runtime 1.32 | 316MB，htdemucs v4 | 鼓、贝斯、其他、人声 | 约 1.4× 实时 |

"伴奏"被定义为"人声以外的全部"，所以 4 轨后端会由 `StemRouter` 求和归一，
调用方感知不到后端差异。

### 新增一个后端

1. 为你的运行时实现 `SeparationModel`（或者直接调用模型）。
2. 实现 `StemSeparator`：
   ```kotlin
   class MySeparator : StemSeparator {
       override val id = "my-model"
       override val displayName = "My model"
       override val stems = listOf(Stem.VOCALS, Stem.ACCOMPANIMENT)
       override fun separate(audio: StereoAudio, progress: (Float) -> Unit) =
           mapOf(Stem.VOCALS.id to vocals, Stem.ACCOMPANIMENT.id to accompaniment)
       override fun separateTo(source: PcmSource, sink: StemSink, progress: (Float) -> Unit) { … }
   }
   ```
3. 加一个 `Backend` 枚举值，并在 `Zhiyin.extract` 里构造它。

其他都不用动：人声/伴奏的投影由 `StemRouter` 负责，解码、进度、写盘由门面负责。

## 解码

两条路径，用 `Decoder` 选择：

| 解码器 | 实现 | 说明 |
|---|---|---|
| `MEDIA_CODEC` | `MediaExtractor` + `MediaCodec` | 覆盖所有 Android 能播的格式；长文件上逐帧读取的开销会占大头 |
| `FFMPEG` | RxFFmpeg（JitPack） | 一次过、解码快约 3.5 倍，重采样走 swresample；**失败不兜底** |

## 基准（Galaxy S24 Ultra，8 核）

| 负载 | Spleeter | Demucs |
|---|---|---|
| 模型加载 | 0.25 s | 7.3 s |
| 单个 11.9 秒段（仅模型） | 314 ms（CPU）/ 64 ms（GPU） | 5.6 s |
| 21.8 秒片段（整链路） | 1.05 s | — |
| 3.5 分钟整曲（整链路） | 约 20 s | 约 3 分钟 |
| 解码 3.5 分钟 MP3 | 2.5 s（MediaCodec）/ 0.73 s（FFmpeg） | 相同 |

几点说明：

- GPU delegate 要求模型不能用 `TRANSPOSE_CONV` v4（转换器把 deconv 的 bias 折成第 4
  个输入，GPU 内核只实现到 v3）。`export/export_tflite_gpu.py` 把 bias 留成独立的
  4 维加法，导出的就是 v1，94 个节点全部能下沉。详见 `docs/HISTORY.zh-CN.md`。
- 以上数字都来自 **release** 构建；debug 构建的 DSP 阶段慢约 10 倍（ART 不内联
  `Math.sqrt`）。
- htdemucs 做 int8 动态量化会掉约 20dB（相对 fp32 只有 5–11dB SDR），所以没有采用。
- htdemucs 也成功转成了 TFLite（`export/export_demucs_tflite.py`，2,542 个节点，
  315.8 MB，和 ONNX 模型对比 SDR 66–110 dB），但**慢 1.6×**（每块 8.96 s vs ONNX
  Runtime 的 5.6 s），GPU delegate 也编译不了，所以 Demucs 继续用 ONNX Runtime。
  TFLite 的收益只在 Spleeter 这种纯卷积图上。

## 许可说明

本项目的代码是 MIT；Spleeter 与 Demucs 也是 MIT。但 RxFFmpeg 打包的 FFmpeg 二进制
是 GPL（x264 + fdk-aac），所以"要不要分发 APK"不只是技术问题。详见
`THIRD_PARTY_NOTICES.md`。

## 已知限制

- **流式延迟约 11.9 秒**。U-Net 的感受野覆盖整个 512 帧段，需要这么多未来上下文。
  缩短窗口能降延迟但有可测的质量代价（256 帧 ≈ 5.9 秒，约 −20dB）。
- **GPU/NPU 没用上**。LiteRT `CompiledModel` 在 Adreno 上编译失败
  （`Failed to compile model`，只接管 42/190 个节点）；旧版 GPU delegate 能跑但输出错误。
  CPU 是目前唯一可用的加速器。
- **Demucs 很重**：316MB 模型，旗舰机上大约 1 倍实时。
