/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.prefetch

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.TranslationProvider
import org.schabi.newpipe.subtitle.ondevice.OnDeviceModelStore

/**
 * Stable model identity used in cache keys.
 *
 * For on-device models [modelFingerprint] is the SHA-256 of the whole GGUF file (cached per
 * path/size/last-modified in memory), so replacing a model file at the same path cannot reuse
 * stale translations. For HTTP providers the identity includes the endpoint and model name.
 */
data class PrefetchModelIdentity(
    val modelId: String,
    val modelVersion: String,
    val modelFingerprint: String
)

/**
 * Resolves the model identity and a cheap hard-key stamp for the prefetch controller.
 */
class PrefetchModelIdentityResolver(private val appContext: Context) {
    private val fingerprints = ConcurrentHashMap<String, String>()

    /**
     * Cheap synchronous stamp used by the poller to detect model file changes. It does not hash
     * the file; the worker computes the real SHA-256 once per file identity.
     */
    fun quickStamp(config: SubtitleTranslationConfig): String {
        return when (config.provider) {
            TranslationProvider.ON_DEVICE -> {
                val file = OnDeviceModelStore.findModel(appContext, config.onDeviceModelPath)
                if (file == null) {
                    "missing:${config.onDeviceModelPath}"
                } else {
                    "file:${file.absolutePath}:${file.length()}:${file.lastModified()}"
                }
            }

            TranslationProvider.DEEPSEEK ->
                "deepseek:${config.deepSeekBaseUrl.trim()}:${config.deepSeekModel.trim()}"

            TranslationProvider.LOCAL ->
                "local:${config.localBaseUrl.trim()}:${config.localModel.trim()}"
        }
    }

    /** Computes (and caches) the stable identity; call from an IO dispatcher. */
    fun resolve(config: SubtitleTranslationConfig): PrefetchModelIdentity {
        return when (config.provider) {
            TranslationProvider.ON_DEVICE -> {
                val file = OnDeviceModelStore.findModel(appContext, config.onDeviceModelPath)
                if (file == null) {
                    PrefetchModelIdentity(
                        modelId = config.activeModel(),
                        modelVersion = "",
                        modelFingerprint = "missing"
                    )
                } else {
                    PrefetchModelIdentity(
                        modelId = file.name,
                        modelVersion = "${file.length()}-${file.lastModified()}",
                        modelFingerprint = sha256OfFile(file)
                    )
                }
            }

            TranslationProvider.DEEPSEEK -> PrefetchModelIdentity(
                modelId = config.deepSeekModel.trim().ifBlank { "deepseek-chat" },
                modelVersion = "openai-chat",
                modelFingerprint = sha256Hex(
                    "deepseek\u0000${config.deepSeekBaseUrl.trim()}\u0000" +
                        config.deepSeekModel.trim()
                )
            )

            TranslationProvider.LOCAL -> PrefetchModelIdentity(
                modelId = config.localModel.trim(),
                modelVersion = "openai-chat",
                modelFingerprint = sha256Hex(
                    "local\u0000${config.localBaseUrl.trim()}\u0000" +
                        config.localModel.trim()
                )
            )
        }
    }

    private fun sha256OfFile(file: File): String {
        val cacheKey = "${file.absolutePath}\u0000${file.length()}\u0000${file.lastModified()}"
        fingerprints[cacheKey]?.let { return it }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(512 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) {
                    break
                }
                digest.update(buffer, 0, read)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        fingerprints[cacheKey] = hash
        return hash
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
