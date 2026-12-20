/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.schabi.newpipe.subtitle.TranslationFailure

/**
 * Process-wide application context used by the on-device engine for resolving model files and
 * reading available memory. Set from the UI / overlay entry points; no Android Context is kept
 * in the pure translation logic.
 */
object OnDeviceRuntime {
    @Volatile
    private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    fun contextOrNull(): Context? = appContext

    /** Devices with an ABI for which `libllama_jni.so` is packaged (the app is Android 15+ only). */
    val isDeviceSupported: Boolean
        get() = LlamaBridge.isAvailable &&
            Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" }

    /** Human readable reason when [isDeviceSupported] is false. */
    fun unsupportedReason(): String {
        if (!LlamaBridge.isAvailable) {
            return "libllama_jni.so is not available for this device " +
                "(${LlamaBridge.loadErrorDescription ?: "unknown load error"})"
        }
        return "unsupported ABI: ${Build.SUPPORTED_ABIS.joinToString()}"
    }
}

/** Everything needed to (re)load the native model. Changing any field reloads the model. */
data class OnDeviceModelSpec(
    val modelPath: String,
    val contextSize: Int,
    val threads: Int
)

/** Facts about the loaded model, shown in the settings screen and used for diagnostics. */
data class OnDeviceModelInfo(
    val modelPath: String,
    val displayName: String,
    val description: String,
    val name: String,
    val parameterCount: Long,
    val sizeBytes: Long,
    val trainingContext: Int,
    val contextSize: Int,
    val threads: Int,
    val nativeVersion: String,
    val architecture: String = "",
    val modelProfile: OnDeviceModelProfile = OnDeviceModelProfile.GENERIC,
    val fileType: Int? = null
) {
    /** e.g. `Qwen2.5-0.5B-Instruct Q4_K_M · 0.4B params · 2048 ctx · 4 threads`. */
    fun summary(): String {
        val label = name.ifBlank { displayName }
        val paramText = when {
            parameterCount <= 0L -> null

            parameterCount >= 1_000_000_000L ->
                String.format(java.util.Locale.ROOT, "%.2fB params", parameterCount / 1_000_000_000.0)

            else ->
                String.format(java.util.Locale.ROOT, "%.0fM params", parameterCount / 1_000_000.0)
        }
        return listOfNotNull(
            label,
            paramText,
            OnDeviceModelStore.formatBytes(sizeBytes),
            "$contextSize ctx",
            "$threads threads",
            modelProfile.displayName.takeIf { modelProfile != OnDeviceModelProfile.GENERIC }
        ).joinToString(" · ")
    }
}

/** Failure raised by the engine layer; carries the user-visible [TranslationFailure] category. */
class OnDeviceEngineException(
    val failure: TranslationFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Loads one GGUF model through [LlamaBridge] and serialises generation.
 *
 * Design:
 *  - one process-wide engine ([shared]); at most one model/context is kept loaded;
 *  - a [Mutex] guards load / generate / release so requests never race on the native context;
 *  - generation runs on one dedicated worker thread so cancelling a coroutine can flip the
 *    native abort flag without blocking the caller, and the new cue supersedes the old one;
 *  - cancellation is scoped to a request id, so a late cancellation cannot abort a newer
 *    request;
 *  - model path, context size or thread count changes trigger a reload; a deleted model is
 *    released so its mmap is closed.
 */
class OnDeviceTranslationEngine private constructor() {
    private val mutex = Mutex()
    private val requestIds = AtomicLong(0)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "newpipe-llama").apply { isDaemon = true }
    }

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var loadedSpec: OnDeviceModelSpec? = null

    @Volatile
    private var loadedInfo: OnDeviceModelInfo? = null

    /** Info about the currently loaded model, or null. */
    val currentModelInfo: OnDeviceModelInfo?
        get() = loadedInfo

    /** Whether a native model/context is currently loaded. */
    val isLoaded: Boolean
        get() = handle != 0L

    /**
     * Ensures that exactly [spec] is loaded (loading or reloading when needed) and returns the
     * model facts. Safe to call repeatedly; concurrent calls are serialised.
     */
    suspend fun ensureLoaded(context: Context, spec: OnDeviceModelSpec): OnDeviceModelInfo = withContext(Dispatchers.IO) {
        mutex.withLock { ensureLoadedLocked(context, spec) }
    }

    /**
     * Legacy chat-template generation returning only the text. Kept for existing callers; new
     * code uses [generateChat] or [generateRaw] to also receive token/timing metrics.
     */
    @Suppress("LongParameterList")
    suspend fun generate(
        context: Context,
        spec: OnDeviceModelSpec,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        seed: Int
    ): String = generateChat(
        context, spec, systemPrompt, userPrompt, maxTokens, temperature, topK, topP, seed
    ).text

    /**
     * Runs one blocking chat-template generation on the worker thread and returns the text with
     * native metrics. Throws [OnDeviceEngineException] with a [TranslationFailure] category, or
     * rethrows [CancellationException] when the coroutine is cancelled.
     */
    @Suppress("LongParameterList")
    suspend fun generateChat(
        context: Context,
        spec: OnDeviceModelSpec,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        seed: Int
    ): OnDeviceGenerationResult = runGeneration(context, spec) { session, requestId ->
        LlamaBridge.nativeGenerate(
            session, requestId, systemPrompt, userPrompt, maxTokens, temperature, topK, topP, seed
        )
    }

    /**
     * Runs one raw-prompt generation (no chat template; `add_special = false`,
     * `parse_special = true`) with optional repetition penalty. Used by the dedicated
     * translation-model profile, which supplies the model's chat template markers itself.
     */
    @Suppress("LongParameterList")
    suspend fun generateRaw(
        context: Context,
        spec: OnDeviceModelSpec,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        seed: Int,
        repeatPenalty: Float
    ): OnDeviceGenerationResult = runGeneration(context, spec) { session, requestId ->
        LlamaBridge.nativeGenerateRaw(
            session, requestId, prompt, maxTokens, temperature, topK, topP, seed, repeatPenalty
        )
    }

    /**
     * Shared worker plumbing: ensures the spec is loaded, serialises the request, runs [call] on
     * the dedicated llama thread, collects `nativeLastStats` right after it returns (same thread,
     * engine mutex still held) and maps native failures.
     */
    private suspend fun runGeneration(
        context: Context,
        spec: OnDeviceModelSpec,
        call: (session: Long, requestId: Long) -> String
    ): OnDeviceGenerationResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoadedLocked(context, spec)
            val session = handle
            if (session == 0L) {
                throw OnDeviceEngineException(
                    TranslationFailure.MODEL_LOAD_FAILED,
                    "model session is not available"
                )
            }
            val requestId = requestIds.incrementAndGet()
            try {
                suspendCancellableCoroutine<OnDeviceGenerationResult> { continuation ->
                    val future = executor.submit(
                        Runnable {
                            try {
                                val text = call(session, requestId)
                                val statsRaw = try {
                                    LlamaBridge.nativeLastStats(session)
                                } catch (_: Throwable) {
                                    ""
                                }
                                val result = OnDeviceGenerationResult(
                                    text = text,
                                    metrics = OnDeviceGenerationMetrics.parse(statsRaw)
                                )
                                if (continuation.isActive) {
                                    continuation.resume(result)
                                }
                            } catch (error: LlamaNativeException) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(error)
                                }
                            } catch (error: Throwable) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(error)
                                }
                            }
                        }
                    )
                    continuation.invokeOnCancellation {
                        // Abort the in-flight llama decode; the worker thread returns promptly
                        // and the mutex is released by the unwinding withLock below.
                        LlamaBridge.nativeCancel(session, requestId)
                        future.cancel(false)
                    }
                }
            } catch (error: LlamaNativeException) {
                throw mapGenerationFailure(error)
            }
        }
    }

    /** Best-effort cancellation of the current request without taking the engine mutex. */
    fun cancelCurrent() {
        val session = handle
        if (session != 0L) {
            LlamaBridge.nativeCancel(session, requestIds.get())
        }
    }

    /** Frees the native model/context, waiting for an in-flight generation to stop. */
    suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock { releaseLocked() }
    }

    /** Releases the model only when [modelPath] is the loaded one (used after deleting a model). */
    suspend fun releaseIfLoaded(modelPath: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (loadedSpec?.modelPath == modelPath) {
                releaseLocked()
            }
        }
    }

    private fun releaseLocked() {
        val session = handle
        handle = 0L
        loadedSpec = null
        loadedInfo = null
        if (session != 0L) {
            try {
                LlamaBridge.nativeFreeModel(session)
            } catch (_: Throwable) {
                // Nothing sensible can be done while releasing; the handle is gone either way.
            }
        }
    }

    private fun ensureLoadedLocked(context: Context, spec: OnDeviceModelSpec): OnDeviceModelInfo {
        if (!OnDeviceRuntime.isDeviceSupported) {
            throw OnDeviceEngineException(
                TranslationFailure.DEVICE_UNSUPPORTED,
                OnDeviceRuntime.unsupportedReason()
            )
        }
        val normalized = OnDeviceModelSpec(
            modelPath = spec.modelPath.trim(),
            contextSize = spec.contextSize.coerceIn(MIN_CONTEXT_SIZE, MAX_CONTEXT_SIZE),
            threads = spec.threads.coerceIn(1, MAX_THREADS)
        )
        val currentInfo = loadedInfo
        if (handle != 0L && loadedSpec == normalized && currentInfo != null) {
            return currentInfo
        }
        releaseLocked()

        val file = resolveModelFile(context, normalized.modelPath)
        if (GgufModelFile.readHeader(file) == null) {
            throw OnDeviceEngineException(
                TranslationFailure.MODEL_INVALID,
                "the selected file is not a GGUF model: ${file.name}"
            )
        }
        checkAvailableMemory(context, file)

        val session = try {
            LlamaBridge.nativeLoadModel(
                file.absolutePath,
                normalized.contextSize,
                normalized.threads,
                normalized.threads
            )
        } catch (error: LlamaNativeException) {
            throw mapLoadFailure(error)
        } catch (error: OutOfMemoryError) {
            throw OnDeviceEngineException(
                TranslationFailure.OUT_OF_MEMORY,
                "out of memory while loading the model",
                error
            )
        }
        if (session == 0L) {
            throw OnDeviceEngineException(
                TranslationFailure.MODEL_LOAD_FAILED,
                "native model loader returned an empty session"
            )
        }
        val info = try {
            buildInfo(file, session, normalized)
        } catch (_: Exception) {
            OnDeviceModelInfo(
                modelPath = file.absolutePath,
                displayName = file.name.removeSuffix(GgufModelFile.EXTENSION),
                description = "",
                name = "",
                parameterCount = 0L,
                sizeBytes = file.length(),
                trainingContext = 0,
                contextSize = normalized.contextSize,
                threads = normalized.threads,
                nativeVersion = runCatching { LlamaBridge.nativeVersion() }.getOrDefault("")
            )
        }
        handle = session
        loadedSpec = normalized
        loadedInfo = info
        return info
    }

    private fun resolveModelFile(context: Context, path: String): File {
        if (path.isEmpty()) {
            throw OnDeviceEngineException(
                TranslationFailure.MODEL_MISSING,
                "no local model has been imported"
            )
        }
        val file = OnDeviceModelStore.findModel(context, path)
        if (file != null) {
            return file
        }
        // Distinguish "file was deleted/moved" from "not a model in our directory".
        throw if (File(path).exists()) {
            OnDeviceEngineException(
                TranslationFailure.MODEL_INVALID,
                "the configured model path is outside the app model directory"
            )
        } else {
            OnDeviceEngineException(
                TranslationFailure.MODEL_MISSING,
                "the imported model file is missing; import it again"
            )
        }
    }

    private fun checkAvailableMemory(context: Context, file: File) {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return
        val memoryInfo = ActivityManager.MemoryInfo()
        try {
            activityManager.getMemoryInfo(memoryInfo)
        } catch (_: Exception) {
            return
        }
        if (memoryInfo.availMem <= 0L) {
            return
        }
        val modelBytes = file.length()
        val needed = modelBytes + maxOf(256L * 1024L * 1024L, modelBytes / 3L)
        if (memoryInfo.availMem < needed) {
            throw OnDeviceEngineException(
                TranslationFailure.OUT_OF_MEMORY,
                "not enough memory to load ${file.name}: needs about " +
                    "${OnDeviceModelStore.formatBytes(needed)}, " +
                    "${OnDeviceModelStore.formatBytes(memoryInfo.availMem)} available"
            )
        }
    }

    private fun buildInfo(
        file: File,
        session: Long,
        spec: OnDeviceModelSpec
    ): OnDeviceModelInfo {
        val raw = LlamaBridge.nativeModelInfo(session)
        val parts = raw.split('\t')
        val parameterCount = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        val sizeBytes = parts.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0L } ?: file.length()
        val trainingContext = parts.getOrNull(3)?.toIntOrNull() ?: 0
        val name = parts.getOrNull(4).orEmpty()
        val metaRaw = try {
            LlamaBridge.nativeModelMeta(session)
        } catch (_: Exception) {
            ""
        }
        val metadata = OnDeviceModelMetadata.parse(metaRaw)
        val profile = OnDeviceModelProfile.detect(metadata, file.name)
        return OnDeviceModelInfo(
            modelPath = file.absolutePath,
            displayName = file.name.removeSuffix(GgufModelFile.EXTENSION),
            description = parts.getOrNull(0).orEmpty(),
            name = name,
            parameterCount = parameterCount,
            sizeBytes = sizeBytes,
            trainingContext = trainingContext,
            contextSize = spec.contextSize,
            threads = spec.threads,
            nativeVersion = runCatching { LlamaBridge.nativeVersion() }.getOrDefault(""),
            architecture = metadata.architecture,
            modelProfile = profile,
            fileType = metadata.fileType
        )
    }

    private fun mapLoadFailure(error: LlamaNativeException): OnDeviceEngineException {
        val failure = when (error.code) {
            LlamaErrorCode.OUT_OF_MEMORY -> TranslationFailure.OUT_OF_MEMORY
            LlamaErrorCode.UNSUPPORTED -> TranslationFailure.DEVICE_UNSUPPORTED
            LlamaErrorCode.INVALID_ARGUMENT -> TranslationFailure.MODEL_INVALID
            else -> TranslationFailure.MODEL_LOAD_FAILED
        }
        val message = error.message ?: "native model load failed (code ${error.code})"
        return OnDeviceEngineException(failure, message, error)
    }

    private fun mapGenerationFailure(error: LlamaNativeException): OnDeviceEngineException {
        if (error.code == LlamaErrorCode.CANCELLED || error.code == LlamaErrorCode.ABORTED) {
            return OnDeviceEngineException(
                TranslationFailure.INFERENCE_FAILED,
                "generation cancelled",
                error
            )
        }
        val failure = when (error.code) {
            LlamaErrorCode.OUT_OF_MEMORY -> TranslationFailure.OUT_OF_MEMORY
            LlamaErrorCode.CONTEXT_OVERFLOW -> TranslationFailure.CONTEXT_OVERFLOW
            LlamaErrorCode.UNSUPPORTED -> TranslationFailure.DEVICE_UNSUPPORTED
            LlamaErrorCode.INVALID_ARGUMENT -> TranslationFailure.INFERENCE_FAILED
            else -> TranslationFailure.INFERENCE_FAILED
        }
        val message = error.message ?: "native generation failed (code ${error.code})"
        return OnDeviceEngineException(failure, message, error)
    }

    companion object {
        const val DEFAULT_CONTEXT_SIZE = 2048
        const val MIN_CONTEXT_SIZE = 512
        const val MAX_CONTEXT_SIZE = 8192
        const val DEFAULT_THREADS = 4
        const val MAX_THREADS = 8

        val shared: OnDeviceTranslationEngine by lazy { OnDeviceTranslationEngine() }

        /** Default thread count for a device: 4, clamped to the online CPU count and 8. */
        fun defaultThreadCount(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_THREADS).coerceAtMost(4)
    }
}
