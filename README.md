<p align="center">
  <img src="app_icon_512.png" width="128" height="128" alt="LumenSub NPU Logo" />
</p>

<h1 align="center">LumenSub NPU</h1>

<p align="center">
  <strong>End-to-End On-Device Android Real-Time Subtitle Translator</strong><br/>
  Powered by <strong>Qualcomm Snapdragon Hexagon NPU (<code>ggml-hexagon</code>)</strong> + <strong>Ledger KV Compaction</strong> + <strong>Sherpa-ONNX (SenseVoice + Silero VAD)</strong>
</p>

<p align="center">
  <a href="https://github.com/fangzny1/LumenSub-NPU/releases">Download APK (All-in-One ARM64)</a> •
  <a href="https://github.com/fangzny1/llama.cpp-nanbeige-ledger">Modded llama.cpp (Ledger)</a> •
  <a href="https://github.com/fangzny1/win_subtitle">Windows Inspiration (win_subtitle)</a>
</p>

---

## ✨ Why LumenSub NPU?

Most mobile live-subtitle apps either rely purely on paid cloud APIs (high latency, ongoing cost, no offline mode) or run slow CPU models that overheat and mistranslate character names.

**LumenSub NPU** runs the entire pipeline **locally on your unrooted Android phone** — capturing internal system audio, segmenting speech, transcribing, and streaming translations on the **Snapdragon Hexagon NPU** — while also supporting **optional Cloud OpenAI-compatible APIs** and **switchable Glossary Presets** right inside the floating subtitle window.

### Key Features
- **Zero Root / Zero Termux / Zero Shizuku**: Bundles native `llama-server` + `libggml-hexagon.so` + `libggml-htp-v73/v75/v79/v81.so` (Snapdragon 8 Gen 2 / 8 Gen 3 / 8 Elite / 8 Elite Gen 5) with automatic CPU fallback.
- **All-in-One Release APK**: Ships with **Silero VAD + SenseVoice int8** (`auto / ja / en / zh / ko / yue`) built directly into APK assets (zero-copy `noCompress`) — install the APK, import any GGUF (or add a cloud API), and go.
- **1K–8K Context + Auto Ledger Compaction**: On Snapdragon 8 Gen 3 (`v75`, ~3.5 GiB single-session IOVA limit), selecting **6K–8K** with Nanbeige automatically enables `LLAMA_LEDGER=1` so 8K context fits cleanly on NPU.
- **Ultra-Low-Latency Simultaneous Pipeline**:
  - 3-stage parallel threads (`AudioPlaybackCapture` + `Silero VAD` → `SenseVoice ASR` → `NPU Streaming Translator`)
  - **Speculative Interim Translation**: Translates mid-sentence while the speaker is talking, with 0ms draft reuse if the final segment matches
  - **Per-Model Config & Anti-Repeat**: Configurable DRY loop penalty, hard streaming loop circuit-breaker, thinking level (`Off [default] / Low / Medium / Auto`), and short-fragment noise filter
- **Resizable, Rotation-Safe Floating Overlay**:
  - Drag top bar to move, drag bottom-right `◢` handle to freely resize (remembers portrait & landscape layouts independently — never goes off-screen on rotation)
  - One-tap **Bilingual / Translated-only / Original-only** toggle
  - Toggleable **Scrollable History Mode** + one-tap **`.txt` Export** to `/sdcard/Download/`
  - Inline scrollable **`📚▾` Glossary Dropdown** to switch anime/game/domain term cards mid-video
- **Multi-Model Manager (Local GGUF + Cloud API)**:
  - Import local `.gguf` files via Android system file picker, manage multiple models with per-model settings, or use any OpenAI-compatible Cloud API (with optional custom `reasoning.effort` toggle)
  - Built-in recommended model cards with direct Hugging Face links and smart duplicate detection
- **Cloud AI + Exa Glossary Generator**: Generate compact `Original -> Translation` term cards via any OpenAI-compatible LLM + optional Exa web search, stored locally in SQLite.
- **Full Multilingual UI (i18n)**: **English / 简体中文 / 日本語** (auto-follows system locale, instant in-app switch).

---

## 📊 Verified On-Device Benchmarks (Unrooted Nubia Z60 Ultra · Snapdragon 8 Gen 3)

| Model (`HTP0` Hexagon v75 NPU) | Context | Load Time | Prefill | Decode | 2-Line JA→ZH Total |
|---|---:|---:|---:|---:|---:|
| `Nanbeige4.3-3B-Uncensored-Q4_K_M` (CPU `-t 6`, thermal) | 1K | 10.36s | 10.95 tok/s | 3.52 tok/s | 25.07s |
| **`Nanbeige4.3-3B-Uncensored-Q4_K_M` (NPU `HTP0`)** | **4K** | **5.46s** | **427.5 tok/s** (`pp128`: **629.8**) | **10.95 tok/s** | **3.12s** |
| **`Nanbeige4.3-3B-Uncensored-Q4_K_M` (NPU `HTP0` + Ledger)** | **8K** | **5.23s** | **426.4 tok/s** | **11.53 tok/s** | **2.98s** |
| **`GalTransl-v4-4B-2601-Q5_K_S` (NPU `HTP0`, Qwen3-4B)** | **2K** | **8.27s** | **1,152.5 tok/s** | **15.57 tok/s** | **1.43s** (~0.14s TTFT) |

---

## 🚀 Quick Start (All-in-One Release APK)

1. Download **`LumenSub-NPU-v0.1.0-arm64-all-in-one.apk`** from [GitHub Releases](https://github.com/fangzny1/LumenSub-NPU/releases) and install on an **Android 10+ ARM64** device.
2. Open **LumenSub NPU** → tap **Manage** on the Active Model card:
   - **Local NPU mode**: Download a GGUF model (such as [GalTransl-v4-4B-2601](https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601) for JP→ZH or [Nanbeige4.3-3B-GGUF](https://huggingface.co/Nanbeige/Nanbeige4.3-3B-GGUF) for general multilingual) and tap **Add Local GGUF** to pick it via the system file picker.
   - **Cloud API mode**: Tap **Add Cloud API** and enter your OpenAI-compatible Base URL, API Key, and model name.
3. Grant **Overlay**, **All Files**, and **Audio/Notification** permissions (under Advanced if needed).
4. Tap **Start Live Subtitle**, accept the Android internal audio capture prompt, and start playing any video, anime, livestream, or game!

---

## 🛠️ Building from Source

Large prebuilt binaries and ONNX models are excluded from Git. To build the all-in-one APK locally:

1. **Sherpa-ONNX Android AAR**: Download `sherpa-onnx-1.13.8.aar` from [k2-fsa/sherpa-onnx releases](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.8) and place it at:
   `android/app/libs/sherpa-onnx-1.13.8.aar`
2. **ASR + VAD Models**: Place `silero_vad.onnx`, `model.int8.onnx` ([SenseVoice int8](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17)), and `tokens.txt` into:
   `android/app/src/main/assets/asr/`
3. **Snapdragon NPU `llama.cpp` Binaries**: Cross-compile [fangzny1/llama.cpp-nanbeige-ledger](https://github.com/fangzny1/llama.cpp-nanbeige-ledger) using `ghcr.io/snapdragon-toolchain/arm64-android:v0.8` (`-DGGML_HEXAGON=ON -DGGML_BACKEND_DL=ON`), rename `llama-server` to `libllama_server.so`, and place all `.so` files (including `libggml-hexagon.so` and `libggml-htp-v*.so`) in:
   `android/app/src/main/jniLibs/arm64-v8a/`
4. Build the Release APK:
   ```bash
   flutter pub get
   flutter build apk --release --target-platform android-arm64
   ```

---

## 🙏 Credits & Licenses

- [llama.cpp](https://github.com/ggml-org/llama.cpp) (`ggml-hexagon` Snapdragon HTP backend) & [llama.cpp-nanbeige-ledger](https://github.com/fangzny1/llama.cpp-nanbeige-ledger)
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) / [SenseVoice](https://github.com/FunAudioLLM/SenseVoice) / [Silero VAD](https://github.com/snakers4/silero-vad)
- Recommended third-party models retain their own licenses (e.g., SakuraLLM / GalTransl models are **CC BY-NC-SA 4.0** — non-commercial personal study only).
- App source code is licensed under the **MIT License**.
