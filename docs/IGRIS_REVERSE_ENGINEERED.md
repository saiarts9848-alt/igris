# Igris — Reverse-Engineered Architecture & Performance Audit

> Generated using the **REA_Skill** (`understand` / `understand-domain` / `understand-explain`) analysis workflow against `app/src/main/java/com/phoneuse/` (current branch: `main`, commit `cdbed72` + local speed tuning in working tree).  
> Target hardware profile: **Moto G5 Plus (XT1687, Snapdragon 625, 3–4 GB RAM) running crDroid, no Google Play Services (GMS), Gemini free API.**

---

## 1. Codebase Overview & Architectural Layers (`understand`)

`app/src/main/java/com/phoneuse/` contains **25 packages** grouped into 6 architectural layers:

| Layer | Packages (Kotlin file count) | Responsibility |
|---|---|---|
| **UI & Entry** | `ui` (64), `cards` (6), `i18n` (8) | Jetpack Compose chat, settings, model picker, result cards, `MainActivity` (`FLAG_KEEP_SCREEN_ON` during runs). |
| **Voice & Live** | `voice` (6), `assist` (8), `live` (5), `skydive` (36) | Speech-to-text (`SpeechRecognizer`), translucent `AssistVoiceActivity`, Gemini Live WebSocket (`BidiGenerateContent`), legacy Skydive (hidden from UI). |
| **Overlay & OS Bridge** | `service` (11), `overlay` (10), `screen` (5) | `PhoneUseAccessibilityService`, always-on `FloatingVoiceButton`, 3-window `OverlayManager` (blocker / border / dock), `AccessibilityTreeReader`, `TreeCompressor`, `IdleWaiter`, `AccessibilityDeviceController`, `CoordinateSpace`. |
| **Agent Core** | `agent` (49), `risk` (1), `memory` (9) | `AgentLoop`, `ToolExecutor`, `ToolRegistry` / `ToolModule`s, `ModelRetry`, `FallbackModelClient`, `RiskDeclaration`, `ConfirmPolicyGate`, `ScreenJournal`, `ScreenWatch`, `Helper` (`delegate`), `RouteRecorder` / `RouteReplay`. |
| **Model & Auth** | `model` (13), `auth` (9), `security` (1), `usage` (2) | `ChatCompletionsClient` (Gemini, Groq, OpenRouter, Grok), `ClaudeClient`, `OpenAiResponsesClient`, `VisionProfile`, `ModelStatusObserver`, `SecretBox` (Android Keystore AES-GCM). |
| **App Services & Data** | `app` (25), `phone` (29), `routine` (20), `chat` (14), `files` (5), `mcp` (5), `connectors` (5), `notify` (5) | `AgentRunner`, `SettingsStore`, `ModelProviders`, `ModelBackend`, `ScreenAwake`, `AppGraph`, SQLite `chat.db`, alarms/calendar/contacts/files, routines, notifications. |

---

## 2. End-to-End Flow (`understand-domain`)

```mermaid
flowchart LR
    A["FloatingVoiceButton\n(TYPE_ACCESSIBILITY_OVERLAY)"] -->|"Tap (no home screen)"| B["AssistVoiceActivity\n(translucent, autoStart=true,\nsendsWithoutTap=true)"]
    C["Chat Composer\n(hands-free auto-send)"] --> D["AgentRunner.send()\nSource.ASSIST / Source.APP"]
    B -->|"AssistSession.sender\nSource.ASSIST"| D
    D -->|"SettingsStore.chosenBackend()\n+ fallbackBackends()"| E["FallbackModelClient\nGemini keys → Groq/OpenRouter/Grok"]
    D --> F["AgentLoop.run()\n(maxSteps=300)"]
    F <-->|"streamTurn()\nModelStatusObserver → AgentEvent.Log"| E
    F -->|"execute() / batch()\nclickFallback + TARGET_WAIT_MS=5000"| G["ToolExecutor\n(RiskDeclaration + ConfirmPolicyGate)"]
    G <-->|"snapshot() / screenshot()\nclick() / tap() / setText()"| H["AccessibilityDeviceController\n+ AccessibilityTreeReader\n+ IdleWaiter"]
    H --> I["TreeCompressor\n+ CoordinateSpace\n(Gemini: 0-1000, maxEdge=800)"]
    I -->|"Tree + JPEG\n(quality=55)"| F
    G -->|"OverlayManager\n(blocker/border/dock)"| J["ScreenAwake\n(2h SCREEN_BRIGHT_WAKE_LOCK)"]
    K["LiveDialog (Gemini Live)"] --> L["LiveService + connectLive()\nWSS BidiGenerateContent\n(models/gemini-live-1)"]
    L <-->|"1 frame/s + PCM 16kHz"| M["LiveScreen\n(2x confirmationSnapshot + screenshot)"]
```

---

## 3. Component Deep-Dives (`understand-explain`)

### 3.1 Accessibility Screen Reading + Screenshots
- **Entry:** `PhoneUseAccessibilityService` (`service/PhoneUseAccessibilityService.kt`) owns `IdleWaiter`, `AccessibilityDeviceController`, `OverlayManager`, and the always-on `FloatingVoiceButton`.
- **Event filtering (`IdleWaiter.kt`):** ignores `com.phoneuse`, `TYPE_INPUT_METHOD`, `TYPE_ACCESSIBILITY_OVERLAY`, small system bars, surface views, and sources firing continuously for `>= 800 ms` (`ANIMATION_STREAK_MS`).
- **Tree reads (`AccessibilityDeviceController.kt` + `AccessibilityTreeReader.kt`):**
  - Runs on `Dispatchers.IO` inside `readScope`, serialized through `inFlight` so callers join an active read instead of restarting Binder traversals.
  - `READ_BUDGET_MS = 4000L`, `SCREEN_HASH_BUDGET_MS = 400L`, `SAMPLE_REUSE_MS = 400L`.
  - `snapshot()` reuses `settledSample` when no new counted events fired; `confirmationSnapshot()` forces a fresh uncached read.
- **Compression (`screen/TreeCompressor.kt`):** builds `CompressedScreen` with indexed actionable/text elements (`maxElements = 300`), `labels`, `fullLabels`, `dialogWindows`, `keyboardOpen`, and `listContinues` (`more-below`). `ScreenLayout.render(space)` formats coordinates dynamically for the model's `CoordinateSpace`.
- **Screenshots (`AccessibilityDeviceController.capture()`):**
  - Calls `overlay.hiddenForCapture(...)`, then `AccessibilityService.takeScreenshot(DEFAULT_DISPLAY, SHOT_EXECUTOR, ...)`.
  - Copies `HardwareBuffer` → `ARGB_8888` mutable `Bitmap` → `createScaledBitmap(size)` → JPEG compress (now quality **`55`**; Gemini `VisionProfile` caps `maxEdge = 800` with `NORMALIZED_1000`).
  - Handles `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` with a `345 ms` cooldown retry (`SCREENSHOT_TIMEOUT_MS = 3000L`).

### 3.2 `AgentLoop` (`agent/AgentLoop.kt`)
- **Limits & defaults:** `maxSteps = 300`, `inputBudgetChars = 300_000` (compacts down to `0.6×` keeping `KEEP_STEPS = 12` down to `MIN_KEEP_STEPS = 2`), `ROUTES_OFFERED = 3`.
- **Context management:** keeps only the **newest** screen tree and **newest** screenshot in full; older screens become one-line digests via `ScreenJournal.digest()`, and older screenshots become `[earlier screenshot omitted]`. Detects loops/revisits via `ScreenJournal.revisit()` / `loopRefusal()`.
- **Streaming & speculation (`streamTurn()`):**
  - Attaches `ModelStatusObserver { events.trySend(AgentEvent.Log(it)) }` to the `async` coroutine context (merged with `LaunchObserver` when `launchApp != null`).
  - Speculatively watches the live screen while the model thinks; restarts up to `Speculation.MAX_RESTARTS` times if the screen changes within `ScreenWatch.windowMs`.
- **Model dispatch (`callModel()`):**
  - When `planner == null && model is FallbackModelClient`, delegates directly to `model.nextWithRetry(...)` (avoiding double backoff retries).
  - Gemini runs have `helperModel = null`, `plansOn = false`, and `lookupModel = null` (OpenAI-only features), so every step is a single full model turn.

### 3.3 `ToolExecutor` Tapping & Batching (`agent/ToolExecutor.kt`)
- **Live re-check before acting:**
  - `index` targets re-bind via `sameElement()` (same app/class/label/bounds, or unique moved control of identical size).
  - Coordinate targets validate via `checkPoint()` (same app, window, viewId, row neighbors for unnamed/duplicate labels) and pull edge taps inward by `EDGE_INSET_DP = 8`.
- **Click vs tap:** for `index` targets, tries `device.click(node, long)` (walking up `CLICK_PARENT_DEPTH = 3` parents) before falling back to `device.tap(x, y)`.
- **`clickFallback`:** set **only** when `clicked && !long && gate == Gate.PASSED && targetCheck == null` (never on confirmed/gated taps). When the screen print is unchanged after settling and a second read, performs one real `device.tap(x, y)`. Now active in both single-step `ScreenModule.run` and `batch()` steps.
- **Batch execution (`batch()`):**
  - Validates all steps' `risk` declarations and converts coordinates up front.
  - `args.target` steps poll via `awaitTarget()` up to `TARGET_WAIT_MS = 5000L` (every `TARGET_POLL_MS = 75L` or on screen change event).
  - Pins `expectedPackage` across steps and verifies `pendingEdit` text in the same editable field before advancing.
- **Safety gate (`RiskDeclaration` + `ConfirmPolicyGate`):**
  - `confirmSend` now defaults to `false` (so `SEND` / `CHANGE` skip cards when authorized and clean), while `MONEY`, `SECURITY`, and bulk/permanent `DELETE` always prompt.
  - Any third-party text (`!userText` tool output, screens, web results) sets `runThirdParty = true`, re-tightening confirmation rules.

### 3.4 `VoiceInput`, Floating Orb, & `GeminiLive`
- **Floating voice entry:**
  - `PhoneUseAccessibilityService.onServiceConnected()` starts `FloatingVoiceButton` (`overlay/FloatingVoiceButton.kt`) observing `combine(settings.floatingButton, runner.running)`.
  - Uses `TYPE_ACCESSIBILITY_OVERLAY` (no `SYSTEM_ALERT_WINDOW` permission required), draggable anywhere, hides automatically during active runs, and launches translucent `AssistVoiceActivity` with `autoStart = true` and `sendsWithoutTap = true`.
- **Speech recognition (`voice/VoiceRecognizer.kt` + `DictationSession.kt`):**
  - Queries `PackageManager` for `RecognitionService.SERVICE_INTERFACE` and (on API 31+) `SpeechRecognizer.isOnDeviceRecognitionAvailable()`.
  - If none found, sets `engine = VoiceEngine.Dialog` and falls back to `RecognizerIntent.ACTION_RECOGNIZE_SPEECH`.
  - Uses `SERVICE_PAUSE = 0` when `sendsWithoutTap = true` so recognition finishes automatically at end-of-speech and posts directly via `AssistSession.sender.submit()` (`Source.ASSIST`).
- **In-chat hands-free auto-send:** `Composer` passes `voiceAutoSend` (default `true`) into `rememberDraftVoiceInput(..., sendsWithoutTap = autoSend)`, which calls `ChatScreen.submitText(combined)` without tapping Send.
- **Gemini Live (`live/GeminiLive.kt` + `LiveScreen.kt` + `LiveUi.kt`):**
  - Opens WebSocket to `generativelanguage.googleapis.com/ws/...BidiGenerateContent` with `x-goog-api-key` and hardcoded `"model": "models/gemini-live-1"`.
  - Streams PCM 16 kHz audio + JPEG frames; executes validated actions (`point`, `tap`, `type_text`, `swipe`, `back`) behind `LiveScreen.manual` (`confirm = false` for declared risk).
  - Composer's dark pill now opens `LiveDialog` instead of OpenAI/Codex Skydive.

### 3.5 `FallbackModelClient`, `ModelRetry`, & `ChatCompletionsClient`
- **Encrypted key storage:** `SettingsStore` keeps primary Gemini key (`gemini_api_key`) and comma-separated backup keys (`gemini_backup_api_keys`) encrypted in `SecretBox` (Android Keystore AES-GCM, `Dispatchers.IO`). `geminiKeys()` returns `[primary, ...backups]` deduplicated.
- **Intra-provider key rotation (`model/ChatCompletionsClient.kt`):**
  - On `ModelException.isRateLimitOrQuota` (HTTP `429` or `RESOURCE_EXHAUSTED` / `quota exceeded` / `insufficient_quota`), immediately rotates `activeKeyIndex` to the next distinct key, preserves `callTurn` / `callReasoning`, and reports only `(nextKey, totalKeys)` via `ModelStatusObserver` (never raw keys).
  - `keyRefused()` masks every configured key (length ≥ 4) as `***`.
- **Cross-provider fallback (`agent/FallbackModelClient.kt` + `app/ModelBackend.kt`):**
  - `FALLBACK_PROVIDER_ORDER`: `COMPATIBLE` (OpenRouter / Groq with saved key) → `GROK` → `CLAUDE` → `API_KEY` → `GEMINI` (skipping primary).
  - `ModelRetry.callWithFallback()` switches immediately on `429` / quota failure (zero backoff wait when another candidate exists), remembers `active` for later steps in the run, resets partial streamed text (`onRetry`), and emits a run-log note (`AgentEvent.Log`) such as `Rate limit on Gemini — switching to Groq`.

---

## 4. Top 5 Bottlenecks & Weak Spots to Fix Next
*(Prioritized specifically for **Moto G5 Plus, crDroid, no Google Play Services, Gemini free API**)*

1. **No Google Play Services / Google App breaks `SpeechRecognizer` (CRITICAL for voice-to-click)**
   - `VoiceRecognizer.detectEngine()` relies solely on Android `RecognitionService` or API 31+ on-device recognition (`Moto G5 Plus` on crDroid without GMS/Google App typically has neither, causing `VoiceError.UNAVAILABLE`).
   - **Fix next:** Add a direct **record-PCM/AAC → Gemini multimodal audio transcription** fallback inside `VoiceRecognizer` / `AssistVoiceActivity` (using the existing `geminiKeys()` + backup rotation) so hands-free voice always works on de-Googled ROMs.

2. **Full `takeScreenshot()` + `confirmationSnapshot()` overhead on Snapdragon 625 (HIGH latency)**
   - Every turn triggers `overlay.hiddenForCapture()`, `HardwareBuffer → ARGB_8888 → createScaledBitmap → JPEG`, plus a `345 ms` cooldown retry when called back-to-back. `LiveScreen.frame()` is even heavier: **two** full `confirmationSnapshot()` reads + **one** screenshot per frame.
   - **Fix next:** Add a **tree-first / screenshot-on-demand** mode for standard Gemini agent runs (skip sending screenshots when the Accessibility tree has clear clickable labels; attach screenshots only when unlabeled/canvas/game or requested via `screenshot`), and drop `LiveScreen.frame()`'s redundant second `confirmationSnapshot()` except immediately before dispatching an action.

3. **Coordinate-space mismatch on fallback from Gemini → Claude / OpenAI API (MEDIUM–HIGH correctness)**
   - `AgentLoop` builds the system prompt and `CoordinateSpace` once at run start from the primary model's `VisionProfile` (Gemini = `NORMALIZED_1000`, `0–1000`). If `FallbackModelClient` switches mid-run to `Claude` or `OpenAI API` (`IMAGE_PIXELS`), coordinates will miss targets. (Fallbacks to **Groq / OpenRouter / Grok** match `NORMALIZED_1000`.)
   - **Fix next:** Order `FALLBACK_PROVIDER_ORDER` by matching `VisionProfile.format` first, or dynamically re-render `ScreenLayout` / inject a developer note when switching between `NORMALIZED_1000` and `IMAGE_PIXELS`.

4. **Gemini free-tier payload size & no `reasoning_effort` omission fallback on first turn (MEDIUM latency)**
   - `AgentLoop` sends ~30+ tool schemas plus a full prompt on every turn, and `ChatCompletionsClient` sends `reasoning_effort: "low"` even if a free-tier model doesn't support it (paying an extra 400 round trip before caching in `noEffort`), plus `stream_options: {include_usage: true}` can trigger the same round trip on some OpenRouter/Groq endpoints.
   - **Fix next:** Pre-seed `noEffort` for `gemini-2.5-flash-lite` / models known to reject `reasoning_effort`, trim unused tool modules (`FileModule`, `RoutineModule`, `ConnectorModule`, `MessagingModule`) when not needed on voice quick-commands, and add a **lean prompt mode** for Gemini Flash-Lite.

5. **Process/service resilience on 3–4 GB RAM crDroid + `LiveProtocol` hardcoded model & `GMS` leftovers (MEDIUM reliability)**
   - On crDroid with 3–4 GB RAM, `PhoneUseAccessibilityService` (which hosts `FloatingVoiceButton`) can be killed aggressively during heavy apps unless battery optimization is exempted and a lightweight foreground service pins it while enabled.
   - `LiveProtocol.setup()` hardcodes `"model": "models/gemini-live-1"` (no backup key rotation inside `connectLive()`, no configurable Live model, and prompt still says `"OpenPhoneUse Live"`).
   - `RoutineScheduler.kt` still imports `play-services-location` (unused on a no-GMS phone; safe at runtime because gated by `placesSupported`, but adds APK bloat).
   - **Fix next:** Wire `geminiKeys()` rotation into `connectLive()`, update Live prompt branding to `Igris Live`, prompt once for battery-optimization exemption on `FloatingVoiceButton` enable, and consider removing/isolating the `play-services-location` dependency for a leaner APK.

---

## 5. Key Constants Snapshot (Current State)

| Setting / Constant | File | Value |
|---|---|---|
| `maxSteps` | `agent/AgentLoop.kt` | `300` |
| `TARGET_WAIT_MS` / `TARGET_POLL_MS` | `agent/ToolExecutor.kt` | `5000L` / `75L` |
| `clickFallback` in `batch()` | `agent/ToolExecutor.kt` | Enabled (only `Gate.PASSED`, non-confirmed) |
| `confirmSend` default | `app/SettingsStore.kt` | `false` (`MONEY`/`SECURITY`/`DELETE` locked ON) |
| `geminiLive` default | `app/SettingsStore.kt` | `true` |
| `voiceAutoSend` default | `app/SettingsStore.kt` | `true` |
| `floatingButton` default | `app/SettingsStore.kt` | `true` |
| `authMode` default | `app/SettingsStore.kt` | `AuthMode.GEMINI` |
| `GEMINI_DEFAULT` | `app/ModelProviders.kt` | `"gemini-2.5-flash-lite"` |
| `GEMINI_PRESETS` | `app/ModelProviders.kt` | `["gemini-2.5-flash-lite", "gemini-flash-latest"]` |
| `REASONING_EFFORT` | `app/SettingsStore.kt` | `"low"` |
| `ControlSpeed.FAST` (default) | `app/SettingsStore.kt` | `0.55×` |
| Gemini `ImageLimits` | `model/VisionProfile.kt` | `maxEdge = 800`, `NORMALIZED_1000` |
| Screenshot JPEG quality | `service/AccessibilityDeviceController.kt` | `55` |
| `ScreenAwake.LIMIT_MS` | `app/ScreenAwake.kt` | `2 hours` (+ `FLAG_KEEP_SCREEN_ON` in `MainActivity`) |
