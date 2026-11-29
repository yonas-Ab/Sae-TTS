#!/usr/bin/env python3
"""
One-time offline ONNX export helper for MekaHime_Amika (GPT-SoVITS v2ProPlus).

Why this exists:
Hugging Face (MekaHime/MekaHime_Amika) distributes raw PyTorch .ckpt/.pth state_dict weights.
Android executes models completely offline via ONNX Runtime without Python or any internet/bridge server.
Run this script once inside your local GPT-SoVITS environment to produce `onnx/` inside
`models/mekahime-amika/onnx/`, then copy `mekahime-amika/` to `Internal storage/.Sae-tts/models/`
and tap "Import Folder" in Sae TTS Benchmark.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path


def generate_symbols_and_zh_pinyin(onnx_dir: Path, gpt_sovits_root: Path | None) -> None:
    symbols_out = onnx_dir / "symbols.json"
    zh_pinyin_out = onnx_dir / "zh_pinyin.json"

    if gpt_sovits_root is not None and (gpt_sovits_root / "GPT_SoVITS").is_dir():
        sys.path.insert(0, str(gpt_sovits_root))
        try:
            from GPT_SoVITS.text.symbols2 import symbols as v2_symbols  # type: ignore

            symbols_out.write_text(json.dumps(list(v2_symbols), ensure_ascii=False), encoding="utf-8")
            print(f"Wrote {len(v2_symbols)} GPT-SoVITS v2 symbols to {symbols_out}")
        except Exception as exc:
            print(f"Warning: could not import GPT_SoVITS.text.symbols2 ({exc})")

    try:
        from pypinyin import Style, pinyin  # type: ignore

        zh_map: dict[str, list[str]] = {}
        for codepoint in range(0x4E00, 0x9FFF + 1):
            ch = chr(codepoint)
            initials = pinyin(ch, style=Style.INITIALS, strict=False, errors="ignore")
            finals = pinyin(ch, style=Style.FINALS_TONE3, neutral_tone_with_five=True, strict=False, errors="ignore")
            if finals and finals[0] and finals[0][0]:
                init = initials[0][0] if (initials and initials[0] and initials[0][0]) else ""
                fin = finals[0][0]
                phones = [p for p in (init, fin) if p]
                if phones:
                    zh_map[ch] = phones
        zh_pinyin_out.write_text(json.dumps(zh_map, ensure_ascii=False), encoding="utf-8")
        print(f"Wrote {len(zh_map)} offline Hanzi->pinyin mappings to {zh_pinyin_out}")
    except ImportError:
        print("Note: install `pypinyin` to emit offline zh_pinyin.json for Chinese reference transcripts.")


def run_gpt_sovits_onnx_export(
    model_dir: Path,
    gpt_sovits_root: Path,
    cnhubert_dir: Path | None,
    bert_dir: Path | None,
) -> None:
    onnx_dir = model_dir / "onnx"
    onnx_dir.mkdir(parents=True, exist_ok=True)

    ckpt_path = model_dir / "MekaHime_Amika.ckpt"
    pth_path = model_dir / "MekaHime_Amika.pth"
    if not ckpt_path.exists() or not pth_path.exists():
        raise FileNotFoundError(f"Expected MekaHime_Amika.ckpt and .pth inside {model_dir}")

    export_script = gpt_sovits_root / "GPT_SoVITS" / "onnx_export.py"
    if not export_script.exists():
        alt_script = gpt_sovits_root / "export_onnx.py"
        if alt_script.exists():
            export_script = alt_script
        else:
            raise FileNotFoundError(
                f"Could not find GPT_SoVITS/onnx_export.py or export_onnx.py under {gpt_sovits_root}"
            )

    cmd = [
        sys.executable,
        str(export_script),
        "--gpt_path",
        str(ckpt_path),
        "--sovits_path",
        str(pth_path),
        "--output_dir",
        str(onnx_dir),
    ]
    if cnhubert_dir is not None:
        cmd.extend(["--cnhubert_base_path", str(cnhubert_dir)])
    if bert_dir is not None:
        cmd.extend(["--bert_path", str(bert_dir)])

    print("Running:", " ".join(cmd))
    subprocess.run(cmd, cwd=str(gpt_sovits_root), check=True)
    generate_symbols_and_zh_pinyin(onnx_dir, gpt_sovits_root)

    expected = [
        "cnhubert.onnx",
        "t2s_encoder.onnx",
        "t2s_first_stage_decoder.onnx",
        "t2s_stage_decoder.onnx",
        "vits.onnx",
        "symbols.json",
    ]
    print("\nOffline Android onnx/ bundle summary:")
    for name in expected:
        p = onnx_dir / name
        status = f"OK ({p.stat().st_size / (1024 * 1024):.1f} MB)" if p.exists() else "MISSING"
        print(f"  - onnx/{name}: {status}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Export MekaHime_Amika .ckpt/.pth into offline Android ONNX bundle.")
    parser.add_argument("--model-dir", type=Path, default=Path("models/mekahime-amika"))
    parser.add_argument("--gpt-sovits-root", type=Path, required=True, help="Path to local GPT-SoVITS repo")
    parser.add_argument("--cnhubert-dir", type=Path, default=None, help="Path to chinese-hubert-base")
    parser.add_argument("--bert-dir", type=Path, default=None, help="Path to chinese-roberta-wwm-ext-large")
    parser.add_argument("--push-android", action="store_true", help="Push onnx/ to /sdcard/.Sae-tts/models/mekahime-amika/onnx")
    args = parser.parse_args()

    model_dir = args.model_dir.resolve()
    run_gpt_sovits_onnx_export(
        model_dir=model_dir,
        gpt_sovits_root=args.gpt_sovits_root.resolve(),
        cnhubert_dir=args.cnhubert_dir.resolve() if args.cnhubert_dir else None,
        bert_dir=args.bert_dir.resolve() if args.bert_dir else None,
    )

    if args.push_android:
        target = "/sdcard/.Sae-tts/models/mekahime-amika/onnx"
        subprocess.run(["adb", "shell", "mkdir", "-p", target], check=True)
        subprocess.run(["adb", "push", str(model_dir / "onnx") + "/.", target], check=True)
        print(f"Pushed offline ONNX bundle to {target}")


if __name__ == "__main__":
    main()
