/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SubtitleTranslationServiceTest {
    private lateinit var server: FakeTranslationServer
    private val service = SubtitleTranslationService(OpenAiCompatibleClient())

    @Before
    fun setUp() {
        SubtitleTranslationService.clearCache()
        server = FakeTranslationServer()
    }

    @After
    fun tearDown() {
        server.close()
        SubtitleTranslationService.clearCache()
    }

    @Test
    fun `translates all cues and serves identical cues from cache`() = runBlocking {
        server.respond = { request ->
            FakeResponse(200, openAiEnvelope(translateCues(request.body)))
        }
        val config = localConfig()
        val first = service.translate(config, listOf(" Hello ", "Hello", "World"))

        assertTrue(first.success)
        assertFalse(first.fromCache)
        assertNull(first.failure)
        assertEquals(mapOf("Hello" to "译:Hello", "World" to "译:World"), first.translations)
        assertEquals(1, server.requests.size)
        assertNull(server.requests[0].headers["authorization"])
        assertTrue(server.requests[0].body.contains("test-model"))
        assertTrue(server.requests[0].body.contains("Simplified Chinese"))

        val second = service.translate(config, listOf("World"))
        assertTrue(second.success)
        assertTrue(second.fromCache)
        assertEquals(mapOf("World" to "译:World"), second.translations)
        assertEquals(1, server.requests.size)

        val forced = service.translate(config, listOf("Hello"), forceRefresh = true)
        assertTrue(forced.success)
        assertFalse(forced.fromCache)
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `sends optional local token when configured`() = runBlocking {
        server.respond = { request ->
            FakeResponse(200, openAiEnvelope(translateCues(request.body)))
        }
        val result = service.translate(localConfig(localApiKey = "local-secret"), listOf("Hi"))
        assertTrue(result.success)
        assertEquals("Bearer local-secret", server.requests[0].headers["authorization"])
    }

    @Test
    fun `retries without response_format when local server rejects it`() = runBlocking {
        server.respond = { request ->
            if (request.body.contains("response_format")) {
                FakeResponse(400, """{"error":{"message":"response_format is not supported"}}""")
            } else {
                FakeResponse(200, openAiEnvelope(translateCues(request.body)))
            }
        }
        val result = service.translate(localConfig(), listOf("Hello"))
        assertTrue(result.success)
        assertEquals("译:Hello", result.translations["Hello"])
        assertEquals(2, server.requests.size)
        assertFalse(server.requests[1].body.contains("response_format"))
    }

    @Test
    fun `maps provider http failures to sanitised categories`() {
        val cases = listOf(
            401 to TranslationFailure.AUTHENTICATION,
            402 to TranslationFailure.QUOTA,
            429 to TranslationFailure.RATE_LIMIT,
            500 to TranslationFailure.SERVER,
            422 to TranslationFailure.REQUEST_REJECTED
        )
        for ((status, expected) in cases) {
            SubtitleTranslationService.clearCache()
            server.requests.clear()
            server.respond = { FakeResponse(status, """{"error":{"message":"secret-ish detail"}}""") }
            val result = runBlocking { service.translate(localConfig(), listOf("Hello $status")) }
            assertFalse(result.success)
            assertEquals(expected, result.failure)
            assertTrue(result.translations.isEmpty())
        }
    }

    @Test
    fun `maps malformed model output to invalid response`() = runBlocking {
        server.respond = { FakeResponse(200, openAiEnvelope("I cannot do that")) }
        val result = service.translate(localConfig(), listOf("Hello"))
        assertFalse(result.success)
        assertEquals(TranslationFailure.INVALID_RESPONSE, result.failure)
    }

    @Test
    fun `rejects missing cue translations`() = runBlocking {
        val partial = """{"translations":[{"id":0,"text":"译:Hello"}]}"""
        server.respond = { FakeResponse(200, openAiEnvelope(partial)) }
        val result = service.translate(localConfig(), listOf("Hello", "World"))
        assertFalse(result.success)
        assertEquals(TranslationFailure.INVALID_RESPONSE, result.failure)
    }

    @Test
    fun `test connection works even when automatic translation is disabled`() = runBlocking {
        server.respond = { request ->
            FakeResponse(200, openAiEnvelope(translateCues(request.body)))
        }
        val result = service.testConnection(localConfig().copy(enabled = false))
        assertTrue(result.success)
        assertTrue(result.translations.values.single().startsWith("译:Hello"))
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `invalid config fails before any network request`() = runBlocking {
        val result = service.translate(
            localConfig().copy(localBaseUrl = "http://example.com/v1"),
            listOf("Hello")
        )
        assertFalse(result.success)
        assertEquals(TranslationFailure.INVALID_URL, result.failure)
        assertEquals(0, server.requests.size)
    }

    private fun localConfig(
        localApiKey: String = "",
        targetLanguage: String = "zh-CN"
    ): SubtitleTranslationConfig {
        return SubtitleTranslationConfig(
            enabled = true,
            provider = TranslationProvider.LOCAL,
            localBaseUrl = server.baseUrl,
            localModel = "test-model",
            localApiKey = localApiKey,
            targetLanguage = targetLanguage,
            showOriginal = true
        )
    }

    private fun translateCues(requestBody: String): String {
        val root = Json.parseToJsonElement(requestBody).jsonObject
        val messages = root["messages"]!!.jsonArray
        val user = messages[1].jsonObject["content"]!!.jsonPrimitive.content
        val cuesJson = user.substringAfter("Subtitle cues (JSON):\n").substringBefore("\n\nReturn only")
        val cues = Json.parseToJsonElement(cuesJson).jsonArray
        val translations = buildJsonArray {
            for (cue in cues) {
                val obj = cue.jsonObject
                add(
                    buildJsonObject {
                        put("id", obj["id"]!!.jsonPrimitive.int)
                        put("text", "译:" + obj["text"]!!.jsonPrimitive.content)
                    }
                )
            }
        }
        return buildJsonObject { put("translations", translations) }.toString()
    }

    private fun openAiEnvelope(content: String, finishReason: String = "stop"): String {
        return buildJsonObject {
            put(
                "choices",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put(
                                "message",
                                buildJsonObject {
                                    put("role", "assistant")
                                    put("content", content)
                                }
                            )
                            put("finish_reason", finishReason)
                        }
                    )
                }
            )
        }.toString()
    }
}

private data class FakeResponse(val code: Int, val body: String)

private data class FakeRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String
)

private class FakeTranslationServer : Closeable {
    private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newCachedThreadPool()

    val requests = CopyOnWriteArrayList<FakeRequest>()
    val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}/v1"

    @Volatile
    var respond: (FakeRequest) -> FakeResponse = {
        FakeResponse(500, """{"error":{"message":"no handler"}}""")
    }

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

    private fun handle(client: java.net.Socket) {
        client.use { connection ->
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
            val bodyBytes = input.readNBytes(contentLength)
            val parts = requestLine.split(' ')
            val request = FakeRequest(
                method = parts.getOrElse(0) { "" },
                path = parts.getOrElse(1) { "" },
                headers = headers,
                body = String(bodyBytes, StandardCharsets.UTF_8)
            )
            requests.add(request)
            val response = respond(request)
            val responseBytes = response.body.toByteArray(StandardCharsets.UTF_8)
            val output = connection.getOutputStream()
            val headersText = buildString {
                append("HTTP/1.1 ${response.code} Test\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${responseBytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headersText.toByteArray(StandardCharsets.US_ASCII))
            output.write(responseBytes)
            output.flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var previous = -1
        while (true) {
            val current = input.read()
            if (current == -1) {
                return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.UTF_8.name())
            }
            if (current == '\n'.code && previous == '\r'.code) {
                val value = buffer.toString(StandardCharsets.UTF_8.name())
                return value.dropLast(1)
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
