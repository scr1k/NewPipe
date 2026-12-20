/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.timeline

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SubtitleTimelineLoaderTest {

    private lateinit var server: LocalSubtitleServer
    private lateinit var loader: SubtitleTimelineLoader

    @Before
    fun setUp() {
        server = LocalSubtitleServer()
        loader = SubtitleTimelineLoader()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `loads and parses webvtt over http with user agent and accept headers`() {
        server.handler = {
            ServerResponse(
                status = 200,
                body = "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nHello".toByteArray(),
                headers = mapOf("Content-Type" to "text/vtt; charset=utf-8")
            )
        }

        val cues = runBlocking { loader.load(server.url("/caps.vtt"), "vtt") }

        assertEquals(SubtitleCue(0, 1_000, 2_500, "Hello"), cues.single())
        val request = server.requests.single()
        assertEquals("GET", request.method)
        assertEquals("/caps.vtt", request.path)
        assertEquals(SubtitleTimelineLoader.DEFAULT_USER_AGENT, request.headers["user-agent"])
        assertTrue(request.headers["accept"].orEmpty().contains("text/vtt"))
    }

    @Test
    fun `descriptor overload uses format suffix or mime type`() {
        server.handler = {
            ServerResponse(
                body = "<tt><body><p begin=\"1s\" end=\"3s\">TTML <span>cue</span></p></body></tt>".toByteArray(),
                headers = mapOf("Content-Type" to "application/ttml+xml")
            )
        }
        val ttmlDescriptor = descriptor(formatSuffix = "", mimeType = "application/ttml+xml")

        val ttmlCues = runBlocking { loader.load(ttmlDescriptor, server.url("/track")) }
        assertEquals(SubtitleCue(0, 1_000, 3_000, "TTML cue"), ttmlCues.single())

        server.handler = {
            ServerResponse(
                body = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nVTT".toByteArray(),
                headers = mapOf("Content-Type" to "text/vtt")
            )
        }
        val vttDescriptor = descriptor(formatSuffix = "vtt", mimeType = "")
        val vttCues = runBlocking { loader.load(vttDescriptor, server.url("/vtt")) }
        assertEquals(SubtitleCue(0, 1_000, 2_000, "VTT"), vttCues.single())
    }

    @Test
    fun `decompresses gzip and strips a utf8 bom`() {
        val body = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "1\n00:00:01,000 --> 00:00:02,000\nCompressed &amp; encoded\n".toByteArray()
        server.handler = {
            ServerResponse(
                body = gzip(body),
                headers = mapOf(
                    "Content-Type" to "text/srt",
                    "Content-Encoding" to "gzip"
                )
            )
        }

        val cues = runBlocking { loader.load(server.url("/sub.srt"), "srt") }

        assertEquals(SubtitleCue(0, 1_000, 2_000, "Compressed & encoded"), cues.single())
        assertTrue(server.requests.single().headers["accept-encoding"].orEmpty().contains("gzip"))
    }

    @Test
    fun `sniffs the format when no hint is supplied`() {
        server.handler = {
            ServerResponse(
                body = "1\n00:00:01,000 --> 00:00:02,000\nSniffed".toByteArray(),
                headers = mapOf("Content-Type" to "text/plain")
            )
        }

        val cues = runBlocking { loader.load(server.url("/unknown"), null) }

        assertEquals("Sniffed", cues.single().text)
    }

    @Test
    fun `maps non successful http statuses to Http`() {
        server.handler = {
            ServerResponse(
                status = 404,
                body = "missing".toByteArray(),
                headers = mapOf("Content-Type" to "text/plain")
            )
        }

        val error = runBlocking {
            expectLoadFailure<SubtitleLoadException.Http>(loader, server.url("/missing.srt"), "srt")
        }

        assertEquals(404, error.statusCode)
        assertFalse(error.message.orEmpty().contains("missing.srt"))
    }

    @Test
    fun `rejects html error pages by content type or by body`() {
        server.handler = {
            ServerResponse(
                body = "<html><body>consent required</body></html>".toByteArray(),
                headers = mapOf("Content-Type" to "text/html; charset=utf-8")
            )
        }
        val byContentType = runBlocking {
            expectLoadFailure<SubtitleLoadException.Html>(loader, server.url("/caps.vtt"), "vtt")
        }
        assertEquals("text/html", byContentType.contentType)

        server.handler = {
            ServerResponse(
                body = "<!DOCTYPE html><html><body>error</body></html>".toByteArray(),
                headers = mapOf("Content-Type" to "text/plain")
            )
        }
        val byBody = runBlocking {
            expectLoadFailure<SubtitleLoadException.Html>(loader, server.url("/caps.vtt"), "vtt")
        }
        assertEquals("text/plain", byBody.contentType)
    }

    @Test
    fun `rejects responses larger than maxBytes`() {
        val smallLoader = SubtitleTimelineLoader(maxBytes = 128)
        server.handler = {
            ServerResponse(
                body = ("WEBVTT\n\n" + "x".repeat(1_000)).toByteArray(),
                headers = mapOf("Content-Type" to "text/vtt")
            )
        }

        val error = runBlocking {
            expectLoadFailure<SubtitleLoadException.Oversized>(
                smallLoader,
                server.url("/big.vtt"),
                "vtt"
            )
        }

        assertEquals(128L, error.maxBytes)
    }

    @Test
    fun `rejects empty bodies and valid documents without cues`() {
        server.handler = {
            ServerResponse(
                body = " \n\t ".toByteArray(),
                headers = mapOf("Content-Type" to "text/vtt")
            )
        }
        runBlocking {
            expectLoadFailure<SubtitleLoadException.Empty>(loader, server.url("/empty.vtt"), "vtt")
        }

        server.handler = {
            ServerResponse(
                body = "WEBVTT\n\nNOTE only a comment\n".toByteArray(),
                headers = mapOf("Content-Type" to "text/vtt")
            )
        }
        runBlocking {
            expectLoadFailure<SubtitleLoadException.Empty>(loader, server.url("/notes.vtt"), "vtt")
        }
    }

    @Test
    fun `maps unsupported formats and malformed subtitle content`() {
        server.handler = {
            ServerResponse(
                body = "[Script Info]\nTitle: not supported".toByteArray(),
                headers = mapOf("Content-Type" to "text/plain")
            )
        }
        val unsupported = runBlocking {
            expectLoadFailure<SubtitleLoadException.UnsupportedFormat>(
                loader,
                server.url("/sub.ass"),
                "ass"
            )
        }
        assertEquals("ass", unsupported.format)

        server.handler = {
            ServerResponse(
                body = "this is not a subtitle file".toByteArray(),
                headers = mapOf("Content-Type" to "text/plain")
            )
        }
        val malformed = runBlocking {
            expectLoadFailure<SubtitleLoadException.Malformed>(
                loader,
                server.url("/bad.srt"),
                "srt"
            )
        }
        assertEquals(SubtitleParseException.Reason.MALFORMED, malformed.parseCause.reason)
    }

    @Test
    fun `rejects invalid urls without network access`() {
        val error = runBlocking {
            expectLoadFailure<SubtitleLoadException.InvalidUrl>(loader, "not a url", "vtt")
        }
        assertEquals("not a url", error.url)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `cancelling the coroutine cancels the in flight http call`() = runBlocking {
        val arrived = CountDownLatch(1)
        server.handler = {
            arrived.countDown()
            ServerResponse(
                body = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nlate".toByteArray(),
                headers = mapOf("Content-Type" to "text/vtt"),
                delayMs = 3_000
            )
        }

        val deferred = async(Dispatchers.Default) {
            loader.load(server.url("/slow.vtt"), "vtt")
        }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        deferred.cancel()

        val outcome = runCatching { deferred.await() }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    private fun descriptor(formatSuffix: String, mimeType: String): SubtitleTrackDescriptor {
        return SubtitleTrackDescriptor(
            serviceId = 7,
            videoId = "abc123",
            videoUrl = "https://www.youtube.com/watch?v=abc123",
            videoTitle = "My Title",
            trackIndex = 0,
            languageTag = "en",
            displayName = "English",
            rawName = "English",
            autoGenerated = false,
            formatSuffix = formatSuffix,
            mimeType = mimeType
        )
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private suspend inline fun <reified T : SubtitleLoadException> expectLoadFailure(
        loader: SubtitleTimelineLoader,
        url: String,
        format: String?
    ): T {
        try {
            loader.load(url, format)
        } catch (e: SubtitleLoadException) {
            if (e is T) {
                return e
            }
            throw AssertionError(
                "Expected ${T::class.java.simpleName}, got ${e.javaClass.simpleName}: ${e.message}",
                e
            )
        }
        throw AssertionError("Expected ${T::class.java.simpleName}")
    }
}

private data class RecordedRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>
)

private data class ServerResponse(
    val status: Int = 200,
    val body: ByteArray = ByteArray(0),
    val headers: Map<String, String> = emptyMap(),
    val delayMs: Long = 0
)

private class LocalSubtitleServer : Closeable {
    private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    var handler: (RecordedRequest) -> ServerResponse = {
        ServerResponse(status = 404, body = "no handler".toByteArray())
    }

    val requests = CopyOnWriteArrayList<RecordedRequest>()

    init {
        executor.execute {
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    executor.execute { handle(client) }
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    fun url(path: String): String = "http://127.0.0.1:${socket.localPort}$path"

    private fun handle(client: Socket) {
        client.use { connection ->
            connection.soTimeout = 5_000
            try {
                val input = connection.getInputStream()
                val requestLine = readLine(input) ?: return
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) {
                        break
                    }
                    val separator = line.indexOf(':')
                    if (separator > 0) {
                        headers[line.substring(0, separator).trim().lowercase()] =
                            line.substring(separator + 1).trim()
                    }
                }
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (contentLength > 0) {
                    input.readNBytes(contentLength)
                }
                val parts = requestLine.split(' ')
                val request = RecordedRequest(
                    method = parts.getOrElse(0) { "" },
                    path = parts.getOrElse(1) { "" },
                    headers = headers
                )
                requests.add(request)
                val response = handler(request)
                if (response.delayMs > 0) {
                    Thread.sleep(response.delayMs)
                }
                val output = connection.getOutputStream()
                val headersText = buildString {
                    append("HTTP/1.1 ${response.status} Test\r\n")
                    append("Content-Length: ${response.body.size}\r\n")
                    append("Connection: close\r\n")
                    response.headers.forEach { (name, value) ->
                        append("$name: $value\r\n")
                    }
                    append("\r\n")
                }
                output.write(headersText.toByteArray(Charsets.US_ASCII))
                output.write(response.body)
                output.flush()
            } catch (_: Exception) {
                // The client may have cancelled or closed the connection; nothing to do.
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var previous = -1
        while (true) {
            val current = input.read()
            if (current == -1) {
                return if (buffer.size() == 0) {
                    null
                } else {
                    buffer.toString(Charsets.UTF_8.name())
                }
            }
            if (current == '\n'.code && previous == '\r'.code) {
                return buffer.toString(Charsets.UTF_8.name()).dropLast(1)
            }
            buffer.write(current)
            previous = current
        }
    }

    override fun close() {
        socket.close()
        executor.shutdownNow()
    }
}
