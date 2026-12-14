# Local Neural TTS

**Local Neural TTS** is a native Kotlin + Jetpack Compose Android application providing a general-purpose offline local HTTP streaming TTS server (`http://127.0.0.1:1212`) and offline voice-engine benchmark suite for low-resource Android hardware (primary target: **TECNO Pop 8 / BG6**, Android 13 Go Edition, Unisoc T606 ARM64, 4 GB RAM, 720×1612).

Any local client or companion app (such as Sae Core) can stream audio chunks or single WAV clips completely offline over HTTP using **sherpa-onnx** and **ONNX Runtime**:

- `GET /health` → HTTP 200 `{"status": "ok"}`
- `POST /tts` → JSON `{"text": "...", "voice": "sae", "rate": 1.0, "pitch": 1.1, "stream": true}`
  - `stream: true` returns `Content-Type: application/x-ndjson` flushing complete 44-byte RIFF WAV clips (`{"audio_base64": "...", "mime_type": "audio/wav"}`) as each phrase finishes.
  - `stream: false` returns `Content-Type: audio/wav` with complete standalone WAV bytes.

---

## Supported Offline TTS Models

All models are downloaded **on user request only** from official `k2-fsa/sherpa-onnx` GitHub Releases (never bundled in the APK):

1. **Model A — Kitten Nano v0.8 INT8 (`kitten-nano-en-v0_8-int8`)**
   - Archive: `https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kitten-nano-en-v0_8-int8.tar.bz2` (~24 MB)
   - Sample rate: `24000 Hz` • 8 English speakers (`Bella`, `Jasper`, `Luna`, `Bruno`, `Rosie`, `Hugo`, `Kiki`, `Leo`)
   - License: **Apache-2.0**

2. **Model B — Kokoro English v0.19 INT8 (`kokoro-int8-en-v0_19`)**
   - Archive: `https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2` (~103 MB)
   - Sample rate: `24000 Hz` • 11 English speakers (`af`, `af_bella`, `af_nicole`, `af_sarah`, `af_sky`, `am_adam`, `am_michael`, `bf_emma`, `bf_isabella`, `bm_george`, `bm_lewis`)
   - License: **Apache-2.0**

3. **Model C — Supertonic-3 INT8 (`sherpa-onnx-supertonic-3-tts-int8-2026-05-11`)**
   - Archive: `https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2` (~129 MB)
   - Architecture: 66M flow-matching + ConvNeXt vocoder (`duration_predictor.int8.onnx`, `text_encoder.int8.onnx`, `vector_estimator.int8.onnx`, `vocoder.int8.onnx`)
   - Sample rate: `44100 Hz` • 10 preset character style vectors (`F1–F5`, `M1–M5`, reference-audio-independent)
   - Inline tags: `<laugh>`, `<breath>`, `<sigh>` • Configurable denoising steps (`GenerationConfig.numSteps`)
   - License: **OpenRAIL-M (Weights) / MIT (Code)**

4. **Model D — MekaHime Amika (`MekaHime/MekaHime_Amika`, GPT-SoVITS v2ProPlus)**
   - Repository: `https://huggingface.co/MekaHime/MekaHime_Amika` (excludes `live2d/*`)
   - Weights & Manifests: `MekaHime_Amika.ckpt`, `MekaHime_Amika.pth`, `character.json`, `references/emotions.json` (69 emotions + `references/*.wav`)
   - Languages: **English (`en`)**, **Japanese (`ja`)**, and **Chinese (`zh`)** using the Chinese reference transcripts
   - Emotion routing: Inline `【happy2】Hello!` prefix or UI selector (automatically falls back to `neutral1` on unknown/missing tags)
   - Runtime note: Because `sherpa-onnx` on Android does not execute raw PyTorch `.ckpt`/`.pth` checkpoints natively, synthesis dispatches to `scripts/gpt_sovits_bridge_server.py` (configurable in **Settings**).

---

## Architecture & Key Safeguards

- **Strict Single-Model Residency (`TtsEngineManager`)**: Protected by a `Mutex` so two models are never loaded simultaneously. Any active `OfflineTts` instance is explicitly released before loading another model.
- **Live Generation RAM Measurement (`PerformanceMonitor`)**: Samples `/proc/self/status` `VmRSS` every 40 ms while synthesizing audio to record `rssBeforeMb`, `rssPeakDuringGenMb`, `rssAfterMb`, `rssDeltaMb`, and peak delta across every model.
- **Low-Memory Defaults**: `minSdk = 26`, `targetSdk = 36`, `arm64-v8a` native ABIs, default **2 CPU threads** (configurable `1–4` in Settings).
- **Native Audio Playback (`AudioPlayer`)**: Streams 16-bit PCM directly through Android `AudioTrack` with Play, Pause, Resume, Stop, Replay, Seek, and Volume controls.
- **Persistent History & Export (`BenchmarkDatabase`, `BenchmarkRepository`)**: Room SQLite v2 (`MIGRATION_1_2`) stores objective metrics (`initTimeMs`, `isColdInit`, `timeToFirstAudioMs`, `synthesisTimeMs`, `audioDurationMs`, `realTimeFactor`, `rssBeforeMb`, `rssPeakDuringGenMb`, `rssAfterMb`, `rssDeltaMb`, `emotionTag`) separately from subjective 1–5 evaluations, with **CSV** and **JSON** export via `FileProvider`.

---

## Model Storage (`.Sae-tts/models`) & Copying Existing Models

Models are stored in **`.Sae-tts/models`** inside app-owned storage (`context.filesDir/.Sae-tts/models/`), with automatic migration from legacy `Android/data/<package>/files/models/` and a **zero-permission SAF "Import Folder"** picker on the **Models** tab.

To copy your existing downloaded models onto your phone without re-downloading, place them in `Internal storage/.Sae-tts/models/` using this exact folder structure, then tap **Import Folder** in the **Models** tab:

```text
Internal storage/.Sae-tts/models/
├── kitten-nano-en-v0_8-int8/
│   ├── model.int8.onnx               (or *.onnx)
│   ├── voices.bin
│   ├── tokens.txt
│   └── espeak-ng-data/               (or lexicon.txt)
├── kokoro-int8-en-v0_19/
│   ├── model.int8.onnx
│   ├── voices.bin
│   ├── tokens.txt
│   └── espeak-ng-data/
├── supertonic-3-tts-int8/
│   ├── duration_predictor.int8.onnx
│   ├── text_encoder.int8.onnx
│   ├── vector_estimator.int8.onnx
│   ├── vocoder.int8.onnx
│   ├── tts.json
│   ├── unicode_indexer.bin
│   └── voice.bin
├── mekahime-amika/
│   ├── MekaHime_Amika.ckpt
│   ├── MekaHime_Amika.pth
│   ├── character.json
│   ├── references/
│   │   ├── emotions.json
│   │   └── *.wav
│   └── references_3_10s/             (optional; auto-generated padded/trimmed 3–10s clips)
└── shared/
    └── lexicon-en-us.txt             (optional)
```

---

## MekaHime_Amika Python Setup & GPT-SoVITS Bridge

1. **Download weights & normalize 3–10s reference clips** (uses `huggingface_hub.snapshot_download` with `ignore_patterns=["live2d/*"]` and creates 3–10s padded/trimmed copies in `references_3_10s/`):
   ```bash
   pip install -r scripts/requirements.txt
   python scripts/setup_mekahime_amika.py --output-dir models/mekahime-amika
   ```
2. **Start upstream GPT-SoVITS `api_v2.py` (port `9881`) and the Amika bridge server (port `9880`)**:
   ```bash
   python scripts/gpt_sovits_bridge_server.py --model-dir models/mekahime-amika --gptsovits-api http://127.0.0.1:9881 --port 9880
   ```
   On USB, run `adb reverse tcp:9880 tcp:9880` (or enter your PC's LAN IP `http://<PC_IP>:9880` in **Settings**).

---

## Build, GitHub Actions CI/CD & Device Installation

### Prerequisites
- Android SDK (API 26–36, NDK/ABI `arm64-v8a` support)
- JDK 17+
- Network access on first build so Gradle task `:app:downloadSherpaOnnxAar` fetches official `sherpa-onnx-1.12.36.aar` into `app/libs/` (`app/.gitignore` excludes `libs/*.aar` so GitHub pushes stay under file-size limits).

### Local Build Commands
```bash
# Run JVM & Robolectric unit tests
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug
```

### Install on Device (TECNO Pop 8 / Android 13)
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## Known Limitations & Verified Facts

1. **Batch Synthesis Only (No True Audio Streaming)**: `sherpa-onnx` `OfflineTts` returns the complete waveform at the end of synthesis rather than progressive PCM chunks. Consequently, `Time to First Audio (TTFA)` equals total `Synthesis Time`.
2. **GPT-SoVITS PyTorch Weights (`.ckpt` / `.pth`)**: Cannot execute inside Android's `sherpa-onnx` C++ runtime natively; `GptSovitsTtsEngine` validates all local files & `references/emotions.json` on-device and routes synthesis to `scripts/gpt_sovits_bridge_server.py`.
3. **No Model-Exposed Phoneme Timestamps**: `sherpa-onnx` `OfflineTts` returns `GeneratedAudio(samples, sampleRate)` without phoneme alignment timestamps.
4. **Memory Telemetry Scope**: `VmRSS` / `VmHWM` values are read directly from `/proc/self/status` when readable by the OS (`N/A` if restricted).

