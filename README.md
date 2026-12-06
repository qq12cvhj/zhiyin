# zhiyin

**English** | [简体中文](README.zh-CN.md)

On-device music source separation for Android. **知音** (zhī yīn) is the classical
Chinese word for *one who understands the sound* — the friend who truly hears
what is being played.

Given a song, it splits it into a backing track and a lead vocal, or into the
four Demucs stems. Everything runs on the phone: no network, no server.

> Status: experimental. Validated on a Galaxy S24 Ultra (SM-S9280, Android 16).
> API may still change.

## What it does

| | |
|---|---|
| **Offline** | `Zhiyin.extract(input, output)` — decode a file, write the backing track as 16-bit WAV |
| **Vocals** | pass `vocalsOutputPath` to get the isolated vocal as well |
| **Streaming** | `Zhiyin.stream()` — feed live PCM (microphone), receive BGM PCM chunks |
| **Backends** | Spleeter 2-stems (bundled, ~24× realtime on GPU) and Demucs v4 / htdemucs (4 stems, ~1.4× realtime) |
| **Accelerators** | `AUTO` (GPU if the device supports it), `CPU`, `GPU` |
| **Decoders** | MediaCodec (default) or FFmpeg (about 3.5× faster on MP3) |

## Measured on Galaxy S24 Ultra

| Workload | Spleeter (CPU) | Spleeter (GPU) | Demucs v4 |
|---|---|---|---|
| Model size | 39 MB (in APK) | same model | 316 MB (downloaded) |
| 11.9 s segment | 314 ms | **64 ms** | 5.6 s |
| 3.5 min song, total | 14.8 s | **9.2 s** | ~3 min |
| Model load | 0.49 s | 0.83 s | 7.3 s |
| Stems | vocals, accompaniment | vocals, accompaniment | drums, bass, other, vocals |
| Correctness | SDR 137.9 dB vs reference | 130 dB agreement with CPU | RMS identical to desktop ONNX run |

Demucs is *not* on TFLite: it converts (see `export/README.md`) but runs 1.6× slower
than ONNX Runtime and the GPU delegate refuses to compile it, so the transformer
stays on ONNX Runtime.

The GPU path uses LiteRT's ML Drift accelerator with `Precision.FP32`: it is 30 ms
per segment slower than FP16 but agrees with the CPU output to 130 dB, where FP16
drops to 50 dB (audible). Output files from the CPU and GPU paths differ by at most
3e-5 (−90 dBFS).

Benchmarks are measured with a **release** build. A debuggable build is about 10×
slower in the DSP stage — ART does not inline `Math.sqrt` when it may not optimise —
so numbers from `assembleDebug` are meaningless.

## Quick start

```kotlin
// build.gradle.kts
implementation("com.qq12cvhj:zhiyin:0.1.0")
```

```kotlin
// backing track only
Zhiyin.extract("/sdcard/Music/song.mp3", "/sdcard/Music/song-bgm.wav")

// backing track + vocal
Zhiyin.extract(
    inputPath = "/sdcard/Music/song.mp3",
    outputPath = "/sdcard/Music/song-bgm.wav",
    vocalsOutputPath = "/sdcard/Music/song-vocals.wav",
    listener = object : ProgressListener {
        override fun onProgress(stage: Stage, fraction: Float) = updateUi(stage, fraction)
    },
)
```

```kotlin
// live microphone
Zhiyin.stream().use { stream ->
    while (recording) {
        val n = audioRecord.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING) / 2
        stream.write(buf, n)?.let { bgm -> audioTrack.write(bgm, 0, bgm.size, AudioTrack.WRITE_BLOCKING) }
    }
    stream.finish()?.let { audioTrack.write(it, 0, it.size, AudioTrack.WRITE_BLOCKING) }
}
```

No initialisation call is needed: the library obtains the application context
through a `ContentProvider`.

## Modules

```
zhiyin/     the library (Android)
  com.qq12cvhj.zhiyin            facade: Zhiyin / ZhiyinStream / Backend / Decoder / Stage
  com.qq12cvhj.zhiyin.audio      data and IO: StereoAudio / PcmSource / StemSink / WAV / resampling
  com.qq12cvhj.zhiyin.spi        contracts: StemSeparator / SeparationModel / Stem / StemRouter
  com.qq12cvhj.zhiyin.spleeter   implementation: SpleeterEngine / LiteRtModel / SpleeterSeparator
  com.qq12cvhj.zhiyin.demucs     implementation: DemucsSeparator
  com.qq12cvhj.zhiyin.internal   platform glue: AudioDecoder / ZhiyinInitializer

app/        demo: track picker, backend switch, realtime microphone page
```

## Build

```bash
# needs JDK 17 and Android SDK 34
./gradlew :app:assembleDebug          # APK
./gradlew :zhiyin:testDebugUnitTest   # golden tests, no device needed
```

The unit tests compare the Kotlin DSP against tensors produced by
`export/dump_golden.py`, which in turn was validated against the official
Spleeter TensorFlow graph (SDR ≈ 100 dB for the converted model, 137 dB end to end).

## Models and Git LFS

Both model files are tracked with Git LFS:

| file | size |
|---|---|
| `zhiyin/src/main/assets/spleeter_2stems_f16.tflite` | 38 MB |
| `models/htdemucs.onnx` | 302 MB |

```bash
git lfs install
git clone https://github.com/qq12cvhj/zhiyin.git
```

The Spleeter model ships inside the APK. The Demucs model is not: copy it to the
app's private storage before using `Backend.DEMUCS`:

```bash
adb push models/htdemucs.onnx /data/local/tmp/
adb shell run-as com.qq12cvhj.demo mkdir -p /data/user/0/com.qq12cvhj.demo/files
adb shell run-as com.qq12cvhj.demo cp /data/local/tmp/htdemucs.onnx \
    /data/user/0/com.qq12cvhj.demo/files/htdemucs.onnx
```

`./install.sh` automates the install plus this step.

## Documentation

- [docs/API.md](docs/API.md) — public API reference
- [docs/DESIGN.md](docs/DESIGN.md) — architecture, backends, benchmarks, how to add a backend
- [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) — models, runtimes and their licences

## Known limitations

- Streaming latency is one model window (~11.9 s). This is a property of the
  network (its receptive field spans the whole 512-frame segment), not of the code.
- GPU/NPU acceleration is not wired up: the ML Drift path fails to compile this
  graph on Adreno, and the legacy GPU delegate produces wrong output for it.
- Demucs needs 316 MB of storage and runs at roughly real time on a flagship CPU.

## Licence

This repository is [MIT](LICENSE).

It stands on other people's work: Spleeter (Deezer) and Demucs (Meta) are MIT,
TensorFlow Lite and Kotlin are Apache-2.0, JTransforms is BSD-2-Clause, and the
FFmpeg build bundled inside RxFFmpeg is a **GPL** combination (x264 + fdk-aac).

That last one matters if you hand a built APK to someone: the FFmpeg `.so` is
packaged unconditionally, so the APK carries GPL obligations. Read
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) before publishing a build.
