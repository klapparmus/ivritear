# Hebrewpreter (Pixel 10 · Android AICore · Gemma 4)

Always-on, offline-first native Kotlin live Hebrew interpreter for **Google Pixel 10**.

Listens continuously to spoken Hebrew in the room and plays **Russian** (default) or **English** translations directly into your Bluetooth earbud — even with the screen locked — while ignoring nearby Russian and English speech. Automatically records all conversations locally on-device for **Review**, **Hebrew Vocabulary** building, and **Download / Export** (Anki CSV, Markdown, JSON, and local WAV).

*(The earlier v1.0 web PWA is preserved cleanly in Git history under tag `v1.0-pwa`.)*

## Architecture

- **`:core` (Pure Kotlin JVM module)** — Zero Android dependencies for fast deterministic fake-clock tests:
  - `LiveClauseChunker`: LocalAgreement-2 incremental partial chunker committing on clause breaks or 5 stable words (~1.8 s cap) without waiting for end-of-sentence, flushing tails on 350 ms pauses with anti-repeat watermarks.
  - `HebrewPreFilter` & `TranslationPromptContract`: Filters non-Hebrew locally before calling AICore, and enforces `__IGNORE__` suppression of phonetic non-Hebrew leaks.
  - `SequenceReorderBuffer`, `PlaybackRatePolicy` (`1.00×` / `1.10×` / `1.25×` / `1.40×` Behind, configurable `8.0 s` overload skip), `TtsQueueController` (sessionId fencing + watchdog), `AlwaysOnSessionStateMachine` (always-on + zero-speaker-leak Bluetooth standby/auto-resume), `VocabularyExtractor`, `ConversationExporter`, and `BenchmarkScorer`.
- **`:app` (Android Kotlin + Jetpack Compose)** — `com.klapparmus.hebrewpreter` (`minSdk 31`, `compileSdk 35`):
  - `AiCoreGemma4Translator`: Uses Google's GA **ML Kit GenAI Prompt API** (`com.google.mlkit:genai-prompt:1.0.0`) backed by **Android AICore (Gemma 4 / Gemini Nano 4)** on the Pixel 10 Tensor G5 NPU with `warmup()` and stateless single-turn prompts (zero KV-cache drift).
  - `OnDeviceHebrewRecognizer`: Continuous always-on `createOnDeviceSpeechRecognizer` (`he-IL`, `EXTRA_PREFER_OFFLINE = true`, API 33+ pack check/download, silent auto-restart loop).
  - `InterpreterForegroundService`: `FOREGROUND_SERVICE_TYPE_MICROPHONE` with persistent lock-screen **Turn Off** notification.
  - `BluetoothRouteGuard` & `AndroidTtsAdapter`: Enforces offline local `ru-RU`/`en-US` TTS over A2DP/LE Audio (`USAGE_MEDIA`), immediately blocking speaker playback on Bluetooth disconnect and auto-resuming fresh audio on reconnect.
  - `LocalConversationStore` & `SessionAudioRecorder`: Saves every conversation and extracted vocabulary word locally under app-private storage with one-tap **Save to Downloads (`Downloads/Hebrewpreter/`)** and **Share Sheet** export (Anki CSV, Markdown, JSON, WAV).

## Pixel 10 One-Time Setup

1. **Install APK**: Download `hebrewpreter-debug-apk` from GitHub Actions or build locally with `./gradlew :app:assembleDebug` and install via `adb install app/build/outputs/apk/debug/app-debug.apk`.
2. **Android AICore (Gemma 4 / Gemini Nano)**: Ensure Pixel 10 has a locked bootloader and updated **Android AICore** (from Play Store / AICore Developer Preview). Tap **Download** in Hebrewpreter's Setup Gate if prompted.
3. **Offline Hebrew ASR (`he-IL`)**: Tap **Install Pack** in Setup Gate (or enable Hebrew under *Settings → System → Languages → On-device speech recognition*).
4. **Offline Russian / English TTS Voices**: Tap **TTS Settings** in Setup Gate and verify offline voice data is installed for Russian (`ru-RU`) and/or English (`en-US`).
5. **Connect Bluetooth Earbud** and tap **Turn On Always-On Listening**. Hebrewpreter stays listening until you tap **Turn Off**.

## Build & Verify

```bash
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug --no-daemon
```
