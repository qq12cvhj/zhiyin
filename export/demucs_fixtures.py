"""Golden chunk for the TFLite Demucs port.

Writes `out/golden/demucs/in.f32` (1, 2, 343980) and `ref.f32` (1, 4, 2, 343980)
produced by the already-validated ONNX model, so the phone can compare its own
TFLite output against it.
"""
import os

import numpy as np
import onnxruntime as ort

N = 343980
OUT = "out/golden/demucs"


def main():
    os.makedirs(OUT, exist_ok=True)
    rng = np.random.default_rng(0)
    t = np.arange(N, dtype=np.float32) / 44100.0
    # a few partials plus noise: broadband enough to exercise every layer
    left = (0.3 * np.sin(2 * np.pi * 220 * t) + 0.2 * np.sin(2 * np.pi * 331 * t)
            + 0.1 * rng.standard_normal(N).astype(np.float32))
    right = (0.3 * np.sin(2 * np.pi * 277 * t) + 0.2 * np.sin(2 * np.pi * 415 * t)
             + 0.1 * rng.standard_normal(N).astype(np.float32))
    x = np.stack([left, right])[None].astype(np.float32)

    sess = ort.InferenceSession("out/demucs/htdemucs.onnx", providers=["CPUExecutionProvider"])
    y = sess.run(["stems"], {"mix": x})[0]
    print("onnx out", y.shape, "rms", [f"{np.sqrt((y[0, i] ** 2).mean()):.4f}" for i in range(4)])

    x.astype("<f4").tofile(f"{OUT}/in.f32")
    y.astype("<f4").tofile(f"{OUT}/ref.f32")
    for f in ("in.f32", "ref.f32"):
        print(f, os.path.getsize(f"{OUT}/{f}") / 1e6, "MB")


if __name__ == "__main__":
    main()
