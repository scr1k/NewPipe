# On-device GGUF subtitle translation (llama.cpp)

Status: implementation complete; Gradle build successful; **end-to-end emulator smoke passed**
(real SAF import + on-device llama.cpp inference; see "Verification").

## What it is

A third translation provider — **On-device GGUF** — for the AI subtitle translation feature. The
user imports a GGUF model (e.g. Qwen2.5-0.5B-Instruct Q4_K_M, ~0.4–0.5 GB) once; subtitle cues are
then translated **entirely inside the app** by llama.cpp. No network request, no local server, no
API key, no audio/video ever leaving the device. It complements the existing providers:

| provider id | engine | transport |
|---|---|---|
| `deepseek` | DeepSeek cloud chat-completions | HTTPS |
| `local` | Ollama / LM Studio / llama.cpp server (OpenAI-compatible) | HTTP(S) to localhost/private host |
| **`ondevice`** | **vendored llama.cpp v1.2.0 (CPU)** | **none — in-process JNI** |

Target: **Android 15+ (API 35)**. Release/continuous APKs ship `arm64-v8a`; debug APKs ship
`arm64-v8a` + `x86_64` (emulator).

## User flow

1. Settings → AI subtitle translation → Translation engine → **On-device GGUF (offline)**.
2. **Import GGUF model…** → system document picker → the file is copied into app-private storage
   (`filesDir/gguf-models/<name>.gguf`, SAF stream → `.part` → GGUF header validation → rename)
   with a progress line; the original file the user picked is untouched.
3. Model card shows `name · size · GGUF vN`; **Delete** removes the imported copy after a
   confirmation dialog (and releases the loaded model first).
4. Context size (tokens, default 2048, 512–8192) and inference threads (default 4, 1–8) are
   editable. **Save settings** persists provider/model path/context/threads/language.
5. **Test connection** runs the same translation pipeline with a fixed phrase and reports the
   translated text (or the classified error) — works for all three providers.
6. In the player, the existing AI subtitle overlay calls
   `SubtitleTranslationService.translate()`; the `ON_DEVICE` branch routes to the local engine and
   renders original/translation exactly like the other providers (including cancellation when the
   cue changes and the classified error messages).

## Files

### Native (`app/src/main/cpp/`)

| file | role |
|---|---|
| `CMakeLists.txt` | builds vendored llama.cpp (CPU only, static libs) + `llama_jni` → single `libllama_jni.so`; debug builds at `-O2 -g`; 16 KB page flags |
| `llama_jni.cpp` | thin JNI bridge: load/free/generate/cancel/modelInfo/version; UTF-8↔UTF-16; abort callback; error codes |
| `llama.cpp/` | **vendored llama.cpp v1.2.0** (MIT, commit `7b923e60af99239b876f33c192b736623ab573cf`), trimmed to CPU core (18.5 MB / 437 files) — see `llama_jni` README in `app/src/main/cpp/README.md` for exact contents and update procedure |
| `README.md` | vendor provenance, build flags, JNI contract, measured sizes |

### Kotlin: `app/src/main/java/org/schabi/newpipe/subtitle/ondevice/`

| file | role |
|---|---|
| `LlamaBridge.kt` | `LlamaErrorCode`, `LlamaNativeException`, JNI `external` functions, lazy `System.loadLibrary("llama_jni")` with graceful `isAvailable` |
| `GgufModelFile.kt` | pure GGUF header parsing/validation (magic, version, counts, size) — unit-testable, Android-free |
| `OnDeviceModelStore.kt` | models dir (`filesDir/gguf-models`), SAF import with progress + free-space check + `.part` cleanup, list/delete/resolve, filename sanitisation |
| `OnDeviceTranslationEngine.kt` | process-wide singleton: `OnDeviceRuntime` (context + Android 15/ABI support gate), model spec/info, mutex-serialised load/generate/release, OOM pre-check, request-id cancellation via `suspendCancellableCoroutine` + dedicated `newpipe-llama` worker thread, error classification |
| `OnDeviceTranslationClient.kt` | builds the shared chat prompt, calls the engine, parses with `SubtitleTranslationProtocol.parseTranslations`, retries once on malformed JSON, maps errors to `TranslationFailure` |

### Integration edits (existing files)

- `subtitle/SubtitleTranslationModels.kt` — `TranslationProvider.ON_DEVICE("ondevice")`;
  7 new `TranslationFailure` values (`MODEL_MISSING`, `MODEL_INVALID`, `MODEL_LOAD_FAILED`,
  `OUT_OF_MEMORY`, `CONTEXT_OVERFLOW`, `DEVICE_UNSUPPORTED`, `INFERENCE_FAILED`);
  `SubtitleTranslationConfig.onDeviceModelPath / onDeviceContextSize / onDeviceThreads` (+ defaults
  and limits); `validationFailure()` requires a model path for `ON_DEVICE`; `activeModel()` shows
  the GGUF file name.
- `subtitle/SubtitleTranslationProtocol.kt` — extracted `buildChatPrompt()` (data class
  `TranslationChatPrompt`) so the HTTP body and the on-device prompt are **byte-identical**;
  `buildRequestBody()` output unchanged.
- `subtitle/SubtitleTranslationService.kt` — constructor gains an injectable
  `OnDeviceTranslationClient`; `translate()` routes `ON_DEVICE` through it (same cache, same
  `TranslationOutcome` error mapping); cache prefix is `ondevice|modelPath|targetLanguage`.
  DeepSeek/local HTTP path untouched.
- `subtitle/SubtitleTranslationPreferences.kt` — three new preference keys
  (`on_device_model_path`, `on_device_context_size`, `on_device_threads`), defaults 2048 / 4.
- `subtitle/SubtitleTranslationMessages.kt` — provider name for `ON_DEVICE` + messages for the new
  failure categories.
- `subtitle/SubtitleTranslationOverlay.kt` — initialises `OnDeviceRuntime` with the app context
  (existing overlay flow otherwise unchanged).
- `settings/SubtitleTranslationSettingsActivity.kt` + `res/layout/activity_subtitle_translation_settings.xml`
  — third provider radio; on-device card (model summary, Import/Delete, context, threads, note);
  edge-to-edge: `WindowCompat.setDecorFitsSystemWindows(window, false)` and
  `ViewCompat.setOnApplyWindowInsetsListener(settingsScroll)` applying
  `systemBars() | displayCutout()` top/left/right and `max(bars.bottom, ime.bottom)` bottom
  (`clipToPadding=true`, backdrop stays full-bleed behind the bars); `GlassBackdropView` aurora;
  default back (header button → `finish()`, system back default).
- `res/values/strings_glass.xml`, `res/values-zh-rCN/strings_glass.xml` — English + Simplified
  Chinese strings for provider, model import/delete, fields, notes and the 7 error messages.
- `app/proguard-rules.pro` — keep `LlamaBridge` (JNI symbol names) and `LlamaNativeException`
  (constructed via JNI `FindClass`).
- `app/build.gradle.kts` (lead-owned) — `ndkVersion = "30.0.16248370"`,
  `externalNativeBuild.cmake.path = src/main/cpp/CMakeLists.txt`, `version = "4.4.5"`,
  `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, per-buildType `abiFilters`
  (debug: arm64-v8a + x86_64; release/continuous: arm64-v8a), `jniLibs.useLegacyPackaging = false`.

### Tests

`app/src/test/java/org/schabi/newpipe/subtitle/ondevice/OnDeviceSupportTest.kt` — JVM unit tests:
GGUF header parsing/validation (v3, v1, wrong magic, truncation, size gate), `ON_DEVICE` config
validation (`MODEL_MISSING` without a model; `activeModel()` file name; DeepSeek/local validation
untouched), shared chat prompt identical to HTTP request messages, filename sanitisation, byte
formatting, on-device service routing (native lib absent on JVM → `DEVICE_UNSUPPORTED`, no
network), and `OnDeviceTranslationClient` unsupported-device mapping. Existing subtitle tests are
unchanged.

## Runtime contract

### Model / prompt / sampling

- Model loaded via `llama_model_load_from_file` with `n_gpu_layers = 0` (CPU only; no GPU backend
  is vendored). Context via `llama_init_from_model` (`n_ctx` = configured, `n_batch = n_ctx`,
  `n_ubatch = 512`, `n_seq_max = 1`, `n_threads = n_threads_batch = threads`), abort callback set.
- Prompt: `[system, user]` rendered by the model's own chat template
  (`llama_chat_apply_template`, `add_ass=true`); if the model has no template supported by
  llama.cpp → ChatML fallback (`<|im_start|>…`). Tokenise with `add_special=true,
  parse_special=true`.
- Fresh KV state per request (`llama_memory_clear`); no cross-request context reuse.
- Prompt tokens + `maxTokens` must fit `n_ctx`; otherwise `CONTEXT_OVERFLOW` is thrown before
  decoding.
- Sampling: `temperature=0.2`, `top_k=40`, `top_p=0.9`, fixed seed `20261220`, `max_tokens=768`
  (`temperature <= 0` would use greedy). `llama_sampler_sample` (which also accepts the token).
  Output decoded with `llama_token_to_piece` and EOG stopped via `llama_vocab_is_eog`.
- JSON contract identical to the cloud prompt. If parsing fails, one retry is made with an extra
  “reply with ONLY the JSON object…” reminder appended to the user prompt.
- Engine-level OOM guard before load: `availMem < modelSize + max(256 MB, modelSize/3)` →
  `OUT_OF_MEMORY` without trying to load.

### Concurrency, cancellation

- One process-wide engine (`OnDeviceTranslationEngine.shared`), one loaded model/context.
  `Mutex` serialises `ensureLoaded` / `generate` / `release`; a spec change (path, context, threads)
  releases and reloads; loading the same spec is a no-op.
- `nativeGenerate` is blocking and runs on a single-thread executor (`newpipe-llama`, daemon).
  `suspendCancellableCoroutine` + `invokeOnCancellation` calls `nativeCancel(handle, requestId)`,
  which sets an atomic flag consulted by the loop between tokens **and** by the ggml abort callback
  inside `llama_process` (so a long prompt decode aborts promptly). A stale request id is ignored →
  a late cancellation cannot abort the next cue's request (the overlay cancels the old job before
  launching the new one). `nativeFreeModel` takes the session mutex, so it waits for an in-flight
  generation to return before freeing.
- `OnDeviceTranslationEngine.release()` is called after deleting an imported model.

### Failure classification

| condition | `TranslationFailure` | native code (`LlamaErrorCode`) |
|---|---|---|
| no model imported / file vanished | `MODEL_MISSING` | — (client/engine) |
| file is not a GGUF (header) | `MODEL_INVALID` | — (client/engine) |
| `llama_model_load_from_file`/context init failed | `MODEL_LOAD_FAILED` | `MODEL_LOAD_FAILED` (3), `INVALID_ARGUMENT` (2) |
| memory guard / native OOM | `OUT_OF_MEMORY` | `OUT_OF_MEMORY` (4) |
| prompt + max tokens > context | `CONTEXT_OVERFLOW` | `CONTEXT_OVERFLOW` (5) |
| Android < 15, unsupported ABI, `libllama_jni.so` missing | `DEVICE_UNSUPPORTED` | `UNSUPPORTED` (7) |
| `llama_process` error / aborted / internal | `INFERENCE_FAILED` | `DECODE_FAILED` (6), `ABORTED` (8), `INTERNAL` (9) |
| model output not valid translation JSON | `INVALID_RESPONSE` | — (after 1 retry) |
| coroutine cancelled | rethrown `CancellationException` | `CANCELLED` (1) |

All map to localized messages in `SubtitleTranslationMessages` (en + zh-rCN); the player overlay
and the settings “Test connection” status use them.

### Storage / privacy

- Models live only in app-private storage (`filesDir/gguf-models/`) and are never bundled in the
  APK. `OnDeviceModelStore.findModel` canonicalises the configured path and requires its parent to
  be the models dir (a corrupted preference cannot point the loader at arbitrary files).
- Text sent to the model is the subtitle batch + fixed system prompt. Nothing is sent anywhere
  else; no telemetry/logging of subtitle text (native logs only model path, token counts, errors).
- Preferences store only the absolute model path, context size, thread count.

## Build integration (already in `app/build.gradle.kts`)

```kotlin
ndkVersion = "30.0.16248370"
defaultConfig {
    externalNativeBuild { cmake { arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON") } }
}
externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "4.4.5" } }
buildTypes {
    debug { ndk { abiFilters += listOf("arm64-v8a", "x86_64") } }
    release { ndk { abiFilters += listOf("arm64-v8a") } }
    // continuous inherits release's filters and also sets arm64-v8a
}
packaging { jniLibs { useLegacyPackaging = false } }
```

CMake flags: `BUILD_SHARED_LIBS=OFF`, `LLAMA_BUILD_COMMON/TESTS/TOOLS/EXAMPLES/SERVER/APP/MTMD=OFF`,
`LLAMA_OPENSSL=OFF`, `GGML_NATIVE=OFF`, `GGML_OPENMP=OFF`, `GGML_BACKEND_DL=OFF`, CPU backend only;
`-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` on `llama_jni`; debug builds compile
with `-O2 -g` (verified in `build.ninja` FLAGS; AGP default would be `-O0`).

## Verification

Native (NDK r30, CMake 4.4.5, standalone scratch build and Gradle `buildCMakeDebug`):

| ABI | stripped `libllama_jni.so` | PT_LOAD align | NEEDED |
|---|---|---|---|
| arm64-v8a | 6.43 MB (6,739,376 B, Gradle-stripped) / 6.66 MB standalone | `0x4000` (all 4 LOAD) | liblog, libm, libdl, libc |
| x86_64 | 6.86 MB (7,197,464 B, Gradle-stripped) / 6.76 MB standalone | `0x4000` (all 4 LOAD) | liblog, libm, libdl, libc |

- 7 JNI exports (`Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_native*`); no
  `libc++_shared.so` dependency (static libc++).
- Gradle `buildCMakeDebug[arm64-v8a]` and `[x86_64]` succeeded; `mergeDebugNativeLibs` →
  `stripDebugDebugSymbols` OK. Only warnings: two unused constexpr in `llama_jni.cpp`.
- 16 KB: `llvm-readelf -l` Align 0x4000 on both stripped libs; final `app-debug.apk`
  (91.6 MB) passes `zipalign -c -P 16 -v 4` → "Verification successful"; both
  `lib/*/libllama_jni.so` entries are stored uncompressed (CompressedLength == Length).

### Emulator smoke (passed, 2026-12-20)

`emulator-5554`, Android 15 (API 35) x86_64, AVD `newpipe_glass`, 3 GB RAM, no network, debug
APK `org.schabi.newpipe.debug.featliquidglassaisubtitles` v0.29.3. Model
`Qwen2.5-0.5B-Instruct-Q4_K_M.gguf` (491,400,032 B = 468.6 MB, GGUF v3, 291 tensors; from
ModelScope, **not** bundled) pushed to `/sdcard/Download/`.

1. Settings → **On-device GGUF** → On-device card appears (summary "No model imported yet",
   context 2048, threads 4). Target language switched to 简体中文. Save settings OK.
2. **Real SAF import**: "Import GGUF model…" opened system DocumentsUI; the pushed file was
   listed in *Recent files* ("Qwen2.5-0.5B-Instruct-Q4_K_M.gguf, 491 MB") and selected. 1.8 s
   later the UI was still importing (summary pending, Import/Delete disabled); the summary then
   showed `Qwen2.5-0.5B-Instruct-Q4_K_M.gguf · 468.6 MB · GGUF v3`. App file
   `files/gguf-models/Qwen2.5-0.5B-Instruct-Q4_K_M.gguf` = 491,400,032 B. (No run-as seeding;
   import took only a few seconds on the emulator; the progress text was too fast to capture.)
3. **Test connection** → success: `Connection works: “你好！这是一个 subtitle 转换测试。”`
   (input "Hello! This is a subtitle translation test.", target 简体中文; 21 tokens / 83 bytes).
   Timings from `NewPipeLlama` logcat: backend initialised 12:58:08.848 → `model loaded`
   12:58:18.853 (10.0 s; n_ctx=2048, n_batch=2048, n_ubatch=512, threads 4/4) → `generated 21
   token(s), 83 byte(s)` 13:00:44.955 (146.1 s prompt eval + generation) → success text
   ~13:00:46. Tap → success ≈ 184 s (≈3 min); ≈20–25 s before backend init was the first
   `System.loadLibrary("llama_jni")` + cold path. Emulator CPU exposes only SSE4.2 (no
   AVX/AVX2), so the baseline SSE3 build is slow there — expected; a real arm64 phone was not
   measured in this run. App RSS during inference ≈ 900 MB (model 469 MB + 307.5 MiB CPU compute
   buffer).
4. Delete: confirmation dialog ("Delete imported model?") appeared; **CANCEL** was pressed to
   keep the model for the lead's remaining QA — actual deletion was not exercised.

Evidence: `docs/screenshots/a15-ai-ondevice-selected.png`,
`docs/screenshots/a15-ai-ondevice-test.png`, raw shots `D:\NEWPIPE\.tmp\qa-ondevice-*.png`,
logcat `D:\NEWPIPE\.tmp\ondevice-smoke\logcat-NewPipeLlama-full.txt` (1530 lines) and the full
report `D:\NEWPIPE\.tmp\qa-ondevice-result.txt`.

Not covered by the smoke: real player overlay translation with on-device (Test connection uses
the same `SubtitleTranslationService` → `OnDeviceTranslationClient` path), cancellation
mid-generation, actual delete execution, OOM/invalid/context-overflow UI branches, long-running
stability. No crash / ANR / `AndroidRuntime` FATAL was observed.

## Known limitations

- CPU-only inference (no NNAPI/GPU/Vulkan). Speed depends on the device; small 0.5B–1.5B Q4_K_M
  models are intended for subtitle latency.
- Android 15+ only (the app's minSdk is 35; `OnDeviceRuntime` checks ABI support and native load,
  with no redundant OS-version gate).
- One model loaded at a time in a process-wide engine; model switch reloads (seconds).
- Whole batch is generated non-streamed; batches that exceed context return `CONTEXT_OVERFLOW`
  (the UI tells the user to raise context size). `max_tokens=768`.
- Quality depends on the imported model: use instruction-tuned (Instruct) GGUFs with a chat
  template; base models / unsupported architectures may load-fail (`MODEL_LOAD_FAILED`) or return
  unparseable output (`INVALID_RESPONSE`, after one retry).
- GGUF v1 headers are accepted for import but not fully parsed; full validation is llama.cpp's.
- The debug-only `SubtitleGlassPreviewActivity` QA harness still saves a LOCAL provider config on
  launch; don't use it for on-device testing without adjusting it.

## Stage 2 update (2026-12-20): Hy-MT2 adaptation, context batches and metrics

Stage 2 supersedes the "always chat template + JSON prompt" path for dedicated translation
models while keeping the old JNI entry points compatible:

- JNI adds `nativeGenerateRaw` (caller-built prompt, optional repetition penalty),
  `nativeLastStats` (prompt/generated tokens, prefill, TTFT, decode, total, tok/s) and
  `nativeModelMeta` (architecture, file type, template kind, sampling defaults, EOS, ctx train).
- `OnDeviceModelProfile` detects `HY_MT2_PLAIN` (`hunyuan-dense` architecture / `hy_User`
  template / filename), `QWEN_CHAT` and `GENERIC`. Hy-MT2 uses its official raw chat template
  (`<｜hy_begin▁of▁sentence｜><｜hy_User｜>…<｜hy_Assistant｜>`), the Structured Data 2 background
  prompt for context/glossary, sampling temp 0.7 / top-p 0.6 / top-k 20 / repetition penalty 1.05,
  and plain-text output; Qwen/generic models keep the shared contextual JSON protocol with batches
  of at most two cues and partial-id retries (`SubtitleTranslationProtocol.parseTranslationsPartial`).
- **Emulator evidence (x86_64 API 35, software CPU, no AVX)**: Hy-MT2-1.8B-Q4_K_M (SHA-256
  `dc5f44fc…6699`, Apache-2.0) was loaded by vendored llama.cpp v1.2.0 with `n_ctx=2048`,
  `threads=4` (`NewPipeLlama: model loaded ...`), EOG 120020; process PSS ≈1.57 GB / RSS ≈1.73 GB.
  One real raw-prompt generation completed: cue 220 `And I do the I do the unthinkable.` →
  `我做了难以想象的事情。` with `generated 6 token(s), 33 byte(s) | prompt=112 tok,
  prefill=143654 ms, ttft=143720 ms, decode=190869 ms` (≈5.6 min total on this emulator).
  The result was cached under `dedicated-mt-v1` with the full-file SHA-256 fingerprint and the UI
  switched AUTO buffering to 120 s because of the very low observed throughput. **Only one cue was
  generated**; multi-cue throughput, quality, glossary/context benefit and Qwen contextual JSON
  were not re-run on the emulator. No real ARM64 phone was available; all phone
  performance/temperature values are unknown. See
  [STAGE2_PREFETCH_AND_MODELS.md](STAGE2_PREFETCH_AND_MODELS.md) for the complete architecture,
  155 JVM tests and honest coverage table.
