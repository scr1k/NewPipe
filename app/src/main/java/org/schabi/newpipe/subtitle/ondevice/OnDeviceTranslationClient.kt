/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import android.content.Context
import kotlinx.coroutines.CancellationException
import org.schabi.newpipe.subtitle.ContextualTranslationOutcome
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.SubtitleTranslationProtocol
import org.schabi.newpipe.subtitle.SubtitleTranslationRequest
import org.schabi.newpipe.subtitle.TranslationFailure
import org.schabi.newpipe.subtitle.TranslationResponseException
import org.schabi.newpipe.subtitle.TranslationTarget

/** A sanitised on-device translation failure with a user-visible [TranslationFailure] category. */
class OnDeviceTranslationException(
    val failure: TranslationFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Translates subtitle cues with the on-device llama.cpp engine.
 *
 * The prompt and sampling strategy depend on the loaded model's [OnDeviceModelProfile]
 * ([OnDeviceModelProfile.detect]):
 *  - dedicated translation models (Hunyuan MT, [OnDeviceModelProfile.HY_MT2_PLAIN]) get one
 *    official plain-text prompt per cue (no system prompt, no JSON) via the raw-prompt path;
 *  - general chat models ([OnDeviceModelProfile.QWEN_CHAT] / [OnDeviceModelProfile.GENERIC]) get
 *    the shared contextual JSON protocol in small batches;
 *  - cue context (before/after), video title, glossary, target language and the user request are
 *    passed to the prompt adapter. Nothing is sent over the network.
 *
 * Partial results are returned as [ContextualTranslationOutcome] with the missing ids. Only the
 * missing cues are retried (one extra attempt); a request that yields no usable translation
 * throws [OnDeviceTranslationException]. Cancellation aborts the native decode and propagates as
 * [CancellationException].
 */
class OnDeviceTranslationClient(
    private val engine: OnDeviceTranslationEngine = OnDeviceTranslationEngine.shared
) {
    /**
     * Legacy API: translates [texts] without surrounding context and returns a `text ->
     * translation` map. Kept for the connection test and old callers; missing answers throw
     * [TranslationFailure.INVALID_RESPONSE].
     */
    suspend fun translate(
        config: SubtitleTranslationConfig,
        texts: List<String>
    ): Map<String, String> {
        if (texts.isEmpty()) {
            return emptyMap()
        }
        val request = SubtitleTranslationRequest(
            targetLanguage = config.targetLanguageInfo(),
            targets = texts.mapIndexed { index, text -> TranslationTarget(index, text) }
        )
        val outcome = translateContextual(config, request)
        val firstMissing = request.targets.firstOrNull { it.id !in outcome.translations }
        if (firstMissing != null) {
            throw OnDeviceTranslationException(
                TranslationFailure.INVALID_RESPONSE,
                "the local model omitted cue ${firstMissing.id}"
            )
        }
        return buildMap {
            request.targets.forEach { target ->
                put(target.text, outcome.translations.getValue(target.id))
            }
        }
    }

    /**
     * Context-aware on-device translation. Chooses the model profile adapter, performs one or
     * more native generations without reloading the model, and returns the translated ids plus
     * the ids that are still missing. Retries only the missing cues (at most two attempts per
     * cue); throws only when no usable translation was produced at all.
     */
    suspend fun translateContextual(
        config: SubtitleTranslationConfig,
        request: SubtitleTranslationRequest
    ): ContextualTranslationOutcome {
        if (request.targets.isEmpty()) {
            return ContextualTranslationOutcome(
                translations = emptyMap(),
                missingIds = emptyList(),
                provider = config.provider,
                targetLanguage = config.targetLanguage
            )
        }
        val startedAt = System.nanoTime()
        val prepared = prepare(config)
        val adapter = OnDevicePromptAdapter(prepared.info.modelProfile)
        return if (prepared.info.modelProfile == OnDeviceModelProfile.HY_MT2_PLAIN) {
            translateDedicated(prepared, adapter, config, request, startedAt)
        } else {
            translateChatJson(prepared, adapter, config, request, startedAt)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Profile paths
    // ---------------------------------------------------------------------------------------

    /** HY_MT2_PLAIN: one official plain-text prompt per cue; retry only cues still missing. */
    private suspend fun translateDedicated(
        prepared: PreparedModel,
        adapter: OnDevicePromptAdapter,
        config: SubtitleTranslationConfig,
        request: SubtitleTranslationRequest,
        startedAt: Long
    ): ContextualTranslationOutcome {
        val translations = linkedMapOf<Int, String>()
        var promptTokens = 0
        var outputTokens = 0
        var firstError: OnDeviceTranslationException? = null
        var pending = request.targets
        var attempt = 0
        while (pending.isNotEmpty() && attempt < MAX_ATTEMPTS) {
            attempt++
            val retryNext = mutableListOf<TranslationTarget>()
            for (target in pending) {
                val plan = adapter.planSingle(request, target)
                try {
                    val result = generatePlan(prepared.context, prepared.spec, plan)
                    promptTokens += result.metrics?.promptTokens ?: 0
                    outputTokens += result.metrics?.generatedTokens ?: 0
                    val cleaned = OnDevicePromptAdapter.cleanPlainTranslation(result.text)
                    if (cleaned.isEmpty()) {
                        firstError = firstError ?: OnDeviceTranslationException(
                            TranslationFailure.INVALID_RESPONSE,
                            "the local model returned an empty translation for cue ${target.id}"
                        )
                        retryNext += target
                    } else {
                        translations[target.id] = cleaned
                    }
                } catch (error: OnDeviceTranslationException) {
                    if (!isRetryableCueFailure(error.failure)) {
                        throw error
                    }
                    firstError = firstError ?: error
                    if (error.failure != TranslationFailure.CONTEXT_OVERFLOW) {
                        retryNext += target
                    }
                }
            }
            pending = retryNext
        }
        if (translations.isEmpty()) {
            throw firstError ?: OnDeviceTranslationException(
                TranslationFailure.INVALID_RESPONSE,
                "the local model did not return any usable translation"
            )
        }
        return outcome(translations, config, request, startedAt, promptTokens, outputTokens)
    }

    /** QWEN_CHAT / GENERIC: contextual JSON protocol in small batches; retry only missing cues. */
    private suspend fun translateChatJson(
        prepared: PreparedModel,
        adapter: OnDevicePromptAdapter,
        config: SubtitleTranslationConfig,
        request: SubtitleTranslationRequest,
        startedAt: Long
    ): ContextualTranslationOutcome {
        val translations = linkedMapOf<Int, String>()
        var promptTokens = 0
        var outputTokens = 0
        var firstError: OnDeviceTranslationException? = null
        var pending = request.targets
        var attempt = 0
        while (pending.isNotEmpty() && attempt < MAX_ATTEMPTS) {
            attempt++
            val retryNext = mutableListOf<TranslationTarget>()
            for (chunk in OnDevicePromptAdapter.chunkTargets(pending)) {
                val expectedIds = chunk.map { it.id }
                val plan = adapter.planBatch(request, chunk, retry = attempt > 1)
                try {
                    val result = generatePlan(prepared.context, prepared.spec, plan)
                    promptTokens += result.metrics?.promptTokens ?: 0
                    outputTokens += result.metrics?.generatedTokens ?: 0
                    val parsed = parsePartialOrNull(result.text, expectedIds).orEmpty()
                    for (target in chunk) {
                        val text = parsed[target.id]
                        if (!text.isNullOrBlank()) {
                            translations[target.id] = text
                        }
                    }
                    for (target in chunk) {
                        if (target.id !in translations) {
                            retryNext += target
                        }
                    }
                } catch (error: OnDeviceTranslationException) {
                    if (!isRetryableCueFailure(error.failure)) {
                        throw error
                    }
                    firstError = firstError ?: error
                    if (error.failure != TranslationFailure.CONTEXT_OVERFLOW) {
                        retryNext += chunk
                    }
                }
            }
            pending = retryNext
        }
        if (translations.isEmpty()) {
            throw firstError ?: OnDeviceTranslationException(
                TranslationFailure.INVALID_RESPONSE,
                "the local model did not return usable translation JSON"
            )
        }
        return outcome(translations, config, request, startedAt, promptTokens, outputTokens)
    }

    // ---------------------------------------------------------------------------------------
    // Plumbing
    // ---------------------------------------------------------------------------------------

    private data class PreparedModel(
        val context: Context,
        val spec: OnDeviceModelSpec,
        val info: OnDeviceModelInfo
    )

    /** Resolves the imported model and makes sure exactly that model is loaded, with its info. */
    private suspend fun prepare(config: SubtitleTranslationConfig): PreparedModel {
        if (!OnDeviceRuntime.isDeviceSupported) {
            throw OnDeviceTranslationException(
                TranslationFailure.DEVICE_UNSUPPORTED,
                OnDeviceRuntime.unsupportedReason()
            )
        }
        val context = OnDeviceRuntime.contextOrNull()
            ?: throw OnDeviceTranslationException(
                TranslationFailure.UNKNOWN,
                "on-device runtime is not initialized"
            )
        val file = OnDeviceModelStore.findModel(context, config.onDeviceModelPath)
            ?: throw OnDeviceTranslationException(
                TranslationFailure.MODEL_MISSING,
                "no imported local model is available; import a GGUF model in the AI subtitle settings"
            )
        if (GgufModelFile.readHeader(file) == null) {
            throw OnDeviceTranslationException(
                TranslationFailure.MODEL_INVALID,
                "the imported file is not a valid GGUF model: ${file.name}"
            )
        }
        val spec = OnDeviceModelSpec(
            modelPath = file.absolutePath,
            contextSize = config.onDeviceContextSize,
            threads = config.onDeviceThreads
        )
        val info = try {
            engine.ensureLoaded(context, spec)
        } catch (error: OnDeviceEngineException) {
            throw OnDeviceTranslationException(
                error.failure,
                error.message ?: "on-device model could not be loaded",
                error
            )
        } catch (error: LlamaNativeException) {
            throw OnDeviceTranslationException(
                TranslationFailure.MODEL_LOAD_FAILED,
                error.message ?: "native model load failed",
                error
            )
        } catch (error: OutOfMemoryError) {
            throw OnDeviceTranslationException(
                TranslationFailure.OUT_OF_MEMORY,
                "out of memory while loading the local model",
                error
            )
        }
        return PreparedModel(context, spec, info)
    }

    private suspend fun generatePlan(
        context: Context,
        spec: OnDeviceModelSpec,
        plan: OnDeviceGenerationPlan
    ): OnDeviceGenerationResult {
        return try {
            val rawPrompt = plan.rawPrompt
            if (rawPrompt != null) {
                engine.generateRaw(
                    context = context,
                    spec = spec,
                    prompt = rawPrompt,
                    maxTokens = plan.maxTokens,
                    temperature = plan.temperature,
                    topK = plan.topK,
                    topP = plan.topP,
                    seed = plan.seed,
                    repeatPenalty = plan.repeatPenalty
                )
            } else {
                engine.generateChat(
                    context = context,
                    spec = spec,
                    systemPrompt = plan.systemPrompt,
                    userPrompt = plan.userPrompt,
                    maxTokens = plan.maxTokens,
                    temperature = plan.temperature,
                    topK = plan.topK,
                    topP = plan.topP,
                    seed = plan.seed
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: OnDeviceEngineException) {
            if (error.message == "generation cancelled") {
                throw CancellationException("on-device generation cancelled")
            }
            throw OnDeviceTranslationException(
                error.failure,
                error.message ?: "on-device inference failed",
                error
            )
        } catch (error: LlamaNativeException) {
            throw OnDeviceTranslationException(
                TranslationFailure.INFERENCE_FAILED,
                error.message ?: "native inference failed",
                error
            )
        } catch (error: OutOfMemoryError) {
            throw OnDeviceTranslationException(
                TranslationFailure.OUT_OF_MEMORY,
                "out of memory during on-device inference",
                error
            )
        }
    }

    private fun outcome(
        translations: Map<Int, String>,
        config: SubtitleTranslationConfig,
        request: SubtitleTranslationRequest,
        startedAt: Long,
        promptTokens: Int,
        outputTokens: Int
    ): ContextualTranslationOutcome {
        return ContextualTranslationOutcome(
            translations = translations,
            missingIds = request.targets.map { it.id }.filter { it !in translations },
            provider = config.provider,
            targetLanguage = config.targetLanguage,
            elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L,
            promptTokens = promptTokens,
            outputTokens = outputTokens
        )
    }

    private fun parsePartialOrNull(raw: String, expectedIds: Collection<Int>): Map<Int, String>? {
        return try {
            SubtitleTranslationProtocol.parseTranslationsPartial(raw, expectedIds)
        } catch (_: TranslationResponseException) {
            null
        }
    }

    /** Failures that only concern one cue/batch; missing cues are retried, others abort. */
    private fun isRetryableCueFailure(failure: TranslationFailure): Boolean = failure == TranslationFailure.INVALID_RESPONSE ||
        failure == TranslationFailure.CONTEXT_OVERFLOW ||
        failure == TranslationFailure.INFERENCE_FAILED

    companion object {
        /** Attempts per cue: the first pass plus one retry for cues that are still missing. */
        const val MAX_ATTEMPTS = 2
    }
}
