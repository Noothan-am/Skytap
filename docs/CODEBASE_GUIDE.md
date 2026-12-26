# SkyTap Codebase Guide — What Every File Does

This guide explains the entire **SkyTap** project in plain English so you can understand how it works, where every feature lives, and how to modify or extend any part of the app.

---

## 1. Big Picture: How SkyTap Works End-to-End

SkyTap is split into **two Gradle modules** so the AI brain can be tested in milliseconds on any computer without needing an Android phone or emulator:

1. **`:core` (`core/`) — The Brain (Pure Kotlin, Zero Android Dependencies)**
   - Knows how to talk to AI models (Ollama, Gemini, OpenAI, Anthropic, OpenRouter, Demo), parse streamed commands line-by-line, block or confirm risky actions (`SafetyGate`), hide passwords and API keys (`Redactor`), and run the multi-step `AgentLoop` until your task is done.
2. **`:app` (`app/`) — The Android Body (Kotlin + Jetpack Compose + Android Services)**
   - Sees the phone screen (`SkyTapAccessibilityService` + `ScreenCaptureService`), taps/types/scrolls/opens apps, draws the floating orb & flying drop animations (`FloatingCompanionService` + `OverlayCanvasView`), listens to your voice & speaks replies (`VoiceManager`), encrypts API keys (`SecureKeyStore`), and renders the app screens (`OnboardingScreen`, `SkyTapApp`).

### Step-by-Step Life of a Request (Example: *"Give me food vlogs"*)

```mermaid
sequenceDiagram
    actor User
    participant HUD as FloatingCompanionService / SkyTapApp
    participant Ctrl as SkyTapController
    participant Loop as AgentLoop (:core)
    participant A11y as SkyTapAccessibilityService
    participant Cap as ScreenCaptureService
    participant LLM as PlannerProvider (Ollama / Gemini / etc.)
    participant Gate as SafetyGate (:core)
    participant Canvas as OverlayCanvasView

    User->>HUD: Speaks or types "give me food vlogs"
    HUD->>Ctrl: submitCommand("give me food vlogs")
    Ctrl->>Loop: run(goal, config, sessionHistory)
    Note over Loop: 1. Check InstantCommands (<1ms). Not a simple nav shortcut -> use LLM.
    loop Step 1, Step 2, ... until done (runUntilDone = true)
        Loop->>Ctrl: observer.captureFrame(includeImage = true)
        Ctrl->>A11y: snapshotUiTree() -> numbered #1..#120 UiElements + passwordBounds
        Ctrl->>Cap: captureJpegFrame(passwordBounds) -> blacks out passwords, encodes JPEG
        Loop->>LLM: Stream SSE request (PromptBuilder system rules + #N table + screenshot)
        LLM-->>Loop: Streams lines ("open \"YouTube\"", "type #3 \"food vlogs\"", "enter", ...)
        Note over Loop: StreamingLineParser parses each line as soon as '\n' arrives
        Loop->>Gate: evaluate(command, frame, mode)
        alt Risky step (Send, WhatsApp Enter, Payment, Password, Uninstall)
            Gate-->>Loop: Confirm(reason, alwaysAsk)
            Loop->>Canvas: ConfirmTargetPreview (flies drop to button & pulses amber ring)
            Loop->>HUD: Show Confirmation Card (500ms settle guard + countdown ring)
            User-->>HUD: Taps "Confirm Now"
        else Safe step
            Gate-->>Loop: Allow
        end
        Loop->>Ctrl: executor.execute(command, frame, mode)
        Ctrl->>Canvas: Animate Drop Flight / tap ripple / swipe trail / Guide badge
        Ctrl->>A11y: executeCommand() (Accessibility click / type / IME Enter / gesture)
        Loop->>Ctrl: observer.awaitUiSettle() (waits for real UI change)
    end
    Loop-->>Ctrl: AgentEvent.Completed / AnswerCard
    Ctrl->>HUD: Show interactive Answer Card + speak TTS reply
```

---

## 2. Root Project Files

| File | What It Does |
|---|---|
| `settings.gradle.kts` | Declares project name (`skytap`), includes the `:core` and `:app` modules, and configures Google & Maven Central artifact repositories. |
| `build.gradle.kts` | Declares top-level Gradle plugins: Android Gradle Plugin (`8.5.2`), Kotlin JVM/Android/Compose (`2.0.21`), and Kotlin Serialization. |
| `gradle.properties` | JVM memory tuning, AndroidX flags, non-transitive R classes, and `android.suppressUnsupportedCompileSdk=35`. |
| `README.md` | Quick overview, build/test commands, and links to documentation. |
| `releases/app-debug.apk` | Pre-built installable Android APK so you can download and install directly on a phone from GitHub. |

---

## 3. `:core` Module — Pure Kotlin Brain (`core/src/main/kotlin/com/skytap/core/`)

### 3.1 `model/Models.kt` — Shared Data Types & Configuration
Defines all core data structures shared between `:core` and `:app`:
- **`AgentMode`**: The 4 operating modes:
  - `DRY_RUN` *(safe default)*: Plans steps and animates tap previews without touching the screen.
  - `ASSIST`: Uses Android Accessibility actions first (`ACTION_CLICK`, `ACTION_SET_TEXT`) and asks confirmation before risky actions.
  - `TOUCH`: Full coordinate touch/gesture mode (requires explicit opt-in `touchModeAllowed = true`).
  - `GUIDE`: Tutorial mode — draws arrows, circles, highlights, numbered step badges, and answer cards; hard-locked to never tap or type.
- **`CompanionState`**: Live visual state of the orb (`IDLE`, `LISTENING`, `THINKING`, `ACTING`, `CONFIRMING`, `GUIDING`, `PAUSED`, `ERROR`, `DONE`).
- **`CoordinateSpace`**: `PIXELS` (screenshot pixel coordinates) vs `NORM1000` (`0..1000` normalized grid natively output by Gemini, Qwen3-VL, Qwen3.5, and Holo3).
- **`RectPx` & `UiElement`**: Represents one on-screen control (`#1`, `#2`, …) with role (`button`, `textfield`, `list`, …), visible text, content description, hint, `viewId`, screen bounds, and flags (`clickable`, `editable`, `scrollable`, `focused`, `isPassword`, `inDialog`, `enabled`, `checked`). Includes privacy-safe `bestName()` and `shortDescribe()` that hide existing text inside password fields.
- **`ScreenFrame`**: One snapshot of the phone screen: physical `width × height`, actual JPEG `imageWidth × imageHeight`, foreground `packageName` & `appLabel`, `#N` `elements`, `passwordBounds` (for blacking out screenshots), and `isPasswordManagerForeground`.
- **`ProviderVendor` & `ProviderSpec`**: Supported AI backends (`DEMO`, `GEMINI`, `OPENAI`, `ANTHROPIC`, `OPENROUTER`, `OLLAMA` defaulting to `qwen3.5:4b`, and `OPENAI_COMPATIBLE`).
- **`SkyTapConfig`**: Complete user settings object (JSON-serializable with safe backwards-compatible defaults), including `runUntilDone = true` (no 8-turn cap), `confirmFinalStep`, `confirmationsEnabled`, `touchModeAllowed`, `privateAppPackage`, `appNotes`, `ollamaBaseUrl`, voice/TTS settings, animation speed, execution pace, orb position/size, and theme.
- **`ActionTiming` & `RunStepLog`**: 6-clock latency telemetry (`observationMs`, `networkMs`, `inferenceMs`, `gateMs`, `dispatchMs`, `totalMs`) and redacted step history records.

---

### 3.2 `commands/Command.kt` — Mobile Command Vocabulary
Defines the sealed class **`MobileCommand`** representing every single action the LLM can emit:
- **Element actions (`#N` Accessibility targets):** `ElementPress`, `ElementDoubleTap`, `ElementLongPress`, `ElementType`, `ElementFocus`, `ElementScroll`.
- **Coordinate touch gestures:** `Tap`, `DoubleTap`, `LongPress`, `Swipe`, `Scroll`.
- **Keyboard & system navigation:** `TypeText` (focused input), `Nav` (`BACK`, `HOME`, `RECENTS`, `NOTIFICATIONS`, `QUICK_SETTINGS`, `ENTER`), `OpenTarget` (launch app, System Settings page, or URL), `Wait`.
- **Visual Guide & communication commands (`isMutating = false`, `isGuideAllowed = true`):** `PointAt`, `ElementPoint`, `Circle`, `ElementCircle`, `Highlight`, `ElementHighlight`, `ElementBox`, `StepBadge`, `ElementStepBadge`, `Arrow`, `ClearOverlay`, `Note` (cross-turn memory), `Answer` (rich floating card), `Say` (spoken update/question), `Done` (finish task).
- **`redactedSummary(elements)`**: Produces human-readable step descriptions while **never** exposing typed characters (`type #1 [typed 10 chars: text]`) or raw URL API keys.

---

### 3.3 `commands/CommandParser.kt` — `StreamingLineParser`
Parses the LLM's text stream **incrementally as chunks arrive over the network**:
- Buffers incoming tokens until `\n`, strips bullets (`-`, `*`, `1.`), markdown fences (```` ``` ````), smart quotes, and function syntax (`tap(500, 300)`), and maps aliases (`click` → `tap`, `write` → `type`, `drag` → `swipe`).
- **Automatic Coordinate Scaling:** Converts `NORM1000` (`0..1000`) or downscaled screenshot pixels (`imageWidth × imageHeight`) into exact physical phone display pixels (`maxWidth × maxHeight`).
- Preserves non-command prose safely in `prose` without crashing, and redacts any malformed `type`/`note`/`answer` lines in `errors` so secrets never leak.

---

### 3.4 `instant/InstantCommands.kt` — Zero-Latency Local Matcher
Executes common voice/text commands in **under 1 millisecond without calling any AI model**:
- Navigation: `"go back"`, `"home"`, `"recent apps"`, `"notifications"`, `"quick settings"`, `"press enter"`.
- Scrolling & repeats: `"scroll down"`, `"scroll up a bit"`, `"page down"`, `"scroll down 2 pages"`, `"again"`, `"another page"`, `"keep scrolling"` (remembers your last scroll for 15 seconds).
- Direct app/URL open & typing: `"open WhatsApp"`, `"open docs.google.com"`, `"type hello!"` (while routing complex multi-step requests like `"open YouTube and search food vlogs"` to the LLM planner).

---

### 3.5 `safety/Redactor.kt` — Secret Scrubbing & Classification
Protects user credentials, typed text, and API keys everywhere in SkyTap:
- **`SafetyNormalizer`**: Strips zero-width/invisible characters, applies Unicode NFKC normalization, folds Cyrillic/Greek look-alike homoglyphs, and splits `snake_case` / `camelCase` Android view IDs so obfuscated labels cannot trick safety checks.
- **`classify()` & `redactTypedText()`**: Classifies typed text into `password`, `card` (Luhn/13–19 digit check), `code` (4–8 digit OTP), `secret`, or `text`, replacing plaintext with `[typed N chars: kind]`.
- **`scrubError()`**: Scrubs known API keys (`sk-...`, `AIza...`, `sk-ant-...`, `sk-or-v1-...`, `ghp_...`, `AKIA...`, `gsk_...`, `hf_...`, case-insensitive `Bearer` tokens, JSON `"api_key"` fields, URL `?key=` params, and truncated prefixes) from all HTTP/exception messages.
- **`asksForSecret()`**: Blocks prompt-injected web pages from making SkyTap display a fake overlay or answer card asking for your password, PIN, OTP, or CVV.
- **`PasswordManagers`**: Catalog of password managers and 2FA authenticator package IDs (1Password, Bitwarden, KeePass, Enpass, Dashlane, LastPass, Proton Pass, Google/Microsoft Authenticator, Authy, Aegis, YubiKey, Duo, Android Credential Manager, etc.).

---

### 3.6 `safety/SafetyGate.kt` — Pre-Execution Safety Firewall
Every `MobileCommand` must pass `SafetyGate.evaluate(command, frame, mode)` before running:
1. **Guide Mode Hard-Lock:** Denies every mutating command (`isGuideAllowed == false`).
2. **Anti-Spoofing Overlay Check:** Denies `Answer`/`Say`/Guide labels if `Redactor.asksForSecret()` detects a credential phishing prompt.
3. **Hard-Deny Rules:** Denies mutating commands when a password manager/2FA app is open; blocks dangerous shell payloads (`rm -rf /`, `curl | sh`, `su -c`, `dd`), emergency dial URIs (`tel:911`, `tel:112`, etc.), and unsafe URI schemes (`javascript:`, `file:`, `intent:`, `content:`, `data:`).
4. **Always-Ask Floor (Active Even When Confirmations Are Off!):** Forces user confirmation for password fields, taps/swipes intersecting `passwordBounds`, login/OTP/2FA controls, payments/UPI/checkout (`Pay`, `Payment`, `Buy Now`, `Checkout`, `GPay`, `PhonePe`, `Paytm`, `PayPal`, `upi://`, etc.), and destructive actions (`Uninstall`, `Factory Reset`, `Delete Account`) across **11+ languages** (English, Hindi, Hinglish, French, Spanish, German, Portuguese, Russian, Arabic, Chinese, Japanese, Korean) and parent+child UI hierarchies.
5. **Fast-Path & Standard Confirmations:** Allows benign navigation/scrolling/search typing immediately; asks confirmation (when `confirmationsEnabled = true`) before **sending messages**, **pressing `Enter` inside WhatsApp/chat/email message boxes**, **making calls**, **bookings/orders**, **deleting items**, or **confirming dialogs**.

---

### 3.7 `providers/` — Model-Agnostic Streaming Clients
Thin HTTP Server-Sent Events (SSE) clients built on OkHttp with **zero bloated vendor SDKs**:
- **`PlannerProvider.kt`**: Defines `PlannerProvider`, `PlannerRequest`, `ProviderException` (with friendly troubleshooting hints), `modelCoordinateSpace()` (`NORM1000` vs `PIXELS`), and **`PromptBuilder`** (constructs the compact system prompt, prompt-injection defense, human phone recipes for Location/Google/Settings/YouTube/WhatsApp, strategy-pivot rules, `#N` UI table, session memory, and notes).
- **`OpenAiStreamProvider.kt`**: Handles **Ollama** (`think: false`, `reasoning_effort: "none"`), **OpenAI** (including `o1`/`o3`/`o4`/`gpt-5` reasoning models), **OpenRouter** (automatic reasoning fallback), and custom OpenAI-compatible servers.
- **`GeminiStreamProvider.kt`**: Native Google Gemini `streamGenerateContent?alt=sse` client using `x-goog-api-key` header, `NORM1000` coordinates, per-model `thinkingConfig` + `+2048` token headroom, and `thought` part filtering.
- **`AnthropicStreamProvider.kt`**: Native Anthropic Claude `/v1/messages` SSE client (`content_block_delta` + `max_tokens` truncation detection).
- **`DemoProvider.kt`**: 100% offline scripted provider so users can test SkyTap immediately without an API key or internet connection.
- **`ProviderFactory.kt`**: Builds the active provider, normalizes Ollama LAN URLs (`192.168.1.12:11434` → `http://192.168.1.12:11434/v1`), enforces HTTPS on public/cloud hosts while allowing private Wi-Fi LAN HTTP for Ollama, uses a 180s read timeout for local models, and provides `ping()` + `listModels()` for 1-tap connection checks and Ollama model discovery.

---

### 3.8 `agent/AgentLoop.kt` — The Autonomous Multi-Step Execution Engine
Coordinates observing the screen, streaming commands from the LLM, checking safety, executing actions, and adapting until the goal is achieved:
- **Non-Blocking Streaming Pipeline:** Reads SSE chunks on a producer coroutine into a `Channel` while executing commands as each newline arrives, so a 10-second confirmation prompt never stalls the HTTP stream.
- **Run Until Done (`runUntilDone = true`):** Continues step-by-step with no artificial 8-turn cutoff until `done "..."` or `answer "..."` is reached (with a 100-step / 10-minute safety ceiling and instant user cancellation).
- **Premature Refusal Auto-Recovery:** If a model says *"I don't have access to your current location"* before trying any phone action, `AgentLoop` intercepts it and coaches the model on the next step to use Location Settings / Google Maps / Chrome like a human.
- **Error & Strategy-Pivot Feedback:** Stops remaining commands in a step if an action fails, waits for real UI changes (`awaitUiSettle`), and feeds errors or *"No visible screen change — try a DIFFERENT approach"* back to the LLM on the next step.
- **Duplicate-Send & Final-Step Guards:** Forces `alwaysAsk` confirmation if the model tries to send a second message in the same run, and optionally prompts before committing the final follow-up action when `confirmFinalStep = true`.

---

## 4. `:app` Module — Native Android App (`app/src/main/`)

### 4.1 Entry Points & Storage
- **`SkyTapApplication.kt`**: Application singleton that initializes `SkyTapController` once for the entire process (shared across UI activities, AccessibilityService, FloatingCompanionService, and Quick Settings Tile).
- **`MainActivity.kt`**: Hosts Jetpack Compose UI (`OnboardingScreen` or `SkyTapApp`), applies the selected Light/Dark/System `SkyTapTheme`, refreshes permission readiness on resume, and opens Android Accessibility/Overlay/Notification settings safely.
- **`data/SecureKeyStore.kt`**:
  - `SecureKeyStore`: Encrypts API keys with hardware-backed 256-bit AES-GCM in `AndroidKeyStore` (`skytap_vault`).
  - `ConfigStore`: Persists `SkyTapConfig` JSON in `SharedPreferences` (`skytap_config`).
  - `LocalRunHistoryStore`: Appends redacted `RunStepLog` JSONL entries to `files/runs/skytap-runs.jsonl` with atomic file rotation at 512 KB.

### 4.2 Background Services (`service/`)
- **`SkyTapAccessibilityService.kt`**: SkyTap's hands and eyes on Android:
  - **Multi-Window UI Snapshot (`snapshotUiTree`):** Walks the active app window (plus expanded `TYPE_SYSTEM` Quick Settings / Notification shades and permission popups while ignoring soft keyboards and SkyTap's own overlay), aggregates child labels onto clickable rows (YouTube videos, WhatsApp contacts), sorts dialog controls first (up to 120 elements), and scans the *entire* hierarchy across all windows to record `passwordBounds` and detect foreground password managers.
  - **Smart Action Execution (`executeCommand`):** Clicks controls (walking up to clickable ancestor rows when needed); opens non-editable search bars first and polls for the real `EditText` before typing (with safe non-password clipboard paste fallback); executes a 5-stage UI-verified **`performImeEnter()`** (API 30 `ACTION_IME_ENTER` → soft-keyboard Search/Go/Enter key → in-app Search button → top search autocomplete suggestion → SafetyGate-approved WhatsApp/chat Send button → bottom-right keyboard action key); opens System Settings pages (`"Location Settings"`, `"Wi-Fi Settings"`, etc.) and app aliases (`"Google Maps"`, `"YouTube"`, `"WhatsApp"`, etc.); and dispatches smooth `GestureDescription` taps/swipes.
  - **Hardware Kill Switch (`onKeyEvent`):** Pressing **Volume Up + Volume Down** together (or double-tapping **Volume Down**) immediately triggers `emergencyStop()`.
- **`ScreenCaptureService.kt`**: Foreground `mediaProjection` service (Android 10–15 compliant) that captures screen frames via `VirtualDisplay` + `ImageReader`, downscales to `≤ 1080px` long edge, paints solid black rectangles over every `passwordBounds` rect before JPEG compression, and returns exact `(base64, width, height)` for accurate coordinate mapping.
- **`ProjectionPermissionActivity.kt`**: Zero-UI translucent helper activity that requests Android's `MediaProjection` screen-capture consent directly from the floating overlay without yanking you out of your current app.
- **`SkyTapQuickSettingsTile.kt`**: Android Quick Settings Tile (`TileService`) letting you toggle the Floating Companion orb on/off from Android's swipe-down shade in any app.

### 4.3 Voice & Floating Overlay (`voice/`, `overlay/`)
- **`voice/VoiceManager.kt`**: Manages on-device `SpeechRecognizer` (live partial speech transcripts + mic RMS dB level + instant `cancelListening()` on Emergency Stop so buffered audio never fires late) and `TextToSpeech` (`QUEUE_ADD` utterance queueing, speech rate `0.6x–1.8x`, local voice selector, test reply, and `onFinished` callback for hands-free auto-listen after agent questions).
- **`overlay/OverlayCanvasView.kt`**: Full-screen click-through (`FLAG_NOT_TOUCHABLE`) 60fps canvas (0% CPU when idle, Reduce-Motion aware, zero `onDraw` allocations) that draws:
  - **Flying Drop + Bezier Arc Trail** from the orb to each target, landing with dual-ring cyan/amber tap ripples.
  - **Confirmation Target Preview** (pulsing amber highlight on the exact button awaiting confirmation).
  - **Swipe Gesture Trails** and **Guide Mode Annotations** (dark-halo curved arrows, circles, highlight boxes, numbered step badges `1, 2, 3`, SkyTap `S` anti-spoofing badge, 8s auto-fade, and password-bound exclusion).
- **`overlay/FloatingCompanionService.kt`**: Foreground `specialUse` overlay service rendering:
  - **Draggable Edge-Snapping Orb** (tap to talk, double-tap/long-press to open Command Sheet, RMS voice halo, idle dimming, saved position).
  - **Floating Status & Live Transcript Pill** (streaming speech text, live step ticker, `Clear Guide ✕` chip, `Enable Vision` chip, inline `■` Stop button).
  - **Expandable Floating Command Sheet** (type commands, switch `Dry-run`/`Assist`/`Touch`/`Guide`, toggle Screen Vision, or stop — right over YouTube/WhatsApp/Maps with safe WindowManager focus handoff).
  - **Interactive Floating Answer Card** (`Copy`, `Insert` routed through `SafetyGate`, `Dismiss`, URLs stripped so links can never bypass safety).
  - **Confirmation Card** (**500ms anti-accidental-tap settle guard** + circular countdown ring, fail-closed on timeout).

### 4.4 Orchestrator & Compose UI (`controller/`, `ui/`)
- **`controller/SkyTapController.kt`**: Central brain-to-Android bridge connecting `AgentLoop` with `SkyTapAccessibilityService`, `ScreenCaptureService`, `VoiceManager`, `FloatingCompanionService`, and `ConfigStore`/`SecureKeyStore`. Maintains 30-minute rolling follow-up `sessionHistory`, offloads heavy I/O off the main thread, deduplicates TTS speech, provides `testProviderConnection` / `fetchAvailableModels` / `installedLaunchableApps` / `buildRedactedDiagnosticReport`, and supplies a simulated demo screen when testing Dry-run/Demo without Accessibility.
- **`ui/Theme.kt`**: Material 3 Light, Dark, and System color schemes.
- **`ui/OnboardingScreen.kt`**: 4-step guided setup: (1) animated flying-drop practice preview + instant dry-run demo, (2) AI provider & model picker with live **Check & Save** ping + Ollama chips, (3) dynamic privacy disclosure + Whole Screen vs single-app Private Mode lock, (4) auto-folding permission cards + auto-launching the floating orb.
- **`ui/SkyTapApp.kt`**: 3-tab main interface:
  - **Home Tab:** 5-pill Readiness Strip, Demo/Vision banners, Mode selector with live descriptions, live elapsed run timer, interactive Answer Card, voice/text prompt bar, quick prompt chips, and live step feed.
  - **History Tab:** Runs grouped by task & day (`Today` / `Yesterday` / `Earlier`), search bar, visual 6-clock stacked latency bars (`Obs | Net | LLM | Gate | Act`), redacted log copy, and 1-tap **Replay in Dry-run**.
  - **Settings Tab:** AI provider/model/Ollama LAN setup + discovered model chips + Check Connection, Safety & Privacy toggles (including **Ask approval before final step** & Private Mode app picker), Voice & TTS controls, Companion & Pace (including **Run until task is achieved**), Per-App Notes picker, Theme switcher, Re-run Onboarding, and Redacted Diagnostic Report copy.

### 4.5 Android Manifest & XML Resources (`res/xml/`)
- **`AndroidManifest.xml`**: Declares permissions, activities, AccessibilityService, MediaProjection `ScreenCaptureService`, `specialUse` `FloatingCompanionService`, `SkyTapQuickSettingsTile`, and `<queries>` for launcher apps, speech recognition, and TTS engines.
- **`accessibility_service_config.xml`**: Enables window content inspection, interactive multi-window retrieval, view ID reporting, hardware key-event filtering (for the Volume kill switch), and gesture dispatch.
- **`network_security_config.xml`**: Allows local/LAN HTTP traffic for Ollama while `ProviderFactory.validateBaseUrl()` strictly enforces HTTPS for all cloud/public hosts.
- **`data_extraction_rules.xml` & `backup_rules.xml`**: Excludes `skytap_vault.xml`, `skytap_config.xml`, and `runs/` from cloud backups and device-to-device transfers so keys and run logs never leave the device.

---

## 5. Automated Test Suites (196 Offline JVM Unit Tests)

| Test File | Tests | What It Verifies |
|---|---:|---|
| `core/.../CommandParserTest.kt` | 4 | Baseline streaming command parsing & aliases. |
| `core/.../ParserFuzzTest.kt` | 23 | Chunk splits mid-token, CRLF, decimal coords, malformed inputs, randomized fuzzing, error redaction. |
| `core/.../InstantCommandsEdgeTest.kt` | 15 | Zero-latency nav/scroll/repeat/open/type matching, URL vs Android package ID disambiguation. |
| `core/.../SafetyAndInstantTest.kt` | 7 | Core safety verdicts & instant command integration. |
| `core/.../SafetyGateAdversarialTest.kt` | 26 | Adversarial bypass defenses: `Swipe`, child-in-risky-parent, zero-width chars, Cyrillic/Greek homoglyphs, `snake_case` viewIds, multilingual labels, shell & URI hard-denies, password manager blocks. |
| `core/.../RedactorEdgeTest.kt` | 13 | Partial/masked API keys, case-insensitive Base64 `Bearer` tokens, GitHub/AWS/Groq/HF/JSON keys, URL secret params, Luhn cards, `"pin"` vs `"Shipping"` false-positive check, expanded password managers & 2FA apps. |
| `core/.../ProvidersAndAgentLoopTest.kt` | 6 | Offline MockWebServer SSE streaming for OpenAI, Gemini, Anthropic, vault blocking, Touch opt-in, Dry-run redaction. |
| `core/.../ProviderErrorPathsTest.kt` | 28 | HTTP 4xx/5xx, 300-char boundary key scrubbing, non-ASCII header key safety, malformed/split SSE, coroutine cancellation & socket teardown. |
| `core/.../AgentLoopEdgeTest.kt` | 17 | Mid-stream cancellation, `maxTurns` clamping when `runUntilDone = false`, fail-closed Private Mode, confirmation timeout/decline, `DRY_RUN` & `GUIDE` guarantees. |
| `core/.../CoreParityFoundationTest.kt` | 12 | `NORM1000` & downscaled image coordinate mapping, new commands (`Note`, `Answer`, `StepBadge`, `ElementDoubleTap`), Hinglish/Hindi/CJK safety patterns, `asksForSecret`. |
| `core/.../CoreParityLoopTest.kt` | 25 | Gemini `thinkingConfig`, OpenRouter reasoning fallback, Ollama `qwen3.5:4b` & LAN URL normalization, WhatsApp `Enter` confirmation, `confirmFinalStep`, premature capability-refusal auto-recovery, `runUntilDone` >20 steps & strategy-pivot coaching. |
| `app/.../AppLayerUnitTest.kt` | 20 | URL log redaction, candidate node scoring, IME/search/chat-send button safety matchers, search suggestion scoring, Quick Settings/system window visibility, System Settings & app alias resolution, atomic JSONL truncation, redacted diagnostic reports. |
