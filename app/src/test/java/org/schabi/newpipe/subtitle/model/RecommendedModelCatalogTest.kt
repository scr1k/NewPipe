/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks down the verified catalog data (sizes, SHA-256, licences, sources, memory guidance)
 * and the invariant that every entry is safe to download and store.
 *
 * If an upstream model changes, update the catalog and this test together only after verifying
 * the new file size + SHA-256 from the official release.
 */
class RecommendedModelCatalogTest {

    @Test
    fun `catalog is internally valid`() {
        val problems = RecommendedModels.validationErrors()
        assertTrue("catalog validation failed: $problems", problems.isEmpty())
        assertEquals(3, RecommendedModels.ALL.size)
    }

    @Test
    fun `hy mt2 entry matches verified audit data`() {
        val model = RecommendedModels.HY_MT2
        assertEquals(RecommendedModels.HY_MT2_ID, model.id)
        assertEquals("Hy-MT2 1.8B", model.displayName)
        assertEquals("Hy-MT2-1.8B", model.version)
        assertEquals("Q4_K_M", model.quantization)
        assertEquals(1_133_080_448L, model.sizeBytes)
        assertEquals(
            "dc5f44fcf1fa496ee7ad725982c0c8c553a4de00259b53af84c4b89fb0c06699",
            model.sha256
        )
        assertEquals("Apache-2.0", model.licenseId)
        assertEquals(ModelTag.DEDICATED_TRANSLATION, model.tag)
        assertEquals(33, model.languageCount)
        assertEquals("hy-mt2-1.8b-q4_k_m.gguf", model.fileName)

        // ModelScope primary, Hugging Face official + hf-mirror fallback (audit B §1.3).
        assertEquals(3, model.urls.size)
        assertTrue(model.primaryUrl.startsWith("https://modelscope.cn/models/Tencent-Hunyuan/"))
        assertTrue(model.primaryUrl.endsWith("Hy-MT2-1.8B-Q4_K_M.gguf"))
        assertTrue(
            model.urls.any {
                it == "https://huggingface.co/tencent/Hy-MT2-1.8B-GGUF/" +
                    "resolve/main/Hy-MT2-1.8B-Q4_K_M.gguf"
            }
        )
        assertTrue(model.urls.any { it.startsWith("https://hf-mirror.com/tencent/Hy-MT2-1.8B-GGUF/") })
        assertEquals("https://huggingface.co/tencent/Hy-MT2-1.8B-GGUF", model.sourceUrl)
    }

    @Test
    fun `qwen 05b entry matches local verified file`() {
        val model = RecommendedModels.QWEN_05B
        assertEquals(RecommendedModels.QWEN_05B_ID, model.id)
        assertEquals("Qwen2.5-0.5B-Instruct", model.version)
        assertEquals("Q4_K_M", model.quantization)
        assertEquals(491_400_032L, model.sizeBytes)
        // Recomputed from the local Qwen2.5-0.5B-Instruct-Q4_K_M.gguf and equal to audit B.
        assertEquals(
            "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
            model.sha256
        )
        assertEquals("Apache-2.0", model.licenseId)
        assertEquals(ModelTag.GENERAL_PURPOSE, model.tag)
        assertNull(model.languageCount)
        assertEquals(
            "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/" +
                "qwen2.5-0.5b-instruct-q4_k_m.gguf",
            model.urls.single()
        )
        assertEquals(
            "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF",
            model.sourceUrl
        )
    }

    @Test
    fun `qwen 15b entry matches verified audit data`() {
        val model = RecommendedModels.QWEN_15B
        assertEquals("qwen2.5-1.5b-instruct-q4_k_m", model.id)
        assertEquals("Qwen2.5-1.5B-Instruct", model.version)
        assertEquals(1_117_320_736L, model.sizeBytes)
        assertEquals(
            "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
            model.sha256
        )
        assertEquals(ModelTag.GENERAL_PURPOSE, model.tag)
        assertEquals(
            "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/" +
                "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            model.urls.single()
        )
    }

    @Test
    fun `memory guidance uses engine formula and plausible phone tiers`() {
        for (model in RecommendedModels.ALL) {
            val expected = model.sizeBytes + maxOf(256L * 1024 * 1024, model.sizeBytes / 3)
            assertEquals(model.id, expected, model.minAvailableMemoryBytes)
            assertTrue(model.id, model.minAvailableMemoryBytes > model.sizeBytes)
            assertTrue(model.id, model.recommendedDeviceRamGb in listOf(4, 8))
            assertEquals(2048, model.recommendedContextSize)
        }
        assertEquals(8, RecommendedModels.HY_MT2.recommendedDeviceRamGb)
        assertEquals(4, RecommendedModels.QWEN_05B.recommendedDeviceRamGb)
        assertEquals(8, RecommendedModels.QWEN_15B.recommendedDeviceRamGb)
    }

    @Test
    fun `ids file names and lookups are stable and unique`() {
        val ids = RecommendedModels.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (model in RecommendedModels.ALL) {
            assertEquals(model.id, ModelDownloadPlanner.safeModelFileName(model.id).removeSuffix(".gguf"))
            assertEquals(model.fileName, ModelDownloadPlanner.safeModelFileName(model.id))
            assertTrue(model.id.matches(Regex("[a-z0-9][a-z0-9._-]+")))
            assertEquals(model, RecommendedModels.findById(model.id))
            assertEquals(model, RecommendedModels.findByFileName(model.fileName))
            assertTrue(model.urls.all { it.startsWith("https://") })
        }
        assertNull(RecommendedModels.findById("does-not-exist"))
        assertNull(RecommendedModels.findByFileName("../evil.gguf"))
        assertNotNull(RecommendedModels.findById(RecommendedModels.HY_MT2_ID))
    }

    @Test
    fun `validation rejects fabricated or unsafe entries`() {
        val good = RecommendedModels.QWEN_05B
        assertTrue(RecommendedModel.validate(good.copy(sha256 = "abc")).isNotEmpty())
        assertTrue(RecommendedModel.validate(good.copy(sizeBytes = 0L)).isNotEmpty())
        assertTrue(RecommendedModel.validate(good.copy(urls = emptyList())).isNotEmpty())
        assertTrue(RecommendedModel.validate(good.copy(urls = listOf("http://example.com/x.gguf"))).isNotEmpty())
        assertTrue(RecommendedModel.validate(good.copy(id = "../evil")).isNotEmpty())
        assertTrue(
            RecommendedModel.validate(good.copy(minAvailableMemoryBytes = good.sizeBytes)).isNotEmpty()
        )
        assertTrue(
            RecommendedModels.validationErrors(listOf(good, good)).any { "duplicate" in it }
        )
    }
}
