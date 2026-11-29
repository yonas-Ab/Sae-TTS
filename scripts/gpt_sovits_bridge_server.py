#!/usr/bin/env python3
"""
GPT-SoVITS v2ProPlus Bridge Server for Sae TTS Benchmark (MekaHime_Amika).

Why this bridge exists:
Android's sherpa-onnx runtime does not support raw PyTorch .ckpt/.pth GPT-SoVITS
v2ProPlus checkpoints natively on-device. Run this server in your GPT-SoVITS Python
environment (on your PC over LAN or via `adb reverse tcp:9880 tcp:9880`) so the
Android app can benchmark MekaHime_Amika with real emotion routing and RAM telemetry.
"""

from __future__ import annotations

import argparse
import io
import json
import os
import re
import time
from pathlib import Path
from typing import Any

import psutil
from fastapi import FastAPI, HTTPException, Response
from pydantic import BaseModel
import requests

EMOTION_TAG_RE = re.compile(r"^\s*【([^】]+)】\s*(.*)$", re.DOTALL)


class SynthesizeRequest(BaseModel):
    text: str
    text_lang: str = "en"  # en, ja, zh
    emotion_tag: str | None = None
    speed: float = 1.0


def load_emotions_manifest(model_dir: Path) -> dict[str, dict[str, str]]:
    emotions_path = model_dir / "references" / "emotions.json"
    if not emotions_path.exists():
        return {}
    raw = json.loads(emotions_path.read_text(encoding="utf-8"))
    parsed: dict[str, dict[str, str]] = {}
    if isinstance(raw, dict):
        for tag, value in raw.items():
            if isinstance(value, dict):
                wav = (
                    value.get("ref_wav")
                    or value.get("wav")
                    or value.get("audio")
                    or value.get("audio_path")
                    or value.get("path")
                    or ""
                )
                prompt = (
                    value.get("prompt_text")
                    or value.get("text")
                    or value.get("transcript")
                    or ""
                )
                lang = value.get("prompt_lang") or value.get("lang") or "zh"
                parsed[tag] = {"wav": str(wav), "prompt_text": str(prompt), "prompt_lang": str(lang)}
            elif isinstance(value, str):
                parsed[tag] = {"wav": value, "prompt_text": "", "prompt_lang": "zh"}
    return parsed


def resolve_emotion_and_text(
    raw_text: str,
    explicit_emotion: str | None,
    manifest: dict[str, dict[str, str]],
) -> tuple[str, str, dict[str, str]]:
    clean_text = raw_text.strip()
    tag = (explicit_emotion or "").strip()

    match = EMOTION_TAG_RE.match(clean_text)
    if match:
        parsed_tag = match.group(1).strip()
        clean_text = match.group(2).strip()
        if parsed_tag:
            tag = parsed_tag

    if not tag or tag not in manifest:
        tag = "neutral1" if "neutral1" in manifest else next(iter(manifest.keys()), "neutral1")

    entry = manifest.get(tag, {"wav": "", "prompt_text": "", "prompt_lang": "zh"})
    return tag, clean_text, entry


def resolve_reference_wav_path(model_dir: Path, rel_or_name: str) -> Path:
    norm_dir = model_dir / "references_3_10s"
    candidate_name = Path(rel_or_name).name
    if (norm_dir / candidate_name).exists():
        return norm_dir / candidate_name
    direct = model_dir / rel_or_name
    if direct.exists():
        return direct
    in_refs = model_dir / "references" / candidate_name
    if in_refs.exists():
        return in_refs
    raise FileNotFoundError(f"Reference WAV not found for '{rel_or_name}' in {model_dir}")


def create_app(model_dir: Path, gptsovits_api_url: str) -> FastAPI:
    app = FastAPI(title="MekaHime Amika GPT-SoVITS Bridge")
    manifest = load_emotions_manifest(model_dir)
    ckpt_path = (model_dir / "MekaHime_Amika.ckpt").resolve()
    pth_path = (model_dir / "MekaHime_Amika.pth").resolve()

    @app.get("/health")
    def health() -> dict[str, Any]:
        proc = psutil.Process(os.getpid())
        return {
            "status": "ok",
            "model": "MekaHime_Amika",
            "ckpt_exists": ckpt_path.exists(),
            "pth_exists": pth_path.exists(),
            "emotions_count": len(manifest),
            "bridge_rss_mb": round(proc.memory_info().rss / (1024 * 1024), 2),
        }

    @app.get("/emotions")
    def emotions() -> dict[str, Any]:
        return {"count": len(manifest), "emotions": list(manifest.keys())}

    @app.post("/synthesize")
    def synthesize(req: SynthesizeRequest) -> Response:
        if not ckpt_path.exists() or not pth_path.exists():
            raise HTTPException(status_code=500, detail="MekaHime_Amika .ckpt/.pth weights not found.")

        tag, clean_text, entry = resolve_emotion_and_text(req.text, req.emotion_tag, manifest)
        if not clean_text:
            raise HTTPException(status_code=400, detail="Text after stripping emotion tag is empty.")

        ref_wav = resolve_reference_wav_path(model_dir, entry["wav"])
        prompt_text = entry.get("prompt_text", "")
        prompt_lang = entry.get("prompt_lang", "zh")
        text_lang = req.text_lang if req.text_lang in ("en", "ja", "zh") else "en"

        proc = psutil.Process(os.getpid())
        rss_before_mb = proc.memory_info().rss / (1024 * 1024)
        t0 = time.perf_counter()

        # Switch GPT & SoVITS weights on upstream GPT-SoVITS api_v2.py
        requests.get(
            f"{gptsovits_api_url}/set_gpt_weights",
            params={"weights_path": str(ckpt_path)},
            timeout=60,
        ).raise_for_status()
        requests.get(
            f"{gptsovits_api_url}/set_sovits_weights",
            params={"weights_path": str(pth_path)},
            timeout=60,
        ).raise_for_status()

        tts_resp = requests.post(
            f"{gptsovits_api_url}/tts",
            json={
                "text": clean_text,
                "text_lang": text_lang,
                "ref_audio_path": str(ref_wav),
                "prompt_text": prompt_text,
                "prompt_lang": prompt_lang,
                "speed_factor": max(0.5, min(2.0, req.speed)),
                "media_type": "wav",
            },
            timeout=120,
        )
        tts_resp.raise_for_status()
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        rss_after_mb = proc.memory_info().rss / (1024 * 1024)

        return Response(
            content=tts_resp.content,
            media_type="audio/wav",
            headers={
                "X-Emotion-Resolved": tag,
                "X-Ref-Wav": ref_wav.name,
                "X-Synth-Ms": str(elapsed_ms),
                "X-Server-Rss-Before-Mb": f"{rss_before_mb:.2f}",
                "X-Server-Rss-After-Mb": f"{rss_after_mb:.2f}",
            },
        )

    return app


if __name__ == "__main__":
    import uvicorn

    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", type=Path, default=Path("models/mekahime-amika"))
    parser.add_argument("--gptsovits-api", type=str, default="http://127.0.0.1:9881")
    parser.add_argument("--host", type=str, default="0.0.0.0")
    parser.add_argument("--port", type=int, default=9880)
    args = parser.parse_args()

    uvicorn.run(create_app(args.model_dir.resolve(), args.gptsovits_api.rstrip("/")), host=args.host, port=args.port)
