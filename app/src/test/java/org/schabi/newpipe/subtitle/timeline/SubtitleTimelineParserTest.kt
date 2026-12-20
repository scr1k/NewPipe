/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTimelineParserTest {

    @Test
    fun `parses srt with multiline tags entities and ass overrides`() {
        val content = """
            1
            00:00:01,250 --> 00:00:03,500
            <i>Hello</i> &amp; welcome<br>to <font color="#ff0000">NewPipe</font>

            2
            00:00:04,000 --> 00:00:06,000
            {\an8}Second line &quot;quoted&quot;
            &#39;third&#x21;

            3
            00:00:05,000 --> 00:00:02,000
            backwards cue

            4
            00:00:06,500 --> 00:00:07,500

        """.trimIndent()

        val cues = SubtitleTimelineParser.parse("srt", content)

        assertEquals(2, cues.size)
        assertEquals(SubtitleCue(0, 1_250, 3_500, "Hello & welcome\nto NewPipe"), cues[0])
        assertEquals(SubtitleCue(1, 4_000, 6_000, "Second line \"quoted\"\n'third!"), cues[1])
    }

    @Test
    fun `srt accepts missing hours overlapping cues and no index line`() {
        val content = """
            2
            00:02,000 --> 00:05,000
            later cue

            1
            00:01,000 --> 00:03,500
            first cue
        """.trimIndent()

        val cues = SubtitleTimelineParser.parse("srt", content)

        assertEquals(2, cues.size)
        assertEquals(listOf(0, 1), cues.map { it.index })
        assertEquals("first cue", cues[0].text)
        assertEquals(1_000L, cues[0].startMs)
        assertEquals(3_500L, cues[0].endMs)
        assertEquals("later cue", cues[1].text)
        assertEquals(2_000L, cues[1].startMs)
        assertEquals(5_000L, cues[1].endMs)

        val withoutIndex = SubtitleTimelineParser.parse(
            "srt",
            "00:00:01.000 --> 00:00:02.000\nno index line"
        )
        assertEquals(SubtitleCue(0, 1_000, 2_000, "no index line"), withoutIndex.single())
    }

    @Test
    fun `parses webvtt with metadata blocks cue identifiers settings and tags`() {
        val content = """
            WEBVTT - Test

            Kind: captions
            Language: en

            NOTE this is a comment
            ignored line

            STYLE
            ::cue { color: yellow }

            REGION
            id:r1

            cue-1
            00:00:01.000 --> 00:00:03.250 line:90% align:center
            <v Roger>Hello</v> <00:00:02.000><c.yellow>world</c>

            00:04.500 --> 00:06.000
            Second &amp; {literal}

            NOTE trailing comment
        """.trimIndent()

        val cues = SubtitleTimelineParser.parse("vtt", content)

        assertEquals(2, cues.size)
        assertEquals(SubtitleCue(0, 1_000, 3_250, "Hello world"), cues[0])
        assertEquals(SubtitleCue(1, 4_500, 6_000, "Second & {literal}"), cues[1])
    }

    @Test
    fun `webvtt accepts header only via BOM and mime format hint`() {
        val content = "\uFEFFWEBVTT\n\n00:01.000 --> 00:02.500\n<u>Underlined</u>\n"
        val cues = SubtitleTimelineParser.parse("text/vtt; charset=utf-8", content)
        assertEquals(SubtitleCue(0, 1_000, 2_500, "Underlined"), cues.single())
    }

    @Test
    fun `parses youtube transcript xml with start and dur`() {
        val content = """
            <?xml version="1.0" encoding="utf-8" ?><transcript>
              <text start="0.52" dur="3.18">Hello &amp; welcome</text>
              <text start="4.0" dur="2.5">Second &lt;line&gt;<br/>next</text>
            </transcript>
        """.trimIndent()

        val cues = SubtitleTimelineParser.parse(null, content)

        assertEquals(2, cues.size)
        assertEquals(SubtitleCue(0, 520, 3_700, "Hello & welcome"), cues[0])
        assertEquals(SubtitleCue(1, 4_000, 6_500, "Second <line>\nnext"), cues[1])
    }

    @Test
    fun `parses standard ttml with clock and offset times spans and inferred end`() {
        val content = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml" xml:lang="en">
              <head><styling><style xml:id="s1"/></styling></head>
              <body><div>
                <p begin="00:00:01.000" end="00:00:03.500">First <span tts:fontStyle="italic">line</span><br/>second &amp; more</p>
                <p begin="4.5s" dur="2s">Offset seconds &nbsp; cue</p>
                <p begin="00:00:07.000">No end before next</p>
                <p begin="00:00:09.000">Last without end</p>
              </div></body>
            </tt>
        """.trimIndent()

        val cues = SubtitleTimelineParser.parse("application/ttml+xml", content)

        assertEquals(3, cues.size)
        assertEquals(SubtitleCue(0, 1_000, 3_500, "First line\nsecond & more"), cues[0])
        assertEquals(SubtitleCue(1, 4_500, 6_500, "Offset seconds cue"), cues[1])
        assertEquals(SubtitleCue(2, 7_000, 9_000, "No end before next"), cues[2])
    }

    @Test
    fun `ttml sorts out of order cues and accepts missing hour clock times`() {
        val content = """
            <tt xmlns="http://www.w3.org/ns/ttml"><body>
              <p begin="00:05.000" end="00:06.000">later</p>
              <p begin="00:01.000" end="00:04.000">earlier</p>
            </body></tt>
        """.trimIndent()

        val cues = SubtitleTimelineParser.parse("ttml", content)

        assertEquals(listOf("earlier", "later"), cues.map { it.text })
        assertEquals(listOf(0, 1), cues.map { it.index })
        assertEquals(1_000L, cues[0].startMs)
        assertEquals(5_000L, cues[1].startMs)
    }

    @Test
    fun `sniffs srt vtt and ttml when the format hint is missing or ambiguous`() {
        val srt = SubtitleTimelineParser.parse(null, "1\n00:00:01,000 --> 00:00:02,000\nHi")
        val vtt = SubtitleTimelineParser.parse(null, "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi")
        val ttml = SubtitleTimelineParser.parse(
            "text/xml",
            "<transcript><text start=\"1\" dur=\"2\">Hi</text></transcript>"
        )
        assertEquals("Hi", srt.single().text)
        assertEquals("Hi", vtt.single().text)
        assertEquals(1_000L, ttml.single().startMs)
    }

    @Test
    fun `normalizes whitespace while preserving line breaks`() {
        assertEquals("a b\nc d", normalizeSubtitleText("  a   b \r\n\tc   d  \r\n"))
        assertEquals("one\n\ntwo\nthree", normalizeSubtitleText(" one \n\ntwo\t\n three "))
    }

    @Test
    fun `reports unsafe or malformed input with typed reasons`() {
        assertEquals(
            SubtitleParseException.Reason.MALFORMED,
            failure("srt", "1\n00:00:aa,000 --> 00:00:02,000\nbad").reason
        )
        assertEquals(
            SubtitleParseException.Reason.MALFORMED,
            failure("srt", "this is not a subtitle file").reason
        )
        assertEquals(
            SubtitleParseException.Reason.MALFORMED,
            failure("vtt", "00:00:01.000 --> 00:00:02.000\nmissing header").reason
        )
        assertEquals(
            SubtitleParseException.Reason.MALFORMED,
            failure("vtt", "WEBVTT\n\n00:00:01.000 --> 00:00:bad\nbad").reason
        )
        assertEquals(
            SubtitleParseException.Reason.MALFORMED,
            failure("ttml", "<tt><body><p end=\"00:00:02.000\">no begin</p></body></tt>").reason
        )
        assertEquals(
            SubtitleParseException.Reason.MALFORMED,
            failure("ttml", "<tt><body><p begin=\"0s\">unclosed</body></tt>").reason
        )
        assertEquals(
            SubtitleParseException.Reason.MALFORMED,
            failure("ttml", "<tt><body><p begin=\"oops\" end=\"2s\">bad</p></body></tt>").reason
        )
    }

    @Test
    fun `reports empty and unsupported documents with typed reasons`() {
        assertEquals(SubtitleParseException.Reason.EMPTY, failure("srt", "  \n\t").reason)
        assertEquals(
            SubtitleParseException.Reason.EMPTY,
            failure("vtt", "WEBVTT\n\nNOTE only a comment\n").reason
        )
        assertEquals(
            SubtitleParseException.Reason.EMPTY,
            failure("ttml", "<tt><body><div></div></body></tt>").reason
        )
        assertEquals(
            SubtitleParseException.Reason.EMPTY,
            failure("srt", "1\n00:00:01,000 --> 00:00:02,000\n   ").reason
        )
        assertEquals(
            SubtitleParseException.Reason.UNSUPPORTED_FORMAT,
            failure("ass", "[Script Info]\nTitle: test").reason
        )
        assertEquals(
            SubtitleParseException.Reason.UNSUPPORTED_FORMAT,
            failure(null, "<srv3>not a ttml document</srv3>").reason
        )
        assertEquals(
            SubtitleParseException.Reason.UNSUPPORTED_FORMAT,
            failure("text/xml", "<srv3>not a ttml document</srv3>").reason
        )
    }

    @Test
    fun `drops cues whose end is not after start or whose text is empty`() {
        val content = """
            WEBVTT

            00:00:01.000 --> 00:00:01.000
            same time

            00:00:02.000 --> 00:00:03.000
            valid

            00:00:05.000 --> 00:00:04.000
            reversed
        """.trimIndent()

        val cues = SubtitleTimelineParser.parse("vtt", content)

        assertEquals(1, cues.size)
        assertEquals("valid", cues.single().text)
        assertTrue(cues.single().durationMs == 1_000L)
    }

    private fun failure(format: String?, content: String): SubtitleParseException {
        try {
            SubtitleTimelineParser.parse(format, content)
        } catch (e: SubtitleParseException) {
            return e
        }
        throw AssertionError("Expected SubtitleParseException for format=$format")
    }
}
