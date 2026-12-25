# SkyTap — Talk, it taps.

**SkyTap** is an open-source, model-agnostic voice-and-screen AI agent for **Android phones** (Android 10 / API 29+), inspired by OpenAI Skydive and [Freefall](https://github.com/walidboulanouar/freefall) and engineered from the ground up for mobile touchscreens.

It runs **100% standalone on the phone** with no companion PC required: bring your own API key (Google Gemini, OpenAI, Anthropic Claude, OpenRouter, or a local/LAN Ollama server), or try it immediately with zero keys and zero permissions in **Offline Demo** mode.

## Features

- **Native Android Accessibility + Touch Execution** (`SkyTapAccessibilityService`):
  - Builds a numbered `#N` interactive UI table so models can act on semantic elements (`press #N`, `type #N "..."`, `scroll #N down`) with fallback to pixel gestures (`tap`, `double_tap`, `long_press`, `swipe`, `scroll`).
  - Global Android navigation (`back`, `home`, `recents`, `notifications`, `quick_settings`) and app/URL launching (`open "WhatsApp"`, `open "https://..."`).
- **Floating Companion Overlay** (`FloatingCompanionService` + `OverlayCanvasView`):
  - Draggable companion orb with live visual states (`Idle`, `Listening`, `Thinking`, `Acting`, `Confirming`, `Guiding`, `Paused`, `Error`, `Done`).
  - One-tap **Push-to-Talk** via Android's on-device `SpeechRecognizer` (streaming partial transcripts, zero STT API key required).
  - Floating **STOP** pill whenever SkyTap is active + **Confirmation Countdown Pill** (`Cancel` / `Confirm Now`, auto-cancels in 30 s).
- **Four Modes**:
  - **Dry-run (default)**: Plans and animates tap ripples on screen, touches nothing.
  - **Assist**: Accessibility-first actions, asks before risky steps.
  - **Touch**: Full touch/gesture control (explicit opt-in in Settings).
  - **Guide**: Explains, circles, highlights, and points on screen — refuses every mutating command in both the safety gate and executor.
- **Instant Commands (< 1 ms, no model call)**:
  - `"scroll down"`, `"scroll up a bit"`, `"again"`, `"a little more"`, `"go back"`, `"home"`, `"recent apps"`, `"notifications"`, `"quick settings"`, `"open Spotify"`, `"open github.com"`.
- **Change-Gated Screen Vision** (`ScreenCaptureService`):
  - Uses `MediaProjection` downscaled to ≤1080 px, skips unchanged frames, paints black rectangles over every detected password field before JPEG encoding, and refuses frames when a password manager is foregrounded.
- **Security & Privacy Enforced in Code**:
  - **Hardware Kill Switch**: Press **Volume Up + Volume Down** together (or double-tap Volume Down) anytime to halt immediately.
  - **Always-Ask Floor**: Passwords, OTPs, credit cards, logins, payments/UPI/checkout, and uninstall/wipe actions *always* confirm — even if confirmations are turned off.
  - **Encrypted Key Vault**: BYOK API keys are encrypted with AES-256-GCM inside `AndroidKeyStore`, never logged, and scrubbed from all provider errors.
  - **Zero-Leak Redacted History**: Typed text never reaches logs or history (`[typed N chars: password|card|code|text]`). Zero remote telemetry.
  - **Private Mode & Per-App Notes**: Optionally lock SkyTap to one Android package, and attach app-specific instructions scoped to that app alone.

## Architecture

```text
skytap/
├── core/                                      # Pure Kotlin JVM library (fast offline unit tests)
│   └── src/main/kotlin/com/skytap/core/
│       ├── model/Models.kt                    # Modes, UiElement, ScreenFrame, Config, 6-clock telemetry
│       ├── commands/Command.kt                # Mobile command grammar + redacted summaries
│       ├── commands/CommandParser.kt          # Lenient incremental StreamingLineParser
│       ├── instant/InstantCommands.kt         # Zero-latency mobile command matcher
│       ├── safety/Redactor.kt                 # Typed-text redaction, API key scrubbing, password managers
│       ├── safety/SafetyGate.kt               # Guide lock, hard deny, always-ask floor, fast path
│       ├── providers/                         # Thin OkHttp SSE streaming adapters (no vendor SDKs)
│       │   ├── PlannerProvider.kt             # Interface + compact PromptBuilder
│       │   ├── DemoProvider.kt                # Offline scripted demo provider
│       │   ├── OpenAiStreamProvider.kt        # OpenAI, OpenRouter, Ollama, OpenAI-compatible
│       │   ├── GeminiStreamProvider.kt        # Google Gemini SSE
│       │   ├── AnthropicStreamProvider.kt     # Anthropic Messages SSE
│       │   └── ProviderFactory.kt
│       └── agent/AgentLoop.kt                 # Streaming line-by-line execution loop
└── app/                                       # Native Android app (Kotlin + Jetpack Compose M3)
    └── src/main/kotlin/com/skytap/mobile/
        ├── data/SecureKeyStore.kt             # AndroidKeyStore AES-GCM vault + JSONL local history
        ├── service/SkyTapAccessibilityService.kt
        ├── service/ScreenCaptureService.kt    # Change-gated MediaProjection + password blackout
        ├── service/ProjectionPermissionActivity.kt
        ├── voice/VoiceManager.kt              # On-device SpeechRecognizer + optional TTS
        ├── overlay/OverlayCanvasView.kt       # Tap ripples, swipe arrows, Guide drawings
        ├── overlay/FloatingCompanionService.kt
        ├── controller/SkyTapController.kt     # Central orchestrator + simulated demo phone screen
        ├── ui/Theme.kt, OnboardingScreen.kt, SkyTapApp.kt
        └── MainActivity.kt
```

## Build, Test & Install

Requirements: JDK 17+ (tested on OpenJDK 21), Android SDK (API 35), Gradle 8.8+.

```bash
# Run all offline JVM unit tests (parser, safety gate, redactor, instant commands, SSE providers, AgentLoop)
gradle :core:test

# Build the installable Android debug APK
gradle :app:assembleDebug

# Install onto a connected Android phone via ADB
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
