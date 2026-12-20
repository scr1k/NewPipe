/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import java.util.Locale
import org.schabi.newpipe.subtitle.TranslationStrategy

/**
 * Model facts reported by `LlamaBridge.nativeModelMeta`. Every field is optional because a GGUF
 * file may omit any of the corresponding metadata keys.
 */
data class OnDeviceModelMetadata(
    val architecture: String = "",
    val generalName: String = "",
    val fileType: Int? = null,
    val sizeLabel: String = "",
    val chatTemplateKind: String = "",
    val chatTemplateChars: Int = 0,
    val samplingTemperature: Float? = null,
    val samplingTopK: Int? = null,
    val samplingTopP: Float? = null,
    val bosTokenId: Int? = null,
    val eosTokenId: Int? = null,
    val trainingContext: Int = 0,
    val tokenizerPre: String = "",
    val addBos: Boolean? = null
) {
    companion object {
        /** Number of tab-separated fields returned by `nativeModelMeta`. */
        const val FIELD_COUNT = 14

        fun parse(raw: String): OnDeviceModelMetadata {
            if (raw.isEmpty()) {
                return OnDeviceModelMetadata()
            }
            val fields = raw.split('\t')
            fun text(index: Int): String = fields.getOrNull(index)?.trim().orEmpty()
            fun int(index: Int): Int? = text(index).toIntOrNull()
            val addBosText = text(13)
            return OnDeviceModelMetadata(
                architecture = text(0),
                generalName = text(1),
                fileType = int(2),
                sizeLabel = text(3),
                chatTemplateKind = text(4),
                chatTemplateChars = int(5) ?: 0,
                samplingTemperature = text(6).toFloatOrNull(),
                samplingTopK = int(7),
                samplingTopP = text(8).toFloatOrNull(),
                bosTokenId = int(9),
                eosTokenId = int(10),
                trainingContext = int(11) ?: 0,
                tokenizerPre = text(12),
                addBos = when (addBosText) {
                    "", "0", "false" -> if (addBosText.isEmpty()) null else false
                    "1", "true" -> true
                    else -> null
                }
            )
        }
    }
}

/**
 * Per-model translation profile. It selects the prompt adapter, the sampling defaults and the
 * translation strategy recorded in cache keys.
 *
 * Detection order: GGUF metadata (architecture / chat template) when a model is loaded, then the
 * file name as a best-effort fallback for callers that need a cache scope before loading.
 * [detectFromFileName] must stay consistent with [detect] for the recommended models: Hunyuan
 * MT files use the dedicated plain-translation prompt (`dedicated-mt-v1`), all others use the
 * chat-JSON protocol (`chat-json-v1`).
 */
enum class OnDeviceModelProfile(val id: String, val displayName: String) {
    /** dedicated translation model with the official Hunyuan MT chat template, plain-text output. */
    HY_MT2_PLAIN("hy-mt2-plain", "Hy-MT2 translation"),

    /** Qwen-family instruction-following model, contextual JSON protocol. */
    QWEN_CHAT("qwen-chat", "Qwen chat"),

    /** Any other chat-template model, contextual JSON protocol. */
    GENERIC("generic-chat", "Generic chat");

    /** Translation strategy used for this profile; part of cache-scope identity. */
    val strategy: TranslationStrategy
        get() = if (this == HY_MT2_PLAIN) {
            TranslationStrategy.DEDICATED_MT
        } else {
            TranslationStrategy.CHAT_JSON
        }

    /** Strategy id, matching the `SubtitleTranslationProtocol.STRATEGY_*` constants. */
    val strategyId: String
        get() = strategy.id

    companion object {
        /**
         * Detects the profile. When [metadata] is available (model loaded) architecture and chat
         * template take precedence; otherwise the file name is used, falling back to [GENERIC].
         */
        @JvmStatic
        fun detect(metadata: OnDeviceModelMetadata?, fileName: String): OnDeviceModelProfile {
            if (metadata != null) {
                val architecture = metadata.architecture.trim().lowercase(Locale.ROOT)
                if (architecture == "hunyuan-dense") {
                    return HY_MT2_PLAIN
                }
                if (metadata.chatTemplateKind == "hy-mt2") {
                    return HY_MT2_PLAIN
                }
                if (architecture.startsWith("qwen")) {
                    return QWEN_CHAT
                }
                if (architecture.isNotEmpty() || metadata.chatTemplateKind.isNotEmpty()) {
                    return GENERIC
                }
            }
            return detectFromFileName(fileName) ?: GENERIC
        }

        /**
         * Pure file-name guess used before a model is loaded (e.g. when the prefetch scheduler
         * decides the cache strategy). Returns null when the name says nothing about the model.
         */
        @JvmStatic
        fun detectFromFileName(fileName: String): OnDeviceModelProfile? {
            val name = fileName.lowercase(Locale.ROOT)
            if (name.contains("hy-mt") || name.contains("hy_mt") || name.contains("hymt") ||
                name.contains("hunyuan")
            ) {
                return HY_MT2_PLAIN
            }
            if (name.contains("qwen")) {
                return QWEN_CHAT
            }
            return null
        }
    }
}

/** Per-generation metrics returned by `LlamaBridge.nativeLastStats`. */
data class OnDeviceGenerationMetrics(
    val promptTokens: Int = 0,
    val generatedTokens: Int = 0,
    val prefillMs: Long = 0,
    val ttftMs: Long = 0,
    val decodeMs: Long = 0,
    val totalMs: Long = 0,
    val tokensPerSecond: Double = 0.0,
    val limitReached: Boolean = false
) {
    companion object {
        /** Number of tab-separated fields returned by `nativeLastStats`. */
        const val FIELD_COUNT = 8

        /** Parses the tab-separated string; returns null for empty or malformed input. */
        fun parse(raw: String): OnDeviceGenerationMetrics? {
            if (raw.isEmpty()) {
                return null
            }
            val fields = raw.split('\t')
            if (fields.size < FIELD_COUNT) {
                return null
            }
            return OnDeviceGenerationMetrics(
                promptTokens = fields[0].toIntOrNull() ?: return null,
                generatedTokens = fields[1].toIntOrNull() ?: return null,
                prefillMs = fields[2].toLongOrNull() ?: return null,
                ttftMs = fields[3].toLongOrNull() ?: return null,
                decodeMs = fields[4].toLongOrNull() ?: return null,
                totalMs = fields[5].toLongOrNull() ?: return null,
                tokensPerSecond = fields[6].toDoubleOrNull() ?: return null,
                limitReached = fields[7].trim() == "1"
            )
        }
    }
}

/** Text plus the native metrics of one generation (metrics may be null for a failed read). */
data class OnDeviceGenerationResult(
    val text: String,
    val metrics: OnDeviceGenerationMetrics? = null
)
