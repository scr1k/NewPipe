/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.model

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.subtitle.ondevice.GgufModelFile
import org.schabi.newpipe.subtitle.ondevice.OnDeviceModelStore

/** Observable lifecycle of the (single) active model download. */
sealed interface ModelDownloadState {
    /** Nothing has been started in this process yet. */
    data object Idle : ModelDownloadState

    /** Transfer in progress. [bytes] is the total `.part` size (including resumed bytes). */
    data class Downloading(
        val modelId: String,
        val bytes: Long,
        val total: Long,
        val bytesPerSecond: Long,
        val resumed: Boolean
    ) : ModelDownloadState

    /** Transfer finished; SHA-256 and GGUF header are being checked on an IO thread. */
    data class Verifying(
        val modelId: String,
        val bytes: Long,
        val total: Long
    ) : ModelDownloadState

    /** Verified and atomically renamed to `<id>.gguf`; [path] can be saved as the model path. */
    data class Completed(
        val modelId: String,
        val path: String,
        val sha256: String,
        val sizeBytes: Long
    ) : ModelDownloadState

    /**
     * Download stopped. When [resumable] is true the `.part` file was kept and a later
     * [ModelDownloadManager.start] continues from [resumableBytes].
     */
    data class Failed(
        val modelId: String,
        val failure: ModelDownloadFailure,
        val httpCode: Int? = null,
        val message: String? = null,
        val resumableBytes: Long = 0L,
        val resumable: Boolean = false
    ) : ModelDownloadState

    /** User cancelled; the `.part` file is kept for a later resume. */
    data class Cancelled(
        val modelId: String,
        val bytes: Long,
        val total: Long
    ) : ModelDownloadState
}

/**
 * Downloads catalog models into `filesDir/gguf-models/` using the app's existing OkHttp stack.
 *
 * Design notes:
 * - **No new dependency, no WorkManager**: one process-wide download runs in an internal
 *   `SupervisorJob + Dispatchers.IO` scope, so rotating / recreating the settings Activity does
 *   not cancel it. A download stops when the process dies; the `.part` file survives and the
 *   next [start] resumes with `Range: bytes=<part>-` from byte 0. UI copy asks users to keep
 *   NewPipe open while downloading (a foreground service is out of scope for this task).
 * - **Resume**: `.part` in the same directory; `206` appends only when `Content-Range` starts
 *   exactly at the part length and its total matches the catalog; `200` restarts from zero;
 *   `416` finalizes a complete part or fails/restarts cleanly. All decisions live in the pure
 *   [ModelDownloadPlanner] and are unit-tested.
 * - **Verification**: after the transfer the whole `.part` is hashed (streaming SHA-256), compared
 *   with the catalog, checked with [GgufModelFile.readHeader] and only then atomically renamed.
 *   Size/SHA/GGUF mismatches delete the `.part` and report a typed failure.
 * - **Multiple sources**: catalog URLs are tried in order (fast mirror first). Network/HTTP errors
 *   keep the `.part` and continue with the next mirror; verification failures stop (all mirrors
 *   are expected to serve the same bytes).
 * - **Guards**: catalog size must be 1 MiB..16 GiB; free storage must cover remaining bytes + a
 *   64 MiB reserve; a transfer exceeding the catalog size is aborted; HTTP content lengths and
 *   Content-Range totals are cross-checked.
 * - No API keys, no analytics/telemetry; only the model file and `.part` are written.
 */
object ModelDownloadManager {
    /** Sync with `DownloaderImpl.USER_AGENT`; duplicated as a literal to keep this file simple. */
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:153.0) Gecko/20100101 Firefox/153.0"
    private const val PART_SUFFIX = ".part"
    private const val PROGRESS_INTERVAL_NANOS = 200_000_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val _state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)

    /** Latest download state; safe to collect from the main thread. */
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var activeModelId: String? = null

    @Volatile
    private var activeCall: Call? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Starts (or resumes) a catalog download.
     *
     * @return `true` when this model is the active download or was started; `false` when another
     *   model is currently downloading (the UI disables other cards in that case). Cancelling or
     *   failing a download frees the active slot so [start] can be called again.
     */
    @JvmStatic
    fun start(context: Context, model: RecommendedModel): Boolean {
        val appContext = context.applicationContext
        synchronized(lock) {
            val running = activeJob
            if (running != null && running.isActive) {
                return activeModelId == model.id
            }
            val job = scope.launch { download(appContext, model) }
            activeJob = job
            activeModelId = model.id
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (activeJob === job) {
                        activeJob = null
                        activeModelId = null
                        activeCall = null
                    }
                }
            }
            return true
        }
    }

    /**
     * Cancels the active download. The `.part` file is kept, so a later [start] resumes it.
     * Safe to call when nothing is downloading.
     */
    @JvmStatic
    fun cancel() {
        activeCall?.cancel()
        activeJob?.cancel()
    }

    /** Final `<id>.gguf` path for [model] (whether or not it exists yet). */
    @JvmStatic
    fun localFile(context: Context, model: RecommendedModel): File = File(OnDeviceModelStore.modelsDir(context), ModelDownloadPlanner.safeModelFileName(model.id))

    /**
     * Returns the absolute path of a completed catalog download, or `null`.
     *
     * Cheap check: exact catalog size + a valid GGUF header. The full SHA-256 was verified when
     * the download completed; this method never hashes a gigabyte on the UI thread. The path is a
     * direct child of the app model directory, so [OnDeviceModelStore.findModel] accepts it.
     */
    @JvmStatic
    fun installedPath(context: Context, model: RecommendedModel): String? {
        val file = localFile(context, model)
        if (!file.isFile || file.length() != model.sizeBytes) return null
        if (GgufModelFile.readHeader(file) == null) return null
        return file.absolutePath
    }

    /** Bytes already on disk in the `.part` file (0 when none) — used for "Resume (N%)". */
    @JvmStatic
    fun partialBytes(context: Context, model: RecommendedModel): Long {
        val part = partFile(context, model)
        return if (part.isFile) part.length() else 0L
    }

    /** Deletes a completed catalog download and its `.part` file. */
    @JvmStatic
    fun deleteDownloaded(context: Context, model: RecommendedModel): Boolean {
        val target = localFile(context, model)
        val part = partFile(context, model)
        val deletedTarget = target.delete()
        val deletedPart = part.delete()
        return deletedTarget || deletedPart
    }

    private fun partFile(context: Context, model: RecommendedModel): File = File(localFile(context, model).parentFile, localFile(context, model).name + PART_SUFFIX)

    private suspend fun download(context: Context, model: RecommendedModel) {
        val dir = OnDeviceModelStore.modelsDir(context)
        val target = File(dir, ModelDownloadPlanner.safeModelFileName(model.id))
        val part = File(dir, target.name + PART_SUFFIX)

        try {
            if (model.sizeBytes <= 0L || model.sizeBytes > ModelDownloadPlanner.MAX_MODEL_BYTES) {
                publishFailure(model, part, ModelDownloadFailure.SIZE_MISMATCH, null, "invalid catalog size")
                return
            }

            // Already installed (valid size + header): report success without touching the file.
            if (target.isFile && target.length() == model.sizeBytes &&
                GgufModelFile.readHeader(target) != null
            ) {
                _state.value = ModelDownloadState.Completed(
                    modelId = model.id,
                    path = target.absolutePath,
                    sha256 = model.sha256,
                    sizeBytes = target.length()
                )
                return
            }
            // A leftover target that does not match the catalog entry is stale: remove it.
            if (target.exists() && target.length() != model.sizeBytes) {
                target.delete()
            }

            var partBytes = if (part.isFile) part.length() else 0L
            if (partBytes > model.sizeBytes) {
                part.delete()
                partBytes = 0L
            }
            _state.value = ModelDownloadState.Downloading(
                modelId = model.id,
                bytes = partBytes,
                total = model.sizeBytes,
                bytesPerSecond = 0L,
                resumed = partBytes > 0L
            )

            // A previous run died while verifying/finalizing a complete part: just verify it.
            if (partBytes == model.sizeBytes) {
                verifyAndFinalize(model, part, target)
                return
            }

            val storage = ModelDownloadPlanner.planStorage(
                usableBytes = dir.usableSpace,
                expectedSize = model.sizeBytes,
                alreadyDownloadedBytes = partBytes
            )
            if (!storage.ok) {
                publishFailure(
                    model,
                    part,
                    ModelDownloadFailure.STORAGE,
                    null,
                    "need ${storage.requiredBytes} bytes, ${storage.missingBytes} more free"
                )
                return
            }

            var lastFailure: AttemptFailure? = null
            var completed = false
            for (url in model.urls) {
                currentCoroutineContext().ensureActive()
                try {
                    downloadFromUrl(model, url, part)
                    completed = true
                    break
                } catch (e: AttemptFailure) {
                    lastFailure = e
                    if (!e.keepPart) {
                        part.delete()
                    }
                    // A cancelled job may surface as an IO "Canceled" error first: re-check so the
                    // state becomes Cancelled (keeping the part) instead of a misleading Failed.
                    currentCoroutineContext().ensureActive()
                    if (!e.tryNextUrl) {
                        break
                    }
                }
            }
            if (!completed) {
                currentCoroutineContext().ensureActive()
                val failure = lastFailure
                    ?: AttemptFailure(ModelDownloadFailure.NETWORK, message = "no download URL succeeded")
                publishFailure(model, part, failure.failure, failure.httpCode, failure.message)
                return
            }
            verifyAndFinalize(model, part, target)
        } catch (e: CancellationException) {
            val partial = if (part.isFile) part.length() else 0L
            _state.value = ModelDownloadState.Cancelled(model.id, partial, model.sizeBytes)
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) {
                markCancelled(model, part)
                throw CancellationException("download cancelled")
            }
            publishFailure(
                model,
                part,
                ModelDownloadPlanner.classifyFailure(e),
                null,
                e.message ?: e.javaClass.simpleName
            )
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                markCancelled(model, part)
                throw CancellationException("download cancelled")
            }
            publishFailure(
                model,
                part,
                ModelDownloadPlanner.classifyFailure(e),
                null,
                e.message ?: e.javaClass.simpleName
            )
        }
    }

    private fun markCancelled(model: RecommendedModel, part: File) {
        val partial = if (part.isFile) part.length() else 0L
        _state.value = ModelDownloadState.Cancelled(model.id, partial, model.sizeBytes)
    }

    /**
     * One HTTP attempt against one mirror. Returns normally only when the `.part` file reached
     * exactly `model.sizeBytes`; otherwise throws [AttemptFailure] describing whether another
     * mirror should be tried and whether the `.part` can be kept for resume.
     */
    private suspend fun downloadFromUrl(model: RecommendedModel, url: String, part: File) {
        var partBytes = if (part.isFile) part.length() else 0L
        val before = ModelDownloadPlanner.decideBeforeRequest(partBytes, model.sizeBytes)
        when (before.action) {
            DownloadAction.FINALIZE -> return

            DownloadAction.RESTART -> {
                part.delete()
                partBytes = 0L
            }

            DownloadAction.FAIL -> throw AttemptFailure(
                before.failure ?: ModelDownloadFailure.SIZE_MISMATCH,
                message = "invalid download plan"
            )

            DownloadAction.APPEND -> Unit
        }

        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
        if (partBytes > 0L) {
            requestBuilder.header("Range", "bytes=$partBytes-")
        }
        val call = client.newCall(requestBuilder.build())
        activeCall = call
        try {
            call.execute().use { response ->
                val code = response.code
                val contentRange = ModelDownloadPlanner.parseContentRange(
                    response.header("Content-Range")
                )
                val decision = ModelDownloadPlanner.decideAfterResponse(
                    status = code,
                    partBytes = partBytes,
                    expectedSize = model.sizeBytes,
                    contentRange = contentRange
                )
                when (decision.action) {
                    DownloadAction.FAIL -> throw AttemptFailure(
                        failure = decision.failure ?: ModelDownloadFailure.HTTP,
                        httpCode = decision.httpCode ?: code,
                        message = "HTTP $code",
                        tryNextUrl = true,
                        keepPart = decision.failure != ModelDownloadFailure.SIZE_MISMATCH
                    )

                    DownloadAction.FINALIZE -> return

                    DownloadAction.RESTART -> {
                        // Only 416 with an incomplete part reaches here; let the next mirror try
                        // from scratch instead of reading an error body into the part file.
                        if (code == 416) {
                            throw AttemptFailure(
                                failure = ModelDownloadFailure.HTTP,
                                httpCode = code,
                                message = "HTTP 416 (part size $partBytes != ${model.sizeBytes})",
                                tryNextUrl = true,
                                keepPart = false
                            )
                        }
                        // 200: the server ignored Range; rewrite the part from byte 0.
                        partBytes = 0L
                    }

                    DownloadAction.APPEND -> partBytes = decision.appendOffset
                }

                val body = response.body
                val contentLength = body.contentLength()
                if (code == 200 && contentLength >= 0L && contentLength != model.sizeBytes) {
                    throw AttemptFailure(
                        failure = ModelDownloadFailure.SIZE_MISMATCH,
                        httpCode = code,
                        message = "Content-Length $contentLength != ${model.sizeBytes}",
                        tryNextUrl = true,
                        keepPart = false
                    )
                }
                if (code == 206) {
                    val range = contentRange
                    // Chunked 206 responses have contentLength -1; accept those, but a known
                    // Content-Length must match the range exactly.
                    if (range == null || (contentLength >= 0L && contentLength != range.length)) {
                        throw AttemptFailure(
                            failure = ModelDownloadFailure.SIZE_MISMATCH,
                            httpCode = code,
                            message = "bad 206 response for range",
                            tryNextUrl = true,
                            keepPart = false
                        )
                    }
                }

                val append = code == 206 && partBytes > 0L
                var written = partBytes
                var lastBytesPerSecond = 0L
                FileOutputStream(part, append).use { output ->
                    if (append) {
                        // The remembered part length is authoritative for the append offset.
                        output.channel.truncate(partBytes)
                    }
                    val resumeWasUsed = partBytes > 0L
                    val sessionStartBytes = partBytes
                    val sessionStartNanos = System.nanoTime()
                    var lastEmitNanos = 0L
                    val buffer = ByteArray(ModelDownloadPlanner.BUFFER_BYTES)
                    val input = body.byteStream()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        written += read
                        if (written > model.sizeBytes) {
                            output.flush()
                            throw AttemptFailure(
                                failure = ModelDownloadFailure.SIZE_MISMATCH,
                                message = "server sent more than ${model.sizeBytes} bytes",
                                tryNextUrl = true,
                                keepPart = false
                            )
                        }
                        val now = System.nanoTime()
                        if (now - lastEmitNanos >= PROGRESS_INTERVAL_NANOS ||
                            written == model.sizeBytes
                        ) {
                            val elapsedNanos = (now - sessionStartNanos).coerceAtLeast(1L)
                            lastBytesPerSecond = (
                                (written - sessionStartBytes) *
                                    1_000_000_000L / elapsedNanos
                                ).coerceAtLeast(0L)
                            _state.value = ModelDownloadState.Downloading(
                                modelId = model.id,
                                bytes = written,
                                total = model.sizeBytes,
                                bytesPerSecond = lastBytesPerSecond,
                                resumed = resumeWasUsed
                            )
                            lastEmitNanos = now
                        }
                    }
                    output.flush()
                    output.fd.sync()
                }

                if (written != model.sizeBytes) {
                    // Connection closed cleanly but early: keep the part for a Range resume.
                    _state.value = ModelDownloadState.Downloading(
                        modelId = model.id,
                        bytes = written,
                        total = model.sizeBytes,
                        bytesPerSecond = lastBytesPerSecond,
                        resumed = partBytes > 0L
                    )
                    throw AttemptFailure(
                        failure = ModelDownloadFailure.NETWORK,
                        message = "transfer ended at $written of ${model.sizeBytes} bytes",
                        tryNextUrl = true,
                        keepPart = true
                    )
                }
            }
        } catch (e: AttemptFailure) {
            throw e
        } catch (e: IOException) {
            throw AttemptFailure(
                failure = ModelDownloadPlanner.classifyFailure(e),
                message = e.message ?: e.javaClass.simpleName,
                tryNextUrl = true,
                keepPart = true
            )
        } finally {
            if (activeCall === call) {
                activeCall = null
            }
        }
    }

    private suspend fun verifyAndFinalize(
        model: RecommendedModel,
        part: File,
        target: File
    ) {
        _state.value = ModelDownloadState.Verifying(model.id, model.sizeBytes, model.sizeBytes)
        currentCoroutineContext().ensureActive()
        val verification = ModelDownloadPlanner.verifyDownloadedFile(
            file = part,
            expectedSize = model.sizeBytes,
            expectedSha256 = model.sha256
        )
        currentCoroutineContext().ensureActive()
        if (!verification.ok) {
            part.delete()
            _state.value = ModelDownloadState.Failed(
                modelId = model.id,
                failure = verification.failure ?: ModelDownloadFailure.CHECKSUM_MISMATCH,
                message = "verification failed (size ${verification.actualSize})",
                resumableBytes = 0L,
                resumable = false
            )
            return
        }
        if (!ModelDownloadPlanner.atomicFinalize(part, target)) {
            publishFailure(
                model,
                part,
                ModelDownloadFailure.IO,
                null,
                "could not finalize ${target.name}",
                resumable = true
            )
            return
        }
        _state.value = ModelDownloadState.Completed(
            modelId = model.id,
            path = target.absolutePath,
            sha256 = model.sha256,
            sizeBytes = target.length()
        )
    }

    private fun publishFailure(
        model: RecommendedModel,
        part: File,
        failure: ModelDownloadFailure,
        httpCode: Int?,
        message: String?,
        resumable: Boolean = true
    ) {
        val bytes = if (part.isFile) part.length() else 0L
        val canResume = resumable && bytes in 1 until model.sizeBytes
        _state.value = ModelDownloadState.Failed(
            modelId = model.id,
            failure = failure,
            httpCode = httpCode,
            message = message,
            resumableBytes = if (canResume) bytes else 0L,
            resumable = canResume
        )
    }

    private class AttemptFailure(
        val failure: ModelDownloadFailure,
        val httpCode: Int? = null,
        message: String? = null,
        val tryNextUrl: Boolean = true,
        val keepPart: Boolean = true
    ) : Exception(message)
}
