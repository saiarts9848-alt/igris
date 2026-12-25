# Igris Project Rules

## Product & Model Constraints
- **No GPT / ChatGPT / OpenAI / Skydive dependency:** Igris is a fork of upstream OpenPhoneUse (base commit `db3a107`) that must run completely on **Gemini API keys** (and optional non-GPT OpenAI-compatible API providers like Groq or OpenRouter) without ChatGPT login, Codex, or Skydive.
- **Target device:** Optimize for **Moto G5 Plus (XT1687, Snapdragon 625, 3–4 GB RAM) running crDroid with no Google Play Services (GMS)** and **Gemini free API**.
  - Never assume GMS or Google App `SpeechRecognizer` is available.
  - Keep screenshot resolution/quality, settle waits, and reasoning effort fast and lean (`gemini-2.5-flash-lite`, `REASONING_EFFORT="low"`, `ControlSpeed.FAST`).
  - Keep the **always-on floating voice button** (`TYPE_ACCESSIBILITY_OVERLAY`), **hands-free voice auto-send**, and **keep-screen-awake** behavior working.
- **Security:** Store all API keys strictly in `SecretBox` (Android Keystore). Never log raw keys, tokens, or secrets. Keep `MONEY`, `SECURITY`, and bulk/permanent `DELETE` confirmation hard blocks intact.

## Repository & Testing Conventions
- The git repository root is `C:\Users\ADMIN\Desktop\igris\igris\` (nested inside workspace `C:\Users\ADMIN\Desktop\igris\`).
- Upstream OpenPhoneUse base commit is `db3a107` — distinguish upstream behavior from Igris fork changes when auditing or documenting.
- Unit tests run with `user.language=ko`. Any test asserting English `tr(en, ko)` text must set `Lang.korean = false` in `@Before` and restore it in `@After`.
- Changing tool names, order, or descriptions breaks `ToolSpecsPinTest`; avoid editing tool spec descriptions unless intentionally updating its pinned hash.
- User-facing strings must provide both English and Korean via `tr(en, ko)`.
- Keep `.agents/skills/` gitignored (do not commit cloned external skills).

## Local Windows Build Environment
- Shell is Windows PowerShell 5.1 (use `;` instead of `&&` / `||`; prefer `curl.exe -L` over `Invoke-WebRequest` for large downloads).
- JDK 17: `C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot`
- Android SDK: `C:\Users\ADMIN\AppData\Local\Android\Sdk` (with `platform-tools`, `build-tools/36.0.0`, `platforms/android-36`, `platforms/android-37.0`)
- Set `$env:JAVA_HOME` and `$env:ANDROID_HOME` when running `.\gradlew.bat`.
