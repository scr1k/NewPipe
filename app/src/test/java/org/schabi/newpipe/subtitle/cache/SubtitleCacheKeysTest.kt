/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.cache

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleCacheKeysTest {
    private val hex = Regex("[0-9a-f]{64}")

    @Test
    fun `video key matches the track descriptor vector and ignores the url when an id exists`() {
        val key = SubtitleCacheKeys.videoKey(
            7,
            "abc123",
            "https://www.youtube.com/watch?v=abc123&si=token"
        )
        assertEquals(
            "b941fdc62353f08f4bdaa9e4422aea5740dea7d61b56140167e81a8dcd0837e1",
            key
        )
        assertEquals(key, SubtitleCacheKeys.videoKey(7, "abc123", "https://example.test/other?x=1"))
        assertEquals(key, SubtitleCacheKeys.videoKey(7, "abc123", null))
        assertTrue(key.matches(hex))
    }

    @Test
    fun `video key falls back to the url without query and fragment when the id is blank`() {
        val fromUrl = SubtitleCacheKeys.videoKey(
            1,
            "   ",
            "https://example.test/video/42?token=secret#part"
        )
        assertEquals(
            SubtitleCacheKeys.videoKey(1, "", "https://example.test/video/42"),
            fromUrl
        )
        assertNotEquals(fromUrl, SubtitleCacheKeys.videoKey(1, "", "https://example.test/video/43"))
        assertNotEquals(fromUrl, SubtitleCacheKeys.videoKey(2, "", "https://example.test/video/42"))
        assertTrue(fromUrl.matches(hex))
    }

    @Test
    fun `track key matches the track descriptor vector`() {
        val videoKey = "b941fdc62353f08f4bdaa9e4422aea5740dea7d61b56140167e81a8dcd0837e1"
        val key = SubtitleCacheKeys.trackKey(videoKey, "en-US", false, "vtt", "text/vtt", 2)
        assertEquals("007d7803780be2074da21721eaddb9754abd23d979eaf74043a058eeae5f441c", key)
        assertTrue(key.matches(hex))
    }

    @Test
    fun `track key distinguishes every track component and normalises case`() {
        val base = SubtitleCacheKeys.trackKey("v", "en-US", false, "vtt", "text/vtt", 2)
        assertNotEquals(base, SubtitleCacheKeys.trackKey("v2", "en-US", false, "vtt", "text/vtt", 2))
        assertNotEquals(base, SubtitleCacheKeys.trackKey("v", "en-GB", false, "vtt", "text/vtt", 2))
        assertNotEquals(base, SubtitleCacheKeys.trackKey("v", "en-US", true, "vtt", "text/vtt", 2))
        assertNotEquals(base, SubtitleCacheKeys.trackKey("v", "en-US", false, "srt", "text/vtt", 2))
        assertNotEquals(
            base,
            SubtitleCacheKeys.trackKey("v", "en-US", false, "vtt", "application/ttml+xml", 2)
        )
        assertNotEquals(base, SubtitleCacheKeys.trackKey("v", "en-US", false, "vtt", "text/vtt", 3))
        assertEquals(base, SubtitleCacheKeys.trackKey("v", " en_us ", false, " VTT ", "TEXT/VTT", 2))
    }

    @Test
    fun `scope key is deterministic and sensitive to every identity field`() {
        fun scope(
            serviceId: Int = 7,
            videoId: String = "abc123",
            trackKey: String = "track-a",
            trackLanguage: String = "en",
            targetLanguage: String = "zh-CN",
            provider: String = "deepseek",
            modelId: String = "deepseek-chat",
            modelVersion: String = "v1",
            modelFingerprint: String = "fp-a",
            promptVersion: String = SubtitleCacheKeys.PROMPT_VERSION,
            strategyVersion: String = SubtitleCacheKeys.STRATEGY_CHAT_JSON,
            contextVersion: String = SubtitleCacheKeys.CONTEXT_VERSION
        ): String = SubtitleCacheKeys.scopeKey(
            serviceId = serviceId,
            videoId = videoId,
            trackKey = trackKey,
            trackLanguage = trackLanguage,
            targetLanguage = targetLanguage,
            provider = provider,
            modelId = modelId,
            modelVersion = modelVersion,
            modelFingerprint = modelFingerprint,
            promptVersion = promptVersion,
            strategyVersion = strategyVersion,
            contextVersion = contextVersion
        )

        val base = scope()
        assertEquals(base, scope())
        assertTrue(base.matches(hex))
        assertNotEquals(base, scope(serviceId = 8))
        assertNotEquals(base, scope(videoId = "other"))
        assertNotEquals(base, scope(trackKey = "track-b"))
        assertNotEquals(base, scope(trackLanguage = "fr"))
        assertNotEquals(base, scope(targetLanguage = "ja"))
        assertNotEquals(base, scope(provider = "ondevice"))
        assertNotEquals(base, scope(modelId = "other-model"))
        assertNotEquals(base, scope(modelVersion = "v2"))
        assertNotEquals(base, scope(modelFingerprint = "fp-b"))
        assertNotEquals(base, scope(promptVersion = "ctx-v2"))
        assertNotEquals(base, scope(strategyVersion = "chat-json-v2"))
        assertNotEquals(base, scope(contextVersion = "ctx-v2"))
        assertEquals(base, scope(trackLanguage = " EN ", provider = "DeepSeek"))
    }

    @Test
    fun `cache key is deterministic and sensitive to every entry component`() {
        fun key(
            scopeKey: String = "scope",
            cueIndex: Int = 3,
            startMs: Long = 1000L,
            endMs: Long = 2000L,
            originalHash: String = "oh",
            contextHash: String = "ch",
            cueGroupHash: String = ""
        ): String = SubtitleCacheKeys.cacheKey(
            scopeKey = scopeKey,
            cueIndex = cueIndex,
            startMs = startMs,
            endMs = endMs,
            originalHash = originalHash,
            contextHash = contextHash,
            cueGroupHash = cueGroupHash
        )

        val base = key()
        assertEquals(base, key())
        assertTrue(base.matches(hex))
        assertNotEquals(base, key(scopeKey = "scope2"))
        assertNotEquals(base, key(cueIndex = 4))
        assertNotEquals(base, key(startMs = 1001L))
        assertNotEquals(base, key(endMs = 2001L))
        assertNotEquals(base, key(originalHash = "oh2"))
        assertNotEquals(base, key(contextHash = "ch2"))
        assertNotEquals(base, key(cueGroupHash = "grp"))
    }

    @Test
    fun `original hash is a plain sha256 of the normalised text`() {
        val raw = "  Hello\t\tworld  \r\n\r\nSecond line  "
        val normalized = "Hello world\n\nSecond line"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        val expected = digest.joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
        assertEquals(expected, SubtitleCacheKeys.originalHash(raw))
        assertEquals(
            SubtitleCacheKeys.originalHash("Hello world\n\nSecond line"),
            SubtitleCacheKeys.originalHash(raw)
        )
        assertNotEquals(
            SubtitleCacheKeys.originalHash("Hello world"),
            SubtitleCacheKeys.originalHash(raw)
        )
        assertEquals(64, SubtitleCacheKeys.originalHash(raw).length)
    }

    @Test
    fun `normalize cue text matches the existing translation rules`() {
        assertEquals(
            "Hello world\n\nSecond line",
            SubtitleCacheKeys.normalizeCueText("  Hello\t\tworld  \r\n\r\nSecond line  ")
        )
        assertEquals("", SubtitleCacheKeys.normalizeCueText("   \n\t "))
        assertEquals("a\nb", SubtitleCacheKeys.normalizeCueText("a\rb"))
        assertEquals("a b c", SubtitleCacheKeys.normalizeCueText(" a   b\tc "))
        assertEquals("line one\nline two", SubtitleCacheKeys.normalizeCueText(" line one \n line two "))
    }

    @Test
    fun `context hash is sensitive to neighbour text title glossary and version`() {
        val base = SubtitleCacheKeys.contextHash(
            previousTexts = listOf("one", "two"),
            nextTexts = listOf("three")
        )
        assertTrue(base.matches(hex))
        assertEquals(
            base,
            SubtitleCacheKeys.contextHash(
                previousTexts = listOf(" one ", "two"),
                nextTexts = listOf("three")
            )
        )
        assertNotEquals(
            base,
            SubtitleCacheKeys.contextHash(
                previousTexts = listOf("one", "changed"),
                nextTexts = listOf("three")
            )
        )
        assertNotEquals(
            base,
            SubtitleCacheKeys.contextHash(
                previousTexts = listOf("two", "one"),
                nextTexts = listOf("three")
            )
        )
        assertNotEquals(
            base,
            SubtitleCacheKeys.contextHash(
                previousTexts = listOf("one", "two"),
                nextTexts = listOf("three", "four")
            )
        )
        assertNotEquals(
            base,
            SubtitleCacheKeys.contextHash(
                previousTexts = listOf("one", "two"),
                nextTexts = listOf("three"),
                title = "My video"
            )
        )
        assertNotEquals(
            base,
            SubtitleCacheKeys.contextHash(
                previousTexts = listOf("one", "two"),
                nextTexts = listOf("three"),
                glossaryVersion = "g2"
            )
        )
        assertNotEquals(
            base,
            SubtitleCacheKeys.contextHash(
                contextVersion = "ctx-v2",
                previousTexts = listOf("one", "two"),
                nextTexts = listOf("three")
            )
        )
        assertEquals(
            base,
            SubtitleCacheKeys.contextHash(
                previousTexts = listOf("one", "two"),
                nextTexts = listOf("three"),
                title = "   "
            )
        )
    }

    @Test
    fun `generic context hash is deterministic and field sensitive`() {
        val value = SubtitleCacheKeys.contextHashOf("ctx-v1", "title", "prev", "next")
        assertEquals(value, SubtitleCacheKeys.contextHashOf("ctx-v1", "title", "prev", "next"))
        assertNotEquals(value, SubtitleCacheKeys.contextHashOf("ctx-v1", "title", "prev", "next2"))
        assertNotEquals(value, SubtitleCacheKeys.contextHashOf("ctx-v2", "title", "prev", "next"))
        assertNotEquals(value, SubtitleCacheKeys.contextHashOf("ctx-v1", "title", "prev"))
        assertTrue(value.matches(hex))
    }

    @Test
    fun `timeline key depends on both descriptor keys`() {
        val base = SubtitleCacheKeys.timelineKey("video-a", "track-a")
        assertEquals(base, SubtitleCacheKeys.timelineKey("video-a", "track-a"))
        assertNotEquals(base, SubtitleCacheKeys.timelineKey("video-b", "track-a"))
        assertNotEquals(base, SubtitleCacheKeys.timelineKey("video-a", "track-b"))
        assertTrue(base.matches(hex))
    }

    @Test
    fun `sha256 helpers hash utf8 and join parts with a null byte`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            SubtitleCacheKeys.sha256Hex("")
        )
        assertEquals(SubtitleCacheKeys.sha256Hex("abc"), SubtitleCacheKeys.sha256Hex("a" + "bc"))
        assertEquals(SubtitleCacheKeys.sha256Parts("a", "b"), SubtitleCacheKeys.sha256Hex("a\u0000b"))
        assertEquals(SubtitleCacheKeys.sha256Parts("a", null), SubtitleCacheKeys.sha256Parts("a", ""))
        assertNotEquals(SubtitleCacheKeys.sha256Parts("ab", "c"), SubtitleCacheKeys.sha256Parts("a", "bc"))
        assertEquals(64, SubtitleCacheKeys.sha256Hex("你好").length)
        assertNotEquals(SubtitleCacheKeys.sha256Hex("你"), SubtitleCacheKeys.sha256Hex("好"))
    }

    @Test
    fun `text bytes counts utf8 bytes of original plus translation`() {
        assertEquals(6, SubtitleCacheKeys.textBytesFor("abc", "def"))
        assertEquals(7, SubtitleCacheKeys.textBytesFor("你好", "a"))
        assertEquals(0, SubtitleCacheKeys.textBytesFor("", ""))
    }

    @Test
    fun `cue group hash is order independent and sensitive to membership`() {
        val base = SubtitleCacheKeys.cueGroupHash("scope", listOf(4, 2, 3))
        assertEquals(base, SubtitleCacheKeys.cueGroupHash("scope", listOf(2, 3, 4)))
        assertNotEquals(base, SubtitleCacheKeys.cueGroupHash("scope", listOf(2, 3, 5)))
        assertNotEquals(base, SubtitleCacheKeys.cueGroupHash("scope2", listOf(2, 3, 4)))
        assertTrue(base.matches(hex))
    }
}
