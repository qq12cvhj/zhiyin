"""Export the same spleeter U-Net, but without `TRANSPOSE_CONV` v4.

The TFLite converter folds the Keras `Conv2DTranspose` bias into the op as a
fourth input and labels it `TRANSPOSE_CONV` version 4. The LiteRT/ML Drift GPU
delegate only implements v3, so half of the graph falls back to the CPU and the
whole model fails to compile. Re-creating the bias as an explicit add keeps the
arithmetic identical while producing a v3 op.

    python export/export_tflite_gpu.py --model-dir models/2stems --stem 2stems \
        --out out --tag gpu

Writes `out/spleeter_<stem>_<tag>_f32.tflite` / `... _f16.tflite`.
"""
import argparse
import json
import os

import tensorflow as tf

import export_tflite as base
from spleeter.model.functions import unet as spleeter_unet

OriginalDeconv = spleeter_unet.Conv2DTranspose


class ExplicitBiasDeconv:
    """Drop-in for `Conv2DTranspose` that adds the bias with a rank-4 constant.

    Keeping the constant at rank 4 stops the converter's `FuseTransposeConvBias`
    pass from folding it back, which is what bumps the op to version 4.
    """

    def __init__(self, filters, kernel_size, strides=(2, 2), padding="same",
                 kernel_initializer=None, **kwargs):
        kwargs = dict(kwargs)
        kwargs.pop("use_bias", None)
        self.layer = OriginalDeconv(
            filters=filters, kernel_size=kernel_size, strides=strides,
            padding=padding, use_bias=False, kernel_initializer=kernel_initializer,
            **kwargs,
        )
        self.filters = filters

    def __call__(self, inputs):
        y = self.layer(inputs)
        # same variable name the checkpoint expects: "<layer name>/bias"
        with tf.compat.v1.variable_scope(self.layer.name, reuse=tf.compat.v1.AUTO_REUSE):
            b = tf.compat.v1.get_variable(
                "bias", shape=(self.filters,), initializer=tf.compat.v1.zeros_initializer()
            )
        return y + tf.reshape(b, [1, 1, 1, self.filters])


def _restore_via_mapping(graph, model_dir):
    """Restore the checkpoint, tolerating keras re-uniqified variable names.

    Creating the bias by hand changes keras' name bookkeeping, so one decoder
    kernel ends up as `conv2d_transpose_1_1/kernel` where the checkpoint says
    `conv2d_transpose_1/kernel`. Strip trailing `_<n>` suffixes until the key
    exists instead of hand-maintaining an alias table.
    """
    import re

    ckpt = tf.train.latest_checkpoint(model_dir)
    assert ckpt, f"no checkpoint in {model_dir}"
    ckpt_keys = set(tf.train.load_checkpoint(ckpt).get_variable_to_shape_map())
    with graph.as_default():
        var_list = {}
        for var in tf.compat.v1.global_variables():
            key = var.name[:-2]
            while key not in ckpt_keys:
                scope, _, leaf = key.rpartition("/")
                stripped = re.sub(r"_\d+$", "", scope) + "/" + leaf
                if stripped == key:
                    raise KeyError(f"{key} not found in checkpoint")
                key = stripped
            var_list[key] = var
        saver = tf.compat.v1.train.Saver(var_list)
        sess = tf.compat.v1.Session(graph=graph)
        saver.restore(sess, ckpt)
    return sess


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model-dir", required=True)
    ap.add_argument("--stem", default="2stems")
    ap.add_argument("--out", default="out")
    ap.add_argument("--tag", default="gpu")
    args = ap.parse_args()

    spleeter_unet.Conv2DTranspose = ExplicitBiasDeconv
    cfg = base.CONFIGS[args.stem]
    graph, x, outs = base.build_graph(args.model_dir, cfg)
    sess = _restore_via_mapping(graph, args.model_dir)
    os.makedirs(args.out, exist_ok=True)

    names = sorted(outs, key=lambda k: k != "vocals_spectrogram")
    tensors = [outs[n] for n in names]
    for dtype, opt in (("f32", []), ("f16", [tf.lite.Optimize.DEFAULT])):
        conv = tf.compat.v1.lite.TFLiteConverter.from_session(sess, [x], tensors)
        conv.optimizations = opt
        if dtype == "f16":
            conv.target_spec.supported_types = [tf.float16]
        tfl = conv.convert()
        path = os.path.join(args.out, f"spleeter_{args.stem}_{args.tag}_{dtype}.tflite")
        with open(path, "wb") as f:
            f.write(tfl)
        print(f"{path}: {os.path.getsize(path)/1e6:.1f} MB")

    meta = dict(stem=args.stem, tag=args.tag, instruments=cfg["instruments"], outputs=names, T=512, F=1024, C=2)
    with open(os.path.join(args.out, f"spleeter_{args.stem}_{args.tag}.json"), "w") as f:
        json.dump(meta, f, indent=2)


if __name__ == "__main__":
    main()
