package app.videobrowser.player

import app.videobrowser.player.player.SubtitleFiles
import app.videobrowser.player.player.TrackNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.Charset

/** 💬 Subtitle files read with Media3's parsers, in the encodings they come in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubtitlesTest {
    private val srt = "1\r\n00:00:02,000 --> 00:00:04,000\r\nHello there\r\n\r\n2\r\n00:00:05,500 --> 00:00:07,000\r\nCafé au lait\r\n"

    private fun SubtitleFiles.Track.textAt(ms: Long) = at(ms * 1000).joinToString(" / ") { it.text.toString() }

    @Test fun subRipLinesShowAtTheirTimes() {
        val t = SubtitleFiles.parse(srt.toByteArray(Charsets.UTF_8), "Movie.srt")!!
        assertEquals(2, t.size)
        assertEquals("", t.textAt(1_000))
        assertEquals("Hello there", t.textAt(2_000))
        assertEquals("Hello there", t.textAt(3_999))
        assertEquals("between the lines", "", t.textAt(4_500))
        assertEquals("Café au lait", t.textAt(6_000))
        assertEquals("", t.textAt(60_000))
    }

    @Test fun filesInOtherEncodingsReadTheSame() {
        fun last(bytes: ByteArray) = SubtitleFiles.parse(bytes, "Movie.srt")!!.textAt(6_000)
        // Windows encoding (older files), with a byte-order mark, and in UTF-16.
        assertEquals("Café au lait", last(srt.toByteArray(Charset.forName("windows-1252"))))
        assertEquals("Café au lait", last(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + srt.toByteArray(Charsets.UTF_8)))
        assertEquals("Café au lait", last(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + srt.toByteArray(Charsets.UTF_16LE)))
    }

    @Test fun webVttAndAssFilesToo() {
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nFirst line\n"
        val ass = """
            [Script Info]
            ScriptType: v4.00+

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,2,2,10,10,10,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Sign here
        """.trimIndent() + "\n"
        assertEquals("First line", SubtitleFiles.parse(vtt.toByteArray(), "a.vtt")!!.textAt(2_000))
        assertEquals("Sign here", SubtitleFiles.parse(ass.toByteArray(), "a.ass")!!.textAt(2_000))
        // A name that says nothing: told apart by what's inside.
        assertEquals(SubtitleFiles.Kind.VTT, SubtitleFiles.kindOf("subtitles", vtt.toByteArray()))
        assertEquals(SubtitleFiles.Kind.SSA, SubtitleFiles.kindOf("subtitles", ass.toByteArray()))
        assertEquals(SubtitleFiles.Kind.SRT, SubtitleFiles.kindOf("subtitles", srt.toByteArray()))
        assertEquals("Hello there", SubtitleFiles.parse(srt.toByteArray(), "document.txt")!!.textAt(3_000))
    }

    @Test fun otherFilesAreNotSubtitles() {
        assertNull(SubtitleFiles.parse("Shopping list\nmilk\n".toByteArray(), "notes.txt"))
        assertNull(SubtitleFiles.parse(ByteArray(64) { it.toByte() }, "broken.srt"))
    }

    @Test fun tracksAreNamedPlainly() {
        assertEquals("stereo", TrackNames.channels(2))
        assertEquals("5.1", TrackNames.channels(6))
        val f = androidx.media3.common.Format.Builder().setLanguage("en").setChannelCount(6).setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_AC3).build()
        assertEquals("English · 5.1 · Dolby Digital", TrackNames.audio(f, 1))
        assertEquals("Sound 2", TrackNames.audio(androidx.media3.common.Format.Builder().build(), 2))
        val forced = androidx.media3.common.Format.Builder().setLanguage("es").setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_FORCED).build()
        assertEquals("Spanish (forced)", TrackNames.text(forced, 1))
    }
}
