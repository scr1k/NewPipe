/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.ondevice

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A GGUF file imported into app-private storage. */
data class ImportedModelFile(
    val file: File,
    val sizeBytes: Long
) {
    val path: String get() = file.absolutePath

    /** User-facing name (file name without the `.gguf` suffix). */
    val displayName: String get() = file.name.removeSuffix(GgufModelFile.EXTENSION)

    val prettySize: String get() = OnDeviceModelStore.formatBytes(sizeBytes)
}

/** Raised when a model file cannot be imported or is not a usable GGUF model. */
class OnDeviceModelException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Owns the on-device GGUF models: importing a user-picked file through SAF into app-private
 * storage (`filesDir/gguf-models/NAME.gguf`), listing, deleting and resolving them.
 *
 * Models are never bundled in the APK and never leave the device. The app only ever opens files
 * from its own model directory when a path comes from the settings.
 */
object OnDeviceModelStore {
    private const val MODELS_DIR_NAME = "gguf-models"
    private const val PART_SUFFIX = ".part"
    private const val BUFFER_BYTES = 256 * 1024
    private const val MAX_MODEL_BYTES = 16L * 1024L * 1024L * 1024L
    private const val MAX_FILE_NAME_LENGTH = 96

    fun modelsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, MODELS_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    /** All imported models, newest first. */
    fun listModels(context: Context): List<ImportedModelFile> {
        val dir = modelsDir(context)
        return dir.listFiles()
            .orEmpty()
            .filter { it.isFile && GgufModelFile.looksLikeGgufName(it.name) }
            .sortedByDescending { it.lastModified() }
            .map { ImportedModelFile(it, it.length()) }
    }

    /**
     * Resolves a stored model path. Only files directly inside the app's model directory are
     * accepted (so a corrupted preference can never point the loader at an arbitrary file).
     */
    fun findModel(context: Context, path: String): File? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val dir = try {
            modelsDir(context).canonicalFile
        } catch (_: IOException) {
            return null
        }
        val file = try {
            File(trimmed).canonicalFile
        } catch (_: IOException) {
            return null
        }
        if (file.parentFile != dir) {
            return null
        }
        return file.takeIf { it.isFile }
    }

    /**
     * Copies the document behind [uri] into the model directory and validates the GGUF header.
     *
     * The copy goes to a `.part` file first; a file only becomes a model after its header has
     * been verified. [onProgress] is invoked on an IO thread with (bytesCopied, totalBytes?).
     */
    @Suppress("LongParameterList")
    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> }
    ): ImportedModelFile = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val displayName = queryDisplayName(appContext, uri)
        val fileName = sanitizeFileName(displayName)
        val dir = modelsDir(appContext)
        val target = uniqueTarget(dir, fileName)
        val part = File(dir, target.name + PART_SUFFIX)

        try {
            val total = querySize(appContext, uri)
            if (total != null) {
                if (total <= 0L) {
                    throw OnDeviceModelException("the selected file is empty")
                }
                if (total > MAX_MODEL_BYTES) {
                    throw OnDeviceModelException("the selected model is larger than 16 GB")
                }
                val usable = dir.usableSpace
                if (usable in 1 until total + 64L * 1024L * 1024L) {
                    throw OnDeviceModelException(
                        "not enough free storage to import this model " +
                            "(needs ${formatBytes(total)}, ${formatBytes(usable)} free)"
                    )
                }
            }

            val input = appContext.contentResolver.openInputStream(uri)
                ?: throw OnDeviceModelException("cannot open the selected file")
            input.use { stream ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var copied = 0L
                    var lastReport = 0L
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) {
                            break
                        }
                        if (read == 0) {
                            continue
                        }
                        output.write(buffer, 0, read)
                        copied += read
                        if (copied > MAX_MODEL_BYTES) {
                            throw OnDeviceModelException("the selected model is larger than 16 GB")
                        }
                        if (copied - lastReport >= 1024L * 1024L || copied == total) {
                            lastReport = copied
                            onProgress(copied, total)
                        }
                    }
                    output.flush()
                    output.fd.sync()
                }
            }

            if (part.length() < 1024L * 1024L || GgufModelFile.readHeader(part) == null) {
                throw OnDeviceModelException(
                    "the selected file is not a GGUF model (missing GGUF header)"
                )
            }
            if (!part.renameTo(target)) {
                throw OnDeviceModelException("could not store the imported model")
            }
            onProgress(target.length(), target.length())
            ImportedModelFile(target, target.length())
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: OnDeviceModelException) {
            part.delete()
            throw e
        } catch (e: Exception) {
            part.delete()
            throw OnDeviceModelException(
                "model import failed: ${e.message ?: e.javaClass.simpleName}",
                e
            )
        }
    }

    /** Deletes an imported model file. Returns true when a file was removed. */
    fun deleteModel(context: Context, path: String): Boolean {
        val file = findModel(context, path) ?: return false
        val deleted = file.delete()
        File(file.parentFile, file.name + PART_SUFFIX).delete()
        return deleted
    }

    /** Deletes all imported models (used by tests / a future "clear models" action). */
    fun deleteAllModels(context: Context): Int {
        var count = 0
        for (model in listModels(context)) {
            if (model.file.delete()) {
                count++
            }
            File(model.file.parentFile, model.file.name + PART_SUFFIX).delete()
        }
        return count
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) {
            return "?"
        }
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.ROOT, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.ROOT, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.ROOT, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    /** Makes a safe `*.gguf` file name out of a SAF display name. Android-free for tests. */
    fun sanitizeFileName(rawName: String?): String {
        var base = (rawName ?: "").substringAfterLast('/').substringAfterLast('\\').trim()
        base = base.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim('.', ' ')
        if (base.isEmpty()) {
            base = "model"
        }
        if (base.lowercase(Locale.ROOT).endsWith(GgufModelFile.EXTENSION)) {
            base = base.substring(0, base.length - GgufModelFile.EXTENSION.length)
        }
        if (base.length > MAX_FILE_NAME_LENGTH) {
            base = base.substring(0, MAX_FILE_NAME_LENGTH)
        }
        base = base.trim('.', ' ')
        if (base.isEmpty()) {
            base = "model"
        }
        return base + GgufModelFile.EXTENSION
    }

    private fun uniqueTarget(dir: File, fileName: String): File {
        val first = File(dir, fileName)
        if (!first.exists()) {
            return first
        }
        val stem = fileName.removeSuffix(GgufModelFile.EXTENSION)
        for (index in 1..999) {
            val candidate = File(dir, "$stem-$index${GgufModelFile.EXTENSION}")
            if (!candidate.exists()) {
                return candidate
            }
        }
        return File(dir, "$stem-${System.currentTimeMillis()}${GgufModelFile.EXTENSION}")
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        cursor.getString(index)
                    } else {
                        null
                    }
                } else {
                    null
                }
            } ?: uri.lastPathSegment
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    private fun querySize(context: Context, uri: Uri): Long? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) {
                        cursor.getLong(index)
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
