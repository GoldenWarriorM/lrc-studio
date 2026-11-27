#!/usr/bin/env python3
"""Spike: turn line-synced LRC into word-synced ELRC with HubertFA v0.0.7.

This is a reference implementation for the app's future auto-sync feature, not
shipped code: it uses HubertFA's own Apache-2.0 decoder (`tools/`) and the
v0.0.7 ONNX release as-is, so it can measure quality and speed on a real song
before anything is ported to Kotlin.

Setup (once):

    git clone --depth 1 https://github.com/wolfgitpr/HubertFA /tmp/hfa-spike/HubertFA
    curl -fL -o /tmp/hfa-spike/release.zip \
        https://github.com/wolfgitpr/HubertFA/releases/download/v0.0.7/1218_hfa_model_new_dict.zip
    unzip -o /tmp/hfa-spike/release.zip -d /tmp/hfa-spike/release
    uv venv /tmp/hfa-spike/venv --python 3.12
    uv pip install --python /tmp/hfa-spike/venv/bin/python onnxruntime "numpy~=1.26.4"

The audio is decoded by ffmpeg, so no librosa/numba stack is needed.

Usage:

    /tmp/hfa-spike/venv/bin/python scripts/autosync/hfa_align.py \
        --audio song.mp3 --lrc song.lrc \
        --model-dir /tmp/hfa-spike/release/1218_hfa_model_new_dict \
        --hubertfa-dir /tmp/hfa-spike/HubertFA \
        --lang en --out song.elrc

The window around each line is aligned independently: the model never sees the
whole song at once (a few seconds of 44.1 kHz audio per run), which is also how
the app would drive it on a phone. Words that the dictionary does not know are
reported and left without timings instead of being guessed.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import subprocess
import sys
import time

import numpy as np

LINE_STAMP = re.compile(r"^\[(\d{1,3}):(\d{2})[.:](\d{2,3})\](.*)$")
META_TAG = re.compile(r"^\[[a-zA-Z#]+:.*\]$")
SAMPLE_RATE = 44_100
HOP_SIZE = 441  # the model's mel hop: one output frame is 10 ms
LEAD_IN = 0.0
TAIL = 0.0
# A long instrumental gap must not become one huge window: on "de messiah" that
# let the model place a whole phrase 12-22 s later, inside the gap.
MAX_LINE_WINDOW_MS = 6_000


def log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def parse_lrc(path: pathlib.Path) -> list[tuple[int, str]]:
    """(timestamp_ms, text) for every timed, non-empty line, in file order."""
    lines: list[tuple[int, str]] = []
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        stripped = raw.strip()
        if not stripped or META_TAG.match(stripped):
            continue
        match = LINE_STAMP.match(stripped)
        if not match:
            continue
        minutes, seconds, fraction = match.groups()[:3]
        tail = match.group(4).strip()
        # The third group is 2-3 digits: hundredths or milliseconds.
        frac_ms = int(fraction) * (10 if len(fraction) == 2 else 1)
        timestamp = int(minutes) * 60_000 + int(seconds) * 1_000 + frac_ms
        text = re.sub(r"<[^>]*>", "", tail).strip()
        if text:
            lines.append((timestamp, text))
    lines.sort(key=lambda item: item[0])
    return lines


def format_stamp(ms: float) -> str:
    total = max(0, int(round(ms)))
    return f"{total // 60_000:02d}:{total % 60_000 // 1_000:02d}.{total % 1_000 // 10:02d}"


def word_tokens(text: str) -> list[str]:
    return [token for token in re.split(r"\s+", text) if token]


# Punctuation on the edges is not part of a word for the dictionary, but it stays
# in the text: "years," is looked up as "years" and written back with its comma.
EDGE_PUNCTUATION = re.compile(r"^[^\w']+|[^\w']+$", re.UNICODE)


def lookup_key(token: str) -> str:
    return EDGE_PUNCTUATION.sub("", token).lower()


def load_audio(path: pathlib.Path) -> np.ndarray:
    """Mono float32 at 44.1 kHz, which is what the model's mel front-end expects."""
    decoded = subprocess.run(
        [
            "ffmpeg", "-v", "error", "-i", str(path),
            "-f", "f32le", "-ac", "1", "-ar", str(SAMPLE_RATE), "-",
        ],
        capture_output=True,
        check=True,
    )
    return np.frombuffer(decoded.stdout, dtype="<f4")


def build_session(model_path: pathlib.Path):
    import onnxruntime as ort

    options = ort.SessionOptions()
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    options.intra_op_num_threads = 4
    return ort.InferenceSession(str(model_path), options, providers=["CPUExecutionProvider"])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--audio", required=True, type=pathlib.Path)
    parser.add_argument("--lrc", required=True, type=pathlib.Path)
    parser.add_argument("--model-dir", required=True, type=pathlib.Path)
    parser.add_argument("--hubertfa-dir", required=True, type=pathlib.Path)
    parser.add_argument("--lang", default="en", choices=["en", "zh", "ja"])
    parser.add_argument("--out", type=pathlib.Path, default=None)
    parser.add_argument("--report", type=pathlib.Path, default=None)
    parser.add_argument("--limit", type=int, default=0, help="align only the first N lines")
    args = parser.parse_args()

    sys.path.insert(0, str(args.hubertfa_dir))
    from tools.decoder import AlignmentDecoder
    from tools.g2p import DictionaryG2P

    vocab = json.loads((args.model_dir / "vocab.json").read_text(encoding="utf-8"))
    dictionary_path = args.model_dir / vocab["dictionaries"][args.lang]
    g2p = DictionaryG2P(args.lang if vocab.get("language_prefix") else None, dictionary_path)
    decoder = AlignmentDecoder(vocab=vocab, sample_rate=SAMPLE_RATE, hop_size=HOP_SIZE)

    log(f"loading {args.audio}")
    audio = load_audio(args.audio)
    duration_ms = len(audio) / SAMPLE_RATE * 1000
    log(f"audio: {duration_ms / 1000:.1f} s")

    lines = parse_lrc(args.lrc)
    if args.limit:
        lines = lines[: args.limit]
    if not lines:
        log("no timed lines in the LRC")
        return 2

    log(f"loading model {args.model_dir / 'model.onnx'}")
    session = build_session(args.model_dir / "model.onnx")
    log("inputs: " + ", ".join(f"{i.name}{i.shape}" for i in session.get_inputs()))
    log("outputs: " + ", ".join(f"{o.name}{o.shape}" for o in session.get_outputs()))

    out_lines: list[str] = []
    report: list[dict] = []
    model_seconds = 0.0
    started = time.perf_counter()

    for index, (timestamp, text) in enumerate(lines):
        next_start = lines[index + 1][0] if index + 1 < len(lines) else int(duration_ms)
        # The line's own LRC timestamp is the authority: the window starts there,
        # not earlier, so the model cannot slide the words into the previous line.
        window_start = max(0, timestamp - int(LEAD_IN * 1000))
        window_end = min(
            len(audio),
            max(next_start + int(TAIL * 1000), timestamp + 800) if index + 1 < len(lines)
            else timestamp + 3000,
        )
        window_end = min(window_end, timestamp + MAX_LINE_WINDOW_MS)
        window = audio[int(window_start / 1000 * SAMPLE_RATE) : int(window_end / 1000 * SAMPLE_RATE)]
        if len(window) < SAMPLE_RATE // 2:
            report.append({"line": index, "text": text, "status": "too-short-window"})
            out_lines.append(f"[{format_stamp(timestamp)}]{text}")
            continue

        tokens = word_tokens(text)
        keys = [lookup_key(token) for token in tokens]
        known = [(index, key) for index, key in enumerate(keys) if key]
        try:
            ph_seq, word_seq, ph_idx_to_word_idx = g2p(" ".join(key for _, key in known))
        except Exception as err:  # noqa: BLE001 - a spike should report, not crash
            report.append({"line": index, "text": text, "status": f"g2p-failed: {err}"})
            out_lines.append(f"[{format_stamp(timestamp)}]{text}")
            continue

        t0 = time.perf_counter()
        outputs = session.run(None, {"waveform": np.array([window], dtype=np.float32)})
        names = [o.name for o in session.get_outputs()]
        logits = dict(zip(names, outputs))
        try:
            words, confidence = decoder.decode(
                ph_frame_logits=logits["ph_frame_logits"],
                ph_edge_logits=logits["ph_edge_logits"],
                wav_length=len(window) / SAMPLE_RATE,
                ph_seq=ph_seq,
                word_seq=word_seq,
                ph_idx_to_word_idx=ph_idx_to_word_idx,
            )
        except Exception as err:  # noqa: BLE001
            report.append({"line": index, "text": text, "status": f"decode-failed: {err}"})
            out_lines.append(f"[{format_stamp(timestamp)}]{text}")
            continue
        elapsed = time.perf_counter() - t0
        model_seconds += elapsed

        # A word cannot start before its line or run into the next one. Timings
        # are keyed by token position: a line repeats words like "dying" a lot.
        line_start_ms = float(timestamp)
        line_end_ms = float(next_start)
        aligned: dict[int, tuple[float, float]] = {}
        for row, word in enumerate(words):
            if row >= len(known):
                break
            token_index = known[row][0]
            start_ms = min(max(window_start + word.start * 1000, line_start_ms), line_end_ms)
            end_ms = min(max(window_start + word.end * 1000, start_ms), line_end_ms)
            aligned[token_index] = (start_ms, max(start_ms, end_ms))

        body = ""
        missing = [token for position, token in enumerate(tokens) if position not in aligned]
        for position, token in enumerate(tokens):
            span = aligned.get(position)
            if span is None:
                body += (" " if body else "") + token
                continue
            start_ms, end_ms = span
            body += (" " if body else "") + f"<{format_stamp(start_ms)}>{token}"
            if position < len(tokens) - 1:
                body += f" <{format_stamp(end_ms)}>"
        out_lines.append(f"[{format_stamp(timestamp)}]{body}")

        report.append(
            {
                "line": index,
                "start_ms": timestamp,
                "text": text,
                "status": "aligned" if not missing else "partial",
                "word_count": len(tokens),
                "aligned_words": len(tokens) - len(missing),
                "missing": missing,
                "window_start_ms": window_start,
                "window_end_ms": window_end,
                "timings": [
                    {
                        "index": position,
                        "text": tokens[position],
                        "start_ms": round(aligned[position][0], 1),
                        "end_ms": round(aligned[position][1], 1),
                    }
                    for position in sorted(aligned)
                ],
                "confidence": round(float(confidence), 4),
                "seconds": round(elapsed, 3),
            }
        )
        log(
            f"line {index + 1}/{len(lines)}: {len(aligned)}/{len(tokens)} words, "
            f"{elapsed * 1000:.0f} ms, conf {float(confidence):.2f}"
        )

    wall = time.perf_counter() - started
    audio_seconds = len(audio) / SAMPLE_RATE
    aligned_lines = sum(1 for entry in report if entry["status"] == "aligned")
    summary = {
        "audio_seconds": round(audio_seconds, 1),
        "lines": len(lines),
        "aligned_lines": aligned_lines,
        "model_seconds": round(model_seconds, 1),
        "wall_seconds": round(wall, 1),
        "realtime_factor": round(model_seconds / audio_seconds, 3) if audio_seconds else None,
    }
    log("summary: " + json.dumps(summary))

    output_text = "\n".join(out_lines)
    if args.out:
        args.out.write_text(output_text + "\n", encoding="utf-8")
        log(f"wrote {args.out}")
    else:
        print(output_text)
    if args.report:
        args.report.write_text(json.dumps({"summary": summary, "lines": report}, ensure_ascii=False, indent=2))
        log(f"wrote {args.report}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
