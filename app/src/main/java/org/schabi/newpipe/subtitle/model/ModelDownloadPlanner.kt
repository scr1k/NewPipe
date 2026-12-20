/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.model

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.SSLException
import org.schabi.newpipe.subtitle.ondevice.GgufModelFile

/** Stable, user-presentable classification of every way a model download can fail. */
enum class ModelDownloadFailure {
    /** Not enough free storage for the remaining bytes + safety reserve. */
    STORAGE,

    /** DNS / connect / reset / connection-closed style network failure (resumable). */
    NETWORK,

    /** Read/connect timed out (resumable). */
    TIMEOUT,

    /** TLS handshake or certificate failure. */
    TLS,

    /** Non-2xx HTTP response (the status code is carried separately in the state). */
    HTTP,

    /** Server sent a size/range that disagrees with the catalog (e.g. changed upstream file). */
    SIZE_MISMATCH,

    /** SHA-256 of the completed file differs from the catalog value. */
    CHECKSUM_MISMATCH,

    /** Completed file is not a valid GGUF model (bad magic/version or too small). */
    INVALID_GGUF,

    /** Local filesystem failure (part file, final rename, permission). */
    IO,

    /** User cancelled; the `.part` file is kept so the download can resume. */
    CANCELLED,

    UNKNOWN
}

/** Action recommended by the pure resume planner for a given HTTP response. */
enum class DownloadAction {
    /** Append the response body at [ResumeDecision.appendOffset]. */
    APPEND,

    /** Truncate the `.part` file and download from byte 0 again. */
    RESTART,

    /** The `.part` file is already complete; verify it without downloading. */
    FINALIZE,

    /** Give up on this URL / fail the download. */
    FAIL
}

/** Parsed `Content-Range: bytes start-end/total` (total may be `*`). */
data class ContentRange(
    val start: Long,
    val end: Long,
    val total: Long?
) {
    val length: Long get() = end - start + 1L
}

/**
 * Decision of [ModelDownloadPlanner.decideAfterResponse].
 *
 * [appendOffset] is where the response body must be written (`0` when restarting). [httpCode] is
 * carried for error reporting. [failure] is non-null only for [DownloadAction.FAIL].
 */
data class ResumeDecision(
    val action: DownloadAction,
    val appendOffset: Long = 0L,
    val expectedTotal: Long? = null,
    val failure: ModelDownloadFailure? = null,
    val httpCode: Int? = null
)

/** Result of the pre-flight free-space check. */
data class StoragePlan(
    val ok: Boolean,
    /** Total free bytes needed (remaining bytes + reserve). */
    val requiredBytes: Long,
    /** How many more bytes are needed when [ok] is false; `0` when ok. */
    val missingBytes: Long
)

/** Outcome of verifying a completed `.part` file before it becomes a model. */
data class ModelVerification(
    val ok: Boolean,
    val failure: ModelDownloadFailure? = null,
    val actualSha256: String? = null,
    val actualSize: Long = 0L
)

/**
 * Pure, Android-free download planning and verification helpers.
 *
 * Everything here is deterministic JVM code (only `java.*` + the pure [GgufModelFile] header
 * inspector), so the tricky resume/verification logic is covered by fast unit tests in
 * `ModelDownloadPlannerTest` without a device or network.
 */
object ModelDownloadPlanner {
    const val STORAGE_RESERVE_BYTES: Long = 64L * 1024L * 1024L
    const val MAX_MODEL_BYTES: Long = 16L * 1024L * 1024L * 1024L
    const val MIN_MODEL_BYTES: Long = 1024L * 1024L
    const val BUFFER_BYTES: Int = 256 * 1024
    const val FILE_NAME_MAX_STEM: Int = 80

    private const val HASH_BUFFER_BYTES = 256 * 1024

    private val CONTENT_RANGE = Regex(
        """^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Parses `Content-Range`. Returns `null` for missing/malformed headers so callers can fail
     * closed instead of appending bytes at a wrong offset.
     */
    @JvmStatic
    fun parseContentRange(header: String?): ContentRange? {
        val match = CONTENT_RANGE.matchEntire(header ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalText = match.groupValues[3]
        val total = if (totalText == "*") null else totalText.toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        if (total != null && total < end + 1L) return null
        return ContentRange(start, end, total)
    }

    /** True when [partBytes] already equals the catalog size and only verification remains. */
    @JvmStatic
    fun isComplete(partBytes: Long, expectedSize: Long): Boolean = expectedSize > 0L && partBytes == expectedSize

    /**
     * Chooses what to do after an HTTP response to a (possibly) ranged GET.
     *
     * - `206`: append only when the server's range starts exactly at the `.part` length. A
     *   missing/mismatched `Content-Range` or a total that disagrees with the catalog is a
     *   [ModelDownloadFailure.SIZE_MISMATCH]; the manager then tries the next mirror. We never
     *   append a body whose start offset is unknown.
     * - `200`: the server ignored `Range` (or this was a fresh request). Rewrite the part file
     *   from byte 0 rather than appending.
     * - `416`: the part is already at (or beyond) the end of the remote file. Finalize when its
     *   size equals the catalog size; otherwise restart from zero.
     * - anything else: fail with the HTTP status.
     */
    @JvmStatic
    fun decideAfterResponse(
        status: Int,
        partBytes: Long,
        expectedSize: Long,
        contentRange: ContentRange?
    ): ResumeDecision {
        if (expectedSize <= 0L) {
            return ResumeDecision(
                DownloadAction.FAIL,
                failure = ModelDownloadFailure.SIZE_MISMATCH,
                httpCode = status
            )
        }
        if (partBytes < 0L) {
            return ResumeDecision(DownloadAction.RESTART, httpCode = status)
        }
        return when (status) {
            206 -> {
                // A 206 without a usable Content-Range, or starting at a different offset than
                // the requested one, cannot be appended safely: fail rather than corrupt the part.
                if (contentRange == null || contentRange.start != partBytes) {
                    ResumeDecision(
                        DownloadAction.FAIL,
                        expectedTotal = contentRange?.total,
                        failure = ModelDownloadFailure.SIZE_MISMATCH,
                        httpCode = status
                    )
                } else if (contentRange.total != null && contentRange.total != expectedSize) {
                    ResumeDecision(
                        DownloadAction.FAIL,
                        expectedTotal = contentRange.total,
                        failure = ModelDownloadFailure.SIZE_MISMATCH,
                        httpCode = status
                    )
                } else {
                    ResumeDecision(
                        DownloadAction.APPEND,
                        appendOffset = partBytes,
                        expectedTotal = contentRange.total ?: expectedSize,
                        httpCode = status
                    )
                }
            }

            200 -> ResumeDecision(
                DownloadAction.RESTART,
                appendOffset = 0L,
                expectedTotal = expectedSize,
                httpCode = status
            )

            416 -> if (isComplete(partBytes, expectedSize)) {
                ResumeDecision(
                    DownloadAction.FINALIZE,
                    appendOffset = expectedSize,
                    expectedTotal = expectedSize,
                    httpCode = status
                )
            } else {
                ResumeDecision(DownloadAction.RESTART, httpCode = status)
            }

            else -> ResumeDecision(
                DownloadAction.FAIL,
                failure = ModelDownloadFailure.HTTP,
                httpCode = status
            )
        }
    }

    /**
     * State of the `.part` file before sending the next request.
     * A part bigger than the expected size is corrupt and must be restarted; an exact match
     * skips the network entirely and goes to [DownloadAction.FINALIZE].
     */
    @JvmStatic
    fun decideBeforeRequest(partBytes: Long, expectedSize: Long): ResumeDecision = when {
        expectedSize <= 0L -> ResumeDecision(
            DownloadAction.FAIL,
            failure = ModelDownloadFailure.SIZE_MISMATCH
        )

        partBytes == expectedSize -> ResumeDecision(
            DownloadAction.FINALIZE,
            appendOffset = expectedSize,
            expectedTotal = expectedSize
        )

        partBytes > expectedSize || partBytes < 0L -> ResumeDecision(
            DownloadAction.RESTART,
            appendOffset = 0L,
            expectedTotal = expectedSize
        )

        else -> ResumeDecision(
            DownloadAction.APPEND,
            appendOffset = partBytes,
            expectedTotal = expectedSize
        )
    }

    /**
     * Pre-flight free-space check. Requires the *remaining* bytes plus a 64 MiB reserve (so a
     * nearly-full disk does not fail halfway through finalisation). An unknown/zero usable space
     * is treated as "pass" so a platform quirk cannot block downloads; actual IO errors still
     * surface as [ModelDownloadFailure.IO].
     */
    @JvmStatic
    @JvmOverloads
    fun planStorage(
        usableBytes: Long,
        expectedSize: Long,
        alreadyDownloadedBytes: Long,
        reserveBytes: Long = STORAGE_RESERVE_BYTES
    ): StoragePlan {
        val downloaded = alreadyDownloadedBytes.coerceIn(0L, expectedSize.coerceAtLeast(0L))
        val remaining = (expectedSize - downloaded).coerceAtLeast(0L)
        val required = remaining + reserveBytes.coerceAtLeast(0L)
        if (usableBytes <= 0L) {
            return StoragePlan(ok = true, requiredBytes = required, missingBytes = 0L)
        }
        val ok = usableBytes >= required
        return StoragePlan(
            ok = ok,
            requiredBytes = required,
            missingBytes = if (ok) 0L else required - usableBytes
        )
    }

    /** Streaming SHA-256 of a whole file (used both for verification and by tests). */
    @JvmStatic
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(HASH_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    /** SHA-256 of an in-memory byte array (test helper / small inputs). */
    @JvmStatic
    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    /**
     * Verifies a completed `.part` file: exact byte size -> SHA-256 -> GGUF header.
     * The file is never modified; the caller decides whether to delete it on failure.
     */
    @JvmStatic
    fun verifyDownloadedFile(
        file: File,
        expectedSize: Long,
        expectedSha256: String
    ): ModelVerification {
        if (!file.isFile) {
            return ModelVerification(ok = false, failure = ModelDownloadFailure.IO)
        }
        val actualSize = file.length()
        if (actualSize != expectedSize) {
            return ModelVerification(
                ok = false,
                failure = ModelDownloadFailure.SIZE_MISMATCH,
                actualSize = actualSize
            )
        }
        val actualSha = try {
            sha256Hex(file)
        } catch (_: IOException) {
            return ModelVerification(
                ok = false,
                failure = ModelDownloadFailure.IO,
                actualSize = actualSize
            )
        }
        if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
            return ModelVerification(
                ok = false,
                failure = ModelDownloadFailure.CHECKSUM_MISMATCH,
                actualSha256 = actualSha,
                actualSize = actualSize
            )
        }
        if (actualSize < MIN_MODEL_BYTES || GgufModelFile.readHeader(file) == null) {
            return ModelVerification(
                ok = false,
                failure = ModelDownloadFailure.INVALID_GGUF,
                actualSha256 = actualSha,
                actualSize = actualSize
            )
        }
        return ModelVerification(
            ok = true,
            actualSha256 = actualSha,
            actualSize = actualSize
        )
    }

    /**
     * Atomically moves a verified `.part` file to its final `<id>.gguf` path. Both files live in
     * the same directory, so a rename is atomic on Android's filesystem. Falls back to a
     * replace-move / rename if the filesystem rejects `ATOMIC_MOVE` (e.g. some FUSE setups).
     */
    @JvmStatic
    fun atomicFinalize(part: File, target: File): Boolean {
        if (!part.isFile) return false
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        return try {
            try {
                Files.move(
                    part.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    part.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            target.isFile && !part.exists()
        } catch (_: Exception) {
            if (target.exists() && !target.delete()) {
                return false
            }
            part.renameTo(target) && target.isFile
        }
    }

    /**
     * Turns a catalog id into a safe, bounded `*.gguf` file name. Catalog ids are already slugs,
     * but this guard also protects against future/edited ids containing path separators or
     * characters Android dislikes.
     */
    @JvmStatic
    fun safeModelFileName(id: String): String {
        val raw = id.trim().lowercase(Locale.ROOT)
        val builder = StringBuilder(raw.length)
        for (ch in raw) {
            builder.append(
                if (ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') ch else '_'
            )
        }
        var stem = builder.toString().trim('.', '_', '-')
        if (stem.length > FILE_NAME_MAX_STEM) {
            stem = stem.substring(0, FILE_NAME_MAX_STEM).trim('.', '_', '-')
        }
        if (stem.isEmpty()) stem = "model"
        return "$stem.gguf"
    }

    /**
     * Maps transport exceptions to a stable failure category. Order matters:
     * `SocketTimeoutException` extends `InterruptedIOException`; connect/DNS errors are network.
     */
    @JvmStatic
    fun classifyFailure(error: Throwable): ModelDownloadFailure = when (error) {
        is SocketTimeoutException -> ModelDownloadFailure.TIMEOUT

        is UnknownHostException, is ConnectException, is NoRouteToHostException ->
            ModelDownloadFailure.NETWORK

        is SSLException -> ModelDownloadFailure.TLS

        is IOException -> {
            val text = (error.message ?: "").lowercase(Locale.ROOT)
            when {
                "timeout" in text || "timed out" in text -> ModelDownloadFailure.TIMEOUT
                "canceled" in text || "cancelled" in text -> ModelDownloadFailure.NETWORK
                else -> ModelDownloadFailure.IO
            }
        }

        else -> ModelDownloadFailure.UNKNOWN
    }

    private fun ByteArray.toHex(): String {
        val out = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }
}
