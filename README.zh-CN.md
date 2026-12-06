# zhiyin（知音）

[English](README.md) | **简体中文**

Android 端本地音乐分离库。**知音**取"伯牙鼓琴，钟子期听之"之意——一个能听懂
曲子的库：给人声与伴奏、或按 Demucs 的四轨拆分，全程在手机上完成，不联网、不依赖服务端。

> 状态：实验阶段。仅在 Galaxy S24 Ultra（SM-S9280 / Android 16）上验证，API 仍可能变动。

## 能力

| | |
|---|---|
| **离线提取** | `Zhiyin.extract(输入, 输出)` —— 解码文件，把伴奏写成 16bit WAV |
| **人声** | 多传一个 `vocalsOutputPath`，同时导出人声 |
| **流式** | `Zhiyin.stream()` —— 喂实时 PCM（麦克风），吐 BGM PCM |
| **后端** | Spleeter 2 轨（内置，GPU 下约 24× 实时）、Demucs v4 / htdemucs（4 轨，约 1.4× 实时） |
| **加速器** | `AUTO`（有可用 GPU 就用）、`CPU`、`GPU` |
| **解码器** | MediaCodec（默认）或 FFmpeg（MP3 上快约 3.5 倍） |

## 实测（Galaxy S24 Ultra）

| 项目 | Spleeter | Demucs v4 |
|---|---|---|
| 模型体积 | 39 MB（打进 APK） | 316 MB（需下载） |
| 单个 11.9 秒段 | 314 ms（CPU）/ **64 ms（GPU）** | 5.6 s |
| 3.5 分钟整曲 | 14.8 s（CPU）/ **9.2 s（GPU）** | 约 3 分钟 |
| 模型加载 | 0.49 s / 0.83 s | 7.3 s |
| 输出分轨 | 人声、伴奏 | 鼓、贝斯、其他、人声 |
| 正确性 | 相对参考 SDR 137.9 dB（GPU 与 CPU 一致到 130 dB） | RMS 与桌面 ONNX 推理完全一致 |

Demucs **没有**迁到 TFLite：能转（见 `export/README.md`），但比 ONNX Runtime
慢 1.6×，GPU delegate 也编译不了，所以这套 transformer 继续跑 ONNX Runtime。
GPU 推理用 LiteRT 的 ML Drift，精度固定 FP32（FP16 快 30 ms/段，但只一致到
50 dB，能听出来）。以上数字都来自 **release** 构建——debug 构建的 DSP 阶段慢约
10 倍。

## 快速开始

```kotlin
// build.gradle.kts
implementation("com.qq12cvhj:zhiyin:0.1.0")
```

```kotlin
// 只要伴奏
Zhiyin.extract("/sdcard/Music/song.mp3", "/sdcard/Music/song-bgm.wav")

// 伴奏 + 人声
Zhiyin.extract(
    inputPath = "/sdcard/Music/song.mp3",
    outputPath = "/sdcard/Music/song-bgm.wav",
    vocalsOutputPath = "/sdcard/Music/song-vocals.wav",
    listener = object : ProgressListener {
        override fun onProgress(stage: Stage, fraction: Float) = 更新界面(stage, fraction)
    },
)
```

```kotlin
// 实时麦克风
Zhiyin.stream().use { stream ->
    while (recording) {
        val n = audioRecord.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING) / 2
        stream.write(buf, n)?.let { bgm -> audioTrack.write(bgm, 0, bgm.size, AudioTrack.WRITE_BLOCKING) }
    }
    stream.finish()?.let { audioTrack.write(it, 0, it.size, AudioTrack.WRITE_BLOCKING) }
}
```

无需初始化：库通过 `ContentProvider` 自动拿到 Application Context。

## 模块

```
zhiyin/     库模块（Android）
  com.qq12cvhj.zhiyin            门面：Zhiyin / ZhiyinStream / Backend / Decoder / Stage
  com.qq12cvhj.zhiyin.audio      数据与 IO：StereoAudio / PcmSource / StemSink / WAV / 重采样
  com.qq12cvhj.zhiyin.spi        契约：StemSeparator / SeparationModel / Stem / StemRouter
  com.qq12cvhj.zhiyin.spleeter   实现：SpleeterEngine / LiteRtModel / SpleeterSeparator
  com.qq12cvhj.zhiyin.demucs     实现：DemucsSeparator
  com.qq12cvhj.zhiyin.internal   平台胶水：AudioDecoder / ZhiyinInitializer

app/        Demo：曲库选择、后端切换、实时麦克风
```

## 构建

```bash
# 需要 JDK 17 与 Android SDK 34
./gradlew :app:assembleDebug          # 打包 APK
./gradlew :zhiyin:testDebugUnitTest   # 金标准单测，不需要设备
```

单测把 Kotlin 的 DSP 实现与 `export/dump_golden.py` 产出的张量对拍；
后者本身又与官方 Spleeter 的 TensorFlow 图对拍过（转换后的模型 SDR ≈ 100 dB，
端到端 137 dB）。

## 模型与 Git LFS

两个模型文件用 Git LFS 管理：

| 文件 | 体积 |
|---|---|
| `zhiyin/src/main/assets/spleeter_2stems_f16.tflite` | 38 MB |
| `models/htdemucs.onnx` | 302 MB |

```bash
git lfs install
git clone https://github.com/qq12cvhj/zhiyin.git
```

Spleeter 模型随 APK 一起分发；Demucs 模型不进包，使用 `Backend.DEMUCS` 前需要
把它放到 App 私有目录：

```bash
adb push models/htdemucs.onnx /data/local/tmp/
adb shell run-as com.qq12cvhj.demo mkdir -p /data/user/0/com.qq12cvhj.demo/files
adb shell run-as com.qq12cvhj.demo cp /data/local/tmp/htdemucs.onnx \
    /data/user/0/com.qq12cvhj.demo/files/htdemucs.onnx
```

`./install.sh` 把安装 APK 和这一步都串好了。

## 文档

- [docs/API.zh-CN.md](docs/API.zh-CN.md) —— 公共 API 参考
- [docs/DESIGN.zh-CN.md](docs/DESIGN.zh-CN.md) —— 架构、后端、基准、如何新增后端
- [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) —— 模型、运行时及各自许可

## 已知限制

- **流式延迟 = 一个模型窗口（约 11.9 秒）**。这是网络结构决定的（感受野覆盖整个
  512 帧段），不是实现问题。
- **GPU/NPU 未接入**：ML Drift 路径在 Adreno 上编译失败，旧版 GPU delegate 对该图
  输出错误。
- **Demucs 需要 316 MB 存储**，在旗舰 CPU 上大约 1.4× 实时。

## 许可

- **本仓库代码：[MIT](LICENSE)**
- **模型**：Spleeter（Deezer）与 Demucs（Meta）都是 MIT，权重按原许可再分发；
  TensorFlow Lite、Kotlin 为 Apache-2.0，JTransforms 为 BSD-2-Clause。
- **FFmpeg（RxFFmpeg 内置）是 GPL 组合**（x264 + fdk-aac）：它的 `.so` 被无条件
  打进包，所以**你自己构建的 APK 一旦分发出去就带有 GPL 义务**。

本项目的定位是个人开源学习；读一下 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
再决定要不要发布构建产物。
