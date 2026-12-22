package app.videobrowser.player.drone

import android.content.Context
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.io.File
import java.security.MessageDigest

/** 🗺 A video with where it was flown. */
data class VideoFlight(val video: VideoRef, val samples: List<FlightSample>)

/**
 * 🛩 What is known of each video's flight, one file each (docs/ROADMAP-5.md §6.6):
 * `filesDir/flight/<sha(key)>.bin` for public videos, `flight/priv/<HMAC(Dk, key)>.bin` for private
 * ones. It says where the owner has been, so it never leaves the phone: it is in no backup, no
 * library a PC or TV reads, no log. Whoever reads it says on whose behalf ([Store.Viewer]): the
 * public side never gets a private video's flight, and the 🎭 decoy PIN gets none.
 *
 * Off the main thread.
 */
object FlightStore {
    private fun dir(c: Context) = File(c.filesDir, "flight")

    internal fun nameOf(key: String) =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) } + SUFFIX
    private const val SUFFIX = ".bin"

    /** 🔒 Follows videos into and out of the private area. Under this object's lock, so a file being written is never half moved. */
    private val step = object : PrivacyShift.FileStep("flight", ::dir, ::nameOf, SUFFIX) {
        override fun becamePrivate(context: Context, keys: Set<String>) = synchronized(this@FlightStore) { super.becamePrivate(context, keys) }
        override fun becamePublic(context: Context, keys: Set<String>) = synchronized(this@FlightStore) { super.becamePublic(context, keys) }
        override fun gone(context: Context, keys: Set<String>) = synchronized(this@FlightStore) { super.gone(context, keys) }
    }

    /* ---------- reading ---------- */

    /**
     * 🗺 The flights of those of [videos] that [v] may see, for a map: public ones only unless
     * `v.private`, private ones only then, and none at all in a decoy private area. A flight known only
     * by where it began has one sample. In the order of [videos].
     */
    fun flights(c: Context, videos: Collection<VideoRef>, v: Store.Viewer): List<VideoFlight> {
        if (v.private && v.decoy) return emptyList()
        val index = Store.privateIndex()
        return videos.filter { sideOf(index, it) == v.private }.distinctBy { it.key }.mapNotNull { r ->
            val f = load(c, r.key, v.private)?.takeIf { it.samples.isNotEmpty() } ?: return@mapNotNull null
            // Hidden (or shown again) while this was reading.
            if (private(r) != v.private) null else VideoFlight(r, f.samples)
        }
    }

    /** One video's flight for [v], or null: none known, or not [v]'s to see. */
    fun flight(c: Context, video: VideoRef, v: Store.Viewer): List<FlightSample>? = flights(c, listOf(video), v).firstOrNull()?.samples

    /**
     * ℹ️ The row for a video's info ("🛩 Flight" to "4:12 in the air, up to 87 m, 1.9 km flown"), or
     * null. A private video's only with the private area open, and not by the decoy PIN.
     */
    fun info(c: Context, video: VideoRef): Pair<String, String>? {
        if (!DronePrefs.on(c)) return null
        val private = private(video)
        if (private && !(Privacy.unlocked && !Privacy.decoy)) return null
        val f = load(c, video.key, private) ?: return null
        FlightMath.summary(f.samples)?.let { return LABEL to FlightMath.say(it) }
        return if (f.has(Flight.SRT_BAD)) LABEL to "Couldn't read the flight data" else null
    }

    private const val LABEL = "🛩 Flight"

    private fun private(v: VideoRef) = Store.isPrivate(v.key) || Store.isPrivateNow(v)
    private fun sideOf(i: Store.PrivateIndex, v: VideoRef) = i.isPrivate(v.key) || i.isPrivateNow(v)

    private fun file(c: Context, key: String, private: Boolean): File? = if (private) step.privateFile(c, key) else step.publicFile(c, key)

    internal fun load(c: Context, key: String, private: Boolean): Flight? = synchronized(this) {
        runCatching { file(c, key, private)?.takeIf { it.length() in 1..FlightCodec.MAX_BYTES }?.readBytes()?.let(FlightCodec::decode) }.getOrNull()
    }

    /** All but the samples: quick, for a whole library. */
    internal fun header(c: Context, key: String, private: Boolean): Flight? = synchronized(this) {
        runCatching {
            file(c, key, private)?.takeIf { it.isFile }?.inputStream()?.use { s ->
                val b = ByteArray(FlightCodec.HEADER)
                var n = 0
                while (n < b.size) { val r = s.read(b, n, b.size - n); if (r <= 0) break; n += r }
                if (n < b.size) null else FlightCodec.header(b)
            }
        }.getOrNull()
    }

    /* ---------- writing ---------- */

    /**
     * Keeps [f] for [video], on its side of the private area. What was known from a better source stays
     * (only its stamp is brought up to date), and so does what was done with it. False when nothing could be written.
     */
    internal fun save(c: Context, video: VideoRef, f: Flight): Boolean = synchronized(this) {
        val private = private(video)
        val old = load(c, video.key, private)
        val done = (old?.flags ?: 0) and (Flight.MAIN_DONE or Flight.SUGGESTED)
        val keep = old != null && old.samples.isNotEmpty() && (f.samples.isEmpty() || f.source.code < old.source.code)
        val now = if (keep) old!!.copy(stamp = f.stamp, flags = done or (old.flags and Flight.SRT_BAD))
        else Flight(f.source, FlightMath.withSpeed(f.samples), f.stamp, done or (f.flags and Flight.SRT_BAD))
        write(c, video.key, private, now)
    }

    /** Notes that [flag] was done for [key]'s flight. */
    internal fun mark(c: Context, video: VideoRef, flag: Int) = synchronized(this) {
        val private = private(video)
        load(c, video.key, private)?.takeIf { !it.has(flag) }?.let { write(c, video.key, private, it.copy(flags = it.flags or flag)) }
    }

    private fun write(c: Context, key: String, private: Boolean, f: Flight): Boolean {
        val to = file(c, key, private) ?: return false
        val ok = runCatching {
            to.parentFile?.mkdirs()
            val tmp = File(to.parentFile, to.name + ".tmp")
            tmp.writeBytes(FlightCodec.encode(f))
            check(tmp.renameTo(to).also { if (!it) tmp.delete() })
        }.isSuccess
        // It changed sides while this was written, and its shift may have run before there was a file.
        if (Store.isPrivate(key) != private) if (private) step.becamePublic(c, setOf(key)) else step.becamePrivate(c, setOf(key))
        return ok
    }

    /**
     * 🖥 Flight data VB Desk read from an `.SRT` on the PC, as [FlightCodec] writes it (its stamp and
     * flags are not taken). The caller has checked that the device may see [video]. False: not a
     * sane flight, or drone features are off. What comes of it (Main part, suggestions) waits for [FlightTask].
     */
    fun put(c: Context, video: VideoRef, bytes: ByteArray): Boolean {
        if (!DronePrefs.on(c) || bytes.size > FlightCodec.MAX_BYTES) return false
        val f = FlightCodec.decode(bytes)?.takeIf { it.samples.isNotEmpty() } ?: return false
        // The stamp stays: the next look at the phone's own files isn't changed by this.
        val stamp = synchronized(this) { header(c, video.key, private(video))?.stamp } ?: 0
        return save(c, video, Flight(FlightSource.PC, f.samples, stamp))
    }

    /** Everything kept of these videos goes (deleted). */
    fun forget(c: Context, keys: Set<String>) = step.gone(c, keys)

    /** The public files of videos that aren't there any more go. [keys]: every public video there is, wherever its file is. */
    internal fun keepOnly(c: Context, keys: Collection<String>) = synchronized(this) {
        val names = keys.mapTo(HashSet(), ::nameOf)
        dir(c).listFiles()?.forEach { if (it.isFile && it.name !in names) it.delete() }
    }

    /** All of it goes: drone features were turned off and the owner wants nothing kept. */
    fun clear(c: Context) = synchronized(this) { dir(c).deleteRecursively(); Unit }

    /* ---------- following the videos ---------- */

    @Volatile private var app: Context? = null
    private val moved: (VideoRef, VideoRef) -> Unit = { from, to -> app?.let { relocated(it, from, to) } }

    /** ✏ Renamed or moved: the flight goes along. */
    private fun relocated(c: Context, from: VideoRef, to: VideoRef) = synchronized(this) {
        if (from.key == to.key) return
        val private = Store.isPrivate(to.key)
        for (was in listOf(private, !private)) {
            val f = load(c, from.key, was) ?: continue
            write(c, to.key, private, f)
            file(c, from.key, was)?.delete()
            return
        }
    }

    /** Once, as the app starts (after [PrivacyShift.start]). Again: nothing more. */
    @Synchronized
    fun start(context: Context) {
        if (app != null) return
        app = context.applicationContext ?: context
        PrivacyShift.register(step)
        Store.addRelocateListener(moved)
    }

    @Synchronized
    internal fun resetForTest() {
        app = null
        PrivacyShift.unregister(step)
        Store.removeRelocateListener(moved)
    }
}
