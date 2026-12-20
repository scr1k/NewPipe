/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * A sanitised failure raised by the translation client. It intentionally never contains API keys,
 * request headers or raw provider response bodies.
 */
class TranslationException(
    val failure: TranslationFailure,
    cause: Throwable? = null
) : Exception(failure.name, cause)

/**
 * OpenAI-compatible chat-completions client used for both DeepSeek and local model servers.
 *
 * The network call is asynchronous and cancellable: cancelling the coroutine cancels the
 * underlying OkHttp call. This matters for subtitles because each new cue supersedes the
 * translation request for the previous cue.
 */
class OpenAiCompatibleClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    suspend fun translate(
        config: SubtitleTranslationConfig,
        texts: List<String>
    ): Map<String, String> {
        if (texts.isEmpty()) {
            return emptyMap()
        }
        config.validationFailure()?.let { throw TranslationException(it) }
        val endpoint = chatCompletionsEndpoint(config.activeBaseUrl())
        val targetLanguage = config.targetLanguageInfo()
        val apiKey = config.activeApiKey().trim()

        var result = execute(
            endpoint,
            apiKey,
            SubtitleTranslationProtocol.buildRequestBody(
                config.activeModel().trim(),
                targetLanguage,
                texts,
                includeJsonMode = true
            )
        )
        if (result.code == 400 || result.code == 422) {
            // Some local servers do not implement response_format. Retry once in plain mode.
            result = execute(
                endpoint,
                apiKey,
                SubtitleTranslationProtocol.buildRequestBody(
                    config.activeModel().trim(),
                    targetLanguage,
                    texts,
                    includeJsonMode = false
                )
            )
        }
        if (result.code !in 200..299) {
            throw TranslationException(httpFailure(result.code))
        }
        val content = try {
            SubtitleTranslationProtocol.extractMessageContent(result.body)
        } catch (e: TranslationResponseException) {
            throw TranslationException(TranslationFailure.INVALID_RESPONSE, e)
        }
        val parsed = try {
            SubtitleTranslationProtocol.parseTranslations(content, texts.size)
        } catch (e: TranslationResponseException) {
            throw TranslationException(TranslationFailure.INVALID_RESPONSE, e)
        }
        return texts.mapIndexed { index, text ->
            text to (
                parsed[index] ?: throw TranslationException(
                    TranslationFailure.INVALID_RESPONSE
                )
                )
        }.toMap()
    }

    /**
     * Context-aware batch translation used by the prefetch scheduler.
     *
     * Returns partial results when the model omits a cue; the caller retries only the missing
     * target ids. Throws [TranslationException] when the request fails or the answer contains no
     * usable translations at all.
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
        config.validationFailure()?.let { throw TranslationException(it) }
        val endpoint = chatCompletionsEndpoint(config.activeBaseUrl())
        val apiKey = config.activeApiKey().trim()
        val startedAt = System.nanoTime()

        var result = execute(
            endpoint,
            apiKey,
            SubtitleTranslationProtocol.buildRequestBody(
                config.activeModel().trim(),
                request,
                includeJsonMode = true
            )
        )
        if (result.code == 400 || result.code == 422) {
            // Some local servers do not implement response_format. Retry once in plain mode.
            result = execute(
                endpoint,
                apiKey,
                SubtitleTranslationProtocol.buildRequestBody(
                    config.activeModel().trim(),
                    request,
                    includeJsonMode = false
                )
            )
        }
        if (result.code !in 200..299) {
            throw TranslationException(httpFailure(result.code))
        }
        val content = try {
            SubtitleTranslationProtocol.extractMessageContent(result.body)
        } catch (e: TranslationResponseException) {
            throw TranslationException(TranslationFailure.INVALID_RESPONSE, e)
        }
        val expectedIds = request.targets.map { it.id }
        val parsed = try {
            SubtitleTranslationProtocol.parseTranslationsPartial(content, expectedIds)
        } catch (e: TranslationResponseException) {
            throw TranslationException(TranslationFailure.INVALID_RESPONSE, e)
        }
        if (parsed.isEmpty()) {
            throw TranslationException(TranslationFailure.INVALID_RESPONSE)
        }
        return ContextualTranslationOutcome(
            translations = parsed,
            missingIds = expectedIds.filter { it !in parsed },
            provider = config.provider,
            targetLanguage = config.targetLanguage,
            elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
        )
    }

    private suspend fun execute(endpoint: String, apiKey: String, body: String): HttpResult {
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Accept", "application/json")
                .header("User-Agent", "NewPipe-LiquidGlass/1.0 (Android)")
                .apply {
                    if (apiKey.isNotEmpty()) {
                        header("Authorization", "Bearer $apiKey")
                    }
                }
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            throw TranslationException(TranslationFailure.INVALID_URL, e)
        }
        return try {
            httpClient.newCall(request).await().use { response ->
                HttpResult(response.code, response.body?.string().orEmpty())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TranslationException) {
            throw e
        } catch (e: Exception) {
            throw TranslationException(classifyNetworkFailure(e), e)
        }
    }

    private fun classifyNetworkFailure(error: Exception): TranslationFailure = when (error) {
        is SocketTimeoutException, is InterruptedIOException -> TranslationFailure.TIMEOUT
        is UnknownHostException, is SSLException, is IOException -> TranslationFailure.NETWORK
        else -> TranslationFailure.UNKNOWN
    }

    private fun httpFailure(code: Int): TranslationFailure = when (code) {
        401, 403 -> TranslationFailure.AUTHENTICATION
        402 -> TranslationFailure.QUOTA
        429 -> TranslationFailure.RATE_LIMIT
        in 500..599 -> TranslationFailure.SERVER
        400, 404, 405, 409, 422 -> TranslationFailure.REQUEST_REJECTED
        else -> TranslationFailure.UNKNOWN
    }

    private data class HttpResult(val code: Int, val body: String)

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(40, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) {
                    continuation.resume(response)
                } else {
                    response.close()
                }
            }
        }
    )
}
