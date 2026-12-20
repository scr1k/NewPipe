/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.timeline

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Typed failures raised by [SubtitleTimelineLoader].
 *
 * Messages contain no signed subtitle URLs or response bodies; callers may log them and map them
 * to user-visible "original subtitles only" fallback states. Coroutine cancellation is not
 * wrapped: the coroutine keeps its CancellationException after cancelling the OkHttp call.
 */
sealed class SubtitleLoadException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {

    /** The URL could not be parsed as an http(s) URL. Never includes the URL in the message. */
    class InvalidUrl(val url: String) : SubtitleLoadException("Invalid subtitle URL")

    /** The server answered with a non-2xx status. */
    class Http(val statusCode: Int) : SubtitleLoadException("Subtitle request failed with HTTP $statusCode")

    /** Network/transport failure. The cause is preserved but not included in the message. */
    class Network(cause: Throwable) :
        SubtitleLoadException("Subtitle request failed: ${cause.javaClass.simpleName}", cause)

    /** The decoded response body exceeds [SubtitleTimelineLoader.maxBytes]. */
    class Oversized(val maxBytes: Long) :
        SubtitleLoadException("Subtitle response exceeds $maxBytes bytes")

    /** The response body was empty or contained only whitespace. */
    class Empty : SubtitleLoadException("Subtitle response is empty")

    /** An HTML page (typically a consent/error page) was returned instead of subtitle data. */
    class Html(val contentType: String? = null) :
        SubtitleLoadException("Subtitle response is HTML, not a subtitle file")

    /** The subtitle format is unknown/not supported by the timeline parser. */
    class UnsupportedFormat(val format: String? = null) :
        SubtitleLoadException("Unsupported subtitle format: ${format ?: "(unknown)"}")

    /** The body was not a syntactically valid subtitle document. */
    class Malformed(val parseCause: SubtitleParseException) :
        SubtitleLoadException("Malformed subtitle content: ${parseCause.message}", parseCause)
}

/**
 * Downloads and parses a complete subtitle track before playback.
 *
 * The fetch uses OkHttp's asynchronous `enqueue` path wrapped in [suspendCancellableCoroutine],
 * so cancelling the calling coroutine cancels the underlying call immediately. OkHttp handles
 * transparent gzip decompression; the loader enforces a decoded-byte limit ([maxBytes]),
 * strips a UTF-8 (or UTF-16) BOM, rejects HTML error pages and maps [SubtitleTimelineParser]
 * failures to [SubtitleLoadException].
 *
 * The default `User-Agent` mirrors `DownloaderImpl.USER_AGENT`. It is duplicated as a literal
 * instead of referencing that Android-facing class so this layer remains pure Kotlin and can be
 * tested on a plain JVM; keep the two values in sync if the app UA changes.
 *
 * @param httpClient injectable OkHttp client (tests use a custom timeout / interceptor).
 * @param maxBytes maximum decoded body size; defaults to 16 MiB.
 * @param userAgent `User-Agent` header sent with subtitle requests.
 */
class SubtitleTimelineLoader(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val userAgent: String = DEFAULT_USER_AGENT
) {

    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    /**
     * Loads [url] and parses it using [format] as a hint (suffix or MIME type, or `null` to sniff
     * the content). See [SubtitleTimelineParser.parse].
     */
    suspend fun load(url: String, format: String?): List<SubtitleCue> {
        val content = fetch(url)
        return withContext(Dispatchers.Default) {
            try {
                SubtitleTimelineParser.parse(format, content)
            } catch (e: SubtitleParseException) {
                throw when (e.reason) {
                    SubtitleParseException.Reason.UNSUPPORTED_FORMAT ->
                        SubtitleLoadException.UnsupportedFormat(format)

                    SubtitleParseException.Reason.EMPTY -> SubtitleLoadException.Empty()

                    SubtitleParseException.Reason.MALFORMED -> SubtitleLoadException.Malformed(e)
                }
            }
        }
    }

    /**
     * Loads [url] using the format metadata of [descriptor]. The signed URL is passed explicitly
     * and is not stored in the descriptor or in any key.
     */
    suspend fun load(descriptor: SubtitleTrackDescriptor, url: String): List<SubtitleCue> {
        val formatHint = descriptor.formatSuffix
            .ifBlank { descriptor.mimeType }
            .takeIf { it.isNotBlank() }
        return load(url, formatHint)
    }

    private suspend fun fetch(url: String): String {
        val httpUrl = url.trim().toHttpUrlOrNull()
            ?: throw SubtitleLoadException.InvalidUrl(url)
        val request = Request.Builder()
            .url(httpUrl)
            .header("User-Agent", userAgent)
            .header("Accept", "text/vtt, application/ttml+xml, text/srt, text/plain, */*")
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(SubtitleLoadException.Network(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val text = response.use { readResponse(it) }
                        if (continuation.isActive) {
                            continuation.resume(text)
                        }
                    } catch (e: SubtitleLoadException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    } catch (e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(SubtitleLoadException.Network(e))
                        }
                    } catch (e: Exception) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(SubtitleLoadException.Network(e))
                        }
                    }
                }
            })
        }
    }

    private fun readResponse(response: Response): String {
        if (!response.isSuccessful) {
            throw SubtitleLoadException.Http(response.code)
        }
        val contentTypeHeader = response.header("Content-Type")
        val contentType = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (contentType == "text/html" || contentType == "application/xhtml+xml") {
            throw SubtitleLoadException.Html(contentType)
        }
        val body = response.body ?: throw SubtitleLoadException.Empty()
        val declaredLength = body.contentLength()
        if (declaredLength > maxBytes) {
            throw SubtitleLoadException.Oversized(maxBytes)
        }
        val bytes = readLimited(body.byteStream())
        if (bytes.isEmpty()) {
            throw SubtitleLoadException.Empty()
        }
        val text = decodeSubtitleBytes(bytes)
        if (text.isBlank()) {
            throw SubtitleLoadException.Empty()
        }
        if (looksLikeHtml(text)) {
            throw SubtitleLoadException.Html(contentType)
        }
        return text
    }

    private fun readLimited(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) {
                break
            }
            total += read
            if (total > maxBytes) {
                throw SubtitleLoadException.Oversized(maxBytes)
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun decodeSubtitleBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun looksLikeHtml(text: String): Boolean {
        return HTML_START.containsMatchIn(text.take(2048))
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 16L * 1024 * 1024

        /**
         * Must stay in sync with `org.schabi.newpipe.DownloaderImpl.USER_AGENT` (literal copied
         * to keep this file free of Android-facing dependencies).
         */
        const val DEFAULT_USER_AGENT: String =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:153.0) Gecko/20100101 Firefox/153.0"

        private val HTML_START = Regex(
            "(?is)^\\s*(?:<!--.*?-->\\s*)*<(?:!doctype\\s+html|html|head|body)\\b"
        )

        /** Default OkHttp client with conservative timeouts for subtitle downloads. */
        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
