"""Export htdemucs to TFLite through ai-edge-torch (PyTorch -> StableHLO -> LiteRT).

Why not ONNX -> TFLite: `onnx2tf` needs ~30 GB of RAM for the 24,765 node ONNX
graph and gets OOM-killed on this 15 GB machine. The PyTorch graph is both
smaller (42 M params, 80 MB) and already free of complex tensors once
`demucs_onnx.export.patch_htdemucs_for_onnx` has replaced `torch.stft` with the
conv1d sin/cos kernels.

    python export/export_demucs_tflite.py --out out/demucs/htdemucs.tflite
"""
import argparse
import math
import time
import types

import numpy as np
import torch

try:                                   # ai-edge-torch was renamed in 2025
    import litert_torch as converter
except ImportError:                    # pragma: no cover
    import ai_edge_torch as converter

from demucs.pretrained import get_model
from demucs_onnx.export import patch_htdemucs_for_onnx
import torch.nn.functional as F

# htdemucs' segment is 7.8 s at 44.1 kHz; the ONNX/ORT path uses the same value.
N_SAMPLES = 343980


def avoid_6d_pad(model):
    """TFLite pads are 5-D at most, demucs pads a (B,S,C,2,F,T) tensor.

    `_mask` produces a 6-D real tensor to stand in for complex numbers; folding
    the leading (B,S,C) dims into the batch lets the iSTFT pad in 4-D and
    reshape back afterwards. Numerically identical.
    """

    def _ispec_real(self_, z, length=0, scale=0):
        hop = self_.hop_length // (4 ** scale)
        lead = z.shape[:-3]
        z4 = z.reshape(-1, *z.shape[-3:])            # (B*S*C, 2, F, T)
        z4 = F.pad(z4, (0, 0, 0, 1))                 # restore the Nyquist bin
        z4 = F.pad(z4, (2, 2))                       # symmetric time pad
        pad = hop // 2 * 3
        le = hop * math.ceil(length / hop) + 2 * pad
        x = self_.real_istft(z4, length=le)
        x = x.view(*lead, x.shape[-1])
        return x[..., pad: pad + length]

    model._ispec = types.MethodType(_ispec_real, model)
    return model


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="htdemucs")
    ap.add_argument("--out", default="out/demucs/htdemucs.tflite")
    ap.add_argument("--samples", type=int, default=N_SAMPLES)
    args = ap.parse_args()

    print(f"loading {args.model} ...", flush=True)
    bag = get_model(args.model)
    model = bag.models[0].eval()
    patch_htdemucs_for_onnx(model)
    avoid_6d_pad(model)

    torch.manual_seed(0)
    dummy = torch.randn(1, 2, args.samples, dtype=torch.float32)
    with torch.no_grad():
        ref = model(dummy).clone()
    print(f"pytorch reference: {tuple(ref.shape)}", flush=True)

    t0 = time.time()
    print("torch.export + convert ...", flush=True)
    # `onnx_friendly_mha_forward` decides whether q/k/v share a projection with
    # `torch.equal(query, key)`, which torch.export cannot evaluate (it is a
    # data-dependent op). demucs always self-attends with the same tensor, so
    # identity is the right answer during tracing.
    real_equal = torch.equal
    torch.equal = lambda a, b: a is b
    try:
        edge = converter.convert(model, sample_args=(dummy,))
    finally:
        torch.equal = real_equal
    edge.export(args.out)
    print(f"wrote {args.out} in {time.time() - t0:.0f}s", flush=True)

    # parity check with the exported model
    from ai_edge_litert.interpreter import Interpreter   # type: ignore
    it = Interpreter(model_path=args.out)
    it.allocate_tensors()
    inp = it.get_input_details()[0]
    it.set_tensor(inp["index"], dummy.numpy())
    it.invoke()
    got = it.get_tensor(it.get_output_details()[0]["index"])
    ref_np = ref.numpy()
    print(f"tflite out {got.shape} vs torch {ref_np.shape}")
    if got.size == ref_np.size and got.shape == ref_np.shape:
        d = np.abs(got - ref_np)
        sig = (ref_np ** 2).sum()
        err = (d ** 2).sum()
        print(f"max abs diff {d.max():.3e}, SDR {10 * np.log10(sig / max(err, 1e-30)):.1f} dB")
        print(f"ref rms {np.sqrt((ref_np ** 2).mean()):.6f} got rms {np.sqrt((got ** 2).mean()):.6f}")
    else:
        print("shape mismatch, compare manually")


if __name__ == "__main__":
    main()
