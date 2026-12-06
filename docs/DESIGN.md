# Design notes

**English** | [简体中文](DESIGN.zh-CN.md)

## One sentence

`zhiyin` splits a song into stems **on the phone**, behind a two-function API:
`Zhiyin.extract(file → files)` and `Zhiyin.stream(PCM → PCM)`.

## Package layout

One library module, six packages, dependencies pointing one way:

```
com.qq12cvhj.zhiyin            facade      Zhiyin, ZhiyinStream, Backend, Decoder, Stage
com.qq12cvhj.zhiyin.audio      data + IO   StereoAudio, PcmSource, StemSink, WAV, resampling
com.qq12cvhj.zhiyin.spi        contracts   StemSeparator, SeparationModel, Stem, StemRouter
com.qq12cvhj.zhiyin.spleeter   backend     SpleeterEngine, SpleeterParams, LiteRtModel
com.qq12cvhj.zhiyin.demucs     backend     DemucsSeparator
com.qq12cvhj.zhiyin.internal   glue        AudioDecoder (MediaCodec/FFmpeg), initializer
```

`facade → spi → audio`; backends depend on `spi` + `audio` and are wired by the facade.

Why this split:

- **`audio`** holds things that would work for any audio library: sample buffers,
  PCM sources/sinks, WAV IO. No model knowledge.
- **`spi`** holds what a backend must implement (`StemSeparator`), what a model must
  implement (`SeparationModel`), and the projection from N stems to vocals + backing
  (`StemRouter`).
- **`spleeter` / `demucs`** know their own model format and runtime (TFLite / ONNX)
  and nothing about Android UI or file picking.

## The contract is "waveform in, stems out"

Spleeter consumes a 512×1024×2 magnitude spectrogram, so the STFT has to happen
outside the model. Demucs consumes raw audio and does its own STFT, segmentation
and overlap internally. Keeping the SPI at the waveform level lets both live
behind one interface, and callers never need to know which one ran.

`SeparationModel` is the lower-level contract (spectrogram in, spectrogram out)
that the TFLite and ONNX bindings implement; `SpleeterEngine` drives it.

## Processing model

```
whole file ──► decode ──► [ segment 512 frames ] ──► STFT ──► model ──► mask ──► iSTFT ──► WAV
                              ▲                                                     │
                              └──────────── 3072-sample carry (overlap-add) ◄────────┘
```

Segments are processed in order and consecutive segments overlap by 3072 samples in
the output, which is carried over. That is why:

- peak memory is O(one segment) — about 60 MB regardless of track length;
- `ZhiyinStream` can run forever;
- streaming output is **bit-identical** to offline output (asserted by a JVM test).

## Backends

| backend | runtime | model | stems | speed (S24 Ultra) |
|---|---|---|---|---|
| `SPLEETER` | LiteRT 2.4 (CPU or GPU) | 39 MB, 2-stem U-Net | vocals, accompaniment | ≈ 15× realtime CPU, ≈ 24× GPU |
| `DEMUCS` | ONNX Runtime 1.32 | 316 MB, htdemucs v4 | drums, bass, other, vocals | ≈ 1.4× realtime |

The backing track is defined as "everything except vocals", so a 4-stem backend is
summed down by `StemRouter`; no caller-visible difference between backends.

### Adding another backend

1. Implement `SeparationModel` for your runtime (or call the model directly).
2. Implement `StemSeparator`:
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
3. Add a `Backend` enum value and construct it in `Zhiyin.extract`.

Nothing else changes: `StemRouter` handles vocals/backing projection, the facade
handles decoding, progress and file output.

## Decoding

Two paths, selected with `Decoder`:

| decoder | implementation | notes |
|---|---|---|
| `MEDIA_CODEC` | `MediaExtractor` + `MediaCodec` | works for everything Android plays; per-frame extractor cost dominates on long files |
| `FFMPEG` | RxFFmpeg (JitPack) | one pass, ~3.5× faster decode, resamples with swresample; **no fallback** on failure |

## Benchmarks (Galaxy S24 Ultra, 8-core)

| workload | Spleeter | Demucs |
|---|---|---|
| model load | 0.25 s | 7.3 s |
| 11.9 s segment (model only) | 314 ms CPU / 64 ms GPU | 5.6 s |
| 21.8 s clip, whole pipeline | 1.05 s | — |
| 3.5 min song, whole pipeline | 14.8 s CPU / 9.2 s GPU | ≈ 3 min |
| decode 3.5 min MP3 | 2.5 s (MediaCodec) / 0.73 s (FFmpeg) | same |

Notes:

- The GPU delegate needs the model exported without `TRANSPOSE_CONV` v4 (the
  converter folds the deconv bias into a fourth input, which only the CPU kernel
  understands). `export/export_tflite_gpu.py` keeps the bias as a separate rank-4
  add, which yields v1 and lets all 94 nodes delegate. See `docs/HISTORY.zh-CN.md`.
- Those numbers are from a **release** build. Debug builds are ~10× slower in the
  DSP stage because ART does not inline `Math.sqrt` without optimisation.
- Int8 dynamic-range quantization of htdemucs reduces quality by ~20 dB (5–11 dB
  SDR vs fp32), so it is not shipped.
- htdemucs also converts to TFLite (`export/export_demucs_tflite.py`, 2 542 nodes,
  315.8 MB, 66–110 dB SDR against the ONNX model) but is **1.6× slower** than ONNX
  Runtime on the phone (8.96 s vs 5.6 s per chunk) and the GPU delegate refuses to
  compile it, so Demucs stays on ONNX Runtime. TFLite only pays off for the
  conv-only Spleeter graph.

## Licence note

The code here is MIT. Spleeter and Demucs are MIT as well, but the FFmpeg binary
packaged by RxFFmpeg is GPL (x264 + fdk-aac), so redistributing a built APK is a
licensing decision, not just a technical one. See `THIRD_PARTY_NOTICES.md`.

## Known limitations

- **Streaming latency is ~11.9 s.** The U-Net's receptive field spans the whole
  512-frame segment, so it needs that much future context. Shorter windows reduce
  latency at a measurable quality cost (256 frames ≈ 5.9 s, −20 dB).
- **GPU/NPU unused.** LiteRT `CompiledModel` cannot compile this graph on Adreno
  (`Failed to compile model`, only 42/190 nodes delegated); the legacy GPU delegate
  runs but returns wrong output. CPU is the only working accelerator.
- **Demucs is heavy**: 316 MB model, roughly realtime on a flagship.
