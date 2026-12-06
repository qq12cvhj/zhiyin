"""Export official Spleeter checkpoints to TFLite.

Builds the exact same U-Net graph that spleeter trains (same layer creation
order => same auto-generated variable names), restores the official v1.4.0
checkpoint into it, then freezes it into a TFLite flatbuffer.

Input  : mixture magnitude spectrogram, shape (1, T=512, F=1024, C=2)
Output : one masked magnitude spectrogram per instrument, same shape
"""
import argparse
import json
import os

import numpy as np
import tensorflow as tf

from spleeter.model.functions.unet import apply_unet

# Same hyper-parameters as the embedded spleeter configs.
CONFIGS = {
    "2stems": dict(
        instruments=["vocals", "accompaniment"],
        params={},  # -> LeakyReLU(0.2) both sides, per spleeter defaults
    ),
    "4stems": dict(
        instruments=["vocals", "drums", "bass", "other"],
        params={"conv_activation": "ELU", "deconv_activation": "ELU"},
    ),
    "5stems": dict(
        instruments=["vocals", "piano", "drums", "bass", "other"],
        params={"conv_activation": "ELU", "deconv_activation": "ELU"},
        softmax=True,  # softmax_unet: 5 logit heads + softmax over instruments
    ),
}


def build_graph(model_dir, cfg):
    tf.compat.v1.reset_default_graph()
    graph = tf.compat.v1.Graph()
    with graph.as_default():
        x = tf.compat.v1.placeholder(tf.float32, [1, 512, 1024, 2], name="mix_spectrogram")
        outs = {}
        if cfg.get("softmax"):
            logits = []
            for inst in cfg["instruments"]:
                logits.append(
                    apply_unet(
                        x,
                        output_name=f"{inst}_spectrogram",
                        params=cfg["params"],
                        output_mask_logit=True,
                    )
                )
            stack = tf.stack(logits, axis=4)          # (1,512,1024,2,5)
            masks = tf.nn.softmax(stack, axis=4)
            for i, inst in enumerate(cfg["instruments"]):
                outs[f"{inst}_spectrogram"] = tf.identity(
                    masks[..., i] * x, name=f"{inst}_spectrogram"
                )
        else:
            for inst in cfg["instruments"]:
                outs[f"{inst}_spectrogram"] = apply_unet(
                    x, output_name=f"{inst}_spectrogram", params=cfg["params"]
                )
    return graph, x, outs


def restore(graph, model_dir):
    ckpt = tf.train.latest_checkpoint(model_dir)
    assert ckpt, f"no checkpoint in {model_dir}"
    with graph.as_default():
        saver = tf.compat.v1.train.Saver()
        sess = tf.compat.v1.Session(graph=graph)
        saver.restore(sess, ckpt)
    return sess


def convert(sess, inp, outs, out_dir, stem, float16=True):
    names = sorted(outs, key=lambda k: k != "vocals_spectrogram")
    out_tensors = [outs[n] for n in names]
    conv = tf.compat.v1.lite.TFLiteConverter.from_session(sess, [inp], out_tensors)
    conv.optimizations = []
    tfl = conv.convert()
    p32 = os.path.join(out_dir, f"spleeter_{stem}_f32.tflite")
    with open(p32, "wb") as f:
        f.write(tfl)

    if float16:
        conv = tf.compat.v1.lite.TFLiteConverter.from_session(sess, [inp], out_tensors)
        conv.optimizations = [tf.lite.Optimize.DEFAULT]
        conv.target_spec.supported_types = [tf.float16]
        tfl16 = conv.convert()
        p16 = os.path.join(out_dir, f"spleeter_{stem}_f16.tflite")
        with open(p16, "wb") as f:
            f.write(tfl16)
    else:
        p16 = None
    return p32, p16, names


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model-dir", required=True)
    ap.add_argument("--stem", default="4stems")
    ap.add_argument("--out", default="out")
    ap.add_argument("--no-f16", action="store_true")
    args = ap.parse_args()

    cfg = CONFIGS[args.stem]
    graph, x, outs = build_graph(args.model_dir, cfg)
    sess = restore(graph, args.model_dir)
    os.makedirs(args.out, exist_ok=True)
    p32, p16, names = convert(sess, x, outs, args.out, args.stem, not args.no_f16)
    meta = dict(stem=args.stem, instruments=cfg["instruments"], outputs=names,
                T=512, F=1024, C=2, files=[p32, p16])
    with open(os.path.join(args.out, f"spleeter_{args.stem}.json"), "w") as f:
        json.dump(meta, f, indent=2)
    for p in (p32, p16):
        if p:
            print(f"{p}: {os.path.getsize(p)/1e6:.1f} MB")


if __name__ == "__main__":
    main()
