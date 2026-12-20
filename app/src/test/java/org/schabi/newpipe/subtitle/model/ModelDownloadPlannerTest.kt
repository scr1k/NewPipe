/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.model

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pure JVM tests for the download resume planner, storage check, streamed SHA-256 verification,
 * GGUF gate and atomic finalize — the parts of the downloader that are too risky to get wrong on
 * a multi-gigabyte transfer. Live HTTP is exercised on-device, not here.
 */
class ModelDownloadPlannerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val mib = 1024L * 1024L

    // --- Content-Range -------------------------------------------------------------------------

    @Test
    fun `content range parses bytes start end total`() {
        val range = ModelDownloadPlanner.parseContentRange("bytes 100-199/1000")
        assertNotNull(range)
        assertEquals(100L, range!!.start)
        assertEquals(199L, range.end)
        assertEquals(1000L, range.total)
        assertEquals(100L, range.length)

        val openEnd = ModelDownloadPlanner.parseContentRange("  BYTES 0-0/*  ")
        assertNotNull(openEnd)
        assertEquals(0L, openEnd!!.start)
        assertNull(openEnd.total)
    }

    @Test
    fun `malformed content range is rejected instead of guessed`() {
        assertNull(ModelDownloadPlanner.parseContentRange(null))
        assertNull(ModelDownloadPlanner.parseContentRange(""))
        assertNull(ModelDownloadPlanner.parseContentRange("bytes */1000"))
        assertNull(ModelDownloadPlanner.parseContentRange("bytes 5-4/100"))
        assertNull(ModelDownloadPlanner.parseContentRange("bytes 0-10/5"))
        assertNull(ModelDownloadPlanner.parseContentRange("items 0-10/100"))
        assertNull(ModelDownloadPlanner.parseContentRange("bytes 0-10"))
    }

    // --- Resume decisions ----------------------------------------------------------------------

    @Test
    fun `206 appends at the part length when range and total match`() {
        val part = 100L
        val range = ModelDownloadPlanner.parseContentRange("bytes 100-999/1000")
        val decision = ModelDownloadPlanner.decideAfterResponse(206, part, 1000L, range)
        assertEquals(DownloadAction.APPEND, decision.action)
        assertEquals(100L, decision.appendOffset)
        assertEquals(1000L, decision.expectedTotal)
        assertNull(decision.failure)
    }

    @Test
    fun `206 with unknown total still appends but keeps catalog total`() {
        val range = ModelDownloadPlanner.parseContentRange("bytes 10-999/*")
        val decision = ModelDownloadPlanner.decideAfterResponse(206, 10L, 1000L, range)
        assertEquals(DownloadAction.APPEND, decision.action)
        assertEquals(1000L, decision.expectedTotal)
    }

    @Test
    fun `206 with wrong start missing header or mismatched total fails closed`() {
        val wrongStart = ModelDownloadPlanner.decideAfterResponse(
            206,
            100L,
            1000L,
            ModelDownloadPlanner.parseContentRange("bytes 0-999/1000")
        )
        assertEquals(DownloadAction.FAIL, wrongStart.action)
        assertEquals(ModelDownloadFailure.SIZE_MISMATCH, wrongStart.failure)

        val missing = ModelDownloadPlanner.decideAfterResponse(206, 100L, 1000L, null)
        assertEquals(DownloadAction.FAIL, missing.action)
        assertEquals(ModelDownloadFailure.SIZE_MISMATCH, missing.failure)

        val wrongTotal = ModelDownloadPlanner.decideAfterResponse(
            206,
            100L,
            1000L,
            ModelDownloadPlanner.parseContentRange("bytes 100-1999/2000")
        )
        assertEquals(DownloadAction.FAIL, wrongTotal.action)
        assertEquals(ModelDownloadFailure.SIZE_MISMATCH, wrongTotal.failure)
        assertEquals(2000L, wrongTotal.expectedTotal)
    }

    @Test
    fun `200 restarts from zero because the server ignored range`() {
        val decision = ModelDownloadPlanner.decideAfterResponse(200, 100L, 1000L, null)
        assertEquals(DownloadAction.RESTART, decision.action)
        assertEquals(0L, decision.appendOffset)
        assertEquals(1000L, decision.expectedTotal)
    }

    @Test
    fun `416 finalizes a complete part and restarts an incomplete or oversized one`() {
        val complete = ModelDownloadPlanner.decideAfterResponse(416, 1000L, 1000L, null)
        assertEquals(DownloadAction.FINALIZE, complete.action)

        val partial = ModelDownloadPlanner.decideAfterResponse(416, 900L, 1000L, null)
        assertEquals(DownloadAction.RESTART, partial.action)

        val oversized = ModelDownloadPlanner.decideAfterResponse(416, 1200L, 1000L, null)
        assertEquals(DownloadAction.RESTART, oversized.action)
    }

    @Test
    fun `other statuses fail with http classification and code`() {
        for (status in listOf(204, 301, 400, 403, 404, 429, 500, 503)) {
            val decision = ModelDownloadPlanner.decideAfterResponse(status, 0L, 1000L, null)
            assertEquals("status $status", DownloadAction.FAIL, decision.action)
            assertEquals("status $status", ModelDownloadFailure.HTTP, decision.failure)
            assertEquals("status $status", status, decision.httpCode)
        }
    }

    @Test
    fun `decideBeforeRequest skips network only for a complete part`() {
        assertEquals(DownloadAction.APPEND, ModelDownloadPlanner.decideBeforeRequest(100L, 1000L).action)
        assertEquals(100L, ModelDownloadPlanner.decideBeforeRequest(100L, 1000L).appendOffset)
        assertEquals(DownloadAction.FINALIZE, ModelDownloadPlanner.decideBeforeRequest(1000L, 1000L).action)
        assertEquals(DownloadAction.RESTART, ModelDownloadPlanner.decideBeforeRequest(1001L, 1000L).action)
        assertEquals(DownloadAction.RESTART, ModelDownloadPlanner.decideBeforeRequest(-1L, 1000L).action)
        assertEquals(DownloadAction.FAIL, ModelDownloadPlanner.decideBeforeRequest(0L, 0L).action)
    }

    // --- Storage budget ------------------------------------------------------------------------

    @Test
    fun `storage plan requires remaining bytes plus reserve`() {
        val insufficient = ModelDownloadPlanner.planStorage(
            usableBytes = 1000L,
            expectedSize = 1000L,
            alreadyDownloadedBytes = 0L,
            reserveBytes = 64L
        )
        assertFalse(insufficient.ok)
        assertEquals(1064L, insufficient.requiredBytes)
        assertEquals(64L, insufficient.missingBytes)

        val enough = ModelDownloadPlanner.planStorage(
            usableBytes = 1064L,
            expectedSize = 1000L,
            alreadyDownloadedBytes = 0L,
            reserveBytes = 64L
        )
        assertTrue(enough.ok)
        assertEquals(0L, enough.missingBytes)

        // Resuming only needs the remaining bytes + reserve.
        val resume = ModelDownloadPlanner.planStorage(
            usableBytes = 564L,
            expectedSize = 1000L,
            alreadyDownloadedBytes = 500L,
            reserveBytes = 64L
        )
        assertTrue(resume.ok)
        assertEquals(564L, resume.requiredBytes)
    }

    @Test
    fun `default reserve is 64 mib and unknown usable space does not block`() {
        assertEquals(64L * mib, ModelDownloadPlanner.STORAGE_RESERVE_BYTES)
        val exactly = ModelDownloadPlanner.planStorage(
            usableBytes = 100L * mib + ModelDownloadPlanner.STORAGE_RESERVE_BYTES,
            expectedSize = 100L * mib,
            alreadyDownloadedBytes = 0L
        )
        assertTrue(exactly.ok)
        assertFalse(
            ModelDownloadPlanner.planStorage(100L * mib, 100L * mib, 0L).ok
        )
        // usableSpace == 0 means the platform could not report it; do not block on that.
        assertTrue(ModelDownloadPlanner.planStorage(0L, 100L * mib, 0L).ok)
    }

    // --- Hashing + verification ----------------------------------------------------------------

    @Test
    fun `sha256 matches known vector`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ModelDownloadPlanner.sha256Hex("abc".toByteArray(Charsets.UTF_8))
        )
    }

    @Test
    fun `verify accepts a correctly sized sha matching gguf file`() {
        val file = writeGguf("good.gguf", payload = 32 * 1024)
        val expectedSha = ModelDownloadPlanner.sha256Hex(file)
        val result = ModelDownloadPlanner.verifyDownloadedFile(file, file.length(), expectedSha)
        assertTrue(result.failure?.name, result.ok)
        assertEquals(expectedSha, result.actualSha256)
        assertEquals(file.length(), result.actualSize)
    }

    @Test
    fun `verify catches size and checksum mismatches`() {
        val file = writeGguf("model.gguf", payload = 32 * 1024)
        val sha = ModelDownloadPlanner.sha256Hex(file)

        val wrongSize = ModelDownloadPlanner.verifyDownloadedFile(file, file.length() + 1L, sha)
        assertFalse(wrongSize.ok)
        assertEquals(ModelDownloadFailure.SIZE_MISMATCH, wrongSize.failure)

        val wrongSha = ModelDownloadPlanner.verifyDownloadedFile(file, file.length(), "0".repeat(64))
        assertFalse(wrongSha.ok)
        assertEquals(ModelDownloadFailure.CHECKSUM_MISMATCH, wrongSha.failure)
        assertEquals(sha, wrongSha.actualSha256)

        val missing = ModelDownloadPlanner.verifyDownloadedFile(
            File(temporaryFolder.root, "absent.gguf"),
            10L,
            sha
        )
        assertFalse(missing.ok)
        assertEquals(ModelDownloadFailure.IO, missing.failure)
    }

    @Test
    fun `verify rejects a sha-correct file that is not a gguf model`() {
        val file = temporaryFolder.newFile("not-a-model.gguf")
        val bytes = ByteArray(1024 * 1024 + 64) { 0x2A }
        FileOutputStream(file).use { it.write(bytes) }
        val sha = ModelDownloadPlanner.sha256Hex(file)
        val result = ModelDownloadPlanner.verifyDownloadedFile(file, file.length(), sha)
        assertFalse(result.ok)
        assertEquals(ModelDownloadFailure.INVALID_GGUF, result.failure)
    }

    @Test
    fun `verify rejects a gguf file that is too small`() {
        // Valid magic/version but below the 1 MiB minimum: a truncated transfer must not pass.
        val file = temporaryFolder.newFile("tiny.gguf")
        val header = ggufHeaderBytes(version = 3, tensors = 1L, metadata = 1L)
        FileOutputStream(file).use { it.write(header) }
        val sha = ModelDownloadPlanner.sha256Hex(file)
        val result = ModelDownloadPlanner.verifyDownloadedFile(file, file.length(), sha)
        assertFalse(result.ok)
        assertEquals(ModelDownloadFailure.INVALID_GGUF, result.failure)
    }

    // --- Finalize / names / classification -----------------------------------------------------

    @Test
    fun `atomic finalize moves part over an existing target`() {
        val dir = temporaryFolder.newFolder("gguf-models")
        val part = File(dir, "model.gguf.part")
        val target = File(dir, "model.gguf")
        part.writeBytes(byteArrayOf(1, 2, 3, 4))
        target.writeBytes(byteArrayOf(9, 9))

        assertTrue(ModelDownloadPlanner.atomicFinalize(part, target))
        assertFalse(part.exists())
        assertTrue(target.isFile)
        assertEquals(4L, target.length())
        assertEquals(listOf<Byte>(1, 2, 3, 4), target.readBytes().toList())
    }

    @Test
    fun `atomic finalize returns false when the part is missing`() {
        val dir = temporaryFolder.newFolder("missing")
        assertFalse(
            ModelDownloadPlanner.atomicFinalize(File(dir, "no.part"), File(dir, "no.gguf"))
        )
    }

    @Test
    fun `safe model file name strips paths and characters`() {
        assertEquals("hy-mt2-1.8b-q4_k_m.gguf", ModelDownloadPlanner.safeModelFileName("hy-mt2-1.8b-q4_k_m"))
        assertEquals("model.gguf", ModelDownloadPlanner.safeModelFileName(""))
        assertEquals("model.gguf", ModelDownloadPlanner.safeModelFileName("..."))
        // Path traversal collapses into a single safe file name in the model directory.
        assertEquals("etc_passwd.gguf", ModelDownloadPlanner.safeModelFileName("../../etc/passwd"))
        val ugly = ModelDownloadPlanner.safeModelFileName("My Model: Q4/K_M\\..?")
        assertTrue(ugly.endsWith(".gguf"))
        assertFalse(ugly.contains('/'))
        assertFalse(ugly.contains('\\'))
        assertFalse(ugly.contains(':'))
        assertFalse(ugly.contains(' '))
        assertFalse(ugly.startsWith("."))
        val long = ModelDownloadPlanner.safeModelFileName("a".repeat(300))
        assertTrue(long.length <= ModelDownloadPlanner.FILE_NAME_MAX_STEM + ".gguf".length)
    }

    @Test
    fun `transport exceptions map to typed failure categories`() {
        assertEquals(
            ModelDownloadFailure.NETWORK,
            ModelDownloadPlanner.classifyFailure(UnknownHostException("no dns"))
        )
        assertEquals(
            ModelDownloadFailure.NETWORK,
            ModelDownloadPlanner.classifyFailure(ConnectException("refused"))
        )
        assertEquals(
            ModelDownloadFailure.TIMEOUT,
            ModelDownloadPlanner.classifyFailure(SocketTimeoutException("slow"))
        )
        assertEquals(
            ModelDownloadFailure.TLS,
            ModelDownloadPlanner.classifyFailure(SSLHandshakeException("bad cert"))
        )
        assertEquals(
            ModelDownloadFailure.IO,
            ModelDownloadPlanner.classifyFailure(IOException("disk full"))
        )
        assertEquals(
            ModelDownloadFailure.UNKNOWN,
            ModelDownloadPlanner.classifyFailure(IllegalStateException("boom"))
        )
    }

    // --- fixtures ------------------------------------------------------------------------------

    private fun ggufHeaderBytes(version: Int, tensors: Long, metadata: Long): ByteArray {
        val buffer = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put('G'.code.toByte())
        buffer.put('G'.code.toByte())
        buffer.put('U'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.putInt(version)
        buffer.putLong(tensors)
        buffer.putLong(metadata)
        return buffer.array()
    }

    private fun writeGguf(name: String, payload: Int): File {
        val file = temporaryFolder.newFile(name)
        RandomAccessFile(file, "rw").use { raf ->
            raf.write(ggufHeaderBytes(version = 3, tensors = 42L, metadata = 17L))
            val total = 1024L * 1024L + payload
            raf.setLength(total)
            raf.seek(24L)
            raf.write(ByteArray(payload) { (it * 31 + 7).toByte() })
        }
        return file
    }
}
