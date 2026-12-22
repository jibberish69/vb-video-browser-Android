package app.videobrowser.player.reel

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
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
        return try {
            Waiting.run(uri, stop) { w -> listenTo(c, uri, keep, w) } ?: Answer.Stopped
        } catch (_: Exception) {
            if (stop()) Answer.Stopped else Answer.Unusable
        }
    }

    private fun listenTo(c: Context, uri: String, keep: Boolean, w: Waiting.Work): Answer {
        val file = if (keep) kept(c, uri, w.signal) else null
        file?.let(::read)?.let { return Answer.Found(it) }
        return try {
            var out = BeatMath.Listener()
            val by = listen
            if (by != null) by(c, uri, out, w::stopped)
            else if (!wav(c, uri, out, w.signal, w::stopped)) { out = BeatMath.Listener(); platform(c, uri, out, w.signal, w::stopped) }
            if (w.stopped()) return Answer.Stopped
            if (out.durationMs <= 0) return Answer.Unusable
            // From here on it only counts: nobody else is waited for.
            w.counting()
            val t = out.finish()
            if (w.stopped()) return Answer.Stopped
            file?.let { write(it, t) }
            Answer.Found(t)
        } catch (_: OutOfMemoryError) {
            Answer.Unusable
        }
    }

    private fun open(c: Context, uri: String, signal: CancellationSignal?) =
        c.contentResolver.openAssetFileDescriptor(Uri.parse(uri), "r", signal) ?: throw java.io.IOException("no file")

    /** A WAV file, read without a decoder. False when it isn't one, or one of a kind [WavReader] doesn't read. */
    private fun wav(c: Context, uri: String, out: BeatMath.Listener, signal: CancellationSignal, stop: () -> Boolean): Boolean =
        BufferedInputStream(open(c, uri, signal).createInputStream()).use { i ->
            i.mark(16)
            val head = ByteArray(12)
            var n = 0
            while (n < 12) { val r = i.read(head, n, 12 - n); if (r <= 0) break; n += r }
            if (n < 12 || !WavReader.isWav(head)) return false
            i.reset()
            try { WavReader.read(i, out, stop); true } catch (e: WavReader.Refused) { if (stop()) throw Halted(); false }
        }

    /** Anything Android can decode. */
    internal fun platform(c: Context, uri: String, out: BeatMath.Listener, signal: CancellationSignal? = null, stop: () -> Boolean) {
        val x = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            open(c, uri, signal).use { x.setDataSource(it) }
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
    private fun kept(c: Context, uri: String, signal: CancellationSignal): File? {
        val size = runCatching { open(c, uri, signal).use { it.length } }.getOrNull() ?: return null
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

/**
 * ⏳ Work on a file that another app hands over. A cloud app may take as long as it likes, or never
 * answer, and need not hear of being cancelled: the work is done on a thread of its own, which is
 * told to stop and, if it can't be, left behind, so a night task or a screen never hangs with it.
 */
internal object Waiting {
    /** Given up on after this long without a sign of life. */
    private const val SILENT_MS = 30_000L
    /** How long work told to stop has to end by itself. */
    private const val GRACE_MS = 1_000L
    /** For tests. */
    @Volatile var silentMs = SILENT_MS

    /** What was left behind and still hangs: not begun a second time, or each night would leave one more. */
    private val left = HashSet<String>()

    private fun now() = System.nanoTime() / 1_000_000

    class Work {
        val signal = CancellationSignal()
        @Volatile private var halted = false
        @Volatile private var seen = now()
        /** Asked now and then by the work: a sign of life, and whether it is to end. */
        fun stopped(): Boolean { if (seen != Long.MAX_VALUE) seen = now(); return halted }
        /** Nothing of another app's is waited for any more. */
        fun counting() { seen = Long.MAX_VALUE }
        internal fun silent(ms: Long) = seen != Long.MAX_VALUE && now() - seen > ms
        internal fun halt() { halted = true; runCatching { signal.cancel() } }
    }

    /** [f]'s answer; null once [stop] is true. Throws what [f] throws, or when [f] hangs. [key]: the file. */
    fun <T : Any> run(key: String, stop: () -> Boolean, f: (Work) -> T): T? {
        if (stop()) return null
        synchronized(left) { if (key in left) throw java.io.IOException("still hangs") }
        val w = Work()
        val ended = CountDownLatch(1)
        var out: Result<T>? = null
        Thread({
            out = runCatching { f(w) }
            synchronized(left) { ended.countDown(); left.remove(key) }
        }, "vb-reel-file").apply { isDaemon = true; start() }
        while (!ended.await(50, TimeUnit.MILLISECONDS)) {
            val stopped = stop()
            if (!stopped && !w.silent(silentMs)) continue
            w.halt()
            if (!ended.await(GRACE_MS, TimeUnit.MILLISECONDS)) synchronized(left) { if (ended.count > 0) left += key }
            if (stopped) return null
            throw java.io.IOException("no answer")
        }
        return if (stop()) null else out!!.getOrThrow()
    }

    internal fun resetForTest() { silentMs = SILENT_MS; synchronized(left) { left.clear() } }

    /** Android's own providers of files that are on this phone. */
    private val here = setOf("com.android.externalstorage.documents", "com.android.providers.media.documents", "com.android.providers.downloads.documents")

    /** Can opening [uri] make another app download it? Only Android's own providers (and VB Player's) are known not to. */
    fun mayDownload(c: Context, uri: String): Boolean {
        val u = Uri.parse(uri)
        if (u.scheme != "content") return false
        val by = u.authority.orEmpty()
        // The photo picker's part of the gallery shows cloud pictures too.
        if (by == "media") return u.pathSegments.firstOrNull()?.startsWith("picker") == true
        return by !in here && !by.startsWith(c.packageName + ".")
    }

    /** Is the phone on a network that is paid by the amount (mobile data, as a rule)? */
    fun metered(c: Context): Boolean = runCatching {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
    }.getOrDefault(true)
}
