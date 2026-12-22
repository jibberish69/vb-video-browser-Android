package app.videobrowser.player.reel

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * 🎧 A song from the phone, listened to for its beats (docs/ROADMAP-5.md §11.2). Off the main
 * thread. The song isn't trusted: only a small piece of it is in memory at a time, and at most
 * [BeatMath.MAX_MS] of it is listened to. Nothing is logged, and no answer names the song.
 */
object AudioDecode {
    sealed interface Answer {
        /** Listened to; [BeatMath.Track.steady] tells whether it has a clear beat. */
        class Found(val track: BeatMath.Track) : Answer
        /** It can't be opened now (gone, or no longer allowed), or not decoded (protected, an odd format). */
        data object Unusable : Answer
        data object Stopped : Answer
    }

    /** What the owner is told of [Answer.Unusable]. */
    const val UNUSABLE = "This song can't be used"

    /** The decoder is given up on after this long without a sound. */
    private const val STUCK_MS = 10_000L
    /** Beats are kept for this many songs. */
    private const val KEEP = 20

    private class Halted : Exception()

    /** For tests: what listens to a song (null: Android's own decoder, or [WavReader]). */
    @Volatile internal var listen: ((Context, String, BeatMath.Listener, () -> Boolean) -> Unit)? = null

    /**
     * The beats of the song at [uri]. [keep]: remember them for next time; never for a song picked
     * in the private area, of which nothing is written down.
     */
    fun track(c: Context, uri: String, keep: Boolean, stop: () -> Boolean): Answer {
        val file = if (keep) kept(c, uri) else null
        file?.let(::read)?.let { return Answer.Found(it) }
        return try {
            var out = BeatMath.Listener()
            val by = listen
            if (by != null) by(c, uri, out, stop)
            else if (!wav(c, uri, out, stop)) { out = BeatMath.Listener(); platform(c, uri, out, stop) }
            if (stop()) return Answer.Stopped
            if (out.durationMs <= 0) return Answer.Unusable
            val t = out.finish()
            if (stop()) return Answer.Stopped
            file?.let { write(it, t) }
            Answer.Found(t)
        } catch (_: Exception) {
            if (stop()) Answer.Stopped else Answer.Unusable
        } catch (_: OutOfMemoryError) {
            Answer.Unusable
        }
    }

    /** A WAV file, read without a decoder. False when it isn't one, or one of a kind [WavReader] doesn't read. */
    private fun wav(c: Context, uri: String, out: BeatMath.Listener, stop: () -> Boolean): Boolean =
        BufferedInputStream(c.contentResolver.openInputStream(Uri.parse(uri)) ?: throw java.io.IOException()).use { i ->
            i.mark(16)
            val head = ByteArray(12)
            var n = 0
            while (n < 12) { val r = i.read(head, n, 12 - n); if (r <= 0) break; n += r }
            if (n < 12 || !WavReader.isWav(head)) return false
            i.reset()
            try { WavReader.read(i, out, stop); true } catch (e: WavReader.Refused) { if (stop()) throw Halted(); false }
        }

    /** Anything Android can decode. */
    internal fun platform(c: Context, uri: String, out: BeatMath.Listener, stop: () -> Boolean) {
        val x = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            x.setDataSource(c, Uri.parse(uri), null)
            // Protected: there is nothing to decode it with here.
            if (x.drmInitData != null) throw java.io.IOException("protected")
            val track = (0 until x.trackCount).firstOrNull { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw java.io.IOException("no sound")
            val format = x.getTrackFormat(track)
            x.selectTrack(track)
            val d = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = d
            d.configure(format, null, null, 0)
            d.start()
            decode(x, d, out, stop)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { x.release() }
        }
    }

    private fun decode(x: MediaExtractor, d: MediaCodec, out: BeatMath.Listener, stop: () -> Boolean) {
        val info = MediaCodec.BufferInfo()
        var mono: Mono? = null
        var float = false
        var fed = false
        var moved = SystemClock.elapsedRealtime()
        while (!out.full) {
            if (stop()) throw Halted()
            if (!fed) {
                val i = d.dequeueInputBuffer(5_000)
                if (i >= 0) {
                    val n = x.readSampleData(d.getInputBuffer(i)!!, 0)
                    if (n < 0) { d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                    else {
                        if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) throw java.io.IOException("protected")
                        d.queueInputBuffer(i, 0, n, x.sampleTime, 0)
                        x.advance()
                    }
                }
            }
            when (val o = d.dequeueOutputBuffer(info, 5_000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = d.outputFormat
                    float = when (if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT) {
                        AudioFormat.ENCODING_PCM_16BIT -> false
                        AudioFormat.ENCODING_PCM_FLOAT -> true
                        else -> throw java.io.IOException("odd samples")
                    }
                    mono?.flush()
                    mono = Mono(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), out)
                }
                else -> if (o >= 0) {
                    if (info.size > 0) {
                        val m = mono ?: throw java.io.IOException("no format")
                        d.getOutputBuffer(o)?.let { pcm(it, info, float, m) }
                        moved = SystemClock.elapsedRealtime()
                    }
                    d.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            if (SystemClock.elapsedRealtime() - moved > STUCK_MS) throw java.io.IOException("stuck")
        }
        mono?.flush()
    }

    private fun pcm(b: ByteBuffer, info: MediaCodec.BufferInfo, float: Boolean, m: Mono) {
        b.position(info.offset); b.limit(info.offset + info.size)
        b.order(ByteOrder.nativeOrder())
        if (float) { val f = b.asFloatBuffer(); while (f.hasRemaining()) m.add(f.get()) }
        else { val s = b.asShortBuffer(); while (s.hasRemaining()) m.add(s.get() / 32768f) }
    }

    /* ---------- kept beats ---------- */

    private fun dir(c: Context) = File(c.filesDir, "beats")

    /** `beats/<sha(uri|size)>.txt`; null when the song's size isn't known, as another could take its place unseen. */
    internal fun kept(c: Context, uri: String): File? {
        val size = runCatching { c.contentResolver.openAssetFileDescriptor(Uri.parse(uri), "r")?.use { it.length } }.getOrNull() ?: return null
        if (size <= 0) return null
        val sha = MessageDigest.getInstance("SHA-256").digest("$uri|$size".toByteArray())
        return File(dir(c), sha.joinToString("") { "%02x".format(it) } + ".txt")
    }

    private fun read(f: File): BeatMath.Track? = runCatching {
        if (f.isFile && f.length() <= BeatMath.MAX_TEXT) BeatMath.decode(f.readText()) else null
    }.getOrNull()

    private fun write(f: File, t: BeatMath.Track) {
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeText(BeatMath.encode(t))
            if (!tmp.renameTo(f)) tmp.delete()
            f.parentFile?.listFiles()?.sortedByDescending { it.lastModified() }?.drop(KEEP)?.forEach { it.delete() }
        }
    }
}
