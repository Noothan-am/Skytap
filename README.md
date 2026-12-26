# SkyTap — Talk, it taps.

**SkyTap** is an open-source, model-agnostic voice-and-screen AI agent for **Android phones** (Android 10 / API 29 through Android 15 / API 35+), inspired by OpenAI Skydive and [Freefall](https://github.com/walidboulanouar/freefall) and engineered from the ground up for mobile touchscreens.

It runs **100% standalone on the phone** with no companion PC required: connect a local/Wi-Fi LAN **Ollama** server (`qwen3.5:4b`), bring your own API key (**Google Gemini**, **OpenAI**, **Anthropic Claude**, **OpenRouter**), or try it immediately offline in **Demo** mode.

## Documentation

- **[Codebase Guide — What Every File Does](docs/CODEBASE_GUIDE.md)**: Beginner-friendly walkthrough of every module, file, class, and test suite, plus a step-by-step diagram of how a request flows through SkyTap.
- **[Product & Technical Specification](docs/SPECIFICATION.md)**: Formal architecture spec, operating modes, coordinate scaling (`NORM1000` & `PIXELS`), full mobile command grammar, `AgentLoop` state machine, provider SSE wire protocols, safety invariants, and `SkyTapConfig` schema.

## Key Capabilities

- **Human-Like Autonomous Phone Execution (`runUntilDone = true`)**:
  - Works like a real human holding the phone — enables Location via Quick Settings or Android Settings, opens Google Maps / Chrome / YouTube / WhatsApp, types into search bars, submits via a 5-stage UI-verified `Enter` pipeline, reads the screen, and answers.
  - No artificial 8-turn cutoff: keeps trying alternate approaches and apps whenever a step fails or the screen doesn't change, with premature chatbot-refusal auto-recovery.
- **In-Overlay Command HUD & Flying Drop Visuals** (`FloatingCompanionService` + `OverlayCanvasView`):
  - Draggable edge-snapping orb (tap to speak, double-tap/long-press to open the **Floating Command Sheet** with text input, mode switcher, and 1-tap Screen Vision toggle — without leaving your active app).
  - Live partial speech transcript pill, RMS mic-level voice halo, 60fps Bezier-arc **Drop Flight** & tap ripples, pulsing **Confirmation Target Preview**, interactive **Answer Cards** (`Copy` / `Insert` / `Dismiss`), and Android **Quick Settings Tile**.
- **Four Operating Modes**:
  - **Dry-run (default)**: Plans and animates tap previews, touches nothing.
  - **Assist**: Accessibility-first actions, asks confirmation before sends, WhatsApp/chat `Enter`, calls, bookings, deletes, and sensitive actions.
  - **Touch**: Full touch/gesture control (explicit opt-in in Settings).
  - **Guide**: Draws dark-halo curved arrows, boxes, circles, and numbered step badges (`1, 2, 3`) — hard-locked in both `SafetyGate` and the executor to never tap or type.
- **Code-Enforced Security & Privacy**:
  - **Hardware Kill Switch**: Press **Volume Up + Volume Down** together (or double-tap Volume Down) anytime to halt immediately.
  - **Always-Ask Floor + 500ms Settle Guard**: Passwords, OTPs, credit cards, logins, payments/UPI/checkout, uninstall/wipe, and duplicate message sends *always* confirm across 11+ languages (including Hindi & Hinglish) — even when standard confirmations are turned off.
  - **Password Blackout & Vault Lock**: Masks every password field with solid black rectangles before JPEG encoding and pauses automatically when password managers or 2FA authenticators are visible.
  - **Zero-Leak Storage**: AES-256-GCM `AndroidKeyStore` key vault, cloud/D2D backup exclusions, `[typed N chars: kind]` log redaction, and zero remote telemetry.

## Build, Test & Install

Requirements: JDK 17+ (tested on OpenJDK 21), Android SDK (API 35), Gradle 8.8+.

```bash
# Run all 196 offline JVM unit tests (:core + :app) and Android lint
gradle :core:test :app:testDebugUnitTest :app:lintDebug

# Build the installable Android debug APK
gradle :app:assembleDebug

# Install onto a connected Android phone via ADB
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Pre-built APK: [`releases/app-debug.apk`](releases/app-debug.apk)
