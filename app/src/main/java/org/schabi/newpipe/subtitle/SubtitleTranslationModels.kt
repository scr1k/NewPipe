/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import java.net.URI
import java.util.Locale
import org.schabi.newpipe.subtitle.prefetch.PrefetchBufferMode

/**
 * The service used to translate subtitle cues.
 *
 * DeepSeek uses the official cloud API. [LOCAL] targets an OpenAI-compatible local inference
 * server such as Ollama or LM Studio, keeping the subtitle text on the user's machine.
 * [ON_DEVICE] runs a user-imported GGUF model through llama.cpp inside the app, with no network
 * or local server involved at all.
 */
enum class TranslationProvider(val id: String) {
    DEEPSEEK("deepseek"),
    LOCAL("local"),
    ON_DEVICE("ondevice");

    companion object {
        fun fromId(id: String?): TranslationProvider = entries.firstOrNull { it.id == id } ?: DEEPSEEK
    }
}

/**
 * A target language offered by the subtitle translator.
 *
 * @property code stable preference value and language tag
 * @property nativeName name shown to the user
 * @property promptName unambiguous English name used in the model prompt
 */
data class TranslationLanguage(
    val code: String,
    val nativeName: String,
    val promptName: String
)

object TranslationLanguages {
    val ALL: List<TranslationLanguage> = listOf(
        TranslationLanguage("zh-CN", "简体中文", "Simplified Chinese"),
        TranslationLanguage("zh-TW", "繁體中文", "Traditional Chinese"),
        TranslationLanguage("en", "English", "English"),
        TranslationLanguage("ja", "日本語", "Japanese"),
        TranslationLanguage("ko", "한국어", "Korean"),
        TranslationLanguage("es", "Español", "Spanish"),
        TranslationLanguage("fr", "Français", "French"),
        TranslationLanguage("de", "Deutsch", "German"),
        TranslationLanguage("pt", "Português", "Portuguese"),
        TranslationLanguage("ru", "Русский", "Russian"),
        TranslationLanguage("it", "Italiano", "Italian"),
        TranslationLanguage("nl", "Nederlands", "Dutch"),
        TranslationLanguage("pl", "Polski", "Polish"),
        TranslationLanguage("uk", "Українська", "Ukrainian"),
        TranslationLanguage("tr", "Türkçe", "Turkish"),
        TranslationLanguage("ar", "العربية", "Arabic"),
        TranslationLanguage("hi", "हिन्दी", "Hindi"),
        TranslationLanguage("id", "Bahasa Indonesia", "Indonesian"),
        TranslationLanguage("vi", "Tiếng Việt", "Vietnamese"),
        TranslationLanguage("th", "ไทย", "Thai")
    )

    fun find(code: String?): TranslationLanguage = ALL.firstOrNull { it.code == code } ?: ALL[2]

    /**
     * Picks a sensible default target language from the device locale. English is the fallback
     * for locales that are not offered by the translator.
     */
    fun defaultCode(locale: Locale = Locale.getDefault()): String {
        return when (locale.language.lowercase(Locale.ROOT)) {
            "zh" -> {
                val country = locale.country.uppercase(Locale.ROOT)
                if (country == "TW" || country == "HK" || country == "MO") "zh-TW" else "zh-CN"
            }

            "en" -> "en"

            "ja" -> "ja"

            "ko" -> "ko"

            "es" -> "es"

            "fr" -> "fr"

            "de" -> "de"

            "pt" -> "pt"

            "ru" -> "ru"

            "it" -> "it"

            "nl" -> "nl"

            "pl" -> "pl"

            "uk" -> "uk"

            "tr" -> "tr"

            "ar" -> "ar"

            "hi" -> "hi"

            "id", "in" -> "id"

            "vi" -> "vi"

            "th" -> "th"

            else -> "en"
        }
    }
}

/**
 * User-visible classes of translation failures. Keeping the reasons separate from text lets the
 * UI localise every message and avoids leaking request details or credentials.
 */
enum class TranslationFailure {
    NOT_CONFIGURED,
    INVALID_URL,
    INVALID_API_KEY,
    INVALID_MODEL,
    AUTHENTICATION,
    QUOTA,
    RATE_LIMIT,
    TIMEOUT,
    NETWORK,
    SERVER,
    REQUEST_REJECTED,
    INVALID_RESPONSE,

    /** No on-device GGUF model has been imported / the imported file disappeared. */
    MODEL_MISSING,

    /** The selected file is not a valid GGUF model. */
    MODEL_INVALID,

    /** llama.cpp could not load the model (unsupported architecture, corrupt file, ...). */
    MODEL_LOAD_FAILED,

    /** Not enough memory to load the model or run inference. */
    OUT_OF_MEMORY,

    /** Prompt plus max output tokens exceed the configured model context. */
    CONTEXT_OVERFLOW,

    /** On-device inference is unavailable: Android < 15, unsupported ABI or missing native lib. */
    DEVICE_UNSUPPORTED,

    /** Native inference failed or was aborted. */
    INFERENCE_FAILED,
    UNKNOWN
}

/**
 * Complete, immutable subtitle-translation configuration.
 *
 * API keys hold plaintext only in memory. [SubtitleTranslationPreferences] encrypts them with an
 * Android Keystore key before writing them to disk.
 */
data class SubtitleTranslationConfig(
    val enabled: Boolean = true,
    val provider: TranslationProvider = TranslationProvider.DEEPSEEK,
    val deepSeekApiKey: String = "",
    val deepSeekBaseUrl: String = DEFAULT_DEEPSEEK_BASE_URL,
    val deepSeekModel: String = DEFAULT_DEEPSEEK_MODEL,
    val localBaseUrl: String = DEFAULT_LOCAL_BASE_URL,
    val localModel: String = DEFAULT_LOCAL_MODEL,
    val localApiKey: String = "",
    /** Absolute path of the imported GGUF file used by [TranslationProvider.ON_DEVICE]. */
    val onDeviceModelPath: String = "",
    /** Context window for on-device inference (tokens). */
    val onDeviceContextSize: Int = DEFAULT_ON_DEVICE_CONTEXT_SIZE,
    /** CPU threads used for on-device inference. */
    val onDeviceThreads: Int = DEFAULT_ON_DEVICE_THREADS,
    val targetLanguage: String = TranslationLanguages.defaultCode(),
    val showOriginal: Boolean = true,
    /** Pre-translate the full subtitle timeline before/while playing, instead of per-cue only. */
    val prefetchEnabled: Boolean = true,
    /** Prefetch buffer preset or adaptive mode. */
    val prefetchBufferMode: PrefetchBufferMode = PrefetchBufferMode.AUTO,
    /** When paused, keep filling the buffer up to the target instead of stopping immediately. */
    val prefetchContinueWhenPaused: Boolean = true,
    /** If the full timeline cannot be prefetched, fall back to queued real-time translation. */
    val prefetchFallbackRealtime: Boolean = true,
    /** User glossary, one `source = target` per line. */
    val glossary: String = "",
    /** Multiplier for AI caption text sizes (1.0 = current design). */
    val captionFontScale: Float = 1.0f,
    /** Extra bottom offset for the AI caption card in dp. */
    val captionBottomOffsetDp: Int = 0,
    /** Opacity of the AI caption card in 0.4..1.0. */
    val captionOpacity: Float = 1.0f
) {
    fun activeBaseUrl(): String = if (provider == TranslationProvider.DEEPSEEK) {
        deepSeekBaseUrl
    } else {
        localBaseUrl
    }

    fun activeModel(): String = if (provider == TranslationProvider.DEEPSEEK) {
        deepSeekModel
    } else if (provider == TranslationProvider.ON_DEVICE) {
        onDeviceModelPath.replace('\\', '/').substringAfterLast('/')
    } else {
        localModel
    }

    fun activeApiKey(): String = if (provider == TranslationProvider.DEEPSEEK) {
        deepSeekApiKey
    } else {
        localApiKey
    }

    fun targetLanguageInfo(): TranslationLanguage = TranslationLanguages.find(targetLanguage)

    /**
     * Returns the first configuration problem, or `null` when translation can be attempted.
     *
     * Remote DeepSeek traffic is always HTTPS. Cleartext HTTP is accepted only for explicitly
     * local model hosts (`localhost`, loopback, emulator host, `.local` and private IPv4 ranges).
     */
    fun validationFailure(): TranslationFailure? {
        if (provider == TranslationProvider.ON_DEVICE) {
            // The file itself is validated by the on-device client (existence + GGUF header);
            // here we only require that the user picked a model.
            return if (onDeviceModelPath.isBlank()) TranslationFailure.MODEL_MISSING else null
        }
        val baseUrl = activeBaseUrl().trim()
        val uri = parseHttpUri(baseUrl) ?: return TranslationFailure.INVALID_URL
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT) ?: return TranslationFailure.INVALID_URL
        if (provider == TranslationProvider.DEEPSEEK) {
            if (scheme != "https") {
                return TranslationFailure.INVALID_URL
            }
            if (deepSeekApiKey.isBlank()) {
                return TranslationFailure.INVALID_API_KEY
            }
        } else {
            if (scheme != "https" && !(scheme == "http" && isLocalHost(host))) {
                return TranslationFailure.INVALID_URL
            }
        }
        if (activeModel().isBlank()) {
            return TranslationFailure.INVALID_MODEL
        }
        return null
    }

    fun isUsable(): Boolean = enabled && validationFailure() == null
}

const val DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com"
const val DEFAULT_DEEPSEEK_MODEL = "deepseek-chat"
const val DEFAULT_LOCAL_BASE_URL = "http://127.0.0.1:11434/v1"
const val DEFAULT_LOCAL_MODEL = "qwen2.5:7b"
const val DEFAULT_ON_DEVICE_CONTEXT_SIZE = 2048
const val DEFAULT_ON_DEVICE_THREADS = 4
const val MIN_ON_DEVICE_CONTEXT_SIZE = 512
const val MAX_ON_DEVICE_CONTEXT_SIZE = 8192
const val MIN_ON_DEVICE_THREADS = 1
const val MAX_ON_DEVICE_THREADS = 8

/**
 * Resolves a configured base URL or full endpoint into the chat-completions URL.
 */
fun chatCompletionsEndpoint(baseUrl: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    return if (trimmed.endsWith("/chat/completions")) trimmed else "$trimmed/chat/completions"
}

private fun parseHttpUri(value: String): URI? {
    if (value.isEmpty() || value.any { it.isWhitespace() }) {
        return null
    }
    return try {
        val uri = URI(value)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) null else uri
    } catch (_: Exception) {
        null
    }
}

private fun isLocalHost(host: String): Boolean {
    if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "10.0.2.2") {
        return true
    }
    if (host.endsWith(".local")) {
        return true
    }
    val octets = host.split('.').mapNotNull { it.toIntOrNull()?.takeIf { part -> part in 0..255 } }
    if (octets.size != 4) {
        return false
    }
    return octets[0] == 10 ||
        (octets[0] == 192 && octets[1] == 168) ||
        (octets[0] == 172 && octets[1] in 16..31)
}
