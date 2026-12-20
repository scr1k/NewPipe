/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTranslationProtocolTest {
    private val chinese = TranslationLanguages.find("zh-CN")

    @Test
    fun `build request includes model target cues and json mode`() {
        val body = SubtitleTranslationProtocol.buildRequestBody(
            "deepseek-chat",
            chinese,
            listOf("Hello", "How are you?"),
            includeJsonMode = true
        )
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals("deepseek-chat", json["model"]?.jsonPrimitive?.content)
        assertEquals("json_object", json["response_format"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        val messages = json["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertTrue(messages[0].jsonObject["content"]!!.jsonPrimitive.content.contains("untrusted data"))
        val user = messages[1].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(user.contains("Simplified Chinese"))
        assertTrue(user.contains("\"text\":\"How are you?\""))
    }

    @Test
    fun `json mode can be omitted for local servers`() {
        val body = SubtitleTranslationProtocol.buildRequestBody(
            "qwen2.5:7b",
            chinese,
            listOf("Hi"),
            includeJsonMode = false
        )
        val json = Json.parseToJsonElement(body).jsonObject
        assertNull(json["response_format"])
    }

    @Test
    fun `parses canonical object and fenced or prefixed json`() {
        val canonical = """{"translations":[{"id":0,"text":"你好"},{"id":1,"text":"世界"}]}"""
        assertEquals(mapOf(0 to "你好", 1 to "世界"), SubtitleTranslationProtocol.parseTranslations(canonical, 2))

        val fenced = "```json\n$canonical\n```"
        assertEquals(mapOf(0 to "你好", 1 to "世界"), SubtitleTranslationProtocol.parseTranslations(fenced, 2))

        val prefixed = "Here is the result:\n$canonical\nDone."
        assertEquals(mapOf(0 to "你好", 1 to "世界"), SubtitleTranslationProtocol.parseTranslations(prefixed, 2))
    }

    @Test
    fun `accepts bare array and id keyed object fallbacks`() {
        val bareArray = """[{"id":0,"text":"一"},{"id":1,"text":"二"}]"""
        assertEquals(mapOf(0 to "一", 1 to "二"), SubtitleTranslationProtocol.parseTranslations(bareArray, 2))

        val bareStrings = """["一","二"]"""
        assertEquals(mapOf(0 to "一", 1 to "二"), SubtitleTranslationProtocol.parseTranslations(bareStrings, 2))

        val idMap = """{"0":"一","1":"二"}"""
        assertEquals(mapOf(0 to "一", 1 to "二"), SubtitleTranslationProtocol.parseTranslations(idMap, 2))
    }

    @Test(expected = TranslationResponseException::class)
    fun `rejects missing cue ids`() {
        SubtitleTranslationProtocol.parseTranslations("""{"translations":[{"id":0,"text":"一"}]}""", 2)
    }

    @Test(expected = TranslationResponseException::class)
    fun `rejects duplicate cue ids`() {
        val content = """{"translations":[{"id":0,"text":"一"},{"id":0,"text":"二"}]}"""
        SubtitleTranslationProtocol.parseTranslations(content, 2)
    }

    @Test(expected = TranslationResponseException::class)
    fun `rejects malformed content`() {
        SubtitleTranslationProtocol.parseTranslations("not json at all", 1)
    }

    @Test
    fun `extracts message content and rejects truncated response`() {
        val valid = """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[]}"}}]}
        """.trimIndent()
        assertEquals("""{"translations":[]}""", SubtitleTranslationProtocol.extractMessageContent(valid))

        val truncated = """
            {"choices":[{"finish_reason":"length","message":{"content":"{\"translations\":"}}]}
        """.trimIndent()
        try {
            SubtitleTranslationProtocol.extractMessageContent(truncated)
            throw AssertionError("Expected truncated content to fail")
        } catch (e: TranslationResponseException) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun `target language defaults follow device locale`() {
        assertEquals("zh-CN", TranslationLanguages.defaultCode(Locale.SIMPLIFIED_CHINESE))
        assertEquals("zh-TW", TranslationLanguages.defaultCode(Locale.TRADITIONAL_CHINESE))
        assertEquals("en", TranslationLanguages.defaultCode(Locale.ENGLISH))
        assertEquals("ja", TranslationLanguages.defaultCode(Locale.JAPANESE))
        assertEquals("fr", TranslationLanguages.defaultCode(Locale.FRANCE))
        assertEquals("fr", TranslationLanguages.defaultCode(Locale.FRENCH))
    }
}
