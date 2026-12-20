/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

/**
 * Result codes thrown by the native `llama_jni` library inside [LlamaNativeException].
 *
 * The values are mirrored in `app/src/main/cpp/llama_jni.cpp` (ERR_* constants); keep both
 * sides in sync.
 */
object LlamaErrorCode {
    const val OK = 0
    const val CANCELLED = 1
    const val INVALID_ARGUMENT = 2
    const val MODEL_LOAD_FAILED = 3
    const val OUT_OF_MEMORY = 4
    const val CONTEXT_OVERFLOW = 5
    const val DECODE_FAILED = 6
    const val UNSUPPORTED = 7
    const val ABORTED = 8
    const val INTERNAL = 9
}

/**
 * Failure raised by the native llama.cpp bridge. The message never contains subtitle text or
 * model prompt content; it is limited to native diagnostics (model path, llama error codes).
 */
class LlamaNativeException(val code: Int, message: String) : Exception(message)

/**
 * Raw JNI surface of the vendored llama.cpp engine (see `app/src/main/cpp/llama_jni.cpp`).
 *
 * This object only exposes the thin native bridge: model load/unload, blocking generation on a
 * dedicated worker thread, cancellation and model metadata. All higher level concerns (model
 * files, prompts, error mapping, concurrency) live in [OnDeviceTranslationEngine].
 *
 * The library is loaded lazily; [isAvailable] is `false` when `libllama_jni.so` is missing for
 * the current ABI (for example an arm-only install on an unsupported device) instead of
 * crashing the app.
 */
object LlamaBridge {
    private val loadError: Throwable? = try {
        System.loadLibrary("llama_jni")
        null
    } catch (error: Throwable) {
        error
    }

    /** Whether `libllama_jni.so` was loaded for this process. */
    @JvmStatic
    val isAvailable: Boolean
        get() = loadError == null

    /** Human readable reason why the native library could not be loaded, if any. */
    @JvmStatic
    val loadErrorDescription: String?
        get() = loadError?.let { "${it.javaClass.simpleName}: ${it.message}" }

    /** e.g. `llama.cpp v1.2.0 (7b923e60...)`. Only call when [isAvailable]. */
    @JvmStatic
    external fun nativeVersion(): String

    /** llama.cpp `llama_print_system_info()`: CPU features and backend list. */
    @JvmStatic
    external fun nativeSystemInfo(): String

    /**
     * Loads a GGUF model and creates a fresh context.
     *
     * @param path absolute path of the GGUF file
     * @param nCtx context size in tokens
     * @param nThreads generation threads
     * @param nThreadsBatch prompt/batch threads
     * @return opaque session handle (never 0 on success)
     * @throws LlamaNativeException on invalid arguments, unreadable/unsupported model or OOM
     */
    @JvmStatic
    external fun nativeLoadModel(
        path: String,
        nCtx: Int,
        nThreads: Int,
        nThreadsBatch: Int
    ): Long

    /** Frees the context and model behind [handle]. Safe to call with 0. */
    @JvmStatic
    external fun nativeFreeModel(handle: Long)

    /**
     * Requests cancellation of an in-flight [nativeGenerate] call.
     *
     * [requestId] is the id that was passed to `nativeGenerate`; a stale cancellation for an
     * older request is ignored. Passing 0 cancels unconditionally (engine shutdown).
     */
    @JvmStatic
    external fun nativeCancel(handle: Long, requestId: Long)

    /**
     * Runs one blocking chat completion and returns the raw generated text (no API envelope).
     *
     * The prompt is formatted with the model's built-in chat template; generation is stopped by
     * the model's end-of-generation token, [maxTokens], or a [nativeCancel] call. Cancellation
     * throws [LlamaNativeException] with [LlamaErrorCode.CANCELLED].
     */
    @JvmStatic
    external fun nativeGenerate(
        handle: Long,
        requestId: Long,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        seed: Int
    ): String

    /**
     * Runs one blocking completion from a ready-made prompt without applying the model's chat
     * template. The prompt must contain the model's special tokens itself (e.g. Hy-MT2's
     * `<｜hy_begin▁of▁sentence｜>...<｜hy_Assistant｜>`); it is tokenized with
     * `add_special = false, parse_special = true`. [repeatPenalty] > 1.0 enables repetition
     * penalty (0 or 1.0 = disabled).
     */
    @JvmStatic
    external fun nativeGenerateRaw(
        handle: Long,
        requestId: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        seed: Int,
        repeatPenalty: Float
    ): String

    /**
     * Metrics of the last successful [nativeGenerate] / [nativeGenerateRaw] call, as a
     * tab-separated string: `promptTokens, generatedTokens, prefillMs, ttftMs, decodeMs,
     * totalMs, tokensPerSecond, limitReached`; empty when no generation succeeded yet.
     */
    @JvmStatic
    external fun nativeLastStats(handle: Long): String

    /**
     * Model metadata as a tab-separated string (14 fields): architecture, general.name,
     * general.file_type, general.size_label, chat template kind, chat template chars,
     * general.sampling.temp, top_k, top_p, bos id, eos id, n_ctx_train, tokenizer.ggml.pre,
     * add_bos_token. Empty fields mean the GGUF did not carry that key.
     */
    @JvmStatic
    external fun nativeModelMeta(handle: Long): String

    /** Tab-separated model metadata: description, params, size, train context, name. */
    @JvmStatic
    external fun nativeModelInfo(handle: Long): String
}
