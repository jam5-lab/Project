#!/usr/bin/env python3
"""Run a repeatable CPU-only A/B separation benchmark for PureVideo cloud candidates.

The script deliberately does not select a winner automatically. Listen to both
outputs on the same headphones/speakers and compare speech intelligibility,
music leakage, ambience, and transient/effect preservation.
"""
from __future__ import annotations

import argparse
import json
import os
import platform
import shutil
import subprocess
import sys
import time
from pathlib import Path

UVR_MODEL = "UVR_MDXNET_3_9662.onnx"
DEMUCS_MODEL = "htdemucs"


def run_command(label: str, command: list[str], env: dict[str, str]) -> dict:
    started = time.perf_counter()
    result = subprocess.run(command, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True,
                            env=env, check=False)
    elapsed = time.perf_counter() - started
    if result.returncode:
        raise RuntimeError(
            f"{label} failed (exit {result.returncode}).\n"
            f"{(result.stdout or '')[-5000:]}"
        )
    return {"label": label, "seconds": round(elapsed, 3),
            "command": command, "log_tail": (result.stdout or "")[-1500:]}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True, type=Path,
                        help="One local audio/video file")
    parser.add_argument("--output-dir", type=Path,
                        default=Path("purevideo-ab-results"))
    parser.add_argument("--threads", type=int,
                        default=max(1, os.cpu_count() or 2))
    parser.add_argument("--uvr-model", default=UVR_MODEL,
                        help="audio-separator model filename")
    args = parser.parse_args()

    source = args.input.expanduser().resolve()
    if not source.is_file():
        parser.error(f"Input file does not exist: {source}")
    if args.threads < 1:
        parser.error("--threads must be at least 1")

    audio_separator = shutil.which("audio-separator")
    if not audio_separator:
        parser.error("Install audio-separator; its audio-separator command was not found.")

    output = args.output_dir.expanduser().resolve()
    uvr_dir = output / "uvr_mdxnet_3_9662"
    demucs_dir = output / "demucs_htdemucs"
    uvr_dir.mkdir(parents=True, exist_ok=True)
    demucs_dir.mkdir(parents=True, exist_ok=True)

    # Keep both candidates on CPU with the same thread budget.
    env = os.environ.copy()
    env.update({
        "CUDA_VISIBLE_DEVICES": "",
        "OMP_NUM_THREADS": str(args.threads),
        "MKL_NUM_THREADS": str(args.threads),
        "OPENBLAS_NUM_THREADS": str(args.threads),
    })

    results = [
        run_command("UVR_MDXNET_3_9662", [
            audio_separator, str(source),
            "--model_filename", args.uvr_model,
            "--output_dir", str(uvr_dir),
            "--output_format", "WAV",
        ], env),
        run_command("Demucs htdemucs", [
            sys.executable, "-m", "demucs",
            "--device", "cpu",
            "--jobs", str(args.threads),
            "--two-stems", "vocals",
            "--name", DEMUCS_MODEL,
            "--out", str(demucs_dir),
            str(source),
        ], env),
    ]

    uvr_files = sorted(str(p) for p in uvr_dir.rglob("*.wav"))
    demucs_files = sorted(str(p) for p in demucs_dir.rglob("vocals.wav"))
    if not uvr_files:
        raise RuntimeError("UVR completed but produced no WAV files.")
    if not demucs_files:
        raise RuntimeError("Demucs completed but produced no vocals.wav file.")

    report = {
        "benchmark": "PureVideo cloud model A/B",
        "input": str(source),
        "input_bytes": source.stat().st_size,
        "runtime": {
            "python": sys.version.split()[0],
            "platform": platform.platform(),
            "cpu_threads": args.threads,
            "device": "CPU only",
        },
        "results": results,
        "outputs": {
            "uvr_mdxnet_3_9662": uvr_files,
            "demucs_htdemucs_vocals": demucs_files,
        },
        "decision": None,
        "decision_note": (
            "No automatic quality winner is selected. Listen to both outputs "
            "against the same source and assess speech clarity, music leakage, "
            "ambience, and sound-effect preservation."
        ),
    }
    output.mkdir(parents=True, exist_ok=True)
    report_path = output / "benchmark-report.json"
    report_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))
    print(f"\nReport: {report_path}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError) as exc:
        print(f"Benchmark error: {exc}", file=sys.stderr)
        raise SystemExit(2)
