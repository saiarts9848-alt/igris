# Project: Igris Token & Rate-Limit Optimization

## Architecture
- Single-module Android project (`:app`, `com.phoneuse`) using Kotlin + Jetpack Compose, targeting Moto G5 Plus (XT1687, Snapdragon 625, 3-4 GB RAM, crDroid without GMS) and Gemini free-tier API (`gemini-2.5-flash-lite` via `ChatCompletionsClient`).
- Request flow: Entry points (`ChatViewModel`, `PhoneUseSession`, `PhoneUseAccessibilityService`, `RoutineSystem`) -> `AgentRunner.send()` / `run()` -> (new: `LocalCommandRouter` 0-LLM-call fast-path) -> `AgentLoop.run()` -> `ModelRetry` / `FallbackModelClient` -> `ChatCompletionsClient`.
- Screen perception flow: `AccessibilityDeviceController` + `AccessibilityTreeReader` + `TreeCompressor` + `SetOfMark` + `VisionProfile` -> `ToolExecutor.shown()` -> `AgentLoop.addOutput()` / `addImage()`.

## Code Layout
- `app/src/main/java/com/phoneuse/app/`: `AgentRunner.kt`, `ModelProviders.kt`, `SettingsStore.kt`
- `app/src/main/java/com/phoneuse/agent/`: `AgentLoop.kt`, `AgentPrompt.kt`, `ModelPlans.kt`, `ModelRetry.kt`, `ScreenWatch.kt`, `ToolExecutor.kt`, `ToolRegistry.kt`, `LocalCommandRouter.kt` (new)
- `app/src/main/java/com/phoneuse/model/`: `ChatCompletionsClient.kt`, `VisionProfile.kt`, `ModelTypes.kt`
- `app/src/main/java/com/phoneuse/chat/`: `HistoryBuilder.kt`
- `app/src/main/java/com/phoneuse/screen/`: `TreeCompressor.kt`
- `app/src/main/java/com/phoneuse/service/`: `AccessibilityDeviceController.kt`, `OpenUriPolicy.kt`
- `app/src/main/AndroidManifest.xml`: `<queries>` for package-targeted intents
- `app/src/test/java/com/phoneuse/`: unit tests (with `app/src/test/java/com/phoneuse/e2e/` for E2E Testing Track)

## Feature Inventory
Every Survey feature assigned a milestone (none unassigned).
| # | Feature | Description | Milestone | Source |
|---|---------|-------------|-----------|--------|
| 1 | Disable Speculation restarts on Gemini | Gate `Speculation` (`ScreenWatch`) off for `AuthMode.GEMINI` so UI transitions do not cancel and restart in-flight requests up to 2x per step | M1 | Survey 1 & 2 |
| 2 | Disable LookupPlanner on Gemini | Skip `lookupModel` (`AgentRunner.kt:596`) for `AuthMode.GEMINI` to avoid extra step-1 planning calls | M1 | Survey 1 & 2 |
| 3 | Gemini quota detection & 429 parsing | Align `ModelRetry.usageLimit(e)` with `RESOURCE_EXHAUSTED` / `quota exceeded` / `exceeded your current quota` to stop wasted retries, and parse `Retry-After` / `retry-after-ms` & `error.code` in `ChatCompletionsClient.stream()` | M1 | Survey 1 |
| 4 | Tighten history & loop budgets for Gemini | Reduce `HistoryBuilder` `maxChars` (`24_000` -> lean Gemini budget), `AgentLoop.inputBudgetChars` (`300_000` -> lean budget), and disable `describePreviousStep` (`StepObservations`) in Gemini/lean mode | M1 | Survey 1 |
| 5 | Fix stale UserImage retention | Clear earlier `InputItem.UserImage` items in `AgentLoop` whenever a new screen arrives even if `treeFirst` skips the screenshot (`result.screenshot == null`) | M2 | Survey 2 |
| 6 | Avoid forcing screenshot on first "no visible change" | Do not force `Capture.IMAGE` on the first `"no visible change"` when `treeFirst` is enabled and screen has sufficient labeled elements | M2 | Survey 2 |
| 7 | Avoid double JPEG encode & tune image/tree caps | Defer JPEG encoding in `AccessibilityDeviceController` until after `SetOfMark` annotation, and tighten `TreeCompressor` (`maxElements`, `MAX_LABEL`) / `VisionProfile` (`maxEdge`, JPEG quality) for Gemini lean mode | M2 | Survey 2 |
| 8 | Eliminate unnecessary thinking tokens | Change Gemini default `REASONING_EFFORT` from `"low"` to `"none"` (where supported by `gemini-2.5-flash-lite`) to avoid thinking-token overhead on simple navigation | M2 | Survey 2 |
| 9 | Lean system prompt & ModelPlans for Gemini | Provide a compact Gemini system prompt profile (`AgentPrompt.kt`, `ModelPlans.GUIDANCE`) removing irrelevant domain essays and encouraging `open_uri` search deep links + `stay_in_app=true` | M3 | Survey 1 & 3 |
| 10 | Dynamic tool-list filtering in AgentLoop | Filter `AgentLoop.tools` dynamically for Gemini/lean mode (omitting irrelevant tool modules when not needed) while keeping `ToolExecutor.specs` and `ToolSpecsPinTest` intact | M3 | Survey 1 & 2 |
| 11 | 0-LLM-call LocalCommandRouter | Pre-LLM deterministic router in `AgentRunner.run()` for unambiguous app launches (`"open <app>"`) and app+search deep links (e.g. YouTube search via `https://www.youtube.com/results?search_query=...` or package-targeted `intent:` URI + `<queries>` in `AndroidManifest.xml`), returning `stayInApp=true` with 0 LLM calls | M4 | Survey 3 |

## Milestones
| # | Name | Scope | Dependencies | Status |
|---|------|-------|-------------|--------|
| M1 | Request & Retry Efficiency | Features 1-4: Speculation gate, LookupPlanner gate, ModelRetry/ChatCompletionsClient 429/quota handling, HistoryBuilder/AgentLoop budgets | none | DONE (146/146 M1+pin tests, Auditor CLEAN) |
| M2 | Vision, Tree & Reasoning Token Reduction | Features 5-8: Stale UserImage fix, `no visible change` screenshot fix, single-pass JPEG + TreeCompressor/VisionProfile tuning, `reasoning_effort="none"` | M1 | IN_PROGRESS (b8ac4937bcbb3dd88cb11b511958b6cb) |
| M3 | Prompt & Tool Schema Slimming | Features 9-10: Lean Gemini `AgentPrompt` + `ModelPlans.GUIDANCE` + `open_uri` deep-link guidance, dynamic `AgentLoop.tools` filtering (preserving `ToolSpecsPinTest`) | M2 | PLANNED |
| M4 | 0-LLM-Call Local Command Router | Feature 11: `LocalCommandRouter` in `AgentRunner.run()` for app launches & YouTube/app search deep links + `AndroidManifest.xml` `<queries>` | M3 | PLANNED |
| E2E | E2E Testing Track | Opaque-box requirement-driven 4-tier test suite under `app/src/test/java/com/phoneuse/e2e/` + `TEST_INFRA.md` + `TEST_READY.md` | none | IN_PROGRESS (b8503fa946bfa086ade49a284bf4d424) |
| Final | Final Milestone (E2E Pass + Tier 5) | Phase 1: Pass 100% of E2E tests (Tiers 1-4); Phase 2: Tier 5 adversarial coverage hardening; Whole-Project Forensic Audit | M4, E2E | PLANNED |

## Interface Contracts
### `AgentRunner` ↔ `LocalCommandRouter`
- `LocalCommandRouter.tryRoute(userText: String, installedApps: List<AppInfo>, packageInstalled: (String) -> Boolean): LocalRoute?`
- `LocalRoute` executes via `LiveDeviceController.openUri(...)` or `launchApp(...)` and returns a completion summary (`stayInApp = true`) without invoking `resolveBackend()` or `AgentLoop`.

### `AgentLoop` ↔ `ToolRegistry` / `ToolSpecsPinTest`
- `ToolExecutor.specs` order, names, descriptions, and parameters MUST remain unchanged so `ToolSpecsPinTest` continues to pass.
- Tool filtering for Gemini/lean mode happens only when constructing `AgentLoop.tools` (or via an explicit filter helper).
