/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import kotlinx.coroutines.CancellationException
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.SubtitleTranslationProtocol
import org.schabi.newpipe.subtitle.TranslationFailure
import org.schabi.newpipe.subtitle.TranslationResponseException

/** A sanitised on-device translation failure with a user-visible [TranslationFailure] category. */
class OnDeviceTranslationException(
    val failure: TranslationFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Translates a batch of subtitle cues with the on-device llama.cpp engine.
 *
 * The prompt and the JSON answer contract are exactly those of the HTTP providers
 * ([SubtitleTranslationProtocol.buildChatPrompt] / [SubtitleTranslationProtocol.parseTranslations]);
 * only the transport differs: instead of an OpenAI-compatible endpoint, the prompt is rendered
 * with the GGUF model's own chat template and decoded locally. Subtitle text never leaves the
 * device.
 *
 * Errors are surfaced as [OnDeviceTranslationException] carrying one of the new
 * [TranslationFailure] categories (model missing/invalid/load failure, OOM, unsupported device,
 * context overflow, inference failure, invalid response). Cancellation is rethrown as
 * [CancellationException] and aborts the native decode promptly.
 */
class OnDeviceTranslationClient(
    private val engine: OnDeviceTranslationEngine = OnDeviceTranslationEngine.shared
) {
    suspend fun translate(
        config: SubtitleTranslationConfig,
        texts: List<String>
    ): Map<String, String> {
        if (texts.isEmpty()) {
            return emptyMap()
        }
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
        val prompt = SubtitleTranslationProtocol.buildChatPrompt(config.targetLanguageInfo(), texts)

        var raw = generate(context, spec, prompt.system, prompt.user)
        var parsed = parseOrNull(raw, texts.size)
        if (parsed == null) {
            // Small models sometimes emit prose or a truncated JSON object. Retry once with a
            // stricter reminder before surfacing INVALID_RESPONSE.
            val stricterUser = prompt.user +
                "\n\nReminder: reply with ONLY the JSON object, no markdown fences, no commentary."
            raw = generate(context, spec, prompt.system, stricterUser)
            parsed = parseOrNull(raw, texts.size)
        }
        val translations = parsed
            ?: throw OnDeviceTranslationException(
                TranslationFailure.INVALID_RESPONSE,
                "the local model did not return valid translation JSON"
            )
        return buildMap {
            texts.forEachIndexed { index, text ->
                val translation = translations[index]
                    ?: throw OnDeviceTranslationException(
                        TranslationFailure.INVALID_RESPONSE,
                        "the local model omitted cue $index"
                    )
                put(text, translation)
            }
        }
    }

    private suspend fun generate(
        context: android.content.Context,
        spec: OnDeviceModelSpec,
        systemPrompt: String,
        userPrompt: String
    ): String {
        return try {
            engine.generate(
                context = context,
                spec = spec,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = MAX_OUTPUT_TOKENS,
                temperature = TEMPERATURE,
                topK = TOP_K,
                topP = TOP_P,
                seed = SEED
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: OnDeviceEngineException) {
            if (e.message == "generation cancelled") {
                throw CancellationException("on-device generation cancelled")
            }
            throw OnDeviceTranslationException(
                e.failure,
                e.message ?: "on-device inference failed",
                e
            )
        } catch (e: LlamaNativeException) {
            throw OnDeviceTranslationException(
                TranslationFailure.INFERENCE_FAILED,
                e.message ?: "native inference failed",
                e
            )
        } catch (e: OutOfMemoryError) {
            throw OnDeviceTranslationException(
                TranslationFailure.OUT_OF_MEMORY,
                "out of memory during on-device inference",
                e
            )
        }
    }

    private fun parseOrNull(raw: String, expectedCount: Int): Map<Int, String>? {
        return try {
            SubtitleTranslationProtocol.parseTranslations(raw, expectedCount)
        } catch (_: TranslationResponseException) {
            null
        }
    }

    companion object {
        const val MAX_OUTPUT_TOKENS = 768
        const val TEMPERATURE = 0.2f
        const val TOP_K = 40
        const val TOP_P = 0.9f
        const val SEED = 20261220
    }
}
