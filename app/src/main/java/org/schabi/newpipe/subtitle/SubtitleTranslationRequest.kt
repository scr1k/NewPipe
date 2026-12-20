/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

/**
 * A user-provided glossary entry. Both sides are plain text; the model is instructed to use the
 * target for the source term when it occurs in a subtitle.
 */
data class TranslationGlossaryTerm(val source: String, val target: String)

/** One subtitle cue that must be translated in a contextual request. */
data class TranslationTarget(val id: Int, val text: String)

/**
 * A context-aware translation request.
 *
 * [contextBefore] and [contextAfter] are for understanding only: only [targets] must be translated
 * and only their ids may appear in the answer. [videoTitle] and [glossary] are optional hints.
 */
data class SubtitleTranslationRequest(
    val targetLanguage: TranslationLanguage,
    val targets: List<TranslationTarget>,
    val contextBefore: List<String> = emptyList(),
    val contextAfter: List<String> = emptyList(),
    val videoTitle: String = "",
    val glossary: List<TranslationGlossaryTerm> = emptyList()
) {
    /** Canonical glossary representation used for prompt construction and its cache version. */
    fun normalizedGlossary(): List<TranslationGlossaryTerm> = glossary
        .map { TranslationGlossaryTerm(it.source.trim(), it.target.trim()) }
        .filter { it.source.isNotEmpty() && it.target.isNotEmpty() }
        .distinct()
        .take(MAX_GLOSSARY_TERMS)

    companion object {
        const val MAX_GLOSSARY_TERMS = 100
        const val MAX_GLOSSARY_FIELD_CHARS = 200

        private val separators = listOf("=>", "→", "=")

        /**
         * Parses the multi-line user glossary setting. Each non-empty line is `source = target`
         * (also accepts `=>`, `→`). Lines without a separator or with an empty side are ignored.
         */
        fun parseGlossary(raw: String): List<TranslationGlossaryTerm> {
            if (raw.isBlank()) {
                return emptyList()
            }
            val result = linkedSetOf<TranslationGlossaryTerm>()
            raw.lines().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    return@forEach
                }
                val separator = separators
                    .map { separator -> separator to trimmed.indexOf(separator) }
                    .filter { it.second > 0 }
                    .minByOrNull { it.second }
                    ?: return@forEach
                val source = trimmed.substring(0, separator.second)
                    .trim()
                    .take(MAX_GLOSSARY_FIELD_CHARS)
                val target = trimmed.substring(separator.second + separator.first.length)
                    .trim()
                    .take(MAX_GLOSSARY_FIELD_CHARS)
                if (source.isNotEmpty() && target.isNotEmpty()) {
                    result.add(TranslationGlossaryTerm(source, target))
                }
                if (result.size >= MAX_GLOSSARY_TERMS) {
                    return result.toList()
                }
            }
            return result.toList()
        }
    }
}

/** Result of one contextual translation request. Missing ids were not answered by the model. */
data class ContextualTranslationOutcome(
    val translations: Map<Int, String>,
    val missingIds: List<Int>,
    val provider: TranslationProvider,
    val targetLanguage: String,
    val elapsedMs: Long = 0L,
    val promptTokens: Int = 0,
    val outputTokens: Int = 0
)

/** Prompt/output strategy used for a translation request (recorded in cache keys). */
enum class TranslationStrategy(val id: String) {
    /** Chat-style structured JSON with cue ids; used by cloud, remote and general local models. */
    CHAT_JSON("chat-json-v1"),

    /** Chat-style, one short prompt per target, plain-text answer; used by general small models. */
    CHAT_PLAIN("chat-plain-v1"),

    /** Dedicated translation model prompt (e.g. Hunyuan MT): official template, plain translation. */
    DEDICATED_MT("dedicated-mt-v1")
}
