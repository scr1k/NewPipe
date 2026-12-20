/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.timeline

import java.util.Locale
import kotlin.math.roundToLong

/**
 * Pure-Kotlin parser for the subtitle formats returned by NewPipeExtractor.
 *
 * The Stage 2 audit suggested reusing ExoPlayer's `SubripDecoder`, `WebvttDecoder` and
 * `TtmlDecoder`. Those classes ship in the Android/ExoPlayer modules and their JVM test stubs
 * throw on use, while the timeline layer must be verifiable with plain `testDebugUnitTest` and
 * without an emulator. This parser is therefore self-contained (no Android or ExoPlayer imports,
 * no new dependencies). It produces the same cue model for both YouTube's legacy
 * `<transcript><text start="…" dur="…">` documents and standard TTML
 * (`<tt><body><p begin="…" end="…">`), plus SRT and WebVTT.
 *
 * Parsing rules:
 * - cues are sorted by start time (stable), empty cues are dropped, cues with `endMs <= startMs`
 *   are dropped and [SubtitleCue.index] is reassigned sequentially from 0;
 * - markup (HTML-style tags, WebVTT timestamp tags, ASS override blocks, TTML spans), `<br>` line
 *   breaks and common numeric/named entities are normalised;
 * - document type declarations and comments are ignored and no external entities/DTDs are
 *   resolved, so malformed untrusted subtitles cannot make the parser fetch anything.
 */
object SubtitleTimelineParser {

    /**
     * Parses [content] using [format] as a hint.
     *
     * [format] accepts either a suffix (`"srt"`, `"vtt"`, `"ttml"`) or a MIME type
     * (`"text/srt"`, `"text/vtt"`, `"application/ttml+xml"`, case-insensitive, optional
     * parameters such as `; charset=utf-8`). A missing or unrecognised hint falls back to content
     * sniffing; an ambiguous XML MIME type only selects TTML when the document looks like TTML.
     *
     * @throws SubtitleParseException with reason `UNSUPPORTED_FORMAT`, `EMPTY` or `MALFORMED`.
     */
    fun parse(format: String?, content: String): List<SubtitleCue> {
        val text = content.removePrefix("\uFEFF")
        if (text.isBlank()) {
            throw SubtitleParseException(
                "Subtitle content is empty",
                reason = SubtitleParseException.Reason.EMPTY
            )
        }
        val resolved = resolveFormat(format, text)
            ?: throw SubtitleParseException(
                "Unsupported subtitle format: " +
                    (format?.takeIf { it.isNotBlank() } ?: "(unknown)"),
                reason = SubtitleParseException.Reason.UNSUPPORTED_FORMAT
            )
        val rawCues = when (resolved) {
            SubtitleFormat.SRT -> parseSrt(text)
            SubtitleFormat.WEBVTT -> parseWebVtt(text)
            SubtitleFormat.TTML -> parseTtml(text)
        }
        val cues = rawCues
            .filter { it.text.isNotEmpty() && it.endMs > it.startMs }
            .sortedWith(compareBy<RawCue> { it.startMs }.thenBy { it.order })
        if (cues.isEmpty()) {
            throw SubtitleParseException(
                "No usable subtitle cues found in $resolved content",
                reason = SubtitleParseException.Reason.EMPTY
            )
        }
        return cues.mapIndexed { index, cue ->
            SubtitleCue(index = index, startMs = cue.startMs, endMs = cue.endMs, text = cue.text)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Format detection
    // ---------------------------------------------------------------------------------------

    private enum class SubtitleFormat { SRT, WEBVTT, TTML }

    private fun resolveFormat(format: String?, content: String): SubtitleFormat? {
        val token = format?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val explicit = when (token) {
            "srt", "text/srt", "application/x-subrip", "subrip" -> SubtitleFormat.SRT

            "vtt", "webvtt", "text/vtt", "text/webvtt" -> SubtitleFormat.WEBVTT

            "ttml", "ttml+xml", "application/ttml+xml", "text/ttml", "application/ttml" ->
                SubtitleFormat.TTML

            else -> null
        }
        if (explicit != null) {
            return explicit
        }
        if (token == "xml" || token == "text/xml" || token == "application/xml") {
            return if (looksLikeTtml(content)) SubtitleFormat.TTML else null
        }
        return sniffFormat(content)
    }

    private fun sniffFormat(content: String): SubtitleFormat? {
        val sample = content.removePrefix("\uFEFF").trimStart()
        val firstLine = sample.lineSequence().firstOrNull()?.trim().orEmpty()
        if (isWebVttHeader(firstLine)) {
            return SubtitleFormat.WEBVTT
        }
        if (looksLikeTtml(sample)) {
            return SubtitleFormat.TTML
        }
        if (SRT_TIMING_LINE.containsMatchIn(sample)) {
            return SubtitleFormat.SRT
        }
        return null
    }

    private fun isWebVttHeader(trimmedLine: String): Boolean {
        return trimmedLine == "WEBVTT" ||
            trimmedLine.startsWith("WEBVTT ") ||
            trimmedLine.startsWith("WEBVTT\t")
    }

    private fun looksLikeTtml(content: String): Boolean {
        return TTML_ROOT_MARKER.containsMatchIn(content.take(16 * 1024))
    }

    // ---------------------------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------------------------

    private data class RawCue(
        val order: Int,
        val startMs: Long,
        val endMs: Long,
        val text: String
    )

    private fun malformed(message: String): SubtitleParseException {
        return SubtitleParseException(message, reason = SubtitleParseException.Reason.MALFORMED)
    }

    private fun splitBlocks(lines: List<String>): List<List<String>> {
        val blocks = ArrayList<List<String>>()
        var current = ArrayList<String>()
        for (line in lines) {
            if (line.isBlank()) {
                if (current.isNotEmpty()) {
                    blocks.add(current)
                    current = ArrayList()
                }
            } else {
                current.add(line)
            }
        }
        if (current.isNotEmpty()) {
            blocks.add(current)
        }
        return blocks
    }

    /**
     * Parses an SRT/WebVTT clock timestamp: `hh:mm:ss.mmm`, `hh:mm:ss`, `mm:ss.mmm` or
     * `mm:ss`, with either `.` or `,` as the decimal separator. Missing leading hours are
     * accepted. Fractional digits shorter than 3 are padded on the right (`.5` → 500 ms).
     */
    private fun parseClockTimestamp(raw: String): Long? {
        val match = CLOCK_TIME.matchEntire(raw.trim()) ?: return null
        val hasHours = match.groupValues[1].isNotEmpty()
        val hours = match.groupValues[1].toLongOrNull() ?: 0L
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        if (seconds !in 0..59) {
            return null
        }
        if (hasHours && minutes !in 0..59) {
            return null
        }
        val millis = if (match.groupValues[4].isEmpty()) {
            0L
        } else {
            match.groupValues[4].take(3).padEnd(3, '0').toLongOrNull() ?: return null
        }
        return try {
            Math.addExact(
                Math.addExact(
                    Math.multiplyExact(hours, 3_600_000L),
                    Math.multiplyExact(minutes, 60_000L)
                ),
                Math.addExact(Math.multiplyExact(seconds, 1_000L), millis)
            )
        } catch (_: ArithmeticException) {
            null
        }
    }

    /**
     * Parses a TTML time expression: clock time (`hh:mm:ss.mmm`, `hh:mm:ss`), an offset in
     * seconds (`3.18`, `3.18s`, `1500ms`, `2m`, `1h`) or a plain numeric value (seconds).
     */
    private fun parseTtmlTime(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        parseClockTimestamp(value)?.let { return it }
        val match = TTML_OFFSET_TIME.matchEntire(value) ?: return null
        val amount = match.groupValues[1].toDoubleOrNull() ?: return null
        if (!amount.isFinite() || amount < 0.0) {
            return null
        }
        val factor = when (match.groupValues[2].lowercase(Locale.ROOT)) {
            "ms" -> 1.0
            "", "s" -> 1_000.0
            "m" -> 60_000.0
            "h" -> 3_600_000.0
            else -> return null
        }
        val millis = amount * factor
        return if (millis.isFinite() && millis >= 0.0) millis.roundToLong() else null
    }

    /** Removes format markup/entities and normalises whitespace while keeping line breaks. */
    private fun cleanMarkup(raw: String): String {
        var text = raw.replace("\r\n", "\n").replace('\r', '\n')
        text = text.replace(HTML_BREAK, "\n")
        text = text.replace(RUBY_ANNOTATION, "")
        text = text.replace(HTML_TAG, "")
        text = text.replace(VTT_TIMESTAMP_TAG, "")
        text = text.replace(ASS_OVERRIDE, "")
        text = decodeEntities(text)
        return normalizeSubtitleText(text)
    }

    private fun decodeEntities(text: String): String {
        if ('&' !in text) {
            return text
        }
        return ENTITY_REGEX.replace(text) { match ->
            val body = match.groupValues[1]
            when {
                body.startsWith("#x", ignoreCase = true) -> {
                    val codePoint = body.substring(2).toIntOrNull(16)
                    codePointToString(codePoint) ?: match.value
                }

                body.startsWith("#") -> {
                    val codePoint = body.substring(1).toIntOrNull()
                    codePointToString(codePoint) ?: match.value
                }

                else -> NAMED_ENTITIES[body.lowercase(Locale.ROOT)] ?: match.value
            }
        }
    }

    private fun codePointToString(codePoint: Int?): String? {
        if (codePoint == null || codePoint <= 0 || !Character.isValidCodePoint(codePoint)) {
            return null
        }
        if (codePoint in 0xD800..0xDFFF) {
            return null
        }
        return String(Character.toChars(codePoint))
    }

    // ---------------------------------------------------------------------------------------
    // SRT
    // ---------------------------------------------------------------------------------------

    private fun parseSrt(content: String): List<RawCue> {
        val lines = content.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = splitBlocks(lines)
        val cues = ArrayList<RawCue>()
        var sawTimingLine = false
        blocks.forEachIndexed { order, block ->
            val first = block.first().trim()
            val timingIndex = if (first.contains("-->")) {
                0
            } else {
                if (first.toIntOrNull() == null || block.size < 2) {
                    throw malformed("Malformed SRT block: missing numeric index or timing line")
                }
                1
            }
            val timingLine = block[timingIndex]
            if (!timingLine.contains("-->")) {
                throw malformed("Malformed SRT cue ${order + 1}: missing timing line")
            }
            sawTimingLine = true
            val (startMs, endMs) = parseSrtTimingLine(timingLine)
            val text = cleanMarkup(block.drop(timingIndex + 1).joinToString("\n"))
            cues.add(RawCue(order = order, startMs = startMs, endMs = endMs, text = text))
        }
        if (!sawTimingLine) {
            throw malformed("Malformed SRT content: no timing lines found")
        }
        return cues
    }

    private fun parseSrtTimingLine(line: String): Pair<Long, Long> {
        val arrow = line.indexOf("-->")
        if (arrow < 0) {
            throw malformed("Malformed SRT timing line: $line")
        }
        val startToken = line.substring(0, arrow).trim()
        val tail = line.substring(arrow + 3).trim()
        val endToken = tail.split(WHITESPACE_REGEX, limit = 2).firstOrNull().orEmpty()
        val startMs = parseClockTimestamp(startToken)
            ?: throw malformed("Invalid SRT start timestamp: $startToken")
        val endMs = parseClockTimestamp(endToken)
            ?: throw malformed("Invalid SRT end timestamp: $endToken")
        return startMs to endMs
    }

    // ---------------------------------------------------------------------------------------
    // WebVTT
    // ---------------------------------------------------------------------------------------

    private fun parseWebVtt(content: String): List<RawCue> {
        val lines = content.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val headerIndex = lines.indexOfFirst { it.isNotBlank() }
        if (headerIndex < 0 || !isWebVttHeader(lines[headerIndex].trim())) {
            throw malformed("Malformed WebVTT: missing WEBVTT header")
        }
        val blocks = splitBlocks(lines.drop(headerIndex + 1))
        val cues = ArrayList<RawCue>()
        var sawCue = false
        blocks.forEachIndexed { order, block ->
            val first = block.first().trim()
            if (isWebVttBlockKeyword(first)) {
                return@forEachIndexed
            }
            val arrowIndex = block.indexOfFirst { it.contains("-->") }
            if (arrowIndex < 0) {
                if (!sawCue) {
                    // Metadata lines between the WEBVTT header and the first cue
                    // (for example "Kind: captions" or "X-TIMESTAMP-MAP=...").
                    return@forEachIndexed
                }
                throw malformed("Malformed WebVTT block: missing timing line")
            }
            if (arrowIndex > 1) {
                throw malformed("Malformed WebVTT cue: unexpected lines before the timing line")
            }
            val (startMs, endMs) = parseVttTimingLine(block[arrowIndex])
            sawCue = true
            val text = cleanMarkup(block.drop(arrowIndex + 1).joinToString("\n"))
            cues.add(RawCue(order = order, startMs = startMs, endMs = endMs, text = text))
        }
        return cues
    }

    private fun isWebVttBlockKeyword(line: String): Boolean {
        val upper = line.uppercase(Locale.ROOT)
        return WEBVTT_BLOCK_KEYWORD.matches(upper) ||
            upper.startsWith("NOTE ") ||
            upper.startsWith("NOTE\t") ||
            upper.startsWith("STYLE ") ||
            upper.startsWith("STYLE\t") ||
            upper.startsWith("REGION ") ||
            upper.startsWith("REGION\t")
    }

    private fun parseVttTimingLine(line: String): Pair<Long, Long> {
        val arrow = line.indexOf("-->")
        if (arrow < 0) {
            throw malformed("Malformed WebVTT timing line: $line")
        }
        val startToken = line.substring(0, arrow).trim()
        val tail = line.substring(arrow + 3).trim()
        // Cue settings (align:start, line:90%, ...) may follow the end timestamp.
        val endToken = tail.split(WHITESPACE_REGEX, limit = 2).firstOrNull().orEmpty()
        val startMs = parseClockTimestamp(startToken)
            ?: throw malformed("Invalid WebVTT start timestamp: $startToken")
        val endMs = parseClockTimestamp(endToken)
            ?: throw malformed("Invalid WebVTT end timestamp: $endToken")
        return startMs to endMs
    }

    // ---------------------------------------------------------------------------------------
    // TTML / YouTube timedtext XML
    // ---------------------------------------------------------------------------------------

    private data class TtmlTimedCue(
        val order: Int,
        val startMs: Long,
        val endMs: Long?,
        val text: String
    )

    private fun parseTtml(content: String): List<RawCue> {
        val cleaned = content
            .replace(XML_COMMENT, "")
            .replace(XML_DOCTYPE, "")
            .replace(TTML_SELF_CLOSING_CUE, "")
        var matches = TTML_P_ELEMENT.findAll(cleaned).toList()
        if (matches.isEmpty()) {
            matches = TTML_TEXT_ELEMENT.findAll(cleaned).toList()
        }
        if (matches.isEmpty()) {
            if (TTML_OPEN_CUE_TAG.containsMatchIn(cleaned)) {
                throw malformed("Malformed TTML: cue element is not closed")
            }
            return emptyList()
        }
        val timedCues = ArrayList<TtmlTimedCue>()
        matches.forEachIndexed { order, match ->
            val attributes = parseAttributes(match.groupValues[1])
            val startRaw = attributes["begin"] ?: attributes["start"]
            val startMs = parseTtmlTime(startRaw) ?: throw malformed(
                if (startRaw == null) {
                    "Malformed TTML cue: missing begin/start time"
                } else {
                    "Malformed TTML cue: invalid begin/start time: $startRaw"
                }
            )
            val explicitEnd = attributes["end"]?.let { raw ->
                parseTtmlTime(raw) ?: throw malformed("Malformed TTML cue: invalid end time: $raw")
            }
            val duration = attributes["dur"]?.let { raw ->
                parseTtmlTime(raw) ?: throw malformed("Malformed TTML cue: invalid dur: $raw")
            }
            val endMs = explicitEnd ?: duration?.let { startMs + it }
            val text = cleanMarkup(match.groupValues[2])
            timedCues.add(TtmlTimedCue(order = order, startMs = startMs, endMs = endMs, text = text))
        }
        val sorted = timedCues.sortedWith(compareBy<TtmlTimedCue> { it.startMs }.thenBy { it.order })
        val cues = ArrayList<RawCue>()
        sorted.forEachIndexed { index, cue ->
            // TTML permits a cue with only a begin time: it ends when the next cue starts.
            val endMs = cue.endMs
                ?: sorted.getOrNull(index + 1)?.startMs?.takeIf { it > cue.startMs }
                ?: return@forEachIndexed
            cues.add(RawCue(order = cue.order, startMs = cue.startMs, endMs = endMs, text = cue.text))
        }
        return cues
    }

    private fun parseAttributes(raw: String): Map<String, String> {
        val result = HashMap<String, String>()
        for (match in XML_ATTRIBUTE.findAll(raw)) {
            val name = match.groupValues[1].lowercase(Locale.ROOT)
            val value = match.groups[2]?.value
                ?: match.groups[3]?.value
                ?: match.groups[4]?.value
                ?: ""
            result[name] = decodeEntities(value)
        }
        return result
    }

    // ---------------------------------------------------------------------------------------
    // Regular expressions and entity table
    // ---------------------------------------------------------------------------------------

    private val WHITESPACE_REGEX = Regex("\\s+")

    private val CLOCK_TIME =
        Regex("""^(?:(\d+):)?(\d{1,3}):(\d{1,2})(?:[.,](\d+))?$""")
    private val TTML_OFFSET_TIME =
        Regex("""^(\d+(?:\.\d+)?)(ms|[smh])?$""", RegexOption.IGNORE_CASE)
    private val SRT_TIMING_LINE = Regex(
        "(?m)^\\s*\\d{1,3}:\\d{1,2}(?::\\d{1,2})?[.,]\\d{1,3}\\s*-->\\s*" +
            "\\d{1,3}:\\d{1,2}(?::\\d{1,2})?[.,]\\d{1,3}"
    )
    private val TTML_ROOT_MARKER = Regex(
        "(?i)<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?(?:tt|transcript)(?=[\\s>/])"
    )

    private val HTML_BREAK = Regex("(?i)<br\\s*/?>")
    private val RUBY_ANNOTATION = Regex("(?is)<rt\\b[^>]*>.*?</rt\\s*>")
    private val HTML_TAG = Regex("</?[A-Za-z][A-Za-z0-9.:_-]*(?:\\s[^<>]*)?/?>")
    private val VTT_TIMESTAMP_TAG = Regex("<(?:\\d{1,2}:)?\\d{2}:\\d{2}[.,]\\d{1,3}>")
    private val ASS_OVERRIDE = Regex("\\{\\\\[^}]*\\}")

    private val XML_COMMENT = Regex("(?s)<!--.*?-->")
    private val XML_DOCTYPE = Regex("(?i)<!DOCTYPE[^>]*>")
    private val TTML_SELF_CLOSING_CUE = Regex(
        "(?is)<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?(?:p|text)\\b[^>]*/>"
    )
    private val TTML_P_ELEMENT = Regex(
        "(?is)<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?p\\b([^>]*)>" +
            "(.*?)</(?:[A-Za-z_][A-Za-z0-9_.-]*:)?p\\s*>"
    )
    private val TTML_TEXT_ELEMENT = Regex(
        "(?is)<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?text\\b([^>]*)>" +
            "(.*?)</(?:[A-Za-z_][A-Za-z0-9_.-]*:)?text\\s*>"
    )
    private val TTML_OPEN_CUE_TAG = Regex(
        "(?is)<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?(?:p|text)\\b"
    )
    private val XML_ATTRIBUTE = Regex(
        """([A-Za-z_:][A-Za-z0-9_.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))"""
    )

    private val WEBVTT_BLOCK_KEYWORD = Regex("^(?:NOTE|STYLE|REGION)$")

    private val ENTITY_REGEX = Regex("&(#x[0-9a-fA-F]+|#\\d+|[A-Za-z][A-Za-z0-9]+);")
    private val NAMED_ENTITIES = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "ndash" to "\u2013",
        "mdash" to "\u2014",
        "hellip" to "\u2026",
        "lsquo" to "\u2018",
        "rsquo" to "\u2019",
        "ldquo" to "\u201C",
        "rdquo" to "\u201D",
        "laquo" to "\u00AB",
        "raquo" to "\u00BB",
        "copy" to "\u00A9",
        "reg" to "\u00AE",
        "trade" to "\u2122",
        "deg" to "\u00B0",
        "middot" to "\u00B7",
        "bull" to "\u2022",
        "eacute" to "\u00E9",
        "egrave" to "\u00E8",
        "agrave" to "\u00E0",
        "ccedil" to "\u00E7",
        "uuml" to "\u00FC",
        "ouml" to "\u00F6",
        "auml" to "\u00E4",
        "szlig" to "\u00DF",
        "ntilde" to "\u00F1",
        "iexcl" to "\u00A1",
        "iquest" to "\u00BF",
        "cent" to "\u00A2",
        "pound" to "\u00A3",
        "euro" to "\u20AC",
        "yen" to "\u00A5",
        "times" to "\u00D7",
        "divide" to "\u00F7"
    )
}
