/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.SubtitleTranslationProtocol
import org.schabi.newpipe.subtitle.SubtitleTranslationService
import org.schabi.newpipe.subtitle.TranslationFailure
import org.schabi.newpipe.subtitle.TranslationLanguages
import org.schabi.newpipe.subtitle.TranslationProvider

/**
 * JVM unit tests for the Android-free parts of the on-device path: GGUF header validation, the
 * on-device provider config, the shared chat prompt and the graceful "native library missing"
 * failure mapping. Real inference is exercised on-device only (see docs/ONDEVICE_LLM.md).
 */
class OnDeviceSupportTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `gguf v3 header is parsed`() {
        val bytes = ggufHeader(version = 3, tensorCount = 42L, metadataCount = 17L)
        val header = GgufModelFile.parseHeader(bytes)
        assertNotNull(header)
        assertEquals(3, header!!.version)
        assertEquals(42L, header.tensorCount)
        assertEquals(17L, header.metadataCount)
    }

    @Test
    fun `gguf header rejects wrong magic, truncation and unsupported versions`() {
        assertNull(GgufModelFile.parseHeader(ByteArray(8)))
        assertNull(GgufModelFile.parseHeader(ByteArray(64)))

        val wrongMagic = ggufHeader(version = 3, tensorCount = 1L, metadataCount = 1L)
        wrongMagic[0] = 'P'.code.toByte()
        assertNull(GgufModelFile.parseHeader(wrongMagic))

        assertNull(
            GgufModelFile.parseHeader(ggufHeader(version = 99, tensorCount = 1L, metadataCount = 1L))
        )
        // GGUF v1 is recognised but carries 32-bit counts.
        val v1 = GgufModelFile.parseHeader(
            ggufHeader(version = 1, tensorCount = 0L, metadataCount = 0L)
        )
        assertNotNull(v1)
        assertEquals(1, v1!!.version)
    }

    @Test
    fun `gguf file validation requires magic and a plausible model size`() {
        val valid = temporaryFolder.newFile("valid.gguf")
        writeGgufFile(valid, size = 1024L * 1024L + 256L)
        assertTrue(GgufModelFile.isValidModel(valid))
        assertEquals("GGUF v3", GgufModelFile.describe(valid))

        val tiny = temporaryFolder.newFile("tiny.gguf")
        writeGgufFile(tiny, size = 4096L)
        assertNotNull(GgufModelFile.readHeader(tiny))
        assertFalse(GgufModelFile.isValidModel(tiny))

        val notGguf = temporaryFolder.newFile("model.bin")
        notGguf.writeBytes(ByteArray(1024 * 1024) { 7 })
        assertNull(GgufModelFile.readHeader(notGguf))
        assertFalse(GgufModelFile.isValidModel(notGguf))
    }

    @Test
    fun `on device provider is recognised and requires an imported model`() {
        assertEquals(TranslationProvider.ON_DEVICE, TranslationProvider.fromId("ondevice"))

        val blank = SubtitleTranslationConfig(provider = TranslationProvider.ON_DEVICE)
        assertEquals(TranslationFailure.MODEL_MISSING, blank.validationFailure())
        assertFalse(blank.isUsable())

        val withModel = blank.copy(
            onDeviceModelPath = "/data/user/0/app/files/gguf-models/Qwen2.5-0.5B-Q4_K_M.gguf"
        )
        assertNull(withModel.validationFailure())
        assertTrue(withModel.isUsable())
        assertEquals("Qwen2.5-0.5B-Q4_K_M.gguf", withModel.activeModel())
        // DeepSeek/LOCAL validation is untouched by the on-device branch.
        assertEquals(
            TranslationFailure.INVALID_API_KEY,
            withModel.copy(provider = TranslationProvider.DEEPSEEK).validationFailure()
        )
    }

    @Test
    fun `on device request is routed through the on-device client, not the network client`() = runBlocking {
        SubtitleTranslationService.clearCache()
        val service = SubtitleTranslationService()
        val config = SubtitleTranslationConfig(
            provider = TranslationProvider.ON_DEVICE,
            onDeviceModelPath = "/nonexistent/model.gguf"
        )
        val outcome = service.translate(config, listOf("Hello"))
        assertFalse(outcome.success)
        // On the JVM the native library is absent, so the on-device client reports the
        // device as unsupported instead of trying a network request.
        assertEquals(TranslationFailure.DEVICE_UNSUPPORTED, outcome.failure)
        assertTrue(outcome.translations.isEmpty())
    }

    @Test
    fun `on device client maps a missing runtime to device unsupported`() = runBlocking {
        val client = OnDeviceTranslationClient()
        val config = SubtitleTranslationConfig(
            provider = TranslationProvider.ON_DEVICE,
            onDeviceModelPath = "/nonexistent/model.gguf"
        )
        try {
            client.translate(config, listOf("Hello"))
            throw AssertionError("expected OnDeviceTranslationException")
        } catch (error: OnDeviceTranslationException) {
            assertEquals(TranslationFailure.DEVICE_UNSUPPORTED, error.failure)
        }
    }

    @Test
    fun `shared chat prompt is identical for http and on-device providers`() {
        val language = TranslationLanguages.find("zh-CN")
        val texts = listOf("Hello", "Line \"quoted\"")
        val prompt = SubtitleTranslationProtocol.buildChatPrompt(language, texts)

        assertTrue(prompt.system.contains("JSON"))
        assertTrue(prompt.user.contains("Subtitle cues (JSON):"))
        assertTrue(prompt.user.contains("Hello"))
        assertTrue(prompt.user.contains("Line"))
        assertTrue(prompt.user.contains("Return only the JSON object"))

        val request = Json.parseToJsonElement(
            SubtitleTranslationProtocol.buildRequestBody("test-model", language, texts)
        ).jsonObject
        val messages = request["messages"]!!.jsonArray
        assertEquals(prompt.system, messages[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(prompt.user, messages[1].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `sanitises imported gguf file names`() {
        assertEquals("model.gguf", OnDeviceModelStore.sanitizeFileName(null))
        assertEquals("model.gguf", OnDeviceModelStore.sanitizeFileName("   "))
        assertEquals("noext.gguf", OnDeviceModelStore.sanitizeFileName("noext"))
        assertEquals(
            "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf",
            OnDeviceModelStore.sanitizeFileName("Qwen2.5-0.5B-Instruct-Q4_K_M.gguf")
        )
        assertEquals(
            "model.gguf",
            OnDeviceModelStore.sanitizeFileName("C:\\Users\\me\\Downloads\\model.gguf")
        )
        assertEquals(
            "weird name_.GGUF".removeSuffix(".GGUF") + ".gguf",
            OnDeviceModelStore.sanitizeFileName("weird name?.GGUF")
        )
    }

    @Test
    fun `format bytes is human readable`() {
        assertEquals("512 B", OnDeviceModelStore.formatBytes(512))
        assertEquals("1.0 MB", OnDeviceModelStore.formatBytes(1024L * 1024L))
        assertEquals("1.50 GB", OnDeviceModelStore.formatBytes(3L * 512L * 1024L * 1024L))
    }

    private fun ggufHeader(version: Int, tensorCount: Long, metadataCount: Long): ByteArray {
        val buffer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("GGUF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(version)
        buffer.putLong(tensorCount)
        buffer.putLong(metadataCount)
        return buffer.array()
    }

    private fun writeGgufFile(file: File, size: Long) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.write(ggufHeader(version = 3, tensorCount = 1L, metadataCount = 1L))
            raf.setLength(size)
        }
    }
}
