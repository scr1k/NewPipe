# AGENTS.md — Codex / coding-agent notes (scr1k NewPipe fork)

## Read first

- **[docs/STAGE2_HANDOFF_FOR_CODEX.md](docs/STAGE2_HANDOFF_FOR_CODEX.md)** — the authoritative
  "done / not done / verified / how to build / next steps" checklist for Stage 2.
  If you are an automated agent picking this repo up: read this before editing anything.
- [docs/STAGE2_PREFETCH_AND_MODELS.md](docs/STAGE2_PREFETCH_AND_MODELS.md) — detailed Stage 2
  architecture, cache-key formulas, prompts, measured emulator numbers and honest coverage table.
- [docs/ONDEVICE_LLM.md](docs/ONDEVICE_LLM.md) — on-device llama.cpp/JNI/Hy-MT2 adaptation.
- [docs/LIQUID_GLASS_AI_SUBTITLES.md](docs/LIQUID_GLASS_AI_SUBTITLES.md) — Stage 1 glass UI and
  Stage 1 subtitles design; some Stage 1 limitations were superseded by Stage 2 (handled inline).

## Current state (2026-12-20)

- Branch: `feat/liquid-glass-ai-subtitles` (fork `scr1k/NewPipe`; origin = this fork). **Do not open
  PRs against upstream NewPipe; do not force-push.**
- Stage 1 (`3b659ae`), Stage 2 code (`ef90e64`) and the Stage 2 handoff docs are pushed.
- **Verified:** 155/155 subtitle JVM tests; Kotlin/Java compile, KSP, ktlint, runCheckstyle,
  checkDependenciesOrder; `assembleDebug` (arm64+x86_64) and `assembleContinuous` (arm64, R8);
  zipalign 16 KB check; x86_64 API 35 emulator: real PeerTube VTT prefetch, Room cache, cached
  replay, and **one real Hy-MT2 cue**.
- **Not verified (do not claim as done):** real ARM64 phone runtime/performance; multi-cue Hy-MT2
  quality/speed; real translation-quality evaluation; Qwen contextual path on emulator; E2E seek /
  live fallback / background / track-switch / download-resume scenarios; YouTube (blocked by bot
  check in this environment); 1.1 GB UI download. Full prioritized list:
  [handoff §2](docs/STAGE2_HANDOFF_FOR_CODEX.md#2-尚未完成--未验证--技术债todo按优先级).

## Hard rules for edits

- **Never commit** `.tmp/`, model weights (`*.gguf`), API keys/secrets, `D:\NEWPIPE\.dist` outputs,
  or QA screenshots outside `docs/screenshots/`. Models are user-supplied/downloaded at runtime,
  never bundled in the APK.
- **Do not modify vendored `app/src/main/cpp/llama.cpp/**`.** Only the thin JNI in
  `app/src/main/cpp/llama_jni.cpp` is project-owned. Keep the old 7 JNI exports compatible.
- **Do not change the main Room DB (`newpipe.db`) or backups.** Subtitle cache is the independent
  `subtitle_cache.db` (Room 3) only.
- Keep `buildSrc/build.gradle.kts` committed state free of the local-repo seed (see below).
- One logical change per commit; keep Stage 2/3 work reviewed and tested before pushing.
- If you finish an item in handoff §2/§5, update the handoff and record device model / SoC / RAM /
  Android version / exact command / actual numbers. Never present x86_64 emulator figures as phone
  performance.

## Build / test environment (Windows, D: paths — adjust if on another machine)

Always source the local environment first:

```powershell
Set-ExecutionPolicy -Scope Process Bypass -Force
. D:\NEWPIPE\build-env.ps1
Set-Location D:\NEWPIPE\NewPipe
```

- **Only one Gradle process at a time** (`--no-daemon`); concurrent runs hit `buildLogic.lock`
  timeouts.
- Use `--offline --no-daemon -DskipFormatKtlint` for Gradle runs. `-DskipFormatKtlint` only skips
  auto-format — it does **not** skip ktlint/checkstyle checks. Run `formatKtlint` first when imports
  change, then tests.
- **Offline buildSrc trap:** committed `buildSrc/build.gradle.kts` only has `gradlePluginPortal()`;
  on this machine that hangs downloading `kotlin-compiler-embeddable:2.4.21`. To build offline,
  temporarily add `maven(url = "file:///D:/NEWPIPE/.gradle/local-repo")` before
  `gradlePluginPortal()`, keep `--offline`, then **revert it before committing**
  (`git checkout -- buildSrc/build.gradle.kts`). The jar lives under
  `D:\NEWPIPE\.gradle\local-repo\org\jetbrains\kotlin\kotlin-compiler-embeddable\2.4.21\`.
- Commands:

  ```powershell
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint formatKtlint
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint assembleDebug
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint assembleContinuous   # R8, ~19 min
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint runCheckstyle checkDependenciesOrder
  ```

- Emulator AVD `newpipe_glass` (x86_64 API 35, 4 GB, no acceleration): set
  `ANDROID_EMULATOR_HOME=D:\NEWPIPE\.android` and
  `LOCALAPPDATA=D:\NEWPIPE\.tmp\localappdata`; use
  `-no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -memory 4096 -cores 4 -no-snapshot`.
  Hy-MT2 on this emulator takes ~5.6 min for one short cue — expect slow `adb`/UI.
- QA-only helpers live in `D:\NEWPIPE\.tmp\` (not tracked): `qa-fake-translate-server.py`
  (port 18080), `pull-cache-db.bat`, `qa-inspect-*.py`, `qa-*.png`, `ui*.xml`, `models/`.
  `adb reverse tcp:18080 tcp:18080` plus local provider `http://127.0.0.1:18080/v1`.
- Plan/audit scratch files also live in `D:\NEWPIPE\.tmp\`; do not commit them.
- Prebuilt APKs: `D:\NEWPIPE\dist\NewPipe-Android15-AGSL-OnDevice-stage2-{debug,continuous-arm64}.apk`
  (not in Git). Stage 1 APKs are kept in the same directory.

## Where to start for the next task

Read [handoff §2 "未完成"](docs/STAGE2_HANDOFF_FOR_CODEX.md#2-尚未完成--未验证--技术债todo按优先级) and
[§5 "下一步"](docs/STAGE2_HANDOFF_FOR_CODEX.md#5-建议的下一步给-codex-的-backlog). Highest priority:
real ARM64 device validation + Hy-MT2/Qwen benchmarks, then E2E scenarios and translation quality.

Key entry points: `subtitle/prefetch/SubtitlePrefetchController.kt` (scheduler, owned by
`player/Player.java`), `subtitle/timeline/*`, `subtitle/cache/*`, `subtitle/SubtitleTranslationProtocol.kt`,
`subtitle/ondevice/{OnDeviceModelProfile,OnDevicePromptAdapter,OnDeviceTranslationClient}.kt`,
`app/src/main/cpp/llama_jni.cpp`, `subtitle/model/*`, `settings/SubtitleTranslationSettingsActivity.kt`.
