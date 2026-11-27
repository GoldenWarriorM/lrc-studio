#!/usr/bin/env python3
"""Vocal separation spike: MDX-Net ONNX (UVR/Kim_Vocal_2) over a whole track.

The aligner is distracted by the instrumental: on "de messiah" seven lines were
off by 0.5-3 s because the model heard another vocal-like passage. Composer runs
Mel-Band RoFormer before HubertFA for the same reason. This script does the same
job with a much smaller model a phone can run: a 64 MiB MDX-Net graph that works
on spectrogram chunks.

Everything around the graph is plain numpy: STFT with a periodic Hann window and
reflect padding (torch.stft semantics), 4-plane real/imag input, zero padding of
the upper frequency bins, inverse STFT and chunk overlap. Parameters come from
UVR's model table for Kim_Vocal_2: n_fft 7680, hop 1024, 3072 bins, 256 frames,
compensation 1.009.

    python3 scripts/autosync/separate_vocals.py \
        --audio scripts/autosync/testdata/de_messiah.opus \
        --model /tmp/hfa-spike/sep/Kim_Vocal_2.onnx \
        --out /tmp/hfa-spike/data/de_messiah_vocals.wav
"""

from __future__ import annotations

import argparse
import pathlib
import subprocess
import sys
import time

import numpy as np

SAMPLE_RATE = 44_100
HOP = 1024
DIM_F = 3072
DIM_T = 256


class Stft:
    def __init__(self, n_fft: int, hop: int):
        self.n_fft = n_fft
        self.hop = hop
        self.window = np.hanning(n_fft + 1)[:-1].astype(np.float32)  # periodic Hann

    def forward(self, chunk: np.ndarray) -> np.ndarray:
        """(2, n) samples -> complex spectrogram (2, frames, n_fft // 2 + 1)."""
        pad = self.n_fft // 2
        padded = np.pad(chunk, ((0, 0), (pad, pad)), mode="reflect")
        frames = 1 + (padded.shape[1] - self.n_fft) // self.hop
        view = np.lib.stride_tricks.sliding_window_view(padded, self.n_fft, axis=1)[:, :: self.hop]
        view = view[:, :frames] * self.window
        return np.fft.rfft(view, n=self.n_fft, axis=-1)

    def inverse(self, spec: np.ndarray) -> np.ndarray:
        """Complex spectrogram (2, frames, bins) -> (2, hop * (frames - 1)) samples."""
        frames = np.fft.irfft(spec, n=self.n_fft, axis=-1) * self.window  # (2, frames, n_fft)
        total = self.hop * (frames.shape[1] - 1) + self.n_fft
        output = np.zeros((spec.shape[0], total), dtype=np.float64)
        weight = np.zeros(total, dtype=np.float64)
        for index in range(frames.shape[1]):
            start = index * self.hop
            output[:, start:start + self.n_fft] += frames[:, index]
            weight[start:start + self.n_fft] += self.window.astype(np.float64) ** 2
        output /= np.maximum(weight, 1e-8)
        pad = self.n_fft // 2
        return output[:, pad:pad + self.hop * (frames.shape[1] - 1)]


def load_stereo(path: pathlib.Path) -> np.ndarray:
    decoded = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", str(path), "-f", "f32le", "-ac", "2", "-ar", str(SAMPLE_RATE), "-"],
        capture_output=True,
        check=True,
    )
    return np.frombuffer(decoded.stdout, dtype="<f4").reshape(-1, 2).T


# One 4-plane chunk is 4 * 3072 * 256 floats; a handful at a time keeps the
# spectrogram work at a few hundred MB instead of several GB.
BATCH = 4


def separate(session, audio: np.ndarray, n_fft: int, compensate: float) -> np.ndarray:
    stft = Stft(n_fft, HOP)
    bins = n_fft // 2 + 1
    chunk_size = HOP * (DIM_T - 1)
    trim = n_fft // 2
    gen = chunk_size - 2 * trim
    length = audio.shape[1]
    pad = (-length) % gen
    padded = np.concatenate(
        [np.zeros((2, trim), dtype=np.float32), audio, np.zeros((2, pad), dtype=np.float32),
         np.zeros((2, trim), dtype=np.float32)], axis=1
    )
    starts = list(range(0, length + pad, gen))

    waves = np.zeros((2, len(starts) * gen), dtype=np.float32)
    input_name = session.get_inputs()[0].name
    for begin in range(0, len(starts), BATCH):
        batch_starts = starts[begin:begin + BATCH]
        batch = np.stack([padded[:, index:index + chunk_size] for index in batch_starts])
        spec = stft.forward(batch.reshape(-1, chunk_size)).astype(np.complex64)
        spec = spec[:, :, :DIM_F]  # the model only sees the lowest bins
        frames = spec.shape[1]
        if frames != DIM_T:
            raise SystemExit(f"expected {DIM_T} frames per chunk, got {frames}")
        spec = spec.reshape(-1, 2, frames, DIM_F)  # (2 * n, channel, frames, bins)
        real = np.ascontiguousarray(spec.real.transpose(0, 1, 3, 2))
        imag = np.ascontiguousarray(spec.imag.transpose(0, 1, 3, 2))
        network_input = np.stack([real, imag], axis=2).reshape(-1, 4, DIM_F, DIM_T)

        out = session.run(None, {input_name: np.ascontiguousarray(network_input)})[0]
        out = out.reshape(-1, 4, DIM_F, DIM_T)  # [chunk, plane, bin, frame]
        # Planes are [real_L, imag_L, real_R, imag_R]; each channel's spectrogram is
        # [bin, frame] and must be transposed, not reinterpreted as [frame, bin].
        channels = []
        for plane in (0, 2):
            spec = np.zeros((out.shape[0], bins, DIM_T), dtype=np.complex64)
            spec[:, :DIM_F] = out[:, plane] + 1j * out[:, plane + 1]
            channels.append(spec.transpose(0, 2, 1))  # [chunk, frame, bin]
        complex_spec = np.stack(channels, axis=1)
        piece_waves = stft.inverse(complex_spec.reshape(-1, DIM_T, bins))
        piece_waves = piece_waves.reshape(len(batch_starts), 2, -1)[:, :, trim:trim + gen]
        waves[:, begin * gen:(begin + len(batch_starts)) * gen] = piece_waves.transpose(1, 0, 2).reshape(2, -1)
    return waves[:, :length] * compensate


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--audio", required=True, type=pathlib.Path)
    parser.add_argument("--model", required=True, type=pathlib.Path)
    parser.add_argument("--out", required=True, type=pathlib.Path)
    parser.add_argument("--n-fft", type=int, default=7680)
    parser.add_argument("--compensate", type=float, default=1.009)
    args = parser.parse_args()

    import onnxruntime as ort

    options = ort.SessionOptions()
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    options.intra_op_num_threads = 4
    session = ort.InferenceSession(str(args.model), options, providers=["CPUExecutionProvider"])

    print(f"loading {args.audio}", file=sys.stderr, flush=True)
    audio = load_stereo(args.audio)
    print(f"audio: {audio.shape[1] / SAMPLE_RATE:.1f} s stereo", file=sys.stderr, flush=True)

    started = time.perf_counter()
    # UVR normalizes the mix by its peak before the graph and scales the stem
    # back afterwards; the model was trained on normalized audio.
    peak = float(np.max(np.abs(audio)))
    if peak > 0:
        audio = audio / peak
    vocals = separate(session, audio, args.n_fft, args.compensate) * peak
    elapsed = time.perf_counter() - started
    duration = audio.shape[1] / SAMPLE_RATE
    print(f"separated in {elapsed:.1f} s ({elapsed / duration:.3f}x realtime)", file=sys.stderr, flush=True)

    mono = vocals.mean(axis=0).astype(np.float32)
    raw = args.out.with_suffix(".f32")
    mono.tofile(raw)
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "f32le", "-ar", str(SAMPLE_RATE), "-ac", "1",
         "-i", str(raw), "-c:a", "pcm_s16le", str(args.out)],
        check=True,
    )
    raw.unlink()
    print(f"wrote {args.out}", file=sys.stderr, flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
