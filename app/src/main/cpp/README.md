# On-device subtitle translation (llama.cpp JNI)

`libllama_jni.so` wraps the vendored [llama.cpp](https://github.com/ggml-org/llama.cpp) so the
AI subtitle settings can run a user-imported GGUF model fully on the device (no network, no local
server). The Android side lives in `app/src/main/java/org/schabi/newpipe/subtitle/ondevice/`.

## Vendored source

| | |
|---|---|
| Project | llama.cpp (MIT) |
| Release | **v1.2.0** |
| Commit | `7b923e60af99239b876f33c192b736623ab573cf` (annotated tag object `d05926e610eaa78888e7ef07e34e8c2d3faa8a6c`) |
| Upstream | <https://github.com/ggml-org/llama.cpp/releases/tag/v1.2.0> |
| License | `llama.cpp/LICENSE` (+ `llama.cpp/AUTHORS`, `llama.cpp/licenses/`) |

The vendored tree is intentionally trimmed to what a CPU-only static build needs:

```
llama.cpp/CMakeLists.txt, cmake/, include/, src/, ggml/, vendor/, licenses/, LICENSE, AUTHORS
llama.cpp/ggml/src/ggml-cpu/      (only the CPU backend; GPU backends removed)
llama.cpp/vendor/{hash,miniaudio,nlohmann,sheredom,wuffs}   (added unconditionally by upstream CMake)
```

Removed from the upstream tarball: `examples/`, `tools/`, `tests/`, `app/`, `pocs/`, `docs/`,
`media/`, `models/`, `scripts/`, `conversion/`, `gguf-py/`, CI files and all non-CPU `ggml`
backends (`ggml-cuda`, `ggml-vulkan`, `ggml-opencl`, `ggml-hexagon`, ...). Nothing in the build
references them when only the CPU backend is enabled.

To update: download the release tarball, re-copy the directories above, re-remove the non-CPU
backends, update the version/commit in this file and in `llama_jni.cpp` / `CMakeLists.txt`
(`NP_LLAMA_VERSION`, `NP_LLAMA_COMMIT`), then rebuild.

## Build

`app/build.gradle.kts` wires this directory through `externalNativeBuild.cmake`
(NDK `30.0.16248370`, CMake `4.4.5`, `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`).
ABIs: `arm64-v8a` for release/continuous, `arm64-v8a` + `x86_64` for debug.

`CMakeLists.txt` builds `llama`, `ggml`, `ggml-base`, `ggml-cpu` as **static** libraries and links
them (plus `log`, static libc++) into the single shared library `libllama_jni.so`. No
`libc++_shared.so` is required. Debug builds are compiled with `-O2 -g` because AGP's default
`CMAKE_BUILD_TYPE=Debug` would otherwise compile llama.cpp at `-O0`.

Release build flags of note:

- `BUILD_SHARED_LIBS=OFF`, `LLAMA_BUILD_{COMMON,TESTS,TOOLS,EXAMPLES,SERVER,APP,MTMD}=OFF`,
  `LLAMA_OPENSSL=OFF`, `GGML_NATIVE=OFF`, `GGML_OPENMP=OFF`, `GGML_BACKEND_DL=OFF`.
- Android 15+ **16 KB page sizes**: every `PT_LOAD` segment is aligned to `0x4000`
  (`-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`, plus the NDK flag above).
  Check with `llvm-readelf -l libllama_jni.so | grep LOAD` (Align must be `0x4000`) and
  `zipalign -c -P 16 -v 4 app-debug.apk`.

Measured with NDK r30 (standalone scratch build):

| ABI | stripped `libllama_jni.so` | `PT_LOAD` align |
|---|---|---|
| arm64-v8a | ~6.66 MB | `0x4000` |
| x86_64 | ~6.76 MB | `0x4000` |

## JNI contract

`llama_jni.cpp` exposes the original seven functions on
`org.schabi.newpipe.subtitle.ondevice.LlamaBridge` (unchanged signatures) plus four stage-2
additions:

| method | purpose |
|---|---|
| `nativeVersion()` | `llama.cpp v1.2.0 (7b923e60...)` |
| `nativeSystemInfo()` | `llama_print_system_info()` (CPU features / backends) |
| `nativeLoadModel(path, nCtx, nThreads, nThreadsBatch): Long` | loads GGUF + creates a context, returns an opaque session handle |
| `nativeFreeModel(handle)` | frees context + model (blocks until an in-flight generation returns) |
| `nativeCancel(handle, requestId)` | flips the abort flag for that request (no mutex) |
| `nativeGenerate(handle, requestId, system, user, maxTokens, temperature, topK, topP, seed): String` | renders the model's chat template, decodes, returns raw generated text |
| `nativeModelInfo(handle): String` | tab-separated description / params / size / train-context / name |
| `nativeGenerateRaw(handle, requestId, prompt, maxTokens, temperature, topK, topP, seed, repeatPenalty): String` | decodes a ready-made prompt **without** applying the chat template (`add_special=false`, `parse_special=true`); `repeatPenalty > 1.0` adds a repetition penalty sampler |
| `nativeLastStats(handle): String` | metrics of the last successful generation: `promptTokens, generatedTokens, prefillMs, ttftMs, decodeMs, totalMs, tokensPerSecond, limitReached` (tab-separated; empty before any generation) |
| `nativeModelMeta(handle): String` | 14 tab-separated metadata fields: architecture, general.name, file_type, size_label, chat-template kind (`hy-mt2`/`hunyuan`/`chatml`/`other`/empty), template chars, general.sampling.temp/top_k/top_p, bos id, eos id, n_ctx_train, tokenizer.ggml.pre, add_bos_token |

Error contract: failures throw `LlamaNativeException(code, message)`; codes are mirrored in
`LlamaErrorCode` (`CANCELLED`, `INVALID_ARGUMENT`, `MODEL_LOAD_FAILED`, `OUT_OF_MEMORY`,
`CONTEXT_OVERFLOW`, `DECODE_FAILED`, `UNSUPPORTED`, `ABORTED`, `INTERNAL`).

Behaviour details:

- CPU only (`n_gpu_layers = 0`), one `llama_context` per handle, fresh `llama_memory_clear` before
  every request, prompt formatted with `llama_chat_apply_template` (ChatML fallback when the model
  has no supported template).
- **Raw-prompt path for dedicated translation models.** `llama_chat_apply_template` uses substring
  heuristics; Hy-MT2's template (`hunyuan-dense` arch) contains both `<｜hy_Assistant｜>` and
  `<｜hy_begin▁of▁sentence｜>` and is therefore misclassified as the incompatible Hunyuan-VL
  layout. The plain-translation profile (`OnDeviceModelProfile.HY_MT2_PLAIN`) instead builds the
  official template itself
  (`<｜hy_begin▁of▁sentence｜><｜hy_User｜>{instruction}\n\n{source}<｜hy_Assistant｜>`) and calls
  `nativeGenerateRaw`. Since hunyuan-dense vocab has `add_bos=false`, the BOS marker is part of
  the raw prompt; special tokens are parsed because `parse_special=true`.
- Sampling: `temperature <= 0` → greedy; otherwise the chain is optional repetition penalties
  (raw path, `llama_sampler_init_penalties`, `penalty_last_n=64`, `repeatPenalty>1.0`) → top-k →
  top-p → temp → dist(seed). Stop condition is the model's EOG token (`llama_vocab_is_eog`),
  `maxTokens`, or the 1 MiB output cap.
- Timing: `prefillMs` is measured around the first `llama_process` (prompt batch), `ttftMs` from
  call start to the first sampled token, `decodeMs` from first token to the end, `totalMs` the
  whole native call. Stats are stored per session (guarded by the session mutex) and read with
  `nativeLastStats` right after generation on the same worker thread.
- Cancellation: an atomic request id + abort callback
  (`llama_set_abort_callback`) stops `llama_process` mid-decode; the loop also checks the flag
  between tokens. A stale cancellation for an older request id is ignored.
- Prompt + `maxTokens` must fit in `nCtx`, otherwise `CONTEXT_OVERFLOW` is raised before decoding.
- UTF-8 ⇄ UTF-16 conversion is done manually (standard UTF-8, not JNI modified UTF-8), so emoji
  and other astral characters survive both the prompt and the generated text.
- `nativeGenerate` is blocking; `OnDeviceTranslationEngine` runs it on a dedicated worker thread
  and uses `suspendCancellableCoroutine` so cancelling the coroutine aborts the native decode.

## R8 / ProGuard

`app/proguard-rules.pro` keeps `LlamaBridge` (JNI symbol names) and `LlamaNativeException`
(created from JNI). Release minification must not rename them.
