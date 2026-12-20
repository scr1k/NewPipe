/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTranslationConfigTest {
    @Test
    fun `deepseek requires https key and model`() {
        val valid = SubtitleTranslationConfig(deepSeekApiKey = "sk-test")
        assertNull(valid.validationFailure())
        assertTrue(valid.isUsable())

        assertEquals(TranslationFailure.INVALID_API_KEY, valid.copy(deepSeekApiKey = " ").validationFailure())
        assertEquals(
            TranslationFailure.INVALID_URL,
            valid.copy(deepSeekBaseUrl = "http://api.deepseek.com").validationFailure()
        )
        assertEquals(TranslationFailure.INVALID_MODEL, valid.copy(deepSeekModel = "").validationFailure())
    }

    @Test
    fun `local provider allows cleartext only on private hosts`() {
        val local = SubtitleTranslationConfig(
            provider = TranslationProvider.LOCAL,
            localBaseUrl = "http://127.0.0.1:11434/v1"
        )
        assertNull(local.validationFailure())

        assertNull(local.copy(localBaseUrl = "http://10.0.2.2:11434/v1").validationFailure())
        assertNull(local.copy(localBaseUrl = "http://192.168.1.20:11434/v1").validationFailure())
        assertNull(local.copy(localBaseUrl = "https://my-models.example.com/v1").validationFailure())

        assertEquals(
            TranslationFailure.INVALID_URL,
            local.copy(localBaseUrl = "http://example.com/v1").validationFailure()
        )
        assertEquals(
            TranslationFailure.INVALID_URL,
            local.copy(localBaseUrl = "ftp://127.0.0.1/v1").validationFailure()
        )
        assertEquals(TranslationFailure.INVALID_MODEL, local.copy(localModel = " ").validationFailure())
    }

    @Test
    fun `disabled config is not usable even if valid`() {
        val config = SubtitleTranslationConfig(enabled = false, deepSeekApiKey = "sk-test")
        assertNull(config.validationFailure())
        assertFalse(config.isUsable())
    }

    @Test
    fun `endpoint normalisation accepts base url and full url`() {
        assertEquals(
            "https://api.deepseek.com/chat/completions",
            chatCompletionsEndpoint("https://api.deepseek.com/")
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            chatCompletionsEndpoint("https://api.deepseek.com/v1")
        )
        assertEquals(
            "http://127.0.0.1:11434/v1/chat/completions",
            chatCompletionsEndpoint("http://127.0.0.1:11434/v1/")
        )
        assertEquals(
            "https://example.test/custom/chat/completions",
            chatCompletionsEndpoint("https://example.test/custom/chat/completions")
        )
    }

    @Test
    fun `cue normalisation preserves lines and collapses spaces`() {
        assertEquals(
            "Hello world\nSecond line",
            SubtitleTranslationService.normalizeCueText("  Hello   world \r\n Second\tline  ")
        )
        assertEquals("", SubtitleTranslationService.normalizeCueText(" \n\t "))
    }
}
