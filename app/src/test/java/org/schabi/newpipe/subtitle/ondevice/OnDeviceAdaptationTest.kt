/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.subtitle.SubtitleTranslationProtocol
import org.schabi.newpipe.subtitle.SubtitleTranslationRequest
import org.schabi.newpipe.subtitle.TranslationGlossaryTerm
import org.schabi.newpipe.subtitle.TranslationLanguages
import org.schabi.newpipe.subtitle.TranslationStrategy
import org.schabi.newpipe.subtitle.TranslationTarget

/**
 * JVM tests for the stage-2 on-device model adaptation: GGUF metadata/profile detection, the
 * Hy-MT2 plain-text prompt adapter, the chat-JSON batch plan, output cleaning and metrics
 * parsing. No native library or Android runtime is required.
 */
class OnDeviceAdaptationTest {
    private val hyBegin = "<\uFF5Chy_begin\u2581of\u2581sentence\uFF5C>"
    private val hyUser = "<\uFF5Chy_User\uFF5C>"
    private val hyAssistant = "<\uFF5Chy_Assistant\uFF5C>"

    private fun request(
        targets: List<TranslationTarget>,
        language: String = "zh-CN",
        contextBefore: List<String> = emptyList(),
        contextAfter: List<String> = emptyList(),
        videoTitle: String = "",
        glossary: List<TranslationGlossaryTerm> = emptyList()
    ) = SubtitleTranslationRequest(
        targetLanguage = TranslationLanguages.find(language),
        targets = targets,
        contextBefore = contextBefore,
        contextAfter = contextAfter,
        videoTitle = videoTitle,
        glossary = glossary
    )

    @Test
    fun `gguf model metadata is parsed from the native tab separated fields`() {
        val raw = "hunyuan-dense\t1.8B\t15\t1.8B\thy-mt2\t596\t0.70\t20\t0.80\t120000\t120020\t262144\thunyuan-dense\t"
        val meta = OnDeviceModelMetadata.parse(raw)

        assertEquals("hunyuan-dense", meta.architecture)
        assertEquals("1.8B", meta.generalName)
        assertEquals(15, meta.fileType)
        assertEquals("1.8B", meta.sizeLabel)
        assertEquals("hy-mt2", meta.chatTemplateKind)
        assertEquals(596, meta.chatTemplateChars)
        assertEquals(0.70f, meta.samplingTemperature!!, 0.0001f)
        assertEquals(20, meta.samplingTopK)
        assertEquals(0.80f, meta.samplingTopP!!, 0.0001f)
        assertEquals(120000, meta.bosTokenId)
        assertEquals(120020, meta.eosTokenId)
        assertEquals(262144, meta.trainingContext)
        assertEquals("hunyuan-dense", meta.tokenizerPre)
        assertNull(meta.addBos)
    }

    @Test
    fun `empty or short model metadata falls back to defaults`() {
        assertEquals(OnDeviceModelMetadata(), OnDeviceModelMetadata.parse(""))
        val partial = OnDeviceModelMetadata.parse("qwen2\tQwen2.5 0.5B\t\t\tchatml\t\t\t\t\t\t\t\t\t")
        assertEquals("qwen2", partial.architecture)
        assertEquals("chatml", partial.chatTemplateKind)
        assertNull(partial.fileType)
        assertNull(partial.samplingTemperature)
        assertEquals(0, partial.trainingContext)
        val addBosMeta = OnDeviceModelMetadata.parse(
            listOf("hunyuan-dense", "x", "", "", "hy-mt2", "1", "", "", "", "", "", "", "", "true")
                .joinToString("\t")
        )
        assertEquals(true, addBosMeta.addBos)
    }

    @Test
    fun `profile detection prefers metadata and matches the cache strategy`() {
        val hyMeta = OnDeviceModelMetadata(
            architecture = "hunyuan-dense",
            chatTemplateKind = "hy-mt2",
            generalName = "1.8B"
        )
        val hy = OnDeviceModelProfile.detect(hyMeta, "some-file.gguf")
        assertEquals(OnDeviceModelProfile.HY_MT2_PLAIN, hy)
        assertEquals("dedicated-mt-v1", hy.strategyId)
        assertEquals(TranslationStrategy.DEDICATED_MT, hy.strategy)

        val qwen2 = OnDeviceModelProfile.detect(
            OnDeviceModelMetadata(architecture = "qwen2", chatTemplateKind = "chatml"),
            "anything.gguf"
        )
        assertEquals(OnDeviceModelProfile.QWEN_CHAT, qwen2)
        assertEquals("chat-json-v1", qwen2.strategyId)
        assertEquals(TranslationStrategy.CHAT_JSON, qwen2.strategy)

        val qwen3 = OnDeviceModelProfile.detect(
            OnDeviceModelMetadata(architecture = "qwen3", chatTemplateKind = "chatml"),
            "anything.gguf"
        )
        assertEquals(OnDeviceModelProfile.QWEN_CHAT, qwen3)

        val generic = OnDeviceModelProfile.detect(
            OnDeviceModelMetadata(architecture = "llama", chatTemplateKind = "chatml"),
            "anything.gguf"
        )
        assertEquals(OnDeviceModelProfile.GENERIC, generic)
        assertEquals("chat-json-v1", generic.strategyId)
    }

    @Test
    fun `profile detection falls back to the file name before a model is loaded`() {
        assertEquals(
            OnDeviceModelProfile.HY_MT2_PLAIN,
            OnDeviceModelProfile.detect(null, "Hy-MT2-1.8B-Q4_K_M.gguf")
        )
        assertEquals(
            OnDeviceModelProfile.HY_MT2_PLAIN,
            OnDeviceModelProfile.detect(OnDeviceModelMetadata(), "HY-MT1.5-1.8B-Q4_K_M.gguf")
        )
        assertEquals(
            OnDeviceModelProfile.QWEN_CHAT,
            OnDeviceModelProfile.detect(null, "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf")
        )
        assertEquals(OnDeviceModelProfile.GENERIC, OnDeviceModelProfile.detect(null, "model.gguf"))

        assertEquals(
            OnDeviceModelProfile.HY_MT2_PLAIN,
            OnDeviceModelProfile.detectFromFileName("Hy-MT2-1.8B-Q4_K_M.gguf")
        )
        assertEquals(
            OnDeviceModelProfile.HY_MT2_PLAIN,
            OnDeviceModelProfile.detectFromFileName("hunyuan-mt-7b-q4.gguf")
        )
        assertEquals(
            OnDeviceModelProfile.QWEN_CHAT,
            OnDeviceModelProfile.detectFromFileName("Qwen2.5-0.5B-Instruct-Q4_K_M.gguf")
        )
        assertNull(OnDeviceModelProfile.detectFromFileName("model.gguf"))
        // The pre-load filename guess must agree with the metadata-based detection.
        val hyFile = "Hy-MT2-1.8B-Q4_K_M.gguf"
        assertEquals(
            OnDeviceModelProfile.HY_MT2_PLAIN,
            OnDeviceModelProfile.detect(
                OnDeviceModelMetadata(architecture = "hunyuan-dense", chatTemplateKind = "hy-mt2"),
                hyFile
            )
        )
    }

    @Test
    fun `hy mt2 prompt without context is exact`() {
        val target = TranslationTarget(0, "Hello world")
        val req = request(listOf(target))
        val adapter = OnDevicePromptAdapter(OnDeviceModelProfile.HY_MT2_PLAIN)
        val plan = adapter.planSingle(req, target)

        val expectedInstruction = "Translate the following text into Chinese. Note that you " +
            "should only output the translated result without any additional explanation:\n\n" +
            "Hello world"
        assertEquals(hyBegin + hyUser + expectedInstruction + hyAssistant, plan.rawPrompt)
        assertEquals("", plan.systemPrompt)
        assertEquals("", plan.userPrompt)
        assertEquals(listOf(target), plan.targets)
        // Official Hy-MT2 sampling defaults.
        assertEquals(0.7f, plan.temperature, 0.0001f)
        assertEquals(0.6f, plan.topP, 0.0001f)
        assertEquals(20, plan.topK)
        assertEquals(1.05f, plan.repeatPenalty, 0.0001f)
        assertTrue(plan.maxTokens in 24..512)
        assertEquals("dedicated-mt-v1", adapter.strategy().id)
    }

    @Test
    fun `hy mt2 prompt folds context title and glossary into background information`() {
        val target = TranslationTarget(3, "It's on the house.")
        val req = request(
            targets = listOf(target),
            contextBefore = listOf("Order whatever you like.", "The drinks are free tonight."),
            contextAfter = listOf("Thanks a lot!"),
            videoTitle = "Corner shop",
            glossary = listOf(TranslationGlossaryTerm("on the house", "\u514D\u8D39"))
        )
        val plan = OnDevicePromptAdapter(OnDeviceModelProfile.HY_MT2_PLAIN).planSingle(req, target)
        val prompt = plan.rawPrompt!!
        assertTrue(prompt.startsWith(hyBegin + hyUser + "[Background Information]\n"))
        assertTrue(prompt.endsWith("[Source Text]\nIt's on the house." + hyAssistant))
        assertTrue(prompt.contains("Video title: Corner shop"))
        assertTrue(prompt.contains("Previous subtitles:\n- Order whatever you like.\n- The drinks are free tonight."))
        assertTrue(prompt.contains("Following subtitles:\n- Thanks a lot!"))
        assertTrue(prompt.contains("Glossary (use these translations when the term occurs):"))
        assertTrue(prompt.contains("- on the house => \u514D\u8D39"))
        assertTrue(
            prompt.contains(
                "Please translate the following text into Chinese, taking the provided " +
                    "background information into consideration."
            )
        )
        // Context cues are not duplicated as separate target text: only the target follows
        // the [Source Text] marker.
        assertEquals(1, prompt.split("[Source Text]").size - 1)
    }

    @Test
    fun `hy mt2 contextual prompt keeps working with other target languages`() {
        assertEquals("Traditional Chinese", OnDevicePromptAdapter.targetLanguageName(TranslationLanguages.find("zh-TW")))
        assertEquals("Chinese", OnDevicePromptAdapter.targetLanguageName(TranslationLanguages.find("zh-CN")))
        assertEquals("Japanese", OnDevicePromptAdapter.targetLanguageName(TranslationLanguages.find("ja")))
        assertEquals("English", OnDevicePromptAdapter.targetLanguageName(TranslationLanguages.find("en")))

        val target = TranslationTarget(0, "Hello")
        val req = request(listOf(target), language = "en")
        val plan = OnDevicePromptAdapter(OnDeviceModelProfile.HY_MT2_PLAIN).planSingle(req, target)
        assertTrue(plan.rawPrompt!!.contains("Translate the following text into English. "))
    }

    @Test
    fun `hy mt2 output cleaning strips wrappers and special tokens`() {
        assertEquals("你好", OnDevicePromptAdapter.cleanPlainTranslation("  \n你好\n "))
        assertEquals("你好", OnDevicePromptAdapter.cleanPlainTranslation("<\uFF5Chy_place\u2581holder\u2581no\u25812\uFF5C>你好"))
        assertEquals("你好", OnDevicePromptAdapter.cleanPlainTranslation("\uFF5Chy_place\u2581holder\u2581no\u25812\uFF5C你好"))
        assertEquals("你好", OnDevicePromptAdapter.cleanPlainTranslation("```text\n你好\n```"))
        assertEquals("你好", OnDevicePromptAdapter.cleanPlainTranslation("Translation: 你好"))
        assertEquals("Hello world", OnDevicePromptAdapter.cleanPlainTranslation("Hello world"))
        assertEquals("", OnDevicePromptAdapter.cleanPlainTranslation("   \n"))
        // A normal quote inside the translation is preserved.
        assertEquals("\"Hello\", she said.", OnDevicePromptAdapter.cleanPlainTranslation("  \"Hello\", she said.  "))
    }

    @Test
    fun `chat json plan reuses the shared contextual protocol and small batches`() {
        val targets = listOf(
            TranslationTarget(4, "Hello"),
            TranslationTarget(5, "World"),
            TranslationTarget(6, "Third cue")
        )
        val req = request(targets, contextBefore = listOf("Before"), videoTitle = "Title")
        val chunks = OnDevicePromptAdapter.chunkTargets(targets)
        assertEquals(listOf(listOf(targets[0], targets[1]), listOf(targets[2])), chunks)

        val adapter = OnDevicePromptAdapter(OnDeviceModelProfile.QWEN_CHAT)
        val plan = adapter.planBatch(req, chunks[0])
        val expected = SubtitleTranslationProtocol.buildContextPrompt(req.copy(targets = chunks[0]))
        assertNull(plan.rawPrompt)
        assertEquals(expected.system, plan.systemPrompt)
        assertEquals(expected.user, plan.userPrompt)
        assertEquals(0.2f, plan.temperature, 0.0001f)
        assertEquals(40, plan.topK)
        assertEquals(0.9f, plan.topP, 0.0001f)
        assertEquals(1.0f, plan.repeatPenalty, 0.0001f)
        assertTrue(plan.maxTokens in 96..768)
        assertEquals("chat-json-v1", adapter.strategy().id)

        val retryPlan = adapter.planBatch(req, chunks[0], retry = true)
        assertTrue(retryPlan.userPrompt.startsWith(expected.user))
        assertTrue(retryPlan.userPrompt.contains("Reminder: reply with ONLY the JSON object"))
    }

    @Test
    fun `chat json max tokens is adaptive and bounded`() {
        val short = listOf(TranslationTarget(0, "Hi"))
        assertEquals(2 * 2 + 96 + 32, OnDevicePromptAdapter.chatMaxTokens(short))
        val long = listOf(TranslationTarget(0, "x".repeat(2000)))
        assertEquals(768, OnDevicePromptAdapter.chatMaxTokens(long))
        val medium = listOf(TranslationTarget(0, "x".repeat(50)))
        assertEquals(50 * 2 + 96 + 32, OnDevicePromptAdapter.chatMaxTokens(medium))
        val larger = listOf(TranslationTarget(0, "x".repeat(100)), TranslationTarget(1, "y".repeat(100)))
        assertEquals(200 * 2 + 96 + 64, OnDevicePromptAdapter.chatMaxTokens(larger))

        assertEquals(24, OnDevicePromptAdapter.hyMt2MaxTokens(""))
        assertEquals((10 * 2.2f + 16).toInt(), OnDevicePromptAdapter.hyMt2MaxTokens("0123456789"))
        assertEquals(512, OnDevicePromptAdapter.hyMt2MaxTokens("x".repeat(5000)))
    }

    @Test
    fun `hy mt2 adapter refuses the json batch path`() {
        val adapter = OnDevicePromptAdapter(OnDeviceModelProfile.HY_MT2_PLAIN)
        val target = TranslationTarget(0, "Hello")
        try {
            adapter.planBatch(request(listOf(target)), listOf(target))
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected: dedicated MT profile is per-cue plain text only
        }
    }

    @Test
    fun `generation metrics are parsed from the native stats string`() {
        val metrics = OnDeviceGenerationMetrics.parse("42\t7\t123\t456\t789\t1000\t8.87\t0")
        assertNotNull(metrics)
        assertEquals(42, metrics!!.promptTokens)
        assertEquals(7, metrics.generatedTokens)
        assertEquals(123L, metrics.prefillMs)
        assertEquals(456L, metrics.ttftMs)
        assertEquals(789L, metrics.decodeMs)
        assertEquals(1000L, metrics.totalMs)
        assertEquals(8.87, metrics.tokensPerSecond, 0.0001)
        assertEquals(false, metrics.limitReached)

        assertEquals(true, OnDeviceGenerationMetrics.parse("10\t20\t1\t2\t3\t4\t5.00\t1")!!.limitReached)
        assertNull(OnDeviceGenerationMetrics.parse(""))
        assertNull(OnDeviceGenerationMetrics.parse("1\t2\t3"))
        assertNull(OnDeviceGenerationMetrics.parse("x\t2\t3\t4\t5\t6\t7\t0"))
    }
}
