# E2E Test Infrastructure — Igris Token & Rate-Limit Optimization

## 1. Overview & Package Layout
The 4-tier E2E test suite lives in `app/src/test/java/com/phoneuse/e2e/` (`package com.phoneuse.e2e`) and runs on **pure JVM JUnit 4** (`testDebugUnitTest`) without Robolectric or MockK:

- `E2eTestInfra.kt` — Shared test infrastructure, fakes, MockWebServer SSE harness, reflection bridge, and snapshot/turn builders.
- `E2eSmokeTest.kt` — **Tier 1 (Smoke):** Fast sanity checks across `SettingsStore`, `ModelProviders`, `ChatCompletionsClient`, `AgentLoop`, `ToolExecutor`, and `LocalCommandRouterBridge`.
- `E2eM1ContractsTest.kt` — **Tier 2 (M1 Contracts, Features 1–4):** Speculation gate, LookupPlanner gate, Gemini `RESOURCE_EXHAUSTED` / `Retry-After` 429 handling, and lean `HistoryBuilder` / `AgentLoop` budgets.
- `E2eM2ContractsTest.kt` — **Tier 2 (M2 Contracts, Features 5–8):** Stale `UserImage` eviction, first `"no visible change"` skip in `treeFirst` mode, single-pass `SetOfMark` + `VisionProfile` / `TreeCompressor` caps, and `reasoning_effort = "none"` default.
- `E2eM3ContractsTest.kt` — **Tier 2 (M3 Contracts, Features 9–10):** Lean Gemini `AgentPrompt`, dynamic `AgentLoop` tool filtering, and `ToolExecutor.specs` pin preservation.
- `E2eM4ContractsTest.kt` — **Tier 2 (M4 Contracts, Feature 11):** `LocalCommandRouter` 0-LLM-call app launch & YouTube search deep-link routing + `AndroidManifest.xml` `<queries>` check.
- `E2eIntegrationFlowsTest.kt` — **Tier 3 (Integration Flows):** Multi-component flows (YouTube 3-hr daily use case, multi-step `treeFirst` image eviction, 429 key rotation + fast-fail, long conversation compaction).
- `E2eBoundaryStressTest.kt` — **Tier 4 (Boundary & Stress):** 500-node `TreeCompressor`, 50-message `HistoryBuilder` + `ImageBudget`, malformed 429 headers + key masking, `LocalCommandRouter` rejection of multi-step requests & URL encoding, and mid-stream `AgentLoop` cancellation.

---

## 2. Fakes, Helpers & Bridges (`E2eTestInfra.kt`)
1. **`LangRule : TestWatcher`**
   - Gradle sets `user.language=ko` in `app/build.gradle.kts`.
   - `LangRule` saves `Lang.korean` in `starting()`, sets `Lang.korean = false` for deterministic English `tr(en, ko)` assertions, and restores the prior value in `finished()`.
2. **`E2eMemoryPrefs : DataStore<Preferences>`**
   - Thread-safe in-memory `DataStore<Preferences>` backed by `MutableStateFlow(emptyPreferences())` + `Mutex` for pure-JVM `SettingsStore` tests.
3. **`E2eSecretBox : SecretBox`**
   - Pass-through `seal`/`open` implementation for pure-JVM `SettingsStore` tests (no Android Keystore required).
4. **`E2eScriptedModel : ModelClient`**
   - Accepts a `script: List<Any>` of `ModelTurn` or `Throwable`, optional `delayMs: Long`, and `onCall: (Int) -> Unit`.
   - Records `inputs`, `prompts`, `specs`, `toolNames`, and `endRunCount`.
5. **`E2eFakeDevice : DeviceController`**
   - Configurable `snapshots`, `screenshotBytes`, `apps`, `revision`, `playing`, `quickWindowMs`, `liveHash`, and `snapshotHook`.
   - Records `calls`, `openedUris`, `launchedApps`, `requestedLimits`, and `annotatedCalls`.
6. **`E2eSseServer`**
   - Wraps `okhttp3.mockwebserver.MockWebServer` (`start()`, `shutdown()`, `url(path)`).
   - Helpers: `enqueueSse(vararg chunks: String)`, `enqueue429(body: String, headers: Map<String, String> = emptyMap())`, `enqueueJsonError(code: Int, body: String, headers: Map<String, String> = emptyMap())`, `takeRequest()`, `takeRequestJson()`, and `E2eSseServer.shutdownClient(http)` for clean `OkHttpClient` teardown.
7. **`LocalCommandRouterBridge`**
   - Reflection bridge to `com.phoneuse.agent.LocalCommandRouter` so the E2E suite compiles cleanly prior to M4.
   - Resolves `Class.forName("com.phoneuse.agent.LocalCommandRouter")`, invokes `tryRoute(userText, installedApps, packageInstalled)`, and returns `LocalRouteResult(uri, packageName, summary, stayInApp)` or `null`.
   - Throws `AssertionError("LocalCommandRouter not implemented yet (M4)")` until M4 lands, and throws an explicit `AssertionError` if any expected `LocalRoute` property is missing or inaccessible.

---

## 3. How to Run
Run all E2E tests:
```bash
./gradlew testDebugUnitTest --tests "com.phoneuse.e2e.*" --console=plain
```

Run the tool-spec pin check (must always pass):
```bash
./gradlew testDebugUnitTest --tests "com.phoneuse.ToolSpecsPinTest" --console=plain
```

Run a specific tier or milestone contract test:
```bash
./gradlew testDebugUnitTest --tests "com.phoneuse.e2e.E2eSmokeTest" --console=plain
./gradlew testDebugUnitTest --tests "com.phoneuse.e2e.E2eM1ContractsTest" --console=plain
```

---

## 4. Compilation Safety & `ToolSpecsPinTest` Rules
- **Compilation Safety:** Tests in `com.phoneuse.e2e` only reference existing public/`internal` APIs or use `LocalCommandRouterBridge` for M4's new class, so the suite compiles immediately at all milestones (pre-M1 through M4).
- **No `@Ignore` / No Fake Passes:** Every test runs real production code and asserts real requirements. Tests targeting unimplemented M1–M4 behavior are tagged `[FAIL_UNTIL_M1]`, `[FAIL_UNTIL_M2]`, `[FAIL_UNTIL_M3]`, or `[FAIL_UNTIL_M4]`.
- **`ToolSpecsPinTest` Invariant:** `ToolExecutor.specs` names, order, descriptions, and parameters MUST remain unchanged; M3 tool filtering applies to `AgentLoop`'s model-facing `tools` list.

---

## 5. Requirement-to-Test Matrix

| Tier | Test Class & Method | Feature / Requirement | Status |
|---|---|---|---|
| **T1** | `E2eSmokeTest.smokeGeminiDefaultsAndEndpoint` | Gemini default `AuthMode.GEMINI`, model, endpoint | `[PASS_NOW]` |
| **T1** | `E2eSmokeTest.smokeChatCompletionsClientStream` | `ChatCompletionsClient` SSE text + tool call | `[PASS_NOW]` |
| **T1** | `E2eSmokeTest.smokeAgentLoopBasicRun` | `AgentLoop` `open_app` + `finish` lifecycle | `[PASS_NOW]` |
| **T1** | `E2eSmokeTest.smokeToolExecutorSpecsPinIntact` | `ToolExecutor.specs` core tools present | `[PASS_NOW]` |
| **T1** | `E2eSmokeTest.smokeLocalCommandRouterYouTubeLaunch` | F11: 0-LLM-call YouTube launch | `[FAIL_UNTIL_M4]` |
| **T2** | `E2eM1ContractsTest.f1_speculationRestartsDisabledOnGemini` | F1: `AgentRunner.loopConfigFor(GEMINI).speculation == false` disables Speculation restarts | `[PASS_NOW]` |
| **T2** | `E2eM1ContractsTest.f2_lookupPlannerNotInvokedWhenDisabledForGemini` | F2: `AgentRunner.loopConfigFor(GEMINI).allowLookupPlanner == false` omits `LookupPlanner` | `[PASS_NOW]` |
| **T2** | `E2eM1ContractsTest.f3_geminiQuotaErrorsStopRetriesImmediately` | F3: `ModelRetry.usageLimit` stops on `RESOURCE_EXHAUSTED` | `[PASS_NOW]` |
| **T2** | `E2eM1ContractsTest.f3_chatCompletionsParsesRetryAfterAndErrorCodeOn429` | F3: `ChatCompletionsClient` parses `Retry-After` & `error.code == "RESOURCE_EXHAUSTED"` | `[PASS_NOW]` |
| **T2** | `E2eM1ContractsTest.f4_historyBuilderLeanBudgetDropsOldTurns` | F4: `AgentRunner.loopConfigFor(GEMINI)` (`GEMINI_MAX_CHARS`, `GEMINI_INPUT_BUDGET_CHARS`, `describePreviousStep = false`) | `[PASS_NOW]` |
| **T2** | `E2eM1ContractsTest.f4_agentLoopCompactsInputUnderLeanBudget` | F4: `AgentLoop` compacts under lean `inputBudgetChars` | `[PASS_NOW]` |
| **T2** | `E2eM2ContractsTest.f5_staleUserImageEvictedWhenTreeFirstSkipsScreenshot` | F5: Stale `UserImage` evicted when `treeFirst` skips shot | `[FAIL_UNTIL_M2]` |
| **T2** | `E2eM2ContractsTest.f6_firstNoVisibleChangeDoesNotForceScreenshotOnRichTreeFirstScreen` | F6: 1st `"no visible change"` skips shot on rich screen; 2nd consecutive falls back to `Capture.IMAGE` | `[FAIL_UNTIL_M2]` |
| **T2** | `E2eM2ContractsTest.f7_singlePassJpegAndNoDoubleEncodeInAnnotate` | F7: Single-pass `annotateScreenshot` + `VisionProfile` limits | `[PASS_NOW]` |
| **T2** | `E2eM2ContractsTest.f7_visionProfileAndTreeCompressorCapsTightenedForGemini` | F7: `VisionProfile` (`maxEdge <= 640`) & `TreeCompressor` (`labels <= 80`) caps | `[FAIL_UNTIL_M2]` |
| **T2** | `E2eM2ContractsTest.f8_geminiDefaultReasoningEffortEliminatesThinkingTokens` | F8: `REASONING_EFFORT == "none"` & request JSON | `[FAIL_UNTIL_M2]` |
| **T2** | `E2eM3ContractsTest.f9_leanGeminiPromptReducesCharsAndGuidesOpenUri` | F9: Lean Gemini prompt size & `open_uri` / `stay_in_app` guidance | `[FAIL_UNTIL_M3]` |
| **T2** | `E2eM3ContractsTest.f10_agentLoopFiltersIrrelevantToolsInLeanMode` | F10: Dynamic `AgentLoop` tool filtering in lean mode | `[FAIL_UNTIL_M3]` |
| **T2** | `E2eM3ContractsTest.f10_toolExecutorSpecsRemainUnchangedForPinTest` | F10: `ToolExecutor.specs` unchanged | `[PASS_NOW]` |
| **T2** | `E2eM4ContractsTest.f11_localRouterLaunchesAppWithZeroLlmCalls` | F11: `LocalCommandRouter` launches app with 0 LLM calls | `[FAIL_UNTIL_M4]` |
| **T2** | `E2eM4ContractsTest.f11_localRouterRoutesYouTubeSearchToDeepLink` | F11: `LocalCommandRouter` routes YouTube search deep link | `[FAIL_UNTIL_M4]` |
| **T2** | `E2eM4ContractsTest.f11_manifestDeclaresQueriesForPackageTargetedIntents` | F11: `AndroidManifest.xml` `<queries>` block for YouTube / `https` | `[FAIL_UNTIL_M4]` |
| **T3** | `E2eIntegrationFlowsTest.flowA_youtubeSearch3HrDailyUseCase` | End-to-end YouTube search fast-path + fallback (`stayInApp=true`, `effort="none"`) | `[FAIL_UNTIL_M4]` |
| **T3** | `E2eIntegrationFlowsTest.flowB_treeFirstMultiStepEvictsStaleImagesAndSkipsNoChangeShot` | Multi-step `treeFirst` image eviction, 1st no-change skip & 2nd fallback | `[FAIL_UNTIL_M2]` |
| **T3** | `E2eIntegrationFlowsTest.flowC_gemini429QuotaExhaustionRotatesKeyThenFailsFast` | 429 `RESOURCE_EXHAUSTED` key rotation + fast-fail | `[PASS_NOW]` |
| **T3** | `E2eIntegrationFlowsTest.flowC2_gemini429RotatesToBackupKeyAndSucceeds` | 429 on primary key rotates to backup key & succeeds with 200 SSE | `[PASS_NOW]` |
| **T3** | `E2eIntegrationFlowsTest.flowD_longConversationHistoryAndLoopCompaction` | 30-msg `HistoryBuilder` truncation + `UserImage` retention + 10-step `AgentLoop` compaction | `[PASS_NOW]` |
| **T4** | `E2eBoundaryStressTest.stressTreeCompressor500NodesAndLongLabels` | 500-node `TreeCompressor` cap & `labels <= 80` truncation | `[PASS_NOW]` |
| **T4** | `E2eBoundaryStressTest.stressHistoryBuilder50MessagesAndImageBudget` | 50-message `HistoryBuilder` + `USER` attachments + `ImageBudget` exhaustion | `[PASS_NOW]` |
| **T4** | `E2eBoundaryStressTest.boundaryChatCompletions429MalformedHeadersAndKeyMasking` | Malformed 429 headers + 401/403 key masking | `[PASS_NOW]` |
| **T4** | `E2eBoundaryStressTest.boundaryLocalCommandRouterRejectsAmbiguousOrMultiStepRequests` | Blank, uninstalled-app, multi-step & ambiguous requests return `null` | `[FAIL_UNTIL_M4]` |
| **T4** | `E2eBoundaryStressTest.boundaryLocalCommandRouterUrlEncodesSpecialChars` | Special chars (`+`, `&`, `#`) URL-encoded in search URI | `[FAIL_UNTIL_M4]` |
| **T4** | `E2eBoundaryStressTest.stressAgentLoopCancellationMidStreamCleansUp` | Mid-stream cancellation propagates & calls `endRun()` once | `[PASS_NOW]` |
