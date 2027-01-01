package app.videobrowser.player.dedupe

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.drone.DroneFiles
import app.videobrowser.player.drone.Mp4Boxes
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 🔊 What is in a copy besides its pictures, and whether the original has it too: its sound above all
 * (docs/ROADMAP-5.md §7). A silent drone video and a smaller export of it with music show the same
 * pictures, and the export is the only place that music is. Whatever can't be read or told counts as
 * not there: then the copy isn't deleted. Off the main thread.
 */
internal object CopyContents {
    /** One sound track. */
    class Audio(val durationMs: Long, val channels: Int)

    /** What a file has in it. */
    interface Source : AutoCloseable {
        val audio: List<Audio>
        val pictures: Int
        /** Brighter pictures than an ordinary screen shows (HDR10, HLG, Dolby Vision). */
        val hdr: Boolean
        /** Pictures a second (0: not said). */
        val fps: Int
        /** Subtitle tracks. */
        val words: Int
        /** Sound of [track] as one channel, [SoundMatch.RATE] a second, exactly from [fromMs] to [toMs]; silence before its start and after its end. Null: can't be read. */
        fun sound(track: Int, fromMs: Long, toMs: Long, stop: () -> Boolean): FloatArray?
        override fun close() {}
    }

    /** Opens a file. Throws when what is in it can't be told. */
    @Volatile var open: (Context, VideoRef) -> Source = { c, v -> Phone(c, v) }

    /** Null when [keep] has everything [goes] has, [offsetMs] later; otherwise what it lacks, said of [keep]. */
    fun problem(c: Context, keep: VideoRef, goes: VideoRef, offsetMs: Long, quick: Boolean, stop: () -> Boolean): String? = try {
        open(c, goes).use { small -> open(c, keep).use { large -> compare(large, small, offsetMs, quick, stop) } }
    } catch (_: Exception) {
        "what is in the two files can't be told"
    }

    fun compare(keep: Source, goes: Source, offsetMs: Long, quick: Boolean, stop: () -> Boolean): String? {
        if (goes.pictures > keep.pictures) return "the copy has more pictures tracks"
        if (goes.hdr && !keep.hdr) return "the copy has HDR pictures, and it doesn't"
        if (keep.fps > 0 && goes.fps > keep.fps * 11 / 10 + 1) return "the copy has more pictures a second"
        if (goes.words > keep.words) return "the copy has subtitles that it lacks"
        if (goes.audio.isEmpty()) return null
        if (keep.audio.isEmpty()) return "it has no sound, and the copy has"
        if (goes.audio.size > keep.audio.size) return "the copy has more sound tracks"
        for ((i, a) in goes.audio.withIndex()) {
            // The track at the same place first; another one that has it will do.
            var why: String? = null
            for (j in listOf(i) + keep.audio.indices.filter { it != i }) {
                if (stop()) return "the check was stopped"
                val b = keep.audio[j]
                val now = if (a.channels > b.channels) "the copy's sound has more channels" else
                    SoundMatch.problem(a.durationMs, b.durationMs, offsetMs, quick, { f, t -> goes.sound(i, f, t, stop) }, { f, t -> keep.sound(j, f, t, stop) }, stop)
                if (now == null) { why = null; break }
                why = why ?: now
            }
            if (why != null) return why
        }
        return null
    }

    fun resetForTest() { open = { c, v -> Phone(c, v) } }

    /** As the phone reads it. */
    private class Phone(private val c: Context, private val v: VideoRef) : Source {
        private val x = MediaExtractor()
        private val tracks: List<Int>
        override val audio: List<Audio>
        override val pictures: Int
        override val hdr: Boolean
        override val fps: Int
        override val words: Int
        private var ears: Ears? = null

        init {
            try {
                x.setDataSource(c, Uri.parse(v.uri), null)
                if (x.drmInitData != null) throw java.io.IOException("protected")
                val f = (0 until x.trackCount).map { x.getTrackFormat(it) }
                fun MediaFormat.kind() = getString(MediaFormat.KEY_MIME).orEmpty()
                fun MediaFormat.int(k: String) = if (containsKey(k)) runCatching { getInteger(k) }.getOrElse { getFloat(k).toInt() } else 0
                tracks = f.indices.filter { f[it].kind().startsWith("audio/") }
                audio = tracks.map { Audio(if (f[it].containsKey(MediaFormat.KEY_DURATION)) f[it].getLong(MediaFormat.KEY_DURATION) / 1000 else 0, f[it].int(MediaFormat.KEY_CHANNEL_COUNT)) }
                val seen = f.filter { it.kind().startsWith("video/") }
                hdr = seen.any { it.kind() == "video/dolby-vision" || it.int(MediaFormat.KEY_COLOR_TRANSFER).let { t -> t == MediaFormat.COLOR_TRANSFER_ST2084 || t == MediaFormat.COLOR_TRANSFER_HLG } }
                fps = seen.maxOfOrNull { it.int(MediaFormat.KEY_FRAME_RATE) } ?: 0
                // Android leaves out tracks it can't play without a word: the file's own list has them all.
                val said = DroneFiles.open(c, v)?.use { Mp4Boxes.read(it).tracks.map { t -> t.handler } }.orEmpty()
                if (said.none { it == "vide" }) throw java.io.IOException("not a file whose tracks can be listed")
                if (said.count { it == "soun" } != audio.size) throw java.io.IOException("a sound that can't be played")
                pictures = said.count { it == "vide" }
                words = said.count { it in WORDS }
            } catch (e: Exception) {
                close()
                throw e
            }
        }

        override fun sound(track: Int, fromMs: Long, toMs: Long, stop: () -> Boolean): FloatArray? = try {
            val e = ears?.takeIf { it.track == tracks[track] } ?: run { ears?.close(); ears = null; Ears(x, tracks[track]).also { ears = it } }
            e.hear(fromMs, toMs, audio[track].durationMs, stop)
        } catch (_: Exception) {
            null
        }

        override fun close() { ears?.close(); ears = null; x.release() }
    }

    private val WORDS = setOf("text", "sbtl", "subt", "clcp")

    /** One sound track of [x] being decoded, a stretch at a time. */
    private class Ears(private val x: MediaExtractor, val track: Int) : AutoCloseable {
        private val codec: MediaCodec
        private var used = false

        init {
            val f = x.getTrackFormat(track)
            x.selectTrack(track)
            codec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!)
            try { codec.configure(f, null, null, 0); codec.start() } catch (e: Exception) { close(); throw e }
        }

        fun hear(fromMs: Long, toMs: Long, lengthMs: Long, stop: () -> Boolean): FloatArray? {
            if (used) codec.flush()
            used = true
            // A little earlier: a decoder's first sounds after a jump aren't right yet.
            x.seekTo(maxOf(0, fromMs - 200) * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val out = SoundMatch.Mix(fromMs, toMs)
            val info = MediaCodec.BufferInfo()
            var float = false
            var rate = 0
            var channels = 0
            var fed = false
            var moved = SystemClock.elapsedRealtime()
            while (true) {
                if (stop()) return null
                if (!fed) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = x.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                        else {
                            if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) return null
                            codec.queueInputBuffer(i, 0, n, x.sampleTime, 0)
                            x.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    if (info.size > 0) {
                        if (rate == 0) codec.outputFormat.let { f ->
                            rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            float = when (if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT) {
                                AudioFormat.ENCODING_PCM_16BIT -> false
                                AudioFormat.ENCODING_PCM_FLOAT -> true
                                else -> return null
                            }
                        }
                        if (rate < SoundMatch.RATE || channels < 1) return null
                        codec.getOutputBuffer(o)?.let { pcm(it, info, float, rate, channels, out) }
                        moved = SystemClock.elapsedRealtime()
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || info.presentationTimeUs >= toMs * 1000) break
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) rate = 0
                if (SystemClock.elapsedRealtime() - moved > STUCK_MS) return null
            }
            return out.done(lengthMs)
        }

        private fun pcm(b: ByteBuffer, info: MediaCodec.BufferInfo, float: Boolean, rate: Int, channels: Int, out: SoundMatch.Mix) {
            b.position(info.offset); b.limit(info.offset + info.size)
            b.order(ByteOrder.nativeOrder())
            val f = if (float) b.asFloatBuffer() else null
            val s = if (float) null else b.asShortBuffer()
            val n = (f?.remaining() ?: s!!.remaining()) / channels
            for (i in 0 until n) {
                var sum = 0f
                repeat(channels) { sum += f?.get() ?: (s!!.get() / 32768f) }
                out.add(info.presentationTimeUs, i, rate, sum / channels)
            }
        }

        override fun close() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { x.unselectTrack(track) }
        }
    }

    private const val STUCK_MS = 10_000L
}
