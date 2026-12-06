# Model export

Scripts that turn the official checkpoints into the flatbuffers this library
ships or loads. They are not needed to *use* the library, only to rebuild the
models.

## Spleeter (2 stems) — the bundled 39 MB asset

```bash
pip install "spleeter==2.3.2" tensorflow==2.12.1
# the checkpoints spleeter downloads on first use
python export/export_tflite.py --model-dir models/2stems --stem 2stems --out out
```

`export_tflite.py` produces `spleeter_2stems_f32.tflite` and `_f16.tflite`.
The f16 one is what ships (38 MB), unless you want the GPU delegate, in which
case use the next script instead.

```bash
python export/export_tflite_gpu.py --model-dir models/2stems --stem 2stems --out out
```

`export_tflite_gpu.py` builds the *same* graph but adds the `Conv2DTranspose`
bias as an explicit rank-4 add. Without that, the converter folds the bias into
the op as a fourth input and labels it `TRANSPOSE_CONV` **version 4**, which
only the CPU kernel implements: ML Drift delegates 42 of 94 nodes and then fails
to compile the model at all. With the explicit add the op is v1, all 94 nodes
delegate, and the output is identical to within 141 dB SDR.

`export/op_versions.py` prints the op-code versions of a flatbuffer, which is
the fastest way to check whether a delegate will reject a model.

## Demucs v4 (htdemucs) — experiment, not shipped

```bash
pip install "demucs==4.1.0" demucs-onnx "torch<2.15" litert-torch
python export/export_demucs_tflite.py --out out/htdemucs.tflite
```

Converting the ONNX (316 MB, 24 765 nodes) with `onnx2tf` needs roughly 30 GB of
RAM and gets OOM-killed on a 15 GB machine, so this script goes PyTorch →
`torch.export` → StableHLO → LiteRT instead. Two patches are required on top of
`demucs_onnx.export.patch_htdemucs_for_onnx`:

1. `torch.equal` — the ONNX-friendly `MultiheadAttention` forward decides whether
   q/k/v share a projection with `torch.equal`, which `torch.export` cannot
   evaluate. demucs always self-attends, so identity is the right answer.
2. the inverse STFT pads a 6-D `(B, S, C, 2, F, T)` tensor, but TFLite pads are
   5-D at most; folding the leading dims into the batch keeps the arithmetic
   identical.

The result converts in ~2 minutes, parity against the validated ONNX model is
66–110 dB SDR depending on the stem, and it is **1.6× slower than ONNX Runtime**
on a Galaxy S24 Ultra (8.96 s vs 5.6 s per 7.8 s chunk), with the GPU delegate
refusing to compile it. That is why the library keeps ONNX Runtime for Demucs;
see `docs/HISTORY.zh-CN.md` for the numbers.
