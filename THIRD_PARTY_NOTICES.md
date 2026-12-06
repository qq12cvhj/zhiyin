# Third-party notices

`zhiyin` is a wrapper around other people's models and runtimes. This file
records what is used, under which licence, and what that implies if you
redistribute a built APK.

## Models and reference implementations

| Component | Used for | Licence | Notes |
|---|---|---|---|
| [Deezer Spleeter](https://github.com/deezer/spleeter) | the 2-stem U-Net, its DSP pipeline and the exported weights | **MIT** | `zhiyin/src/main/assets/spleeter_2stems_f16.tflite` is a conversion of the official v1.4.0 checkpoint, redistributed under the same MIT terms. Source and licence text: https://github.com/deezer/spleeter |
| [Demucs v4 / htdemucs](https://github.com/facebookresearch/demucs) | the 4-stem hybrid transformer and its weights | **MIT** | `models/htdemucs.onnx` is an ONNX conversion of the official weights (Copyright Meta Platforms, Inc. and affiliates). |

Attribution requirement for both: keep this notice, and do not claim the models
as your own work. The conversions (PyTorch → TFLite / ONNX) are ours; the
networks and weights are not.

## Runtimes and libraries

| Component | Version | Licence |
|---|---|---|
| [LiteRT](https://github.com/google-ai-edge/LiteRT) | 2.4.1 (runtime + GPU accelerator) | Apache-2.0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | 1.32.0 | MIT |
| [JTransforms](https://github.com/wendykierp/JTransforms) | 3.1 | BSD-2-Clause |
| [RxFFmpeg](https://github.com/microshow/RxFFmpeg) | 4.3.0 | Apache-2.0 **wrapper**, see below |
| AndroidX Test / JUnit | — | Apache-2.0 |
| Kotlin standard library | 2.4.21 | Apache-2.0 |

## The FFmpeg caveat (please read before publishing an APK)

`RxFFmpeg` is only an Apache-2.0 **wrapper**. Its `librxffmpeg-core.so` is a
build of **FFmpeg 4.0 configured with x264, mp3lame, fdk-aac, opencore-amr and
openssl**. That combination is not LGPL:

- **x264** is GPL-2.0-or-later,
- **fdk-aac** is under a proprietary Fraunhofer licence that is not compatible
  with GPL or with permissive redistribution,
- consequently the bundled `.so` is effectively **GPL-covered (or worse, not
  freely redistributable)**.

What this means in practice:

1. **This repository is MIT.** Nothing under version control here includes the
   FFmpeg binary; Gradle fetches it at build time.
2. **An APK you build with `Decoder.FFMPEG` contains that GPL binary.** If you
   hand it to other people you are redistributing GPL code, and GPL requires you
   to offer the corresponding source of the combined work — which conflicts with
   shipping it as a closed or MIT-only app.
3. **Nothing changes if you never call `Decoder.FFMPEG`?** The `.so` is still
   packaged, because the dependency is unconditional. If you need a clean build,
   remove the `RxFFmpeg` dependency and the `Decoder.FFMPEG` branch, or rebuild
   FFmpeg with an LGPL-only configuration (no `--enable-gpl`, no `--enable-nonfree`,
   no x264, no fdk-aac) and replace `librxffmpeg-core.so`.

For a personal learning project that is fine as long as you do not publish the
APK. If you want a distributable build, do (3).
