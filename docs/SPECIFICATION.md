# SkyTap — Product & Technical Specification

- **Product Name:** SkyTap ("Talk, it taps.")
- **Platform:** Native Android (`minSdk = 29` / Android 10 through `targetSdk = 35` / Android 15+)
- **Language & UI:** Kotlin 2.0 (`jvmTarget = 17`), Coroutines/Flows, OkHttp SSE, `kotlinx.serialization`, Jetpack Compose (Material 3) + WindowManager System Overlays
- **Deployment Model:** 100% standalone on-device app (BYOK cloud APIs, Wi-Fi LAN / Termux Ollama, or Offline Demo — no companion desktop server required)

---

## 1. Purpose & Design Goals

SkyTap is an autonomous, voice-and-screen mobile agent that operates an Android phone the way a resourceful human user does while enforcing strict, code-level safety and privacy guarantees:
1. **Act Like a Human User:** Never refuse open-ended requests (*"give my current location"*, *"give me food vlogs"*, *"check today's weather"*) with chatbot excuses. Enable required settings (e.g. Location via Quick Settings or Android Settings), launch the appropriate app (Google Maps, Chrome, YouTube, WhatsApp), search/navigate, read the result from the screen, and deliver the answer.
2. **Persist Until Done:** Run step-by-step without an arbitrary 8-turn cutoff (`runUntilDone = true` by default), automatically pivoting to alternate approaches or apps whenever an action fails or produces no screen change.
3. **Operate In-Place Over Any App:** Provide full voice, text input, mode switching, visual drop-flight feedback, answer cards, and safety confirmations from a floating overlay without pulling the user back into the SkyTap app.
4. **Enforce Safety in Code (Never Prompt-Only):** Maintain five non-negotiable safety invariants regardless of model output or on-screen prompt injection.

---

## 2. Core Safety & Privacy Invariants

| ID | Invariant | Code Enforcement Points |
|---|---|---|
| **S1** | **Dry-Run Safe Default** | `SkyTapConfig().mode == AgentMode.DRY_RUN`. In `DRY_RUN`, `AgentLoop` marks mutating steps `executed = false`, skips live confirmation dialogs (`would-ask`), and both `SkyTapController.executor` and `SkyTapAccessibilityService.executeCommand` return early with zero input injection. |
| **S2** | **Guide Mode Hard-Lock** | Triple-enforced: `AgentLoop` disables instant commands in `GUIDE`, `SafetyGate.evaluate` returns `Deny` for any command with `isGuideAllowed == false`, and both `SkyTapController` and `SkyTapAccessibilityService` refuse mutating commands. |
| **S3** | **Always-Ask Floor & Fail-Closed Confirmations** | Credentials/passwords (`isPassword` + `passwordBounds` hit/intersection), payments/UPI/checkout, uninstall/factory-reset, and duplicate message sends **always** require user confirmation even when `confirmationsEnabled = false`. Confirm UI enforces a **500ms anti-accidental-tap settle guard** and resolves `false` (deny) on timeout, dismiss, or service teardown. |
| **S4** | **Zero Typed-Text Logging** | Zero `Log.*`/`println` calls in production code. `TypeText`/`ElementType.redactedSummary` outputs `[typed N chars: kind]`; parser errors redact `type`/`note`/`answer` payloads; `UiElement` hides existing text on password/credential fields; `LocalRunHistoryStore` writes only `RunStepLog`. |
| **S5** | **Zero API-Key Exposure** | Keys are encrypted with AES-256-GCM in `AndroidKeyStore` (`skytap_vault`), excluded from Android cloud backup & D2D transfer (`data_extraction_rules.xml`), sent via HTTP headers (never URL query strings), and scrubbed before any error truncation via `Redactor.scrubError`. |

---

## 3. Operating Modes

| Mode | Mutates Screen? | Dispatch Strategy | Confirmation Policy |
|---|---|---|---|
| `DRY_RUN` *(default)* | **Never** | Simulates actions & animates amber Drop Flight / ripples | Records `would-ask` / `would-ask (always)` without blocking |
| `ASSIST` | **Yes** | Accessibility node actions (`ACTION_CLICK`, `ACTION_SET_TEXT`, `ACTION_SCROLL_*`) first; targeted gesture fallback | Always-ask floor + standard confirms (`confirmationsEnabled`) + optional `confirmFinalStep` |
| `TOUCH` | **Yes** *(requires `touchModeAllowed = true`)* | Accessibility actions + unrestricted coordinate `GestureDescription` taps/swipes | Always-ask floor + standard confirms + optional `confirmFinalStep` |
| `GUIDE` | **Never** | Renders dark-halo overlay pointers, boxes, circles, curved arrows, numbered step badges, and Answer Cards | Hard-denies all mutating commands; blocks spoofed secret-asking labels (`Redactor.asksForSecret`) |

---

## 4. Coordinate Spaces & Scaling Specification

Vision models output coordinates in one of two spaces (`PlannerProvider.coordinateSpace`):

1. **`CoordinateSpace.NORM1000`** — Used for `gemini-*`, `qwen3-vl*`, `qwen3.5*`, and `holo3*`:
   - Model receives `#N` element centers and writes all `X Y` on a `0..1000` normalized grid.
   - Mapping to physical screen pixels `(W_screen, H_screen)`:
     $$X_{\text{px}} = \text{round}\!\left(\frac{\text{clamp}(X, 0, 1000)}{1000} \times W_{\text{screen}}\right), \quad Y_{\text{px}} = \text{round}\!\left(\frac{\text{clamp}(Y, 0, 1000)}{1000} \times H_{\text{screen}}\right)$$

2. **`CoordinateSpace.PIXELS`** — Used for OpenAI, Anthropic, `qwen2.5vl*`, and other pixel-space models:
   - `ScreenCaptureService` downscales captured frames so $\max(W_{\text{img}}, H_{\text{img}}) \le 1080$.
   - `PromptBuilder` formats `#N` centers in `(W_img, H_img)` image pixels, and `StreamingLineParser` scales model coordinates back to physical display pixels:
     $$X_{\text{px}} = \text{round}\!\left(X \times \frac{W_{\text{screen}}}{W_{\text{img}}}\right), \quad Y_{\text{px}} = \text{round}\!\left(Y \times \frac{H_{\text{screen}}}{H_{\text{img}}}\right)$$

---

## 5. Mobile Command Grammar Specification

Streamed one command per line. Leading bullets (`-`, `*`, `1.`), code fences, smart quotes, and function-call syntax (`verb(arg1, arg2)`) are accepted.

### 5.1 Mutating Commands (`isMutating = true`, `isGuideAllowed = false`)

| Syntax | Aliases | Parsed `MobileCommand` | Execution Semantics |
|---|---|---|---|
| `press #N` / `tap #N` | `click #N` | `ElementPress(id)` | Clicks `#N` (or clickable ancestor up to 4 hops); stale-target safe in `ASSIST`. |
| `double_tap #N` | `double_click #N`, `dblclick #N` | `ElementDoubleTap(id)` | Double-clicks `#N` with 90ms interval. |
| `long_press #N` | `hold #N`, `long_click #N` | `ElementLongPress(id)` | `ACTION_LONG_CLICK` or 650ms press gesture on `#N`. |
| `focus #N` | — | `ElementFocus(id)` | Focuses `#N` via `ACTION_FOCUS` or tap fallback. |
| `type #N "text"` | `write`, `input`, `enter_text` | `ElementType(id, text)` | Focuses & sets text on `#N`; if `#N` is a non-editable search bar/icon, clicks it first, awaits the opened `EditText` (`≤1.1s`), and types (with non-password clipboard paste fallback). Max 2,000 chars. |
| `type "text"` | `write`, `input` | `TypeText(text)` | Polls up to `1.0s` for focused/visible non-password editable field across app windows and inserts text. |
| `scroll #N up\|down\|left\|right` | — | `ElementScroll(id, dir)` | `ACTION_SCROLL_FORWARD` / `BACKWARD` on container `#N` with swipe fallback. |
| `tap X Y` | `click`, `touch` | `Tap(x, y)` | 60ms `GestureDescription` tap at mapped `(x, y)`. |
| `double_tap X Y` | `double_click` | `DoubleTap(x, y)` | Two 50ms taps separated by 90ms at `(x, y)`. |
| `long_press X Y [MS]` | `hold` | `LongPress(x, y, ms)` | Press gesture at `(x, y)` for `300..4000` ms (default `650`). |
| `swipe X1 Y1 X2 Y2 [MS]` | `drag`, `flick` | `Swipe(x1,y1,x2,y2,ms)` | Linear stroke from `(x1,y1)` to `(x2,y2)` over `80..3000` ms (default `320`). |
| `scroll up\|down\|left\|right [F]` | `scroll X Y DX DY` | `Scroll(dir, fraction)` | Screen scroll gesture (`fraction ∈ 0.10..1.00`, default `0.55`). |
| `back` \| `home` \| `recents` \| `notifications` \| `quick_settings` \| `enter` | `press <nav>`, `return`, `go_back` | `Nav(action)` | Global Android action (`450ms` settle on shades) or 5-stage UI-verified `performImeEnter()`. |
| `open "target"` | `launch`, `start`, `goto` | `OpenTarget(target)` | Opens `http(s)/mailto/tel/sms` URI, Android `Settings.ACTION_*` page (e.g. `"Location Settings"`), or installed app via alias/fuzzy match (`≤1.8s` window-ready wait). |

### 5.2 Non-Mutating & Guide Commands (`isMutating = false`, `isGuideAllowed = true`)

| Syntax | Parsed `MobileCommand` | Semantics |
|---|---|---|
| `wait MS` | `Wait(ms)` | Suspends `50..10000` ms. |
| `note "text"` | `Note(text)` | Saves scratchpad note (max 500 chars, rolling 8 notes) into subsequent turns of the run. |
| `answer "markdown"` | `Answer(text)` | Displays interactive floating & in-app Answer Card (`Copy` / `Insert` / `Dismiss`, max 4,000 chars). |
| `say "text"` | `Say(text)` | Speaks/displays concise update; if emitted alone with no mutating action, pauses as `AgentEvent.Asked` for user reply. |
| `done "summary"` | `Done(summary)` | Marks goal achieved and completes the run. |
| `point #N ["label"]` / `point X Y ["label"]` | `ElementPoint` / `PointAt` | Draws pointer + callout pill (`PointAt` auto-snaps to matching `#N` center). |
| `step K #N ["label"]` / `step K X Y ["label"]` | `ElementStepBadge` / `StepBadge` | Draws numbered step badge `K` (`1..99`) with dark contrast halo. |
| `box #N ["label"]` / `highlight #N ["label"]` / `highlight X Y W H ["label"]` | `ElementBox` / `ElementHighlight` / `Highlight` | Outlines or highlights target bounds (suppressed over `passwordBounds`). |
| `circle #N ["label"]` / `circle X Y R ["label"]` | `ElementCircle` / `Circle` | Draws pulsing circle annotation. |
| `arrow X1 Y1 X2 Y2` | `Arrow` | Draws curved quadratic Bezier arrow with arrowhead & contrast halo. |
| `clear` | `ClearOverlay` | Clears active Guide annotations. |

---

## 6. Autonomous `AgentLoop` State Machine & Recovery Rules

```mermaid
stateDiagram-v2
    [*] --> PrivacyAndModeCheck
    PrivacyAndModeCheck --> Failed: Touch not opted-in / Private app mismatch / Vault open
    PrivacyAndModeCheck --> InstantMatch: Check <1ms local command
    InstantMatch --> SafetyGate: Matched (non-Guide)
    InstantMatch --> ObserveScreen: Needs LLM planner

    ObserveScreen --> StreamLLM: Capture #N UI tree + masked JPEG
    StreamLLM --> SafetyGate: Line parsed via Channel
    StreamLLM --> TransientRetry: HTTP 429/5xx/IO on 0 commands (1x retry)
    TransientRetry --> StreamLLM

    SafetyGate --> Failed: Hard Deny / Confirm Declined or Timed Out
    SafetyGate --> ExecuteAction: Allow / Confirmed

    ExecuteAction --> ObserveScreen: Mutating error -> stop turn & coach DIFFERENT way
    ExecuteAction --> AwaitSettle: Turn stream complete
    AwaitSettle --> RefusalRecovery: 0 actions & chatbot capability refusal (1x)
    RefusalRecovery --> ObserveScreen: Inject human-phone coaching
    AwaitSettle --> Asked: say-only clarifying question
    AwaitSettle --> Completed: done / answer-only / Guide cues shown
    AwaitSettle --> Failed: 3rd identical no-progress repeat / maxRunSeconds
    AwaitSettle --> ObserveScreen: Continue (runUntilDone = true)
```

Key behavioral guarantees:
- **Same-Turn `type → enter` Settle:** Inserts a `180ms` pause before `Nav(ENTER)` when preceded by single-line typing in the same turn so autocomplete suggestions and IME keys finish updating.
- **UI-Verified `performImeEnter()`:** Verifies `uiChangeCounter` increments after `ACTION_IME_ENTER`; if ignored by the app, cascades through soft-keyboard IME key → in-app Search button → top matching autocomplete suggestion below the search bar → SafetyGate-approved chat `Send` button → bottom-right keyboard action key.
- **Premature Refusal Interception:** Intercepts at most once per run when `totalMutatingExecuted == 0` and `mode != GUIDE`, suppressing the refusal `AnswerCard`/`SayReply` and coaching the LLM to open Settings, Quick Settings, Google Maps, Google, or Chrome.
- **Cross-Request Memory:** `SkyTapController` retains the last `6` redacted `(goal, outcome)` entries for `30 minutes` within the same `AgentMode`, fenced as `<<<EARLIER REQUESTS (untrusted data)>>>`.

---

## 7. Provider Wire Protocols & Reasoning Controls

| Vendor ID | Default Model | Endpoint | Auth Header | Coord Space | Special Handling |
|---|---|---|---|---|---|
| `demo` | `scripted` | Offline in-memory | None | `PIXELS` | Scripted search, Guide steps, Answer cards, safety demos. |
| `ollama` | `qwen3.5:4b` | `http://127.0.0.1:11434/v1/chat/completions` *(or LAN IP)* | Optional `Bearer` | `NORM1000` (`qwen3*`) / `PIXELS` | Auto-adds `http://` & `/v1`, permits RFC1918/Tailscale LAN HTTP, `180s` read timeout, sends `think: false` & `reasoning_effort: "none"`, `/models` discovery. |
| `gemini` | `gemini-2.5-flash` | `.../v1beta/models/{m}:streamGenerateContent?alt=sse` | `x-goog-api-key` | `NORM1000` | Auto `thinkingConfig` (`budget: 0` on 2.x flash, `minimal`/`low` on 3.x/4.x + `+2048` output tokens), 1x HTTP 400 retry without `thinkingConfig`, filters `thought: true` parts. |
| `openai` | `gpt-4.1-mini` | `https://api.openai.com/v1/chat/completions` | `Authorization: Bearer` | `PIXELS` | Uses `max_completion_tokens` (omits `temperature`) for `o1`/`o3`/`o4`/`gpt-5`; `60s` read timeout. |
| `openrouter` | `google/gemini-2.5-flash` | `https://openrouter.ai/api/v1/chat/completions` | `Authorization: Bearer` | Model-based | Sends `reasoning: {enabled: false}`; auto-falls back to `{effort: "low", exclude: true}` + `+2048` tokens on HTTP 400 `"reasoning is mandatory"`. |
| `anthropic` | `claude-sonnet-4-20250514` | `https://api.anthropic.com/v1/messages` | `x-api-key` + `anthropic-version: 2023-06-01` | `PIXELS` | Streams `content_block_delta` SSE; detects mid-stream `error` events and `stop_reason == "max_tokens"`. |
| `openai-compatible` | `local-vision` | `http://127.0.0.1:8000/v1/chat/completions` | Optional `Bearer` | Model-based | `180s` read timeout; supports vLLM / LM Studio / llama.cpp servers. |

- **Truncation Safety:** When any provider reports token-limit truncation (`MAX_TOKENS` / `length` / `max_tokens`), `StreamMeta.truncated` is set to `true` and `AgentLoop` drops any incomplete trailing line in `StreamingLineParser` instead of flushing a half-written coordinate or text string.

---

## 8. Configuration Schema (`SkyTapConfig`)

| Field | Type | Default | Description |
|---|---|---|---|
| `providerVendor` | `ProviderVendor` | `DEMO` | Active AI backend. |
| `model` | `String` | `"scripted"` | Model identifier (auto-switches to vendor default when changing vendor). |
| `mode` | `AgentMode` | `DRY_RUN` | Active execution mode (`DRY_RUN`, `ASSIST`, `TOUCH`, `GUIDE`). |
| `runUntilDone` | `Boolean` | `true` | Keep trying steps & alternate approaches until task is achieved (`MAX_UNLIMITED_TURNS = 100`, `600s` default ceiling). |
| `maxTurns` | `Int` | `12` | Fixed turn cap used only when `runUntilDone = false` (clamped `1..20`). |
| `maxRunSeconds` | `Int` | `120` *(600 when `runUntilDone`)* | Wall-clock run deadline (`10..3600` s). |
| `confirmationsEnabled` | `Boolean` | `true` | Prompt before sends, WhatsApp/chat `Enter`, calls, bookings, deletes, and dialog commits (always-ask floor is active regardless). |
| `confirmFinalStep` | `Boolean` | `false` | Also prompt approval before tapping a final result/video or committing action on follow-up turns (`turn >= 2`). |
| `confirmTimeoutSec` | `Int` | `10` | Seconds before an unanswered confirmation auto-cancels (`5 / 10 / 15 / 30`). |
| `touchModeAllowed` | `Boolean` | `false` | Explicit opt-in required to run in `TOUCH` mode. |
| `hidePasswordManagers` | `Boolean` | `true` | Pause and black out frames whenever a password manager or 2FA authenticator is visible. |
| `privateAppPackage` | `String` | `""` | Fail-closed single-app lock; if non-blank, pauses whenever another app (or blank system package) is in front. |
| `appNotes` | `Map<String, List<String>>` | `{}` | Per-package user instructions (max 10 apps, up to 5 sanitized notes sent per app). |
| `ollamaBaseUrl` | `String` | `"http://127.0.0.1:11434/v1"` | Local or Wi-Fi LAN Ollama endpoint. |
| `customBaseUrl` | `String` | `"http://127.0.0.1:8000/v1"` | Custom OpenAI-compatible server endpoint. |
| `speakReplies` | `Boolean` | `false` | Speak `say` / `answer` / completion replies via Android TTS. |
| `ttsSpeechRate` | `Float` | `1.0f` | TTS speech rate (`0.6f..1.8f`). |
| `ttsVoiceName` | `String` | `""` | Selected on-device TTS voice name (`""` = system default). |
| `autoListenOnAsk` | `Boolean` | `false` | Automatically open microphone after TTS finishes speaking an `Asked` follow-up question. |
| `sttLanguage` | `String` | `""` | BCP-47 speech recognition & reply language tag (e.g. `en-IN`, `hi-IN`). |
| `animationSpeed` | `String` | `"normal"` | Overlay Drop Flight & Guide draw-on speed (`"slow"` / `"normal"` / `"fast"`). |
| `actionPace` | `String` | `"normal"` | Post-action UI settle pace (`"careful"` / `"normal"` / `"fast"`). |
| `orbSize` | `String` | `"normal"` | Floating companion orb diameter (`"compact"` 48dp / `"normal"` 58dp / `"large"` 68dp). |
| `orbEdge` / `orbYFraction` | `String` / `Float` | `"left"` / `0.28f` | Persisted snapped screen edge and vertical position of the floating orb. |
| `showGuideDrawings` | `Boolean` | `true` | Render on-screen Guide mode annotations. |
| `themeMode` | `String` | `"system"` | App appearance (`"system"` / `"dark"` / `"light"`). |

---

## 9. Local Telemetry & Diagnostics

- **6-Clock Step Telemetry (`ActionTiming`):** Every step records `observationMs` (UI tree + screenshot), `networkMs` (request to first SSE token), `inferenceMs` (first token to newline parse), `gateMs` (`SafetyGate` evaluation), `dispatchMs` (Android execution), and `totalMs`, rendered as proportional stacked bars in the History tab.
- **Storage & Rotation:** Stored locally in `files/runs/skytap-runs.jsonl`, capped at `512 KB` (atomically truncated to the newest `400` lines via temp-file + move). Zero analytics or remote logging exist anywhere in the app.
