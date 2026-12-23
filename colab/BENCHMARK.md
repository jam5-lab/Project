# PureVideo cloud model A/B benchmark

This benchmark compares the two cloud candidates on the **same input**:

- **UVR_MDXNET_3_9662** through `audio-separator`.
- **Demucs htdemucs** through the Demucs CPU CLI.

It is intentionally CPU-only and records wall-clock runtime plus exact output paths
in `benchmark-report.json`. It does **not** claim that one model is better based
on runtime or file size, and it does not change the Android/local engine.

## Install

Use a clean Python environment. Install FFmpeg separately and ensure it is on PATH.

```bash
python -m pip install --upgrade audio-separator demucs
```

## Run

Use a media sample that contains dialogue, background music, and sound effects.
Only use media that you own or are authorized to process.

```bash
python colab/benchmark_models.py --input "/path/to/test-video.mp4" --threads 4
```

The script writes:

- `purevideo-ab-results/uvr_mdxnet_3_9662/` — UVR output stems.
- `purevideo-ab-results/demucs_htdemucs/` — Demucs vocal stem.
- `purevideo-ab-results/benchmark-report.json` — elapsed times, environment, and output paths.

## How to decide the winner

Listen to both outputs using the same playback level and equipment. Score each
sample from 1 (poor) to 5 (excellent) for:

1. Dialogue intelligibility and naturalness.
2. Residual music leakage.
3. Preservation of ambience and non-musical sound effects.
4. Artifacts, warbling, and missing consonants.

Repeat with several short samples: speech over quiet music, dense music under
dialogue, and dialogue with prominent effects. Keep the original source and both
outputs for each sample. Select a cloud default only after the listening review;
a speed advantage alone is not a quality win.

## Important

- This is a **benchmark harness**, not a deployed cloud service.
- Model downloads may occur on first run; cache them between benchmark runs.
- Both candidates run on CPU with the same thread limit. Actual cloud performance
  will depend on the eventual server CPU, memory, concurrency, and storage.
- The existing Colab prototype still uses Demucs htdemucs. This benchmark does
  not switch its production/default model automatically.
- No audio is uploaded by this script; inference runs on the machine where it is
  executed.
