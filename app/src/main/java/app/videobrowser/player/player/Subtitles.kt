package app.videobrowser.player.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.ssa.SsaParser
import androidx.media3.extractor.text.subrip.SubripParser
import androidx.media3.extractor.text.webvtt.WebvttParser
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * 💬 Subtitle files (SubRip .srt, WebVTT .vtt, SubStation .ssa/.ass), read with Media3's own
 * parsers. VB Player shows them itself, at the video's time plus a shift, so a file that is out
 * of step with the video can be moved earlier or later.
 */
@OptIn(UnstableApi::class)
object SubtitleFiles {
    enum class Kind { SRT, VTT, SSA }

    /** A read subtitle file: its lines in time order. */
    class Track(private val lines: List<CuesWithTiming>) {
        val size get() = lines.size

        /** What shows at [timeUs] of the video (the shift already taken off). */
        fun at(timeUs: Long): List<Cue> {
            val out = ArrayList<Cue>()
            for ((i, l) in lines.withIndex()) {
                if (l.startTimeUs > timeUs) break
                // A line without an end lasts until the next one starts.
                val end = if (l.endTimeUs != C.TIME_UNSET) l.endTimeUs else lines.getOrNull(i + 1)?.startTimeUs ?: Long.MAX_VALUE
                if (timeUs < end) out += l.cues
            }
            return out
        }
    }

    /** Reads a subtitle file; null if it isn't one VB Player can read. */
    fun parse(bytes: ByteArray, name: String): Track? {
        val data = utf8(bytes)
        val parser: SubtitleParser = when (kindOf(name, data)) {
            Kind.SRT -> SubripParser()
            Kind.VTT -> WebvttParser()
            Kind.SSA -> SsaParser()
            null -> return null
        }
        val lines = ArrayList<CuesWithTiming>()
        val ok = runCatching { parser.parse(data, SubtitleParser.OutputOptions.allCues()) { lines += it } }.isSuccess
        if (!ok || lines.none { it.cues.isNotEmpty() }) return null
        return Track(lines.filter { it.cues.isNotEmpty() }.sortedBy { it.startTimeUs })
    }

    /** By the name's ending, else by what the file starts with. */
    fun kindOf(name: String, data: ByteArray): Kind? {
        when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "srt" -> return Kind.SRT
            "vtt", "webvtt" -> return Kind.VTT
            "ssa", "ass" -> return Kind.SSA
        }
        val head = String(data, 0, minOf(data.size, 2048), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        return when {
            head.startsWith("WEBVTT") -> Kind.VTT
            head.startsWith("[Script Info]", ignoreCase = true) -> Kind.SSA
            Regex("""^\d+\s*\r?\n\s*\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}\s*-->""").containsMatchIn(head) -> Kind.SRT
            else -> null
        }
    }

    /**
     * Subtitle files are often not in UTF-8: older ones use the Windows encoding, and some are in
     * UTF-16. Whatever they are in, the parsers get UTF-8.
     */
    fun utf8(bytes: ByteArray): ByteArray {
        fun starts(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
        return when {
            starts(0xEF, 0xBB, 0xBF) -> bytes.copyOfRange(3, bytes.size)
            starts(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE).toByteArray(Charsets.UTF_8)
            starts(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE).toByteArray(Charsets.UTF_8)
            else -> try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                bytes
            } catch (_: CharacterCodingException) {
                String(bytes, Charset.forName("windows-1252")).toByteArray(Charsets.UTF_8)
            }
        }
    }
}

/** 🔈💬 How tracks are named in the menus. */
object TrackNames {
    fun language(code: String?): String {
        if (code.isNullOrBlank() || code == C.LANGUAGE_UNDETERMINED) return ""
        val l = Locale.forLanguageTag(code)
        return l.getDisplayName(Locale.getDefault()).ifBlank { code }.replaceFirstChar { it.titlecase(Locale.getDefault()) }
    }

    fun channels(n: Int): String = when (n) {
        Format.NO_VALUE, 0 -> ""
        1 -> "mono"
        2 -> "stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$n channels"
    }

    fun codec(mime: String?): String = when (mime) {
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "Dolby Digital"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus"
        MimeTypes.AUDIO_AC4 -> "Dolby AC-4"
        MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2 -> "MP3"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        else -> ""
    }

    /** "English · 5.1 · Dolby Digital · Director's commentary" */
    fun audio(f: Format, n: Int): String =
        listOf(language(f.language), f.label ?: "", channels(f.channelCount), codec(f.sampleMimeType))
            .filter { it.isNotBlank() }.distinct().joinToString(" · ").ifBlank { "Sound $n" }

    /** "English (forced)", "Spanish · SDH" */
    fun text(f: Format, n: Int): String {
        val base = listOf(language(f.language), f.label ?: "").filter { it.isNotBlank() }.distinct().joinToString(" · ").ifBlank { "Subtitles $n" }
        return base + if (f.selectionFlags and C.SELECTION_FLAG_FORCED != 0) " (forced)" else ""
    }
}
