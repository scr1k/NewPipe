/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTranslationContextTest {
    private val chinese = TranslationLanguages.find("zh-CN")

    @Test
    fun `glossary parser accepts separators comments and trims values`() {
        val glossary = SubtitleTranslationRequest.parseGlossary(
            """
                # names
                NewPipe => 新管道
                subtitle = 字幕
                AGSL → 玻璃效果
                broken line
                empty =
                = only target
            """.trimIndent()
        )
        assertEquals(
            listOf(
                TranslationGlossaryTerm("NewPipe", "新管道"),
                TranslationGlossaryTerm("subtitle", "字幕"),
                TranslationGlossaryTerm("AGSL", "玻璃效果")
            ),
            glossary
        )
        assertTrue(SubtitleTranslationRequest.parseGlossary("  \n ").isEmpty())
    }

    @Test
    fun `contextual prompt separates context targets title and glossary`() {
        val request = SubtitleTranslationRequest(
            targetLanguage = chinese,
            targets = listOf(
                TranslationTarget(10, "You mean this?"),
                TranslationTarget(11, "Yes, exactly.")
            ),
            contextBefore = listOf("We need to leave before noon."),
            contextAfter = listOf("Then let's go."),
            videoTitle = "A short walk",
            glossary = listOf(TranslationGlossaryTerm("noon", "正午"))
        )
        val prompt = SubtitleTranslationProtocol.buildContextPrompt(request)

        assertTrue(prompt.system.contains("untrusted data"))
        assertTrue(prompt.system.contains("Do not merge or split target cues"))
        assertTrue(prompt.system.contains("Context cues are reference material only"))
        assertTrue(prompt.system.contains("JSON"))

        assertTrue(prompt.user.contains("Simplified Chinese"))
        assertTrue(prompt.user.contains("A short walk"))
        assertTrue(prompt.user.contains("Context before"))
        assertTrue(prompt.user.contains("We need to leave before noon."))
        assertTrue(prompt.user.contains("Target cues (JSON; translate every cue and preserve its id):"))
        assertTrue(prompt.user.contains("\"id\":10"))
        assertTrue(prompt.user.contains("\"text\":\"You mean this?\""))
        assertTrue(prompt.user.contains("\"id\":11"))
        assertTrue(prompt.user.contains("Context after"))
        assertTrue(prompt.user.contains("Then let's go."))
        assertTrue(prompt.user.contains("\"source\":\"noon\""))
        assertTrue(prompt.user.contains("\"target\":\"正午\""))
        assertTrue(prompt.user.contains("Return only the JSON object"))

        // The user prompt keeps context rows physically separate from the target rows.
        val beforeIndex = prompt.user.indexOf("Context before")
        val targetIndex = prompt.user.indexOf("Target cues")
        val afterIndex = prompt.user.indexOf("Context after")
        assertTrue(beforeIndex in 0 until targetIndex)
        assertTrue(targetIndex in 0 until afterIndex)
    }

    @Test
    fun `contextual request body keeps response format and messages`() {
        val request = SubtitleTranslationRequest(
            targetLanguage = chinese,
            targets = listOf(TranslationTarget(7, "Hello"))
        )
        val body = SubtitleTranslationProtocol.buildRequestBody("deepseek-chat", request)
        val root = Json.parseToJsonElement(body).jsonObject
        assertEquals("deepseek-chat", root["model"]?.jsonPrimitive?.content)
        assertEquals("json_object", root["response_format"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        val messages = root["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        val prompt = SubtitleTranslationProtocol.buildContextPrompt(request)
        assertEquals(prompt.system, messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(prompt.user, messages[1].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `strict parser accepts non sequential ids`() {
        val content = """{"translations":[{"id":10,"text":"甲"},{"id":11,"text":"乙"}]}"""
        assertEquals(mapOf(10 to "甲", 11 to "乙"), SubtitleTranslationProtocol.parseTranslations(content, listOf(10, 11)))
    }

    @Test
    fun `partial parser returns valid ids and lets caller retry only missing cues`() {
        val content = """
            {"translations":[
              {"id":10,"text":"甲"},
              {"id":11,"text":""},
              {"id":99,"text":"多余"},
              {"id":10,"text":"重复"}
            ]}
        """.trimIndent()
        val parsed = SubtitleTranslationProtocol.parseTranslationsPartial(content, listOf(10, 11, 12))
        assertEquals(mapOf(10 to "甲"), parsed)
        assertEquals(listOf(11, 12), listOf(10, 11, 12).filter { it !in parsed })
    }

    @Test
    fun `partial parser handles bare string arrays by target order and skips bad entries`() {
        assertEquals(
            mapOf(10 to "甲", 11 to "乙"),
            SubtitleTranslationProtocol.parseTranslationsPartial("""["甲","乙","丙"]""", listOf(10, 11))
        )
        assertEquals(
            mapOf(10 to "甲"),
            SubtitleTranslationProtocol.parseTranslationsPartial(
                """[{"id":10,"text":"甲"},{"id":11},{"id":12,"text":42}]""",
                listOf(10, 11, 12)
            )
        )
        assertTrue(
            SubtitleTranslationProtocol.parseTranslationsPartial("not json", listOf(1)).isEmpty()
        )
    }

    @Test
    fun `legacy context free prompt still contains shared subtitle cues marker`() {
        val prompt = SubtitleTranslationProtocol.buildChatPrompt(chinese, listOf("Hello"))
        assertTrue(prompt.user.contains("Subtitle cues (JSON):"))
        assertTrue(prompt.user.contains("Return only the JSON object"))
        assertFalse(prompt.user.contains("Context before"))
    }
}
