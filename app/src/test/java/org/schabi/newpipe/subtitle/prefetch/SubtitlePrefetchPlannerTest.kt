/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.prefetch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.subtitle.timeline.SubtitleCue

class SubtitlePrefetchPlannerTest {
    private val cues = listOf(
        cue(0, 0, 2_000, "zero"),
        cue(1, 2_000, 4_000, "one"),
        cue(2, 4_000, 6_000, "two"),
        cue(3, 10_000, 12_000, "three"),
        cue(4, 12_000, 14_000, "four"),
        cue(5, 14_000, 16_000, "five")
    )

    @Test
    fun `fixed buffer modes honour seconds and scale for faster playback`() {
        assertEquals(30_000L, SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.SEC_30, 1f))
        assertEquals(60_000L, SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.SEC_60, 1f))
        assertEquals(120_000L, SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.SEC_120, 1f))
        assertEquals(60_000L, SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.SEC_30, 2f))
        assertEquals(30_000L, SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.SEC_30, 0.5f))
        assertEquals(120_000L, SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.SEC_120, 2f))
    }

    @Test
    fun `adaptive buffer expands for slow inference and relaxes for fast inference`() {
        // No measurement yet -> initial 60s (at 1x).
        assertEquals(60_000L, SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.AUTO, 1f))
        val fast = SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.AUTO, 1f, 1.5)
        val same = SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.AUTO, 1f, 1.0)
        val slow = SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.AUTO, 1f, 0.5)
        val slower = SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.AUTO, 1f, 0.2)
        assertEquals(30_000L, fast)
        assertEquals(30_000L, same)
        assertEquals(60_000L, slow)
        assertEquals(120_000L, slower)
        // Always clamped to the supported range.
        assertTrue(SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.AUTO, 2f, 0.01) <= 120_000L)
        assertTrue(SubtitlePrefetchPlanner.targetBufferMs(PrefetchBufferMode.AUTO, 0.25f, 10.0) >= 30_000L)
    }

    @Test
    fun `active cue follows playback position and gaps yield null`() {
        assertEquals(0, SubtitlePrefetchPlanner.activeCueIndex(cues, 0L))
        assertEquals(0, SubtitlePrefetchPlanner.activeCueIndex(cues, 1_999L))
        assertEquals(1, SubtitlePrefetchPlanner.activeCueIndex(cues, 2_000L))
        assertEquals(2, SubtitlePrefetchPlanner.activeCueIndex(cues, 5_999L))
        assertNull(SubtitlePrefetchPlanner.activeCueIndex(cues, 6_000L))
        assertNull(SubtitlePrefetchPlanner.activeCueIndex(cues, 9_999L))
        assertEquals(3, SubtitlePrefetchPlanner.activeCueIndex(cues, 10_000L))
        assertNull(SubtitlePrefetchPlanner.activeCueIndex(cues, 99_999L))
        assertNull(SubtitlePrefetchPlanner.activeCueIndex(emptyList(), 1_000L))
    }

    @Test
    fun `selectBatch starts at current pending cue and respects window`() {
        val selected = SubtitlePrefetchPlanner.selectBatch(
            cues = cues,
            translatedIndexes = emptySet(),
            inFlightIndexes = emptySet(),
            positionMs = 3_000L,
            windowEndMs = 11_000L,
            maxBatch = 2
        )
        // Current cue (1) is first; cue 2 follows; cue 3 starts at 10s (within window).
        assertEquals(listOf(1, 2), selected.map { it.index })

        val atGap = SubtitlePrefetchPlanner.selectBatch(
            cues = cues,
            translatedIndexes = emptySet(),
            inFlightIndexes = emptySet(),
            positionMs = 7_000L,
            windowEndMs = 11_000L,
            maxBatch = 3
        )
        assertEquals(listOf(3), atGap.map { it.index })
    }

    @Test
    fun `selectBatch skips translated and in-flight cues and never includes them`() {
        val selected = SubtitlePrefetchPlanner.selectBatch(
            cues = cues,
            translatedIndexes = setOf(1),
            inFlightIndexes = setOf(2),
            positionMs = 2_500L,
            windowEndMs = 15_000L,
            maxBatch = 4
        )
        // Cue 1 is translated and cue 2 is in flight, so the anchor moves to cue 3.
        assertEquals(listOf(3, 4, 5), selected.map { it.index })

        val afterInFlight = SubtitlePrefetchPlanner.selectBatch(
            cues = cues,
            translatedIndexes = setOf(1, 2),
            inFlightIndexes = emptySet(),
            positionMs = 2_500L,
            windowEndMs = 15_000L,
            maxBatch = 4
        )
        assertEquals(listOf(3, 4, 5), afterInFlight.map { it.index })
    }

    @Test
    fun `selectBatch stops at a translated gap and keeps prompt targets contiguous`() {
        val selected = SubtitlePrefetchPlanner.selectBatch(
            cues = cues,
            translatedIndexes = setOf(1),
            inFlightIndexes = emptySet(),
            positionMs = 2_500L,
            windowEndMs = 15_000L,
            maxBatch = 4
        )
        // Anchor 2 is pending, then 3, 4, 5 -- all contiguous in list order.
        assertEquals(listOf(2, 3, 4, 5), selected.map { it.index })

        val gap = SubtitlePrefetchPlanner.selectBatch(
            cues = cues,
            translatedIndexes = setOf(1, 2),
            inFlightIndexes = emptySet(),
            positionMs = 2_500L,
            windowEndMs = 15_000L,
            maxBatch = 4
        )
        assertEquals(listOf(3, 4, 5), gap.map { it.index })
    }

    @Test
    fun `selectBatch returns nothing when window is exhausted or invalid`() {
        assertTrue(
            SubtitlePrefetchPlanner.selectBatch(cues, emptySet(), emptySet(), 20_000L, 30_000L, 4)
                .isEmpty()
        )
        assertTrue(
            SubtitlePrefetchPlanner.selectBatch(cues, emptySet(), emptySet(), 0L, 10_000L, 0)
                .isEmpty()
        )
        assertTrue(
            SubtitlePrefetchPlanner.selectBatch(
                cues,
                setOf(0, 1, 2, 3, 4, 5),
                emptySet(),
                0L,
                120_000L,
                4
            ).isEmpty()
        )
        assertTrue(
            SubtitlePrefetchPlanner.selectBatch(cues, emptySet(), emptySet(), 3_000L, 2_000L, 4)
                .isEmpty()
        )
    }

    @Test
    fun `bufferedAhead only counts the contiguous run from the current cue`() {
        // Current cue 1 translated, cue 2 not.
        assertEquals(
            1_000L,
            SubtitlePrefetchPlanner.bufferedAheadMs(cues, setOf(1), 3_000L)
        )
        // Cue 1+2 translated: buffered until end of cue 2.
        assertEquals(
            3_000L,
            SubtitlePrefetchPlanner.bufferedAheadMs(cues, setOf(1, 2), 3_000L)
        )
        // Current cue 1 not translated, cue 2 is: no contiguous buffer yet.
        assertEquals(
            0L,
            SubtitlePrefetchPlanner.bufferedAheadMs(cues, setOf(2), 3_000L)
        )
        // From position 0: cue 0 translated, cue 1 not -> only until end of cue 0.
        assertEquals(
            2_000L,
            SubtitlePrefetchPlanner.bufferedAheadMs(cues, setOf(0), 0L)
        )
        // Gap after cue 2 is included when all following cues are translated.
        assertEquals(
            10_000L,
            SubtitlePrefetchPlanner.bufferedAheadMs(cues, setOf(0, 1, 2, 3, 4, 5), 6_000L)
        )
        assertEquals(0L, SubtitlePrefetchPlanner.bufferedAheadMs(cues, setOf(1), 16_000L))
    }

    @Test
    fun `context windows are bounded and exclude target cues`() {
        val around = SubtitlePrefetchPlanner.contextAround(cues, 2)
        assertEquals(listOf("zero", "one"), around.before)
        assertEquals(listOf("three", "four"), around.after)

        val start = SubtitlePrefetchPlanner.contextAround(cues, 0)
        assertTrue(start.before.isEmpty())
        assertEquals(listOf("one", "two"), start.after)

        val end = SubtitlePrefetchPlanner.contextAround(cues, 5)
        assertEquals(listOf("three", "four"), end.before)
        assertTrue(end.after.isEmpty())
    }

    @Test
    fun `batch context uses two neighbours before first and after last target`() {
        val targets = cues.subList(2, 4)
        val context = SubtitlePrefetchPlanner.contextForBatch(cues, targets)
        assertEquals(listOf("zero", "one"), context.before)
        assertEquals(listOf("four", "five"), context.after)
        assertTrue(SubtitlePrefetchPlanner.contextForBatch(cues, emptyList()).before.isEmpty())
        assertTrue(SubtitlePrefetchPlanner.contextForBatch(emptyList(), targets).after.isEmpty())
    }

    @Test
    fun `throughput samples are sanitised and smoothed`() {
        assertNull(SubtitlePrefetchPlanner.sanitizeThroughput(0L, 100L))
        assertNull(SubtitlePrefetchPlanner.sanitizeThroughput(100L, 0L))
        assertEquals(0.5, SubtitlePrefetchPlanner.sanitizeThroughput(1_000L, 2_000L)!!, 0.0001)
        assertEquals(0.5, SubtitlePrefetchPlanner.smoothThroughput(null, 0.5), 0.0001)
        val smoothed = SubtitlePrefetchPlanner.smoothThroughput(0.5, 1.0)
        assertEquals(0.675, smoothed, 0.0001)
    }

    private fun cue(index: Int, startMs: Long, endMs: Long, text: String) = SubtitleCue(index, startMs, endMs, text)
}
