/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import kotlinx.coroutines.CancellationException
import org.schabi.newpipe.subtitle.ondevice.OnDeviceTranslationClient
import org.schabi.newpipe.subtitle.ondevice.OnDeviceTranslationException

/**
 * Result of translating one or more visible subtitle cues.
 *
 * [translations] is keyed by the normalised original cue text. When [success] is false it is
 * empty and [failure] describes a localisable error category.
 */
data class TranslationOutcome(
    val success: Boolean,
    val translations: Map<String, String>,
    val failure: TranslationFailure?,
    val provider: TranslationProvider,
    val targetLanguage: String,
    val fromCache: Boolean
)

/**
 * Adds a small in-memory LRU cache and uniform error mapping on top of [OpenAiCompatibleClient].
 *
 * Only the subtitle text and language/model identity are cached; API keys and raw provider
 * responses are never cached. The cache is intentionally process-local and bounded.
 */
class SubtitleTranslationService(
    private val client: OpenAiCompatibleClient = OpenAiCompatibleClient(),
    private val onDeviceClient: OnDeviceTranslationClient = OnDeviceTranslationClient()
) {
    suspend fun translate(
        config: SubtitleTranslationConfig,
        rawTexts: List<String>,
        forceRefresh: Boolean = false
    ): TranslationOutcome {
        val texts = rawTexts.map(::normalizeCueText).filter { it.isNotEmpty() }.distinct()
        if (texts.isEmpty()) {
            return success(config, emptyMap(), fromCache = true)
        }
        config.validationFailure()?.let { failure ->
            return failure(config, failure)
        }

        val prefix = cachePrefix(config)
        val result = linkedMapOf<String, String>()
        val missing = mutableListOf<String>()
        for (text in texts) {
            val cached = if (forceRefresh) null else cacheGet("$prefix\u0000$text")
            if (cached != null) {
                result[text] = cached
            } else {
                missing.add(text)
            }
        }
        if (missing.isEmpty()) {
            return success(config, result, fromCache = true)
        }

        val translated = try {
            if (config.provider == TranslationProvider.ON_DEVICE) {
                // On-device GGUF inference through llama.cpp: no network, no local server.
                // Shares the same prompt, JSON answer contract and error mapping.
                onDeviceClient.translate(config, missing)
            } else {
                client.translate(config, missing)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TranslationException) {
            return failure(config, e.failure)
        } catch (e: OnDeviceTranslationException) {
            return failure(config, e.failure)
        } catch (_: Exception) {
            return failure(config, TranslationFailure.UNKNOWN)
        }
        for (text in missing) {
            val translation = translated[text]
                ?: return failure(config, TranslationFailure.INVALID_RESPONSE)
            result[text] = translation
            cachePut("$prefix\u0000$text", translation)
        }
        return success(config, result, fromCache = false)
    }

    /**
     * Context-aware translation for the prefetch scheduler. The scheduler owns the persistent
     * cache and the task lifecycle; this method only performs the model/HTTP call.
     *
     * Partial answers are returned with their missing ids. A failure to produce any usable
     * translation throws [TranslationException] (including on-device failures) so the scheduler
     * can surface one [TranslationFailure] category to the UI.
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
        config.validationFailure()?.let { failure ->
            throw TranslationException(failure)
        }
        return try {
            if (config.provider == TranslationProvider.ON_DEVICE) {
                onDeviceClient.translateContextual(config, request)
            } else {
                client.translateContextual(config, request)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OnDeviceTranslationException) {
            throw TranslationException(e.failure, e)
        }
    }

    /**
     * Performs a real round trip with the form values currently shown in the settings screen.
     * [SubtitleTranslationConfig.enabled] is ignored for this check.
     */
    suspend fun testConnection(config: SubtitleTranslationConfig): TranslationOutcome {
        return translate(config.copy(enabled = true), listOf(TEST_PHRASE), forceRefresh = true)
    }

    private fun success(
        config: SubtitleTranslationConfig,
        translations: Map<String, String>,
        fromCache: Boolean
    ): TranslationOutcome {
        return TranslationOutcome(
            success = true,
            translations = translations,
            failure = null,
            provider = config.provider,
            targetLanguage = config.targetLanguage,
            fromCache = fromCache
        )
    }

    private fun failure(
        config: SubtitleTranslationConfig,
        failure: TranslationFailure
    ): TranslationOutcome {
        return TranslationOutcome(
            success = false,
            translations = emptyMap(),
            failure = failure,
            provider = config.provider,
            targetLanguage = config.targetLanguage,
            fromCache = false
        )
    }

    private fun cachePrefix(config: SubtitleTranslationConfig): String {
        if (config.provider == TranslationProvider.ON_DEVICE) {
            return listOf(
                config.provider.id,
                config.onDeviceModelPath.trim(),
                config.targetLanguage
            ).joinToString("|")
        }
        return listOf(
            config.provider.id,
            chatCompletionsEndpoint(config.activeBaseUrl()),
            config.activeModel().trim(),
            config.targetLanguage
        ).joinToString("|")
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 512
        private const val TEST_PHRASE = "Hello! This is a subtitle translation test."
        private val cache = LinkedHashMap<String, String>(128, 0.75f, true)

        /**
         * Normalises line endings, trims each line and collapses repeated spaces while preserving
         * deliberate line breaks. Used for both request text and cache keys so UI lookups always
         * match what was sent to the model.
         */
        fun normalizeCueText(text: String): String {
            return text.replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .joinToString("\n") { line ->
                    line.trim().replace(Regex("[\\t ]+"), " ")
                }
                .trim()
        }

        private fun cacheGet(key: String): String? = synchronized(cache) { cache[key] }

        private fun cachePut(key: String, value: String) {
            synchronized(cache) {
                cache[key] = value
                while (cache.size > MAX_CACHE_ENTRIES) {
                    val iterator = cache.entries.iterator()
                    if (!iterator.hasNext()) {
                        break
                    }
                    iterator.next()
                    iterator.remove()
                }
            }
        }

        fun clearCache() {
            synchronized(cache) { cache.clear() }
        }
    }
}
