# Auto-sync spike: LRC line timings → ELRC word timings

Status: research spike, not shipped code. Branch `feature/auto-sync-hubertfa`.

## What exists in the open

- **Model — [wolfgitpr/HubertFA](https://github.com/wolfgitpr/HubertFA)**, Apache-2.0.
  Forced aligner for singing (built on SOFA + `chinese-hubert-base`, MIT encoder).
  Release **v0.0.7** `1218_hfa_model_new_dict.zip` (256 MiB, sha256 `48bd6d…6fa2`)
  unpacks to ~400 MiB: `model.onnx` (396 MiB), `vocab.json` (144 phone classes),
  `config.json`, and dictionaries `ds_cmudict-07b.txt` (English), `ds-zh-pinyin-lite.txt`,
  `japanese_dict_full.txt`.

  ONNX contract (verified by loading the graph):
  - input `waveform` — float32 `[1, n_samples]` at **44 100 Hz** mono;
  - outputs `ph_frame_logits [1,144,T]`, `ph_edge_logits [1,T]`,
    `cvnt_logits [1,3,T]`, `ctc_logits [1,144,T]`;
  - mel front-end: `n_fft 1764`, `hop 441` at 44.1 kHz → **one frame = 10 ms**.

- **Editor — [better-lyrics/composer](https://github.com/better-lyrics/composer)**, **AGPL-3.0**.
  The auto-align feature lives in `src/audio/alignment/hubertfa/` (TypeScript, browser +
  onnxruntime-web). Do **not** copy that code into this app: AGPL would bind the whole
  app. The model and HubertFA's Python decoder are Apache-2.0 and are the safe base.

## Pipeline used by this spike

1. Parse line-synced LRC (timestamps are the authority).
2. Decode the audio with ffmpeg to 44.1 kHz mono float.
3. Per line: window `[line.start, next_line.start)`, G2P the line with the CMU
   dictionary (`tools.g2p.DictionaryG2P`), run the ONNX model, decode with
   `tools.decoder.AlignmentDecoder` (Apache-2.0), map phones → words.
4. Clamp every word into its line's interval and write ELRC.

Windows start exactly at the line timestamp and never include the previous line:
an earlier version with 0.3 s lead-in let the model slide words *before* the line
start (observed on the noise smoke test), which is unacceptable when line timings
come from the user's own LRC.

## Measured on this machine (desktop CPU, 4 threads)

Synthetic 20 s pink-noise file, 4 lines, 24 words (smoke test only — timings are
meaningless on noise, it checks plumbing and speed):

- model sessions: 217–366 ms per line window;
- **0.06× realtime** overall (1.3 s of compute for 20 s of audio), so a 4-minute
  song is ≈ 15 s here. A phone CPU is typically 3–5× slower → roughly 1 minute
  per song, which is acceptable.
- Word times are monotonic and inside the line bounds; all 24 words aligned.

Not validated yet: languages other than the three HubertFA ships (`en`, `zh`,
`ja`; `yue` in its README). Russian has no phone dictionary in the model, so it
cannot be aligned by this checkpoint at all.

## Real song check: "de messiah" (Nao Toyama)

`testdata/de_messiah.lrc` (pulled from the phone) is syllable-synced, so it is a
usable ground truth; `testdata/de_messiah.opus` is the matching track (3:47).
`testdata/de_messiah.lines.lrc` is generated from it by stripping the inline
`<mm:ss.xx>` tags — that is the "unknown" input the aligner gets.

```bash
# align the line-level file, then grade the timings
/tmp/hfa-spike/venv/bin/python scripts/autosync/hfa_align.py \
    --audio testdata/de_messiah.opus --lrc testdata/de_messiah.lines.lrc \
    --model-dir /tmp/hfa-spike/release/1218_hfa_model_new_dict \
    --hubertfa-dir /tmp/hfa-spike/HubertFA --lang en \
    --report /tmp/de_messiah.report.json --out /tmp/de_messiah.elrc
python3 scripts/autosync/eval_quality.py \
    --reference testdata/de_messiah.lrc --report /tmp/de_messiah.report.json
```

Result on the full mix, all 423 words of 64 lines:

| metric | value |
| --- | --- |
| median start error | **86 ms** |
| within 100 ms / 250 ms / 500 ms | 56% / 75% / 88% |
| p90 start error | 571 ms |
| max start error | 3.1 s |
| model time | 12 s for 3:47 (0.05× realtime) |

Seven lines carry nearly all the damage ("Dying, dying, dying or living?",
"What am I living for?", "See how you're acting like a fool"): the model hears a
later/other vocal-like passage and pushes the last words to the window edge.
Median *line* error is 86 ms, and 38 of 64 lines are within 100 ms.

Two fixes came out of this measurement:

- **Window cap.** A long instrumental gap used to make a 25 s window; the model
  then placed the whole phrase 12–22 s later, inside the gap. Windows are capped
  at `MAX_LINE_WINDOW_MS = 6000` in both the spike and `AutoSyncEngine`; max
  error fell from 22 s to 3.1 s and mean error from 421 ms to 257 ms.
- **Case and punctuation.** "Do", "See", "years," were not in the dictionary.
  Tokens are now lower-cased and edge punctuation is stripped for the lookup,
  while the raw token (comma included) is written back by position — a chorus
  repeats words, so the text alone cannot identify a word.

What the numbers say: on the full mix the word timings are usable but rough
(median under one tenth of a second, but one word in four is off by more than
250 ms). The fix is separating the vocals first, which is what Composer does
before HubertFA — see below.

## Vocal separation (MDX-Net)

Composer uses Mel-Band RoFormer (a ~460 MiB, 14-graph model for a browser). For a
phone a much smaller model does the job: **MDX-Net `Kim_Vocal_2.onnx`**, 64 MiB,
input/output `[B, 4, 3072, 256]` spectrogram chunks. It is the UVR-family model
whose parameters live in UVR's public model table.

`scripts/autosync/separate_vocals.py` runs the whole pipeline in numpy: peak
normalize the stereo mix, cut it into `hop * (dim_t - 1)` chunks with an
`n_fft / 2` edge, centred STFT (periodic Hann, reflect padding) at `n_fft 7680`,
hop 1024, keep the lowest 3072 bins, feed `[real_L, imag_L, real_R, imag_R]`,
zero-pad the upper bins, inverse STFT with window-weighted overlap-add, apply
compensation 1.009 and scale back to the original peak.

```bash
/tmp/hfa-spike/venv/bin/python scripts/autosync/separate_vocals.py \
    --audio scripts/autosync/testdata/de_messiah.opus \
    --model /tmp/hfa-spike/sep/Kim_Vocal_2.onnx \
    --out /tmp/hfa-spike/data/de_messiah_vocals.wav
```

The same track through the aligner, mix vs separated vocals:

| metric | full mix | vocals |
| --- | --- | --- |
| median start error | 86 ms | **72 ms** |
| within 100 ms | 56% | **63%** |
| within 250 ms | 75% | **86%** |
| within 500 ms | 88% | **96%** |
| mean absolute error | 257 ms | **157 ms** |
| p90 | 571 ms | **310 ms** |

Separation costs 0.63× realtime on a desktop CPU with four threads (143 s for
this 3:47 track) and the 64 MiB model downloads once.

The app port lives in `MdxVocalSeparator` (`jvmSharedMain`): the same chunking and
STFT in Kotlin with JTransforms' mixed-radix real FFT (7680 is not a power of
two), and `SeparationOnnxSession` as expect/actual over onnxruntime. It is
checked by `SeparatorParityTest` against the Python stem: correlation 0.996, and
feeding the Kotlin stem to the aligner gives the same 73 ms median as the Python
stem, so the DSP port is faithful.

Licensing: the MDX-Net weights are Kimberley Jensen's UVR release; the graph is
used as a downloaded model, not bundled with the app or the repository.

## Kotlin port and parity

The decoder now lives in the app (`commonMain`, package
`com.lrcstudio.app.domain.autosync`):

- `Cmudict.kt` — `ds_cmudict-07b.txt` parser and the line G2P that builds the
  `SP`-separated, `en/`-prefixed phone sequence;
- `PhonemeDecoder.kt` — port of HubertFA's Viterbi decoder (masked log-softmax
  over the phone classes, stay/advance/skip moves, edge fractions, 10 ms frames);
- `AutoSyncEngine.kt` — one window per LRC line, timestamps clamped into the line;
- `AlignmentModel.kt` — `expect class AlignmentOnnxSession`, with actuals in
  `jvmMain` (`onnxruntime`) and `androidMain` (`onnxruntime-android`), both 1.29.0.

`jvmTest` contains `AutoSyncParityTest`, which reruns the same lines over the same
WAV and compares every word with the Python reference above:

```bash
HFA_MODEL_DIR=/tmp/hfa-spike/release/1218_hfa_model_new_dict \
HFA_AUDIO=/tmp/hfa-spike/data/noise.wav \
HFA_REPORT=/tmp/hfa-spike/data/noise.report.json \
./gradlew :composeApp:jvmTest
```

The test skips itself when those variables are unset. Parity on the 20 s smoke
file: **24/24 words across 4 lines within the 20 ms tolerance**, and on the full
"de messiah" track: **423/423 words across 64 lines** (one frame is 10 ms). The
model file is never bundled: it is loaded from disk by path.

The first parity run on the song failed on long lines and exposed a real port
bug: the reference Viterbi walk also consumes frame 0, whose backtrack entry is
still -1, so every path starts with one extra phone pinned to the window start.
The port now does the same.

## Setup

```bash
git clone --depth 1 https://github.com/wolfgitpr/HubertFA /tmp/hfa-spike/HubertFA
curl -fL -o /tmp/hfa-spike/release.zip \
  https://github.com/wolfgitpr/HubertFA/releases/download/v0.0.7/1218_hfa_model_new_dict.zip
unzip -o /tmp/hfa-spike/release.zip -d /tmp/hfa-spike/release
uv venv /tmp/hfa-spike/venv --python 3.12
uv pip install --python /tmp/hfa-spike/venv/bin/python onnxruntime matplotlib "numpy~=1.26.4"
```

`matplotlib` is needed only because HubertFA's `tools/decoder.py` imports its plot
helpers; the audio is decoded by ffmpeg, so no librosa/numba stack is required.

## Run

```bash
/tmp/hfa-spike/venv/bin/python scripts/autosync/hfa_align.py \
  --audio song.mp3 --lrc song.lrc \
  --model-dir /tmp/hfa-spike/release/1218_hfa_model_new_dict \
  --hubertfa-dir /tmp/hfa-spike/HubertFA \
  --lang en --out song.elrc --report song.report.json
```

## Open questions before the port to Kotlin

1. Quality on real songs **without** vocal separation (Composer separates vocals
   first with Mel-Band RoFormer, another ~464 MiB model). Needs a real song.
2. Phone RAM/time with a 396 MiB fp32 graph; ONNX Runtime Android (XNNPACK/NNAPI)
   may not take the whole graph.
3. Languages: `en`/`zh`/`ja` only. Russian needs a different checkpoint.
4. Where the model lives: ~400 MiB download into app storage, or desktop-only
   alignment with the result synced to the phone.

## English post-train checkpoint (the app default)

Composer ships a second, English-only checkpoint on top of v0.0.7: the same graph
post-trained on ~9,400 English songs ("full-H, varied margins, 12000 steps from
big_hubert s17000"). It is served from Composer's model host and listed in
`https://models.composer.dacubeking.com/hubertfa-models-2.json`:

- `hubertfa_pt_fullh_s12000_fp32_webgpu_v2.onnx` — 396 MiB (415 445 072 bytes);
- `hubertfa_v007_cmudict.txt` — 3.2 MiB, byte-identical to the release
  `ds_cmudict-07b.txt` (md5 `e181b82a…c704`);
- same ONNX contract as the release graph (`waveform` → `ph_frame_logits` with
  144 phone classes), so it only needs the phone vocabulary, which is 4 KB of
  metadata and now ships inside the app (`HubertVocab`).

Measured with the same script on the same separated vocals of "de messiah"
(423 words, 64 lines):

| metric | multilingual v0.0.7 | English post-train |
| --- | --- | --- |
| median start error | 72 ms | **60 ms** |
| within 100 ms | 63% | **70%** |
| within 250 ms | 86% | **93%** |
| within 500 ms | 96% | **98%** |
| mean absolute error | 157 ms | **101 ms** |
| p90 | 310 ms | **200 ms** |

The post-train checkpoint is the default in the app. On the first line of a real
song through the Kotlin runner the words land 170 ms earlier (3300 ms vs
3470 ms against a reference start of 3170 ms). Existing installs that only have
the multilingual model keep working: the editor falls back to whatever alignment
checkpoint is installed.

## In the app

The same pipeline is wired into LRC Studio itself:

- **Editor toolbar** — the sparkle button opens the *Auto-sync* sheet: model
  status, the two options, staged progress (audio → vocal separation → lines)
  and the result with a single undo. The default workflow separates the vocal
  first, because that is what the measurements above justify.
- **Settings → Auto-sync** lists both alignment checkpoints with their real
  size on disk, a radio button that picks the one auto-sync uses, per-model
  download with progress and delete, plus the two defaults the sheet starts from
  (separate the vocal, split words into syllables). The sheet shows the same
  list, marks the post-train as *Recommended* and tags each card with its
  languages (EN / 中文 / 日本語).
- Models live in `<app storage>/models/alignment/<model id>/` (`model.onnx` plus
  `dict.txt`) and `<app storage>/models/separator/Kim_Vocal_2.onnx`, and are
  never bundled with the APK. A legacy install with `models/alignment/model.onnx`
  is migrated into the multilingual checkpoint's folder on first start.
- Downloads run in the runner's own scope, so leaving the editor or the settings
  page does not cancel a 400 MB download.
- Android decodes the track with MediaExtractor/MediaCodec to 44.1 kHz stereo
  (16-bit frames first, so a four-minute track costs ~42 MB instead of 85 MB);
  desktop supports WAV only.
- `AutoSyncRunnerTest` runs the whole runner (decode → separate → align →
  syllables) on a real track and prints the first line's word timings.

### Phone memory

The first build that ran separation on the phone died with `OutOfMemoryError`
inside `OnnxTensor.createTensor` (a 48 MB direct buffer for a batch of four
chunks, on top of an 85 MB decoded stereo track and an 85 MB stereo stem, against
a 256 MB heap). Separation now runs one chunk at a time (`batchSize = 1`), writes
straight into one mono accumulator (`separateMono`, verified equal to
`separate().mono()` sample for sample) and the decoded track is scoped to a helper
so it can be collected before alignment; the manifest also declares
`android:largeHeap`. An `OutOfMemoryError` that still slips through is reported in
the sheet instead of killing the process.
