#!/usr/bin/env python3
"""
Download and prepare MekaHime/MekaHime_Amika (GPT-SoVITS v2ProPlus) for Sae TTS Benchmark.

- Uses huggingface_hub.snapshot_download with ignore_patterns=["live2d/*"] so only
  voice weights, character.json, references/emotions.json, and references/*.wav are fetched.
- Inspects every reference WAV duration and creates padded/trimmed 3-10s copies inside
  references_3_10s/ (preserving original references/*.wav intact) for GPT-SoVITS stability.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import wave
from pathlib import Path
from typing import Any

from huggingface_hub import snapshot_download
import numpy as np
import soundfile as sf

REPO_ID = "MekaHime/MekaHime_Amika"
DEFAULT_OUTPUT_DIR = Path("models") / "mekahime-amika"
MIN_REF_SECONDS = 3.0
MAX_REF_SECONDS = 10.0
PAD_TARGET_SECONDS = 3.2
TRIM_TARGET_SECONDS = 9.8


def measure_wav_duration(wav_path: Path) -> float:
    with wave.open(str(wav_path), "rb") as wf:
        frames = wf.getnframes()
        rate = wf.getframerate()
        return frames / float(rate) if rate > 0 else 0.0


def normalize_reference_clip(src_wav: Path, dst_wav: Path) -> tuple[float, float, str]:
    data, sr = sf.read(str(src_wav), dtype="float32")
    if data.ndim > 1:
        data = np.mean(data, axis=1)

    orig_dur = len(data) / float(sr) if sr > 0 else 0.0
    action = "kept"
    out = data

    if orig_dur < MIN_REF_SECONDS and sr > 0:
        target_len = int(PAD_TARGET_SECONDS * sr)
        pad_total = max(0, target_len - len(data))
        pad_left = int(0.15 * sr)
        pad_right = max(0, pad_total - pad_left)
        out = np.pad(data, (pad_left, pad_right), mode="constant", constant_values=0.0)
        action = f"padded({orig_dur:.2f}s->{len(out)/sr:.2f}s)"
    elif orig_dur > MAX_REF_SECONDS and sr > 0:
        target_len = int(TRIM_TARGET_SECONDS * sr)
        fade_len = min(int(0.05 * sr), target_len // 10)
        out = data[:target_len].copy()
        if fade_len > 0:
            out[-fade_len:] *= np.linspace(1.0, 0.0, fade_len, dtype=np.float32)
        action = f"trimmed({orig_dur:.2f}s->{len(out)/sr:.2f}s)"

    dst_wav.parent.mkdir(parents=True, exist_ok=True)
    sf.write(str(dst_wav), out, sr, subtype="PCM_16")
    new_dur = len(out) / float(sr) if sr > 0 else 0.0
    return orig_dur, new_dur, action


def extract_wav_relpath(entry: Any) -> str | None:
    if isinstance(entry, str):
        return entry
    if isinstance(entry, dict):
        for key in ("ref_wav", "wav", "audio", "audio_path", "file", "path"):
            val = entry.get(key)
            if isinstance(val, str) and val.strip():
                return val.strip()
    return None


def prepare_references(model_dir: Path) -> None:
    refs_dir = model_dir / "references"
    emotions_file = refs_dir / "emotions.json"
    norm_dir = model_dir / "references_3_10s"

    short_count = 0
    long_count = 0
    ok_count = 0

    for wav_path in sorted(refs_dir.glob("*.wav")):
        dur = measure_wav_duration(wav_path)
        if dur < MIN_REF_SECONDS:
            short_count += 1
        elif dur > MAX_REF_SECONDS:
            long_count += 1
        else:
            ok_count += 1
        normalize_reference_clip(wav_path, norm_dir / wav_path.name)

    print(
        f"Reference WAV inspection: {ok_count} in 3-10s window, "
        f"{short_count} <3s (padded), {long_count} >10s (faded/trimmed into {norm_dir.name}/)."
    )

    if emotions_file.exists():
        data = json.loads(emotions_file.read_text(encoding="utf-8"))
        print(f"Verified references/emotions.json with {len(data)} entries.")
        if "neutral1" not in data:
            print("Warning: 'neutral1' key was not found in emotions.json.")
    else:
        print("Warning: references/emotions.json not found.")


def push_to_android(model_dir: Path, android_dir: str) -> None:
    print(f"Pushing {model_dir} to Android path {android_dir} via adb...")
    subprocess.run(["adb", "shell", "mkdir", "-p", android_dir], check=True)
    subprocess.run(["adb", "push", str(model_dir) + "/.", android_dir], check=True)
    print("ADB push complete.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Download MekaHime/MekaHime_Amika voice files.")
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=DEFAULT_OUTPUT_DIR,
        help="Target directory for voice model files (default: models/mekahime-amika)",
    )
    parser.add_argument(
        "--push-android",
        action="store_true",
        help="Push downloaded files to /sdcard/.Sae-tts/models/mekahime-amika via adb",
    )
    args = parser.parse_args()

    target_dir: Path = args.output_dir.resolve()
    target_dir.mkdir(parents=True, exist_ok=True)

    print(f"Downloading {REPO_ID} (excluding live2d/*) into {target_dir} ...")
    snapshot_download(
        repo_id=REPO_ID,
        local_dir=str(target_dir),
        ignore_patterns=["live2d/*"],
        resume_download=True,
    )

    required = [
        target_dir / "MekaHime_Amika.ckpt",
        target_dir / "MekaHime_Amika.pth",
        target_dir / "character.json",
        target_dir / "references" / "emotions.json",
    ]
    missing = [str(p.relative_to(target_dir)) for p in required if not p.exists()]
    if missing:
        raise FileNotFoundError(f"Missing required files after download: {missing}")

    prepare_references(target_dir)

    if args.push_android:
        push_to_android(target_dir, "/sdcard/.Sae-tts/models/mekahime-amika")

    print("MekaHime_Amika setup completed successfully.")


if __name__ == "__main__":
    main()
