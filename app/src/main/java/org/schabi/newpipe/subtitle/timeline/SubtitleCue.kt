/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.timeline

/**
 * One parsed subtitle cue on a monotonic millisecond timeline.
 *
 * [index] is sequential (starting at 0) after parsing has sorted the cues by [startMs].
 * [text] is already normalised for translation and display: file format markup and entities
 * have been removed and whitespace has been normalised with [normalizeSubtitleText], while
 * deliberate line breaks are preserved as `\n`.
 */
data class SubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String
) {
    /** Convenience duration in milliseconds; always positive for cues produced by the parser. */
    val durationMs: Long
        get() = endMs - startMs
}

/**
 * Typed failure raised by [SubtitleTimelineParser].
 *
 * [reason] lets callers react differently to unsupported formats (for example YouTube `srv3`
 * transcripts), empty documents and structurally malformed subtitle files.
 */
class SubtitleParseException(
    message: String,
    cause: Throwable? = null,
    val reason: Reason = Reason.MALFORMED
) : Exception(message, cause) {
    enum class Reason {
        UNSUPPORTED_FORMAT,
        EMPTY,
        MALFORMED
    }
}

private val HORIZONTAL_WHITESPACE = Regex("[\\t ]+")

/**
 * Normalises subtitle text for translation requests and cache keys.
 *
 * This mirrors `SubtitleTranslationService.normalizeCueText` (line endings to `\n`, every line
 * trimmed, runs of spaces/tabs collapsed, whole text trimmed) while keeping intentional line
 * breaks. It is duplicated here so the timeline layer stays free of Android/translation-service
 * dependencies and can be unit-tested on a plain JVM.
 */
fun normalizeSubtitleText(text: String): String {
    return text
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .lines()
        .joinToString("\n") { line -> line.trim().replace(HORIZONTAL_WHITESPACE, " ") }
        .trim()
}
