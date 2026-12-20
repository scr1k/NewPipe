/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.prefetch

import org.schabi.newpipe.subtitle.TranslationFailure
import org.schabi.newpipe.subtitle.TranslationProvider

/** User-selectable pre-translation buffer policy. [mediaSeconds] is null for adaptive mode. */
enum class PrefetchBufferMode(val key: String, val mediaSeconds: Int?) {
    AUTO("auto", null),
    SEC_30("30", 30),
    SEC_60("60", 60),
    SEC_120("120", 120);

    companion object {
        fun fromKey(key: String?): PrefetchBufferMode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/** Lifecycle phase of the pre-translation session shown in the player status line. */
enum class PrefetchPhase {
    IDLE,
    LOADING_TIMELINE,
    LOADING_MODEL,
    PREFETCHING,
    BUFFERED,
    FALLBACK,
    ERROR
}

/**
 * Immutable snapshot consumed by the subtitle overlay. Position is deliberately not included:
 * the overlay queries the active cue/translation by position when it renders; this snapshot only
 * drives status text and buffering progress.
 */
data class SubtitlePrefetchUiState(
    val phase: PrefetchPhase = PrefetchPhase.IDLE,
    val sessionId: Long = 0L,
    val provider: TranslationProvider? = null,
    val selectedTrackIndex: Int? = null,
    val totalCues: Int = 0,
    val translatedCues: Int = 0,
    val bufferedAheadMs: Long = 0L,
    val targetBufferMs: Long = 0L,
    val prefetchActive: Boolean = false,
    val fallbackRealtime: Boolean = false,
    val modelLoading: Boolean = false,
    val error: TranslationFailure? = null
) {
    /** True while the UI should keep native subtitles hidden in favour of the AI card. */
    val aiRenderingActive: Boolean
        get() = phase != PrefetchPhase.IDLE
}

/** Result of resolving the cue at a playback position for the overlay. */
data class PrefetchCueDisplay(
    val cueIndex: Int,
    val originalText: String,
    val translation: String?,
    val buffered: Boolean
)
