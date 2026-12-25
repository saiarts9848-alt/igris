# OpenPhoneUse (Upstream `db3a107`) — Reverse-Engineered Architecture Report

> Reverse-engineered using the **REA_Skill** (`understand` / `understand-domain` / `understand-explain`) workflow against the **original upstream OpenPhoneUse base commit `db3a107`** (*"Merge pull request #86 from KristjanKruusPriv/fix/tiktok-comment-editor"*), which `igris/` was forked from.  
> For the Igris-modified fork state, see [IGRIS_REVERSE_ENGINEERED.md](IGRIS_REVERSE_ENGINEERED.md).

---

## 1. What Upstream OpenPhoneUse Actually Is (`understand`)

**OpenPhoneUse** (`com.phoneuse`, Kotlin + Jetpack Compose, `minSdk 30`, `targetSdk 36`, `compileSdk 37`) is a phone-native AI agent operating Android purely through public APIs (`AccessibilityService`) — **no root, no ADB, no Shizuku at runtime**.

Its **entire fast path and primary UX** in upstream `db3a107` are built around **OpenAI ChatGPT plan sign-in (`gpt-6.3-astra`, fast mode ON, WebSocket streaming, `ui_plan` / `lookup_path` / `StreamedLaunch`, `gpt-6-luna` helper)** — with Claude, Grok, Gemini, and OpenAI-compatible servers wired as secondary providers through simpler clients.

### Architectural Layers (25 packages under `app/src/main/java/com/phoneuse/`)

| Layer | Packages | Upstream Role (`db3a107`) |
|---|---|---|
| **Agent Harness** | `agent` (48 files), `risk` (1), `memory` (9) | Custom Kotlin loop (no LangChain/framework). `AgentLoop` (`maxSteps=150`), `ToolExecutor` (`TARGET_WAIT_MS=3000L`), `ToolRegistry` / `ToolModule`s, `ModelPlans` (`ui_plan`, `device_plan`, `form_plan`, `swipe_plan`), `LookupPlanner` (`lookup_path`), `Helper` (`delegate`), `RiskDeclaration`, `ConfirmPolicyGate`, `ScreenJournal`, `ScreenWatch`, `RouteRecorder` / `RouteReplay`. |
| **OS Automation & Screen** | `service` (11), `screen` (5), `overlay` (9) | `PhoneUseAccessibilityService` creates `OverlayManager` (3 windows: touch blocker, border glow, steering dock — shown **only during runs**). `AccessibilityTreeReader` + `TreeCompressor` compress up to 300 elements. `IdleWaiter` settles UI. `AccessibilityDeviceController` runs `dispatchGesture`, `performAction`, `takeScreenshot` (JPEG q=70, `maxEdge=1280`). |
| **Model & Auth** | `model` (13), `auth` (9), `security` (1), `usage` (2) | `OpenAiResponsesClient` (WebSocket + SSE, `service_tier` fast mode, `reasoning.encrypted_content` carry, `StreamedLaunch`, hosted `web_search`), `ClaudeClient` (Anthropic Java SDK + thinking block carry), `ChatCompletionsClient` (single key per provider for Grok / Gemini / Compatible, no reasoning carry, no hosted web search). `SecretBox` encrypts all secrets in Android Keystore. |
| **Voice & Assist** | `voice` (6), `assist` (8) | Android `SpeechRecognizer` + `DictationSession` (segmented pauses). Translucent `AssistVoiceActivity` triggered from side-button assistant or run dock mic. `Composer` dictation writes into draft (no auto-send). |
| **Parallel Control Modes** | `skydive` (36), `live` (5) | **Skydive** (default dark pill in empty composer): WebRTC screen video + mic to OpenAI's unpublished endpoint, requires **ChatGPT sign-in**, uses keyword risk checks (`SkydiveKeywords` / `PointRisk`). **Gemini Live** (hidden behind experimental toggle OFF by default): WebSocket `BidiGenerateContent` hardcoded to `models/gemini-live-1`. |
| **App Shell & Integrations** | `app` (25), `ui` (64), `phone` (29), `routine` (20), `chat` (14), `files` (5), `mcp` (5), `connectors` (5), `notify` (5), `cards` (6), `i18n` (8) | `AgentRunner`, `SettingsStore` (defaults: `authMode=CHATGPT`, `confirmSend=true`, `geminiLive=false`, `controlSpeed=NORMAL`, `REASONING_EFFORT="medium"`), `ModelProviders` (`GEMINI_DEFAULT="gemini-flash-latest"`, `presets(GEMINI)=empty`), SQLite `chat.db`, built-in phone tools, `RoutineScheduler` (uses `play-services-location` for geofences), MCP & Google connectors. |

---

## 2. Upstream End-to-End Flow (`understand-domain`)

```mermaid
flowchart TD
    U["User Input\n(Chat Composer / Side-Button Assist / Routine / Skydive Pill)"]
    U -->|"Chat/Assist"| AR["app/AgentRunner\nresolveBackend() → ModelBackend"]
    U -->|"Composer dark pill"| SK["skydive/SkydiveRuntime\n(OpenAI WebRTC, ChatGPT sign-in required)"]
    AR -->|"OpenAI fast mode + APP"| FAST["OpenAI Fast Path\nLookupPlanner (low effort) + ModelPlans (ui_plan)\n+ StreamedLaunch + SocketStandby (WebSocket)"]
    AR -->|"Claude / Grok / Gemini / Compatible"| STD["Standard AgentLoop (maxSteps=150)\nNO ModelPlans, NO LookupPlanner,\nNO Helper (on Gemini/Grok)"]
    FAST --> TE["agent/ToolExecutor\nLive re-check + RiskDeclaration + ConfirmPolicyGate"]
    STD --> TE
    TE -->|"Accessibility click / gesture\n(no clickFallback inside batch)"| DEV["service/AccessibilityDeviceController\n+ IdleWaiter + TreeCompressor"]
    DEV -->|"Snapshot + Screenshot\n(JPEG q=70, maxEdge=1280)"| AR
    AR -->|"While thinking"| SW["agent/ScreenWatch (Speculation)\nCancels & restarts model if screen changed"]
```

---

## 3. Why Upstream `OpenPhoneUse` Feels Slow / Limited Outside ChatGPT (`understand-explain`)

Upstream `db3a107` achieves its benchmark speed using **five OpenAI-only mechanisms** that are completely turned off when using Gemini / Groq / OpenRouter:

1. **`ModelPlans` (`ui_plan` / `device_plan` / `form_plan` / `swipe_plan`)**: gated in `AgentRunner.kt` strictly to `backend is ModelBackend.OpenAi && options.fast && source == Source.APP && !suggested`. On Gemini, multi-screen plans cannot execute in a single turn.
2. **`LookupPlanner` (`lookup_path`)**: uses a dedicated low-effort secondary GPT client to predict menu titles in one shot. Disabled on Gemini.
3. **`StreamedLaunch` + `SocketStandby`**: reads a streamed leading `"launch"` field from GPT tool arguments to open the target app *while the model is still generating JSON*, over a pre-warmed WebSocket. Disabled on Gemini.
4. **`Helper` (`delegate`)**: offloads long list scrolling to `gpt-6-luna` or `claude-haiku-5-5`. In `ModelProviders.lightModel()`, Grok, Gemini, and Compatible return `null`, so the main model scrolls everything itself.
5. **Reasoning carry & prompt caching**: `OpenAiResponsesClient` carries `reasoning.encrypted_content` and `promptCacheKey`; `ClaudeClient` carries signed thinking blocks. `ChatCompletionsClient` (used for Gemini/Grok/Compatible) carries **neither**, while still defaulting to `REASONING_EFFORT = "medium"` (extra thinking latency every turn).

### Other Key Upstream Design Choices (`db3a107`)
- **Single-key `ChatCompletionsClient`**: no backup key rotation, no cross-provider fallback on HTTP `429` / quota exceeded.
- **No always-on floating button**: `OverlayManager` only renders while a run is active; users must open the app or configure Android's side-button digital assistant.
- **Draft-only voice input**: `Composer` dictation appends to the text box; users must tap Send.
- **Safety defaults**: `confirmSend = true`, `MONEY`/`SECURITY`/`DELETE` always ask, third-party text taints the run (`runThirdParty = true`), passwords/PINs always go to `hand_to_user`.
- **`ScreenAwake`**: acquires `SCREEN_BRIGHT_WAKE_LOCK` (`2h` limit) only inside `engage()` (not while thinking in-app).
- **Skydive isolation**: uses bare coordinates and a keyword risk list (`skydive/SkydiveKeywords`, `skydive/PointRisk`) because OpenAI's WebRTC endpoint doesn't emit `RiskDeclaration` JSON.

---

## 4. Upstream `db3a107` vs. Our `Igris` Fork (What Changed)

| Area | Upstream OpenPhoneUse (`db3a107`) | Igris Fork (`main` + working tree) |
|---|---|---|
| **App name & default auth** | `OpenPhoneUse`, `AuthMode.CHATGPT` | `Igris`, `AuthMode.GEMINI` (ChatGPT/Skydive hidden from UI) |
| **Gemini model & keys** | `gemini-flash-latest`, 1 key, no presets | `gemini-2.5-flash-lite` default + presets, comma-separated `SecretBox` backup keys + 429 rotation |
| **Provider fallback** | None (stops on 429 after backoff) | `FallbackModelClient` → `COMPATIBLE` (OpenRouter/Groq) → `GROK` → `CLAUDE` → `API_KEY` → `GEMINI` + run-log notes |
| **Steps & batch reliability** | `maxSteps=150`, `TARGET_WAIT_MS=3000`, `clickFallback` single-tap only | `maxSteps=300`, `TARGET_WAIT_MS=5000`, `TARGET_POLL_MS=75`, `clickFallback` enabled in `batch()` too |
| **Floating voice & UX** | Side-button / in-app draft mic only, `confirmSend=true`, `geminiLive=false` | Always-on `FloatingVoiceButton` (`TYPE_ACCESSIBILITY_OVERLAY`), hands-free voice auto-send, `confirmSend=false`, `geminiLive=true` |
| **Speed & awake** | `REASONING_EFFORT="medium"`, `ControlSpeed.NORMAL`, Gemini `maxEdge=1280`, JPEG `q=70`, `ScreenAwake` only on `engage()` | `REASONING_EFFORT="low"`, `ControlSpeed.FAST (0.55×)`, Gemini `maxEdge=800`, JPEG `q=55`, `FLAG_KEEP_SCREEN_ON` in `MainActivity` + `ScreenAwake` |

---

## 5. Top 5 Upstream Weak Spots to Fix Next for Moto G5 Plus (crDroid, No GMS, Gemini Free API)

1. **`VoiceRecognizer` fails completely without Google Play Services / Google App:**
   `detectEngine()` only queries `RecognitionService` and API 31+ on-device recognition. On de-Googled crDroid without GMS, tapping the mic returns `VoiceError.UNAVAILABLE`. **Fix:** add direct audio recording → Gemini multimodal transcription fallback.
2. **OpenAI-only fast path leaves Gemini doing slow single-step loops:**
   `ModelPlans`, `LookupPlanner`, `StreamedLaunch`, and `Helper` are locked to OpenAI (and Claude for `Helper`). **Fix:** unlock `ModelPlans` / `ui_plan` and a Flash-Lite `helperModel` (e.g., `gemini-2.5-flash-lite` as helper for `gemini-flash-latest` or Groq) for non-OpenAI providers.
3. **Unconditional `takeScreenshot()` + JPEG pipeline on Snapdragon 625:**
   Every step hides the overlay, reads `HardwareBuffer`, copies `ARGB_8888`, rescales, encodes JPEG, and handles a `345 ms` throttle. `LiveScreen.frame()` runs two `confirmationSnapshot()` reads per frame. **Fix:** add tree-first / screenshot-on-demand mode for text-rich screens and remove the redundant snapshot in `LiveScreen.frame()`.
4. **Static `CoordinateSpace` + large tool prompt payload:**
   `AgentLoop` sends ~30+ tool schemas every turn and locks `CoordinateSpace` to the primary model's `VisionProfile`. Mid-run fallback between `NORMALIZED_1000` (Gemini/Groq/OpenRouter) and `IMAGE_PIXELS` (Claude/OpenAI) breaks coordinate taps. **Fix:** prefer matching `VisionProfile.format` during fallback and offer a lean tool set for voice quick-actions.
5. **No GMS/low-RAM resilience + `LiveProtocol` hardcoded model & `play-services-location` bloat:**
   `RoutineScheduler` pulls in `play-services-location` (unused without GMS); `LiveProtocol` hardcodes `models/gemini-live-1` with no backup key rotation; crDroid can kill `PhoneUseAccessibilityService` under memory pressure without a battery-optimization exemption.
