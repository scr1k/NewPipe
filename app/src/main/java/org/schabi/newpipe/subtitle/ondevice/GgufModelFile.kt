/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** The fixed-size header at the beginning of a GGUF file. */
data class GgufHeader(
    val version: Int,
    val tensorCount: Long,
    val metadataCount: Long
)

/**
 * Small, Android-free GGUF header inspector.
 *
 * It is intentionally not a full GGUF parser: llama.cpp does the real validation when the model
 * is loaded. Here we only make sure a file picked by the user really is a GGUF model (so the
 * import UI can reject `.bin`, `.safetensors`, partial downloads, etc. early) and read the
 * version/counts for diagnostics and unit tests.
 */
object GgufModelFile {
    const val EXTENSION = ".gguf"
    private const val MAGIC = "GGUF"
    private const val HEADER_SIZE = 24
    private const val MIN_MODEL_BYTES = 1024L * 1024L

    fun readHeader(file: File): GgufHeader? {
        if (!file.isFile || file.length() < HEADER_SIZE) {
            return null
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val bytes = ByteArray(HEADER_SIZE)
                raf.readFully(bytes)
                parseHeader(bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun parseHeader(bytes: ByteArray): GgufHeader? {
        if (bytes.size < HEADER_SIZE) {
            return null
        }
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i].code.toByte()) {
                return null
            }
        }
        val buffer = ByteBuffer.wrap(bytes, 4, 20).order(ByteOrder.LITTLE_ENDIAN)
        val version = buffer.int
        if (version !in 1..3) {
            return null
        }
        if (version == 1) {
            // GGUF v1 stores 32-bit counts (header layout differs); still a valid GGUF file.
            return GgufHeader(version = version, tensorCount = 0, metadataCount = 0)
        }
        val tensorCount = buffer.long
        val metadataCount = buffer.long
        if (tensorCount < 0 || metadataCount < 0) {
            return null
        }
        return GgufHeader(version = version, tensorCount = tensorCount, metadataCount = metadataCount)
    }

    /** True when [file] exists, is large enough to be a model, and starts with a GGUF header. */
    fun isValidModel(file: File): Boolean = file.isFile && file.length() >= MIN_MODEL_BYTES && readHeader(file) != null

    /** Returns a short human description such as `GGUF v3`, or null when the header is invalid. */
    fun describe(file: File): String? {
        val header = readHeader(file) ?: return null
        return "GGUF v${header.version}"
    }

    /** Lower-cased extension check used by the import picker / model list. */
    fun looksLikeGgufName(name: String): Boolean = name.lowercase(Locale.ROOT).endsWith(EXTENSION)
}
