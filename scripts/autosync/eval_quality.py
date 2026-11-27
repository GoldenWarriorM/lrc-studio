#!/usr/bin/env python3
"""Grade an alignment report against a syllable-synced ELRC (the ground truth).

The reference file is an ordinary LRC whose lines carry word or syllable start
tags, e.g.

    [00:03.17]<00:03.17>Trav<00:03.44>el <00:03.80>through ...

A word's true start is the first tag inside it; its end is the next word's start
(or the next line's stamp). The report comes from `hfa_align.py --report`.

    python3 scripts/autosync/eval_quality.py \
        --reference scripts/autosync/testdata/de_messiah.lrc \
        --report /tmp/hfa-spike/data/de_messiah.report.json \
        --summary /tmp/hfa-spike/data/de_messiah.eval.json
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import statistics

LINE_STAMP = re.compile(r"^\[(\d{1,3}):(\d{2})[.:](\d{2,3})\](.*)$")
META_TAG = re.compile(r"^\[[a-zA-Z#]+:.*\]$")
INLINE_TAG = re.compile(r"<(\d{1,3}):(\d{2})[.:](\d{2,3})>|[^<]+")
EDGE_PUNCTUATION = re.compile(r"^[^\w']+|[^\w']+$", re.UNICODE)


def stamp_ms(minutes: str, seconds: str, fraction: str) -> int:
    frac = int(fraction) * (10 if len(fraction) == 2 else 1)
    return int(minutes) * 60_000 + int(seconds) * 1_000 + frac


def strip_tags(text: str) -> str:
    return re.sub(r"<[^>]*>", "", text).strip()


def parse_line_words(body: str) -> list[dict]:
    """Words of one ELRC line with their true start, whitespace separated."""
    words: list[dict] = []
    current: dict | None = None
    current_time = 0
    for match in INLINE_TAG.finditer(body):
        if match.group(1) is not None:
            current_time = stamp_ms(match.group(1), match.group(2), match.group(3))
            continue
        for part in re.split(r"(\s+)", match.group(0)):
            if not part:
                continue
            if part.isspace():
                if current is not None:
                    words.append(current)
                    current = None
                continue
            if current is None:
                current = {"text": part, "start_ms": current_time}
            else:
                current["text"] += part
    if current is not None:
        words.append(current)
    return [{"text": strip_tags(word["text"]), "start_ms": word["start_ms"]} for word in words]


def parse_reference(path: pathlib.Path) -> list[dict]:
    lines: list[dict] = []
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        stripped = raw.strip()
        if not stripped or META_TAG.match(stripped):
            continue
        match = LINE_STAMP.match(stripped)
        if not match:
            continue
        start = stamp_ms(*match.groups()[:3])
        words = [word for word in parse_line_words(match.group(4)) if word["text"]]
        if words:
            lines.append({"start_ms": start, "words": words})
    lines.sort(key=lambda item: item["start_ms"])
    for index, line in enumerate(lines):
        end = lines[index + 1]["start_ms"] if index + 1 < len(lines) else None
        for position, word in enumerate(line["words"]):
            if end is None:
                word["end_ms"] = word["start_ms"]
            else:
                word["end_ms"] = line["words"][position + 1]["start_ms"] if position + 1 < len(line["words"]) else end
    return lines


def key(text: str) -> str:
    return EDGE_PUNCTUATION.sub("", text).lower()


def percentile(values: list[float], fraction: float) -> float:
    if not values:
        return float("nan")
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, round(fraction * (len(ordered) - 1))))
    return ordered[index]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference", required=True, type=pathlib.Path)
    parser.add_argument("--report", required=True, type=pathlib.Path)
    parser.add_argument("--summary", type=pathlib.Path, default=None)
    args = parser.parse_args()

    reference = parse_reference(args.reference)
    report = {entry["start_ms"]: entry for entry in json.loads(args.report.read_text(encoding="utf-8"))["lines"]}

    errors: list[float] = []
    end_errors: list[float] = []
    per_line: list[dict] = []
    unmatched_reference = 0
    missing_aligned = 0

    for line in reference:
        entry = report.get(line["start_ms"])
        if entry is None:
            unmatched_reference += len(line["words"])
            continue
        by_index = {timing["index"]: timing for timing in entry.get("timings", [])}
        text_tokens = entry["text"].split()
        line_errors: list[float] = []
        for position, word in enumerate(line["words"]):
            # Reference and aligned line come from the same text, so token
            # positions line up exactly; a mismatch means a broken report.
            if position >= len(text_tokens) or key(text_tokens[position]) != key(word["text"]):
                missing_aligned += 1
                continue
            timing = by_index.get(position)
            if timing is None:
                missing_aligned += 1
                continue
            start_error = timing["start_ms"] - word["start_ms"]
            errors.append(abs(start_error))
            line_errors.append(start_error)
            if word["end_ms"] > word["start_ms"]:
                end_errors.append(abs(timing["end_ms"] - word["end_ms"]))
        per_line.append({
            "start_ms": line["start_ms"],
            "words": len(line["words"]),
            "matched": len(line_errors),
            "median_ms": round(statistics.median(line_errors), 1) if line_errors else None,
            "worst_ms": round(max(line_errors, key=abs), 1) if line_errors else None,
        })

    def share(limit: float) -> float:
        return round(100 * sum(1 for error in errors if error <= limit) / len(errors), 1) if errors else 0.0

    summary = {
        "words": len(errors),
        "reference_lines": len(reference),
        "unmatched_lines": unmatched_reference,
        "words_without_alignment": missing_aligned,
        "mean_abs_start_ms": round(statistics.fmean(errors), 1) if errors else None,
        "median_abs_start_ms": round(statistics.median(errors), 1) if errors else None,
        "p90_abs_start_ms": round(percentile(errors, 0.9), 1) if errors else None,
        "max_abs_start_ms": round(max(errors), 1) if errors else None,
        "within_50ms_pct": share(50),
        "within_100ms_pct": share(100),
        "within_250ms_pct": share(250),
        "within_500ms_pct": share(500),
        "median_abs_end_ms": round(statistics.median(end_errors), 1) if end_errors else None,
        "signed_bias_ms": round(statistics.fmean([error for error in errors]), 1) if errors else None,
        "lines": per_line,
    }
    print(json.dumps({k: v for k, v in summary.items() if k != "lines"}, ensure_ascii=False, indent=2))
    worst = sorted(per_line, key=lambda item: abs(item["worst_ms"] or 0), reverse=True)[:5]
    print("worst lines:", json.dumps(worst, ensure_ascii=False))
    if args.summary:
        args.summary.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
