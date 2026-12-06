"""Print the op-code versions of a TFLite flatbuffer.

TFLite delegates gate on op versions (`TRANSPOSE_CONV` v4 = bias input is not
supported by the GPU/ML Drift delegates), but neither the Python nor the Java
interpreter API exposes them, so parse the flatbuffer directly.
"""
import sys

import tensorflow as tf
from tensorflow.lite.python import schema_py_generated as schema_fb

BUILTIN = {v: k for k, v in vars(schema_fb.BuiltinOperator).items()
           if isinstance(v, int)}


def op_versions(path):
    buf = bytearray(open(path, "rb").read())
    model = schema_fb.Model.GetRootAsModel(buf, 0)
    codes = [model.OperatorCodes(i) for i in range(model.OperatorCodesLength())]
    return [
        (BUILTIN.get(c.DeprecatedBuiltinCode(), c.DeprecatedBuiltinCode()), c.Version())
        for c in codes
    ]


if __name__ == "__main__":
    for p in sys.argv[1:]:
        versions = op_versions(p)
        print(p)
        for name, ver in versions:
            print(f"   {name:24s} v{ver}")
