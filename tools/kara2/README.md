# KARA 2 for Android

KARA 2 is UVR's karaoke model (MDX-Net): it takes the lead vocal out of a song and leaves the backing vocals in. The
debug build needs it as `kara2.tflite`, which is not in git because the model isn't ours to share.

1. Download [UVR_MDXNET_KARA_2.onnx](https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR_MDXNET_KARA_2.onnx)
   (SHA-256 `bf32e15105a09c0f7dddd2b67346146334d6f3ecb399ed7638eba2ab07cbf5f4`, checked by the script).
2. Convert it, in a Python 3.11 environment with `onnx onnxsim onnxruntime tensorflow numpy`:
   `python tools/kara2/convert_kara2.py UVR_MDXNET_KARA_2.onnx OUT`, and copy `OUT/kara2.tflite` to
   `app/src/debug/assets/karaoke`
3. If the checksum it prints differs from the one in `Kara2Engines.kt` (another TensorFlow version can do that), change
   it there. The script has already checked that the model gives the original's output.
4. Build and install the debug app, and open **Karaoke speed test**.

`make_reference.py` checks the app's audio code against audio-separator's. Last result: 132 dB, so the same.
