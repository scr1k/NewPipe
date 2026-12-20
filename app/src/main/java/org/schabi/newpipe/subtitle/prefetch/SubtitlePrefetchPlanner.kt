/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.prefetch

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import org.schabi.newpipe.subtitle.timeline.SubtitleCue

/** The context strings surrounding one cue or one batch. */
data class CueContextWindow(
    val before: List<String>,
    val after: List<String>
)

/**
 * Pure planning logic for the pre-translation scheduler: buffer sizing, cue selection,
 * priority ordering and contiguous-buffer measurement. All functions are deterministic and
 * unit-testable without Android or a live player.
 */
object SubtitlePrefetchPlanner {
    const val CONTEXT_CUES_BEFORE = 2
    const val CONTEXT_CUES_AFTER = 2
    const val MIN_BUFFER_MS = 30_000L
    const val MAX_BUFFER_MS = 120_000L
    const val AUTO_INITIAL_BUFFER_MS = 60_000L

    private const val AUTO_LEAD_WALL_SECONDS = 30.0
    private const val MIN_RATE_MEDIA_PER_WALL = 0.25
    private const val DEFAULT_RATE_MEDIA_PER_WALL = 0.25

    /**
     * Computes the target media-buffer length in milliseconds.
     *
     * Fixed modes use the selected media seconds, scaled (up to 2x) by playback speed so that the
     * buffer covers a similar wall-clock lead at faster playback. AUTO starts at 60s and adapts
     * from observed throughput (`mediaMs / wallMs`): slow inference expands the buffer toward
     * 120s, while fast inference relaxes it to 30s. Values are clamped to [MIN_BUFFER_MS,
     * MAX_BUFFER_MS]; this is a heuristic that still needs real-device calibration.
     */
    fun targetBufferMs(
        mode: PrefetchBufferMode,
        speed: Float,
        measuredMediaPerWall: Double? = null
    ): Long {
        val safeSpeed = speed.coerceIn(0.25f, 3f)
        mode.mediaSeconds?.let { seconds ->
            val scaled = seconds * 1000.0 * max(1f, safeSpeed)
            return scaled.toLong().coerceIn(MIN_BUFFER_MS, MAX_BUFFER_MS)
        }
        if (measuredMediaPerWall == null) {
            // No throughput sample yet: start from a safe middle ground, scaled for playback
            // speed so faster playback still gets enough media buffered.
            val initial = AUTO_INITIAL_BUFFER_MS * max(1f, safeSpeed)
            return initial.toLong().coerceIn(MIN_BUFFER_MS, MAX_BUFFER_MS)
        }
        val rate = (measuredMediaPerWall ?: DEFAULT_RATE_MEDIA_PER_WALL)
            .coerceIn(0.05, 5.0)
        val desiredSeconds = AUTO_LEAD_WALL_SECONDS * safeSpeed / min(1.0, max(rate, MIN_RATE_MEDIA_PER_WALL))
        val mediaMs = ceil(desiredSeconds * 1000.0).toLong()
        return mediaMs.coerceIn(MIN_BUFFER_MS, MAX_BUFFER_MS)
    }

    /** Returns the index of the cue covering [positionMs], or null in a gap / before / after. */
    fun activeCueIndex(cues: List<SubtitleCue>, positionMs: Long): Int? {
        for (i in cues.indices.reversed()) {
            val cue = cues[i]
            if (positionMs >= cue.startMs && positionMs < cue.endMs) {
                return i
            }
        }
        return null
    }

    /**
     * Selects the next contiguous batch of pending cues inside the target window.
     *
     * The first pending cue at/after the current position defines the anchor; only consecutive
     * pending cues are batched (already translated or in-flight cues end the batch, keeping
     * prompt context contiguous and avoiding duplicate work). A seek simply changes the anchor
     * on the next call; nothing is cancelled or queued permanently.
     */
    fun selectBatch(
        cues: List<SubtitleCue>,
        translatedIndexes: Set<Int>,
        inFlightIndexes: Set<Int>,
        positionMs: Long,
        windowEndMs: Long,
        maxBatch: Int
    ): List<SubtitleCue> {
        if (maxBatch <= 0 || cues.isEmpty() || windowEndMs <= positionMs) {
            return emptyList()
        }
        val anchor = cues.indexOfFirst { cue ->
            cue.endMs > positionMs &&
                cue.startMs <= windowEndMs &&
                cue.index !in translatedIndexes &&
                cue.index !in inFlightIndexes
        }
        if (anchor < 0) {
            return emptyList()
        }
        val result = ArrayList<SubtitleCue>(maxBatch)
        var index = anchor
        while (index < cues.size && result.size < maxBatch) {
            val cue = cues[index]
            if (cue.startMs > windowEndMs ||
                cue.index in translatedIndexes ||
                cue.index in inFlightIndexes
            ) {
                break
            }
            result.add(cue)
            index++
        }
        return result
    }

    /**
     * Returns how many media milliseconds ahead of [positionMs] are covered by translated cues,
     * counting only the contiguous run starting with the cue at (or immediately after) the current
     * position. A gap or untranslated cue stops the buffer.
     */
    fun bufferedAheadMs(
        cues: List<SubtitleCue>,
        translatedIndexes: Set<Int>,
        positionMs: Long
    ): Long {
        val start = cues.indexOfFirst { it.endMs > positionMs }
        if (start < 0 || cues[start].index !in translatedIndexes) {
            return 0L
        }
        var last = start
        while (last + 1 < cues.size && cues[last + 1].index in translatedIndexes) {
            last++
        }
        return max(0L, cues[last].endMs - positionMs)
    }

    /** Context window around one cue: the previous/next [beforeCount]/[afterCount] cue texts. */
    fun contextAround(
        cues: List<SubtitleCue>,
        cueIndex: Int,
        beforeCount: Int = CONTEXT_CUES_BEFORE,
        afterCount: Int = CONTEXT_CUES_AFTER
    ): CueContextWindow {
        if (cues.isEmpty()) {
            return CueContextWindow(emptyList(), emptyList())
        }
        val position = cues.indexOfFirst { it.index == cueIndex }.let { if (it < 0) cueIndex else it }
        val safePosition = position.coerceIn(0, cues.size - 1)
        val before = cues.subList(max(0, safePosition - beforeCount), safePosition)
            .map { it.text }
        val after = cues.subList(
            min(cues.size, safePosition + 1),
            min(cues.size, safePosition + 1 + afterCount)
        ).map { it.text }
        return CueContextWindow(before, after)
    }

    /** Context window around a batch of consecutive cue indices. */
    fun contextForBatch(
        cues: List<SubtitleCue>,
        targets: List<SubtitleCue>,
        beforeCount: Int = CONTEXT_CUES_BEFORE,
        afterCount: Int = CONTEXT_CUES_AFTER
    ): CueContextWindow {
        if (cues.isEmpty() || targets.isEmpty()) {
            return CueContextWindow(emptyList(), emptyList())
        }
        val firstPosition = cues.indexOfFirst { it.index == targets.first().index }
        val lastPosition = cues.indexOfFirst { it.index == targets.last().index }
        if (firstPosition < 0 || lastPosition < 0 || lastPosition < firstPosition) {
            return CueContextWindow(emptyList(), emptyList())
        }
        val before = cues.subList(max(0, firstPosition - beforeCount), firstPosition)
            .map { it.text }
        val after = cues.subList(
            min(cues.size, lastPosition + 1),
            min(cues.size, lastPosition + 1 + afterCount)
        ).map { it.text }
        return CueContextWindow(before, after)
    }

    /** Clamps a measured throughput value to a sane positive range for EMA updates. */
    fun sanitizeThroughput(mediaMs: Long, wallMs: Long): Double? {
        if (mediaMs <= 0L || wallMs <= 0L) {
            return null
        }
        return (mediaMs.toDouble() / wallMs.toDouble()).coerceIn(0.01, 10.0)
    }

    /** Exponentially smooth a new throughput sample (lower values react faster). */
    fun smoothThroughput(previous: Double?, sample: Double, alpha: Double = 0.35): Double {
        if (previous == null || previous <= 0.0) {
            return sample
        }
        return previous * (1.0 - alpha) + sample * alpha
    }
}
