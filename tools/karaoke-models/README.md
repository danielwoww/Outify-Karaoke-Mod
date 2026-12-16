# The karaoke models

Karaoke uses two of UVR's MDX-Net models. **Kim Vocal 2** finds every voice in a song, and **KARA 2** splits those into lead
and backing vocals. They're not in git because of their
size. [THIRD_PARTY.md](../../app/src/main/assets/THIRD_PARTY.md) has their makers and terms.

1. Download both:
   [UVR_MDXNET_KARA_2.onnx](https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR_MDXNET_KARA_2.onnx),
   [Kim_Vocal_2.onnx](https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/Kim_Vocal_2.onnx).
   The script checks that they're the right files.
2. Convert each, in a Python 3.11 environment with `onnx onnxsim onnxruntime tensorflow numpy`:
   `python tools/karaoke-models/convert_mdx.py FILE OUT`
3. Copy the two `.tflite` files from `OUT` to `app/src/main/assets/karaoke`. If the checksums the script printed differ
   from the ones in `MdxEngine.kt` (another TensorFlow version can do that), change them there. The script has already
   checked that the models give the originals' output.
4. Build and install the debug app, and open **Karaoke speed test**.

`make_reference.py` checks the app's audio code against audio-separator's.
