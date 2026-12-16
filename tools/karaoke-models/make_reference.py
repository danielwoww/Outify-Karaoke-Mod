"""What audio-separator's own code makes of one chunk of audio, to check MdxSpectrum.kt against.

    python make_reference.py kara2.onnx SONG OUT_FOLDER
    python make_reference.py kim_vocal2.onnx SONG OUT_FOLDER
    KARAOKE_REFERENCE=OUT_FOLDER ./gradlew testDebugUnitTest --tests "*MdxSpectrumTest"

The models are those convert_mdx.py writes.

Runs its STFT class, its run_model steps and the original model on the first 5.9 seconds.
Needs: torch numpy onnxruntime audio-separator==0.49.0 (installed with --no-deps is enough) and FFmpeg.
"""
import logging
import shutil
import subprocess
import sys
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch
from audio_separator.separator.uvr_lib_v5.stft import STFT

model, song, out = sys.argv[1], sys.argv[2], Path(sys.argv[3]) / Path(sys.argv[1]).stem
fft, bins = {"kara2": (5120, 2048), "kim_vocal2": (7680, 3072)}[out.name]
out.mkdir(parents=True, exist_ok=True)
chunk = 1024 * 255
raw = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", song, "-ar", "44100", "-ac", "2", "-f", "f32le", "-"],
                     capture_output=True, check=True).stdout
mix = np.frombuffer(raw, dtype="<f4").reshape(-1, 2).T[:, :chunk].copy()
assert mix.shape[1] == chunk, "The song has to be at least 6 seconds long"

stft = STFT(logging.getLogger(), fft, 1024, bins, torch.device("cpu"))
spectrum = stft(torch.from_numpy(mix)[None])
spectrum[:, :, :3, :] *= 0
result = ort.InferenceSession(model, providers=["CPUExecutionProvider"]).run(None, {"input": spectrum.numpy()})[0]
audio = stft.inverse(torch.tensor(result)).numpy()[0]

for name, values in {"left": mix[0], "right": mix[1], "spectrum": spectrum.numpy(), "out_left": audio[0], "out_right": audio[1]}.items():
    np.ascontiguousarray(values, dtype="<f4").tofile(out / f"{name}.f32")
shutil.copy(model, out / "model.onnx")
