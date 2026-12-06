# API reference

**English** | [简体中文](API.zh-CN.md)

Two entry points. Everything else — models, DSP, backends — is internal.

```kotlin
implementation("com.qq12cvhj:zhiyin:0.1.0")
```

No initialisation call: the library gets the application context from a
`ContentProvider` declared in its manifest.

---

## 1. Offline: file in, stems out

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

| parameter | meaning |
|---|---|
| `inputPath` | any file Android can decode (mp3 / aac / flac / wav / m4a …) |
| `outputPath` | backing track, written as 16-bit WAV, 44.1 kHz stereo |
| `backend` | `SPLEETER` (2 stems, bundled model) or `DEMUCS` (4 stems, external model) |
| `decoder` | `MEDIA_CODEC` (platform) or `FFMPEG` (RxFFmpeg, no fallback on failure) |
| `vocalsOutputPath` | optional: also write the isolated vocal here |
| `accelerator` | `AUTO` / `CPU` / `GPU` (see §3) |
| `listener` | optional progress callback (see §4) |

```kotlin
val ok = Zhiyin.extract("/sdcard/Music/song.mp3", "/sdcard/Music/song-bgm.wav")

val ok2 = Zhiyin.extract(
    inputPath = "/sdcard/Music/song.mp3",
    outputPath = "/sdcard/Music/song-bgm.wav",
    vocalsOutputPath = "/sdcard/Music/song-vocals.wav",
)
```

Internally: `decode → resample to 44.1 kHz → streamed STFT / U-Net / masks / iSTFT → WAV`.
Peak memory is independent of the track length (about 60 MB).

---

## 2. Streaming: PCM in, PCM out

```kotlin
object Zhiyin {
    fun stream(accelerator: Accelerator = Accelerator.AUTO): ZhiyinStream
}

class ZhiyinStream : Closeable {
    val sampleRate: Int   // 44100
    val channels: Int     // 2
    val latencyMs: Int    // ~11 900, one 512-frame window
    val accelerator: String   // "gpu" or "cpu", what AUTO actually picked

    /** Feed [frames] stereo frames (frames * 2 floats). Returns the BGM that
     *  became final, or null when nothing is ready yet. */
    fun write(pcm: FloatArray, frames: Int): FloatArray?

    /** End of input: emits the tail (zero padded). */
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

### Why float32 / interleaved / 44.1 kHz

| choice | reason |
|---|---|
| **float32** | matches the internal precision, no conversion; `AudioRecord` supports `ENCODING_PCM_FLOAT` |
| **interleaved** | same layout as `AudioRecord` / `AudioTrack` / `MediaCodec`, so buffers can be passed through |
| **44.1 kHz** | the models were trained at 44.1 kHz; the stream does no resampling (resample 48 kHz input yourself, or use the offline API) |
| **null chunks** | the first ~11.9 s cannot produce output; callers simply write when non-null |

### Latency and guarantees

- **Latency = one 512-frame window ≈ 11.9 s.** The model needs the whole segment
  as future context; that is a property of the network, not of this code.
- Measured throughput: 30 s of audio consumed in 2.77 s (≈ 10.8× realtime).
- **The streaming output is bit-identical to the offline output** (same segment
  order, same window, same overlap-add); the JVM test asserts `maxDiff = 0.0`.
- `accelerator` works exactly as in §3. It does **not** change `latencyMs`: that
  latency is the model's receptive field (one 11.9 s window), not compute time.
  GPU only lowers the CPU cost of each segment (64 ms versus 314 ms) and with it
  battery drain and heat during a long live session; both are far faster than
  realtime, so audio never starves.

---

## 3. Accelerators

```kotlin
enum class Accelerator { AUTO, CPU, GPU }
```

`Zhiyin.extract(..., accelerator = Accelerator.AUTO)` and
`Zhiyin.stream(accelerator = ...)`. Only the Spleeter backend honours it; Demucs
runs on ONNX Runtime and is unaffected.

- `AUTO` (default) — try the GPU delegate, fall back to CPU when the device has
  no working one. On a Galaxy S24 Ultra the model segment drops from 314 ms to
  64 ms.
- `CPU` — 4 threads, lowest power, no GPU warm-up (0.49 s versus 0.83 s).
- `GPU` — forces the GPU and throws instead of silently falling back, so a
  benchmark cannot accidentally measure the CPU path.

GPU precision is fixed at FP32. FP16 is 30 ms per segment faster but only agrees
with the CPU output to 50 dB instead of 130 dB, which is audible.

---

## 4. Decoders

```kotlin
enum class Decoder { MEDIA_CODEC, FFMPEG }
```

- `MEDIA_CODEC` — platform decoder, handles everything Android can play.
- `FFMPEG` — RxFFmpeg build. On a 3.5-minute MP3 it decodes in 728 ms versus
  2 552 ms for MediaCodec, and it resamples with swresample.
  **There is no fallback**: if FFmpeg fails, `extract` throws and nothing is written.

---

## 5. Progress

```kotlin
enum class Stage { DECODING, LOADING, SEPARATING, DONE }

fun interface ProgressListener {
    fun onProgress(stage: Stage, fraction: Float)   // fraction in 0..1 for the stage
}
```

- `DECODING` — no percentage (codec dependent), show an indeterminate bar
- `LOADING` — loading the model (this is where Demucs spends its first ~8 s)
- `SEPARATING` — fraction is the number of processed segments / total segments
- `DONE`

Measured accuracy on a 3-minute track (Galaxy S24 Ultra):

| item | value |
|---|---|
| total | 13.3 s |
| decode | 2.0 s (15 %) |
| separate | 9.9 s (75 %) |
| segments | 16 (≈ 620 ms each) |
| **max deviation between reported progress and wall clock** | **6.3 %** |

The deviation comes from the per-segment time varying (0–687 ms, scheduling and
thermal throttling). Progress moves in steps of one segment, so short files may
only show one or two steps.

---

## 6. Backends and model placement

```kotlin
enum class Backend { SPLEETER, DEMUCS }

Zhiyin.isBackendAvailable(Backend.DEMUCS)   // true when the ONNX file is present
```

| backend | model | stems | placement |
|---|---|---|---|
| `SPLEETER` | 39 MB, `spleeter_2stems_f16.tflite` | vocals, accompaniment | bundled in the library assets |
| `DEMUCS` | 316 MB, `htdemucs.onnx` | drums, bass, other, vocals | `<app filesDir>/htdemucs.onnx` |

The backing track is always "everything except the vocal": for Demucs the three
non-vocal stems are summed, which is what `StemRouter` does for every backend.

---

## 7. Internal layout (not public)

```
:zhiyin    the only library module
  com.qq12cvhj.zhiyin            facade: Zhiyin / ZhiyinStream / Backend / Decoder / Stage
  com.qq12cvhj.zhiyin.audio      data and IO: StereoAudio / PcmSource / StemSink / WAV / resampling
  com.qq12cvhj.zhiyin.spi        contracts: StemSeparator / SeparationModel / Stem / StemRouter
  com.qq12cvhj.zhiyin.spleeter   implementation: SpleeterEngine / SpleeterParams / LiteRtModel
  com.qq12cvhj.zhiyin.demucs     implementation: DemucsSeparator
  com.qq12cvhj.zhiyin.internal   platform glue: AudioDecoder, ZhiyinInitializer

:app       demo: track picker, backend switch, realtime microphone page
```
