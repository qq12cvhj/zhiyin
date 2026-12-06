# 进度存档（2026-12-05 晚）

## 一句话现状

环境已就绪、模型已验证、方案已定（LiteRT + Kotlin DSP），**代码还只写了参考实现（Python）**，Android 工程的 Kotlin 部分尚未开始。

## 已完成

- [x] clone 官方 `deezer/spleeter`（v2.4.2）→ `spleeter/`
- [x] 下载并解压 2stems / 4stems 权重 → `models/`
- [x] 读完官方推理链路，写成文档 → `RESEARCH.md`（含 10 个步骤的精确参数，和两个必踩的坑）
- [x] 导出 TFLite（f32/f16/int8）→ `out/spleeter_2stems_*.tflite`
- [x] 数值对拍：f32 与官方 TF 输出 **SDR 100.4 dB**，f16 **69–75 dB**
- [x] 推理框架选型调研 + 实测延迟 → `SELECTION.md`
- [x] 读你原来的 DL4J 实现，定位 7 个问题 → `RESEARCH.md` §3
- [x] 工具链装好（免 root）：JDK17 / Android SDK 34 / Gradle 8.7 / Python3.11+TF2.12
- [x] 生成 JVM 测试用的金标准数据 → `out/golden/ref12/`（21.8s 音频，2 段，含 seg_in / seg_out / expect）

## 未完成（明天从这里开始）

1. 在 `android-spleeter/` 里写 Gradle 工程（目录已建好，只有空的 `core/`）
   - 计划：`settings.gradle.kts` + `build.gradle.kts` + `core/build.gradle.kts`（kotlin-jvm + JTransforms + JUnit）
2. `:core` 的 Kotlin 实现（与 `export/ref_pipeline.py` 逐函数对应）：
   - `SpleeterParams` / `StereoAudio` / `StftEngine` / `SpleeterEngine` / `SeparationModel` / `WavIO`
3. 用 `out/golden/ref12/` 写 JUnit 对拍测试（目标 SDR > 100 dB）
4. 接 LiteRT，再写 `:app`

## 恢复方式

```bash
cd /home/qq12cvhj/development
source tools/env.sh          # JAVA_HOME/ANDROID_HOME/GRADLE_USER_HOME/PATH 全在里面
gradle --version             # 8.7
./venv/bin/python -c "import tensorflow as tf; print(tf.__version__)"   # 2.12.1
```

网络：7890 代理已失效；GitHub 直连限速，大文件用 `https://ghfast.top/https://github.com/...`；
Gradle 用腾讯镜像（`tools/env.sh` 里已配 `GRADLE_USER_HOME`）。

## 关键文件索引

| 路径 | 说明 |
|---|---|
| `RESEARCH.md` | 官方链路、你的旧实现的 7 个问题、验证数据、环境清单 |
| `SELECTION.md` | 推理框架选型（DL4J / TFLite / ONNX / MNN / NCNN）与实测延迟 |
| `export/export_tflite.py` | checkpoint → tflite（复刻变量命名后 restore 官方权重） |
| `export/ref_pipeline.py` | numpy 版完整链路，Kotlin 要照这个写 |
| `export/validate.py` | 与官方 Separator 对拍 |
| `export/bench.py` | 延迟基准 |
| `export/dump_golden.py` | 生成 JVM 测试金标准 |
| `out/golden/ref12/` | 2 段、21.8s 的输入/模型输入输出/期望输出（二进制 f32 + meta.json） |
| `spleeter/` | 官方源码 |
| `smart-areaparty-master/` | 你原来的实现 |

## 决定事项（已确认）

- 引擎：LiteRT 2.4.1（GPU 优先，CPU/XNNPACK 兜底）
- 精度：f16 权重（2stems 39MB）
- 打包：2stems 进 APK，4stems 可选下载
- 范围：**先只做 2stems**，4stems/5stems 暂时不管
- 模型来源：用 `models/2stems`（与你下载的 `2stems.tar.gz` md5 一致）

---

# 2026-12-06 进展：Android 端已跑通（真机验证）

## 结论

**TFLite（LiteRT 2.4.1）可以在 Android 上直接推理，不需要 ND4J/DL4J。** 已在你接的 Galaxy S24 Ultra
(SM-S9280, Android 16, arm64-v8a) 上实测通过。

## 实测数据（真机，非模拟器）

| 项 | 结果 |
|---|---|
| 模型加载（39MB f16，mmap） | 509 ms |
| 单段推理（11.9s 音频，CPU 4 线程） | 918 ms → **12.9× 实时** |
| CompiledModel CPU | 892 ms → 13.3× 实时 |
| CompiledModel **GPU** | ❌ `Failed to compile model` |
| 全链路（STFT→模型→掩码→iSTFT），21.8s 音频 | 3960 ms → **5.5× 实时** |
| 全链路相对 Python 参考 | vocals 132.2 dB / accompaniment 136.0 dB |

注：全链路 3.96s 里模型只占 ~1.8s，剩下 2.1s 是单线程 DSP（STFT/iSTFT），是下一步主要优化点。

## 已完成代码

```
android-spleeter/
├── core/     纯 JVM：SpleeterParams / StereoAudio / SeparationModel / SpleeterEngine
│   └── src/test: SpleeterGoldenTest —— 与 Python 参考对拍 137~140 dB
├── litert/   Android 库：LiteRtModel（经典 Interpreter，CPU）
│                        LiteRtCompiledModel（LiteRT 2.x CompiledModel，GPU/NPU）
└── app/      Demo + 两个 instrumented test
```

技术细节：
- 工具链升到 **Kotlin 2.4.21**（LiteRT 2.4.1 的 litert-api 是 Kotlin 2.4 元数据），
  `kotlinOptions.jvmTarget` 已迁移到 `compilerOptions` DSL。
- 模型放 assets 并 `noCompress "tflite"`，用 `AssetFileDescriptor` + `mmap` 直接映射，不做 39MB 拷贝。
- 推理用 direct `ByteBuffer`，避免每次调用分配 512×1024 的装箱数组。

## 待办

1. **GPU 加速**：CompiledModel + `litert-gpu` 在 Adreno 上 `Failed to compile model`，
   需排查（`Environment.getAvailableAccelerators()` 是否报告 GPU；试 GpuOptions 的 CL/GL 后端；
   或确认 TRANSPOSE_CONV / LEAKY_RELU / dilation CONV 是否被 ML Drift 后端拒绝）。
2. **DSP 并行化**：STFT/iSTFT 按帧并行（当前单线程，占全链路一半时间）。
3. 解码层：MediaCodec/MediaExtractor → 44.1k 立体声，替掉老方案的 ffmpeg 转 wav。
4. UI：选文件、进度、分轨播放/导出。

## 模拟器 / WSLg 说明

- WSL2 有 WSLg（`DISPLAY=:0`），模拟器**带窗口**启动时窗口会出现在 Windows 桌面。
- 无 root，模拟器 GUI 缺 `libpulse.so.0`：已构建桩库 `tools/stub/libpulse.so.0`
  （`-no-audio` 时不会被调用），并在 `tools/env.sh` 里加了 `LD_LIBRARY_PATH`。
- KVM 不可用（`/dev/kvm` 属 root:kvm，当前用户不在组内），只能
  `ANDROID_I_WANT_MY_TCG=yes emulator ... -accel off`，启动约 4 分钟、运行很慢，**不适合做性能测试**。
- 真机 `R5CX11Y0PEB` 已连接，性能和正确性都以真机为准。

## 2026-12-06 追加：带 UI 的 Demo 已在真机跑通

- App 已安装并启动在 `SM-S9280`：选文件 / 用示例 → 解码 → 分离 → 播放 / 导出。
- 解码不再用 ffmpeg：`MediaExtractor + MediaCodec` → float PCM → 线性重采样到 44.1k。
- 实测：10.9 秒音频，解码+分离共 **2.0 秒（5.5× 实时）**。
- 设备生成的 wav 与 Python 参考对比 **70.7 dB**（受 16bit 量化 + MediaCodec 与 libsndfile 的 MP3 解码差异限制），
  样本数完全一致（479832），说明没有重采样/对齐问题。
- 截图：`docs/app-screenshot.png`

WSL ↔ 宿主机 adb：直接可用（`adb devices` 能看到宿主机的 `R5CX11Y0PEB`），无需额外配置。

## 2026-12-06 性能复查：关掉 XNNPACK 快 2.7 倍

真机（SM-S9280）参数扫描结果：

| 配置 | 单段耗时（11.9s 音频） | 实时倍率 |
|---|---|---|
| f16 + XNNPACK（原默认） | 938 ms | 12.7× |
| f16 + XNNPACK 关闭 | **333 ms** | **35.7×** |
| f32 + XNNPACK 关闭 | 892 ms* | 13.3× |
| 线程 1/2/4/6（各自相同精度） | 840–905 ms | 约 13–14× |

\* f32 那组是默认路径（XNNPACK 开），与 f16 的对比说明精度不是变量。

结论：
- `Interpreter.Options().setUseXNNPACK(false)` 已设为 `LiteRtModel` 默认，代码里有注释说明。
- 线程数对结果几乎没有影响 → 瓶颈不在并行度（TFLite 内建 kernel 可能本身就是单线程/内存受限）。
- 全链路（21.8s 音频）从 3960 ms 降到 **2075 ms（10.5× 实时）**，SDR 仍为 130.6/134.9 dB。
- 现在 DSP（STFT/iSTFT，单线程）占了全链路约 2/3 的时间，是下一个优化点。

## 2026-12-06 DSP 并行化完成

策略：**并行做每帧独立的 FFT / 幅度 / 掩码，重叠相加保持串行且按帧序**，
因此浮点累加顺序与单线程版本完全一致 —— 实测输出逐位相同（SDR 137.63190928916666 / 138.74106215312545 一字不差）。

真机（SM-S9280，21.8s 音频）结果：

| DSP 线程 | 总耗时 | 实时倍率 | 输出 SDR |
|---|---|---|---|
| 1 | 2096 ms | 10.4× | 130.62 / 134.92 dB |
| 2 | 1223 ms | 17.8× | 同上 |
| **4** | **1045 ms** | **20.8×** | 同上 |
| 8 | 1102 ms | 19.8× | 同上 |

- 默认线程数定为 `min(4, cores)`（8 线程反而慢，多余线程落到小核）。
- 分段计时（4 线程）：stft=46 mag=233 model=628 mask=11 istft=99 ola=28 (ms)
- Google App 端：10.9s 音频冷启 1.9s，热态 1.3s（8.2×）。
- 新瓶颈：**模型占 ~60%**，下一步要么打通 GPU，要么压缩模型。

## 2026-12-06 GPU 结论：这个模型在 Adreno 上是死路（有数据支撑）

| 尝试 | 结果 |
|---|---|
| LiteRT 2.4.1 `CompiledModel` + `litert-gpu`（ML Drift） | `Failed to compile model`；日志显示只接管 42/190 节点（f16）、42/94（f32），"Initializing OpenCL-based API from graph" 后失败 |
| 补 `<uses-native-library libOpenCL.so>` | 加速器能被识别了（`[GPU, CPU]`），但编译仍失败 |
| 改用 f32 模型（去掉 96 个 DEQUANTIZE） | 仍然失败 |
| 换回旧版 TFLite 2.16.1 GPU delegate（支持部分接管） | 能跑，但 **712ms vs CPU 330ms（慢一倍）**，且 **SDR 1.8 dB（结果错误）** |
| 同上 + `setPrecisionLossAllowed(false)`（FP32） | 738ms，SDR 仍 1.8 dB |

结论：转置卷积 + 空洞卷积 + 大空间尺寸的图不适合这两条 GPU 路径（只接管 ~22% 节点，
剩下的在 CPU 上跑还要来回拷贝）。**GPU 放弃，走 CPU。**

运行时最终选 TFLite 2.16.1（CPU 性能与 LiteRT 2.4.1 相当：313~330ms/段），
保留 GPU delegate 代码路径但默认关闭（`useGpu=false`）。

## 2026-12-06 DSP 进一步调优（含 A/B）

- 试过把幅度谱计算融合进 STFT 一趟（`fuseMagnitude` 开关）：
  A/B 结果在噪声范围内（544~773ms 波动），**没有明显收益**，默认关闭。
- 实测噪声很大（同一份代码两次跑 `mag` 阶段 233ms vs 563ms，AP 温度 43°C），
  说明手机在热降频，**微调参数已经没有意义**，前面的大头优化（2 倍）才是有效收益。

## 2026-12-06 工程化：多后端分离库 `stems`

模块化重构（原 `core`/`litert` 已改名并拆出新模块）：

```
android-spleeter/
├── dsp/        纯 JVM：StereoAudio / STFT / 掩码 / SpleeterEngine / WAV
├── api/        纯 JVM：Stem / StemSeparator / Capabilities / EngineRegistry / BgmExtractor
├── spleeter/   Android：TFLite 绑定 + SpleeterSeparator（CPU）
├── karaoke/    纯 JVM：Mid-Side 零模型后端
└── app/        Demo：单选后端 → 分离 → 播放 BGM
```

设计要点：
- SPI 定在**波形进 / 分轨出**，因为 Spleeter 吃幅度谱而 Demucs/MDX 吃波形（内部自带 STFT）。
- `SeparatorFactory` 暴露静态 `Capabilities`，选型不用加载模型。
- `BgmExtractor` 把任意后端归一成「人声 + BGM」，多轨后端（drums/bass/other）自动求和。

实测（真机）：
- `spleeter-2stems`：10.9s 音频 2.1s（5.2×），SDR 130.6/134.9 dB
- `center-cancel`：10.9s 音频 0.4s（26×，含解码与写盘）
- 回归测试全绿（JVM 137 dB，真机 SDR 不变）

文档：`android-spleeter/LIBRARY.md`（含 Demucs 接入步骤与参考实现链接）
界面截图：`docs/library-ui.png`

## 2026-12-06 流式化（第 2 项）

- 新增 `PcmSource` / `StemSink` 抽象 + `separateStreaming()`：按段处理，只保留 3072 样本的
  carry，峰值内存与歌曲长度无关（约 60MB，原来 4 分钟歌约 250MB）。
- 新增 `WavFilePcmSource`（随机读）、`WavStemSink`（逐帧写）、`WavFileWriter`、
  `ResamplingPcmSource`（流式线性重采样）。
- App 改为：MediaCodec 直接边解码边写临时 WAV → 流式分离 → 写两个 WAV → 播放。
- 正确性：JVM 对拍 `streaming vs in-memory maxDiff=0.0`（逐位相同）；
  WAV 往返 16bit 误差 5.5e-5；真机 10.9s 音频 1.8s（5.9×）。

## 2026-12-06 Demucs v4 真正接入（第 3 项，提前做了）

**已删除**：`karaoke` 模块（Mid/Side 零模型后端）——那只是验证多后端抽象的占位实现，
容易和 Demucs 混淆，已从工程里移除。

**Demucs v4 (htdemucs) 管线**：
1. `demucs==4.1.0` + torch 2.15(cpu) 拉官方权重（955717e8…th，80.2MB，42M 参数）
2. `demucs-onnx` 导出 → `out/demucs/htdemucs.onnx`（316MB，24765 节点，opset 17）
   - 与 PyTorch 对拍 max abs diff **4e-6**，ONNX 推理 **6.7e-4**（确认是同一个模型）
3. 新增 `:demucs` 模块：ONNX Runtime 1.32 + `DemucsSeparator`
   复刻 `demucs.apply.apply_model`：全局归一化 → 7.8s 分块（25% overlap）→ 三角权重
   重叠相加 → 按权重和归一化 → 反归一化
4. 真机（SM-S9280）：模型加载 7.3–7.9s，单块 7.8s 音频 **5.6s（1.39× 实时，4 线程）**，
   输出 RMS 与桌面 Python 完全一致（0.1443/0.0940/0.1134/0.1251）

**量化对比**（同一 7.8s 块）：
| 版本 | 体积 | 耗时 | 相对 fp32 |
|---|---|---|---|
| fp32 | 316 MB | 1.72s (x86) | 基准 |
| fp16 | 167 MB | — | 未测（CPU 无收益） |
| int8 动态 | 197 MB | 2.02s | **SDR 5–11 dB，不可用** |

**性能结论**：Demucs 在手机上约 1.4× 实时 → 4 分钟歌约 2.9 分钟；
Spleeter 是 20× → 约 12 秒。差 240 倍，这是模型结构决定的（25k 节点 vs 191 节点）。

## 2026-12-06 解码回归修复 + 人声输出

**修了两个我引入的解码 bug**（表现为"一直卡在解码中"）：
1. 输入缓冲打包条件写反（MP3 解码器缓冲只有 4KB，条件永远不成立）→ 每次塞 0 字节 buffer → 死循环。
   改为"先保证读至少一帧，再按剩余空间继续填"。
2. 批量写入前没预留空间 → `ArrayIndexOutOfBoundsException: length=65536; index=65536`。
   改为转换前按最坏情况（单声道上混成双声道）先 flush。

修完实测：10.9s 样本 `extract ok, 1.9~2.1s`，恢复到出问题前的水平。

**人声输出**：`Bgm.extract(..., vocalsOutputPath = "...")`（默认 null = 只要 BGM）。
底层 `BgmRoutingSink` 本来就把人声单独路由出去了，之前丢进了 DiscardSink，现在可落盘。
App 里加了「同时导出人声」勾选框 + 「播放人声」按钮，两个文件都导出到 `Music/Spleeter/`。
（后来改成只写应用私有目录，见文末「Demo 界面改版」。）

**ffmpeg 状态**：仍然关闭（`AudioDecoder.USE_FFMPEG = false`）。
调用返回 code=1，错误文本未取到；RxFFmpeg 4.3.0 的 so 已在包内（16.3MB）。

## 2026-12-06 GPU 加速（LiteRT / ML Drift）

**结论：Spleeter 的 TFLite GPU 加速打通了，模型段 4.9×，整条流水线 1.6×。**

### 之前为什么失败

不是 delegate 不行，是**模型导出方式**不行：

```
E tflite : Following operations are not supported by GPU delegate:
E tflite : TRANSPOSE_CONV: Max version supported: 3. Requested version 4.
I tflite : Replacing 42 out of 94 node(s) ..., yielding 2 partitions
E litert : Failed to create compiled model: Failed to compile model
```

TF 的 TFLite 转换器把 Keras `Conv2DTranspose` 的 bias 折成了**第 4 个输入**
（`TRANSPOSE_CONV` v4），GPU delegate 只实现到 v3。于是 94 个节点里只有 42 个能
下沉，且剩下的图被切成两个 partition，编译直接失败。

修法（`export/export_tflite_gpu.py`）：把 deconv 的 bias 改成**显式 rank-4 加法**
（`y + reshape(b, [1,1,1,C])`），常量折叠后是个 4 维常量，`FuseTransposeConvBias`
认不出来，就不会再融合回去。导出后 `TRANSPOSE_CONV` 变成 v1，全部 94 个节点都能下沉。

数值等价性：新旧 f32 模型对同一段输入的输出 **SDR 141/144 dB**（纯 fp32 重结合误差）。

### 运行时也要换

`org.tensorflow:tensorflow-lite` 的 GPU delegate 是老 GL delegate，而且会算错
（SDR 1.8 dB）。ML Drift 只随 `com.google.ai.edge.litert:litert-gpu` 发布，
所以 Spleeter 后端整体迁到 **LiteRT 2.4.1**（`CompiledModel` + `TensorBuffer`）。

### 实测（SM-S9280，**release** 构建，11.9 s 段）

| 配置 | 建模 | 每段模型耗时 | 与 f16 参考的 SDR |
|---|---|---|---|
| CPU × 4 线程 | 487 ms | **314 ms** | 137.9 / 141.2 dB |
| GPU Precision.FP32 | 834 ms | **64 ms** | 126.6 / 132.8 dB |
| GPU Precision.FP16_WITH_FP32_ACCUM | 834 ms | 42 ms | 64.7 / 65.4 dB |
| GPU Precision.FP16 | 834 ms | 34 ms | 49.6 / 54.6 dB |
| 老 GL delegate（f16 或 f32 都一样） | — | 770 ms | **1.8 / 9.6 dB** |

选 FP32：比 FP16 慢 30 ms/段，但和 CPU 结果一致到 130 dB（FP16 只有 50 dB，
是能听出来的差别）。

整首 3.5 分钟歌（end-to-end，含解码/写盘）：

| | 总耗时 | 实时倍率 | 模型段 | STFT | iSTFT | 解码 |
|---|---|---|---|---|---|---|
| CPU | 14.8 s | 14.8× | 8.0 s | 0.58 s | 1.17 s | 3.1 s |
| GPU | 9.2 s | 23.6× | 2.4 s | 0.44 s | 0.99 s | 2.5 s |

两种配置输出逐样本对比峰值差 3e-5（−90 dBFS），听感一致。

### 踩到的坑：**debug 构建的 DSP 慢 10 倍**

调试时发现 STFT 阶段 6.6 s/整曲，而 4096 点实数 FFT 单次只要 45 µs（1024 次/段
只需 46 ms）。逐个变量拆开测下来：`sqrt()` 1M 次在 debug 构建里要 240 ms，
在桌面 JVM 只要 0.77 ms —— **ART 在 debuggable 构建里不内联 `Math.sqrt`**。

到 release 构建里同一段 STFT 是 28 ms/段。所以：
- 之前所有 DSP 相关的性能结论都偏悲观，而且是**测量方法**的问题；
- 现在 app 模块的 release 变体用 debug 签名（`tools/run-bench.sh --release`），
  便于装到真机上跑基准；`testBuildType` 由 `-PbenchRelease` 切换。

## 2026-12-06 Demucs 迁 TFLite：能转，但更慢，不值得

**结论：htdemucs 成功转成了 TFLite，但在手机上比 ONNX Runtime 慢 1.6×，GPU
delegate 也编译不了。所以 Demucs 后端保持 ONNX Runtime 不变。**

### 转换路线：ONNX 走不通，走 PyTorch

`onnx2tf` 处理 24,765 节点的 ONNX 需要约 30 GB 内存，**15 GB 机器上被 OOM
killer 杀掉**（两次，即使先停掉 gradle daemon 腾出 14 GB）。

改走 `litert-torch`（`ai-edge-torch` 2025 年改名）：
`PyTorch → torch.export → StableHLO → LiteRT`。关键是要先套
`demucs_onnx.export.patch_htdemucs_for_onnx`（它把 `torch.stft` 换成 conv1d 的
sin/cos 核、把 MHA 换成 primitive 实现），再加两个补丁：

1. `torch.equal` — patched MHA 用 `torch.equal(query, key)` 判断 q/k/v 是否共用
   投影，`torch.export` 没法求值（data-dependent op）。demucs 永远是 self-attention，
   所以导出期间直接把 `torch.equal` 改成 `a is b`。
2. 6 维 pad — `_mask` 为了表示复数会产出 `(B,S,C,2,F,T)`，TFLite 的 pad 最多 5 维。
   把前面的 (B,S,C) 折成 batch，pad 完再 reshape 回来，数值完全等价。

产物：`out/demucs/htdemucs.tflite`，**2,542 个节点**（ONNX 是 24,765），
315.8 MB，转换耗时 129 s。算子全在内置集里：`CONV_2D`(94)、`TRANSPOSE_CONV` v3、
`DEPTHWISE_CONV_2D`、`FULLY_CONNECTED` v5、`BATCH_MATMUL`、`GELU`、`SOFTMAX`、
`LAYER_NORM`(以 MEAN/RSQRT/MUL 展开)、`STABLEHLO_PAD`、`BROADCAST_TO`。

精度：和已验证的 ONNX 模型逐样本对比，四轨 SDR **80.3 / 66.3 / 109.7 / 72.3 dB**
（低能量的 bass 轨 SDR 天然偏低，实际误差量级 < 1e-4）。

### 真机实测（SM-S9280，release 构建，7.8 s 块）

| 运行时 | 建模 | 每块耗时 | 结论 |
|---|---|---|---|
| ONNX Runtime (CPU, 4 线程) | 7.3 s | **5.6 s** | 现在的默认实现 |
| TFLite/LiteRT (CPU, 4 线程) | 0.80 s | **8.96 s** | 慢 1.6× |
| TFLite/LiteRT (GPU, ML Drift) | — | — | `Failed to compile model` |

TFLite CPU 慢的原因很明确：htdemucs 是 transformer/卷积混合体，ORT 的 MLAS
在 MatMul 上比 TFLite 的 CPU 内核实打实更强；而 GPU delegate 又编译不了
（`STABLEHLO_PAD` 和 transformer 那套算子不在 ML Drift 支持范围内）。

所以「迁 TFLite」对 Demucs 是纯亏损：更慢、没有 GPU、体积一样（315.8 MB vs
316.4 MB）、还要多背一个 9 MB 的运行时。Spleeter 那种纯卷积图才是 TFLite GPU
的主场（4.9×）。

### 顺带记一下：ai-edge-torch 的依赖代价

`litert-torch` 要求 `torch<2.15`，默认会拉 CUDA 版（1.1 GB 下载）。用
`--index-url https://download.pytorch.org/whl/cpu` 装 CPU 轮子只要 196 MB。
另外它会升级 numpy 到 2.4，把同环境里的 `onnx2tf`/TF 弄坏——转换环境最好单独建。

## 2026-12-06 Demo 界面改版 + 两处交互修正

界面换成 Material 3（`material:1.12.0` + `Theme.Zhiyin`，日/夜间自动），不再用代码拼
`LinearLayout`：

- App bar「知音 · BGM 提取」，分离引擎做成卡片（单选 + 说明文字）
- 选项改成 filter chip：同时导出人声 / FFmpeg 解码 / GPU 加速
- 曲库改成 `TextInputLayout` 的露底下拉框，不再是旧 Spinner
- 底部固定操作区：`LinearProgressIndicator` + 状态行 + 「开始分离」/「停止」/「其他文件」「实时麦克风」
- 导出结果单独一张卡片，只在这时才出现播放按钮

两处交互修正（用户要求）：

1. **不再往公共媒体库写文件。** 去掉了 `MediaStore` 导出，伴奏/人声只落在
   `filesDir`，路径与文件名显示在结果卡片上。之前每次分离都会在
   `Music/Spleeter/` 留一份拷贝。
2. **选中曲子不再立刻开始分离。** 下拉选曲 / 挑文件只记录选择并点亮「开始分离」，
   真正跑要按按钮。文件名也从 `bgm-<hash>.wav` 换成 `<曲名>-bgm.wav`。
