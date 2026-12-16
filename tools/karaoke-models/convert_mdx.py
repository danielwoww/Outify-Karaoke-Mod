"""Converts UVR's MDX-Net models (ONNX) for Android.

    python convert_mdx.py UVR_MDXNET_KARA_2.onnx OUT_FOLDER
    python convert_mdx.py Kim_Vocal_2.onnx OUT_FOLDER

Writes NAME.tflite for the app (LiteRT: GPU and CPU), and NAME.onnx for checking against audio-separator. Both take one
piece at a time. The LiteRT model is channels-last: [1, 256 frames, bins, 4], where the 4 channels are left real, left
imaginary, right real, right imaginary. Its weights are stored in 16 bits, which halves its size; phone GPUs calculate in
16 bits anyway. The ONNX model keeps the original [1, 4, bins, 256 frames].

Needs: onnx onnxsim onnxruntime tensorflow numpy
"""
import hashlib
import sys
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import tensorflow as tf
from onnx import numpy_helper
from onnxsim import simplify

# SHA-256 of the original: (name in the app, bins)
MODELS = {
    "bf32e15105a09c0f7dddd2b67346146334d6f3ecb399ed7638eba2ab07cbf5f4": ("kara2", 2048),
    "ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b": ("kim_vocal2", 3072),
}


def pin_batch(source):
    model = onnx.load(str(source))
    for value in [*model.graph.input, *model.graph.output]:
        dim = value.type.tensor_type.shape.dim[0]
        dim.ClearField("dim_param")
        dim.dim_value = 1
    model, ok = simplify(model)  # also folds batch normalisation into the convolutions
    if not ok:
        raise SystemExit("onnxsim could not verify the simplified model")
    return model


def to_tensorflow(model, bins):
    """The same graph, channels-last. Inside the network an ONNX tensor is [batch, channels, frames, bins]; here it is
    [batch, frames, bins, channels]. The network starts with a 1x1 convolution and then swaps bins and frames, and swaps
    them back before its last 1x1 convolution. Such a convolution doesn't care about the order, so both swaps go."""
    graph = model.graph
    weights = {w.name: numpy_helper.to_array(w) for w in graph.initializer}
    nodes = list(graph.node)
    swaps = [i for i, n in enumerate(nodes) if n.op_type == "Transpose"]
    between = [n for i, n in enumerate(nodes) if not swaps[0] < i < swaps[-1] and n.op_type == "Conv"]
    if len(swaps) != 2 or any(list(weights[n.input[1]].shape[2:]) != [1, 1] for n in between):
        raise SystemExit("The network isn't laid out as expected")

    upsampled = {n.output[0] for n in nodes if n.op_type == "ConvTranspose"}
    upsampled |= {n.output[0] for n in nodes if n.op_type == "BatchNormalization" and n.input[0] in upsampled}

    # A ReLU right after a transposed convolution would be merged into it, and phone GPUs can't run that. Each of these is
    # multiplied by something that's never negative, so relu(a) * b is relu(a * b), which they can run.
    made_by = {n.output[0]: n for n in nodes}

    def never_negative(name):
        n = made_by.get(name)
        return n is not None and (n.op_type == "Relu" or n.op_type == "Add" and all(map(never_negative, n.input)))

    postponed = {n.output[0] for n in nodes if n.op_type == "Relu" and n.input[0] in upsampled}
    for name in postponed:
        users = [n for n in nodes if name in n.input]
        if [n.op_type for n in users] != ["Mul"] or not all(never_negative(i) for i in users[0].input):
            raise SystemExit("The network isn't laid out as expected")

    @tf.function(input_signature=[tf.TensorSpec([1, 256, bins, 4], tf.float32, name="input")])
    def run(x):
        values = {graph.input[0].name: x}
        for node in nodes:
            attrs = {a.name: onnx.helper.get_attribute_value(a) for a in node.attribute}
            op, a = node.op_type, values.get(node.input[0])
            if op == "Conv":
                if attrs.get("group", 1) != 1 or list(attrs.get("dilations", [1, 1])) != [1, 1]:
                    raise SystemExit(f"Unsupported convolution {node.name}")
                top, left, bottom, right = attrs.get("pads", [0, 0, 0, 0])
                w, strides = weights[node.input[1]], list(attrs.get("strides", [1, 1]))
                same = strides == [1, 1] and [top, left] == [bottom, right] == [(k - 1) // 2 for k in w.shape[2:]]
                if any([top, left, bottom, right]) and not same:
                    raise SystemExit(f"Unsupported padding {node.name}")
                y = tf.nn.conv2d(a, w.transpose(2, 3, 1, 0), strides, "SAME" if same else "VALID")
                if len(node.input) > 2:
                    y = tf.nn.bias_add(y, weights[node.input[2]])
            elif op == "ConvTranspose":
                if any(attrs.get("pads", [0] * 4)) or any(attrs.get("output_padding", [0, 0])) or attrs.get("group", 1) != 1:
                    raise SystemExit(f"Unsupported transposed convolution {node.name}")
                w, (sh, sw) = weights[node.input[1]], attrs["strides"]
                _, h, width, _ = a.shape
                shape = [1, (h - 1) * sh + w.shape[2], (width - 1) * sw + w.shape[3], w.shape[1]]
                y = tf.nn.conv2d_transpose(a, w.transpose(2, 3, 1, 0), shape, [sh, sw], "VALID")
                if len(node.input) > 2:
                    y = tf.nn.bias_add(y, weights[node.input[2]])
            elif op == "BatchNormalization":
                scale, bias, mean, var = (weights[n] for n in node.input[1:5])
                k = scale / np.sqrt(var + attrs.get("epsilon", 1e-5))
                y = a * k.astype("float32") + (bias - mean * k).astype("float32")
            elif op == "MatMul":  # along the bins: a 1x1 convolution with the bins as channels
                w = weights[node.input[1]]
                y = tf.transpose(a, [0, 1, 3, 2])
                y = tf.nn.conv2d(y, w[None, None], 1, "VALID")
                y = tf.transpose(y, [0, 1, 3, 2])
            elif op == "Transpose":
                y = a
            elif op == "Relu" and node.input[0] in upsampled:
                y = a  # done after the multiplication instead, see postponed
            elif op == "Relu":
                y = tf.nn.relu(a)
            elif op in ("Add", "Mul"):
                p, q = (values[n] for n in node.input)
                y = p + q if op == "Add" else p * q
                if any(n in postponed for n in node.input):
                    y = tf.nn.relu(y)
            else:
                raise SystemExit(f"Unsupported operation {op}")
            values[node.output[0]] = y
        return tf.identity(values[graph.output[0].name], name="output")

    return run


def operation_versions(path):
    """{operation: version} of a LiteRT model. A GPU takes a model only if it knows every operation's version."""
    from tensorflow.lite.python import schema_py_generated as schema
    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(path.read_bytes(), 0))
    names = {v: k for k, v in vars(schema.BuiltinOperator).items() if not k.startswith("_")}
    return {names[c.builtinCode]: c.version for c in model.operatorCodes}


def main():
    source, out = Path(sys.argv[1]), Path(sys.argv[2])
    sha256 = hashlib.sha256(source.read_bytes()).hexdigest()
    if sha256 not in MODELS:
        raise SystemExit("That isn't one of the files this was written for")
    name, bins = MODELS[sha256]
    out.mkdir(parents=True, exist_ok=True)
    onnx_path, lite_path = out / f"{name}.onnx", out / f"{name}.tflite"
    pinned = pin_batch(source)
    onnx.save(pinned, str(onnx_path))
    run = to_tensorflow(pinned, bins)
    converter = tf.lite.TFLiteConverter.from_concrete_functions([run.get_concrete_function()])
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.target_spec.supported_types = [tf.float16]
    lite_path.write_bytes(converter.convert())

    # Both must give the original's output. Music-like input: much louder at the bottom than at the top.
    rng = np.random.default_rng(0)
    x = (rng.normal(size=(1, 4, bins, 256)) * np.geomspace(30, 0.01, bins)[None, None, :, None]).astype("float32")
    want = ort.InferenceSession(str(source), providers=["CPUExecutionProvider"]).run(None, {"input": x})[0]
    got = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"]).run(None, {"input": x})[0]
    lite = tf.lite.Interpreter(str(lite_path))
    lite.allocate_tensors()
    lite.set_tensor(lite.get_input_details()[0]["index"], x.transpose(0, 3, 2, 1))
    lite.invoke()
    got_lite = lite.get_tensor(lite.get_output_details()[0]["index"]).transpose(0, 3, 2, 1)
    versions = operation_versions(lite_path)
    print("versions:", versions)
    if versions.get("TRANSPOSE_CONV", 0) > 3:
        raise SystemExit("The LiteRT model has a transposed convolution phone GPUs can't run")
    for path, y in [(onnx_path, got), (lite_path, got_lite)]:
        snr = 10 * np.log10((want ** 2).mean() / max(((want - y) ** 2).mean(), 1e-20))
        size = path.stat().st_size
        print(f"{path.name}: {snr:.0f} dB, {size} bytes, sha256 {hashlib.sha256(path.read_bytes()).hexdigest()}")
        # Noise is a harsh test for the 16-bit weights: on real songs they match to 55 dB or better.
        if snr < 35:
            raise SystemExit(f"{path.name} doesn't match the original")


if __name__ == "__main__":
    main()
