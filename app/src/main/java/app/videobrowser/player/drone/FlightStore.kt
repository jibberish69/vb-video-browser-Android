package app.videobrowser.player.drone

import android.content.Context
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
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
    internal val files = SideFiles("flight", ".bin", FlightCodec.MAX_BYTES.toLong(), ::merged)

    internal fun sha(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
    internal fun nameOf(key: String) = files.nameOf(key)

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

    internal fun load(c: Context, key: String, private: Boolean): Flight? = files.read(c, key, private)?.let(FlightCodec::decode)
    internal fun load(c: Context, video: VideoRef): Flight? = files.now(video)?.let { load(c, it.key, it.private) }
    internal fun header(c: Context, video: VideoRef): Flight? = files.now(video)?.let { header(c, it.key, it.private) }

    /** All but the samples: quick, for a whole library. */
    internal fun header(c: Context, key: String, private: Boolean): Flight? = synchronized(files) {
        runCatching {
            files.file(c, key, private)?.takeIf { it.isFile }?.inputStream()?.use { s ->
                val b = ByteArray(FlightCodec.HEADER)
                var n = 0
                while (n < b.size) { val r = s.read(b, n, b.size - n); if (r <= 0) break; n += r }
                if (n < b.size) null else FlightCodec.header(b)
            }
        }.getOrNull()
    }

    /* ---------- writing ---------- */

    /** What the better source said ([a]'s, when they are equal), with what was done with either. */
    private fun better(a: Flight, b: Flight): Flight {
        val best = if (b.samples.isNotEmpty() && (a.samples.isEmpty() || b.source.code > a.source.code)) b else a
        return best.copy(stamp = a.stamp, flags = ((a.flags or b.flags) and DONE) or (best.flags and Flight.SRT_BAD))
    }
    private const val DONE = Flight.MAIN_DONE or Flight.SUGGESTED

    /** Two videos' files that come together (an extra copy deleted onto the one kept, say). */
    private fun merged(a: ByteArray, b: ByteArray): ByteArray {
        val x = FlightCodec.decode(a) ?: return b
        return FlightCodec.encode(better(x, FlightCodec.decode(b) ?: return a))
    }

    /**
     * Keeps [f] for [video], under what it's called now and on its side of the private area, or not at
     * all. What was known from a better source stays (only its stamp is brought up to date, unless
     * [sameStamp]), and so does what was done with it. False when nothing could be kept.
     */
    internal fun save(c: Context, video: VideoRef, f: Flight, sameStamp: Boolean = false): Boolean = files.edit(c, video) { was ->
        val old = was?.let(FlightCodec::decode)
        val new = Flight(f.source, FlightMath.withSpeed(f.samples), f.stamp, f.flags and Flight.SRT_BAD)
        val next = if (old == null) new else better(new, old)
        FlightCodec.encode(if (sameStamp) next.copy(stamp = old?.stamp ?: 0) else next)
    }

    /** Notes that [flag] was done for [video]'s flight. */
    internal fun mark(c: Context, video: VideoRef, flag: Int) {
        files.edit(c, video) { was -> was?.let(FlightCodec::decode)?.takeIf { !it.has(flag) }?.let { FlightCodec.encode(it.copy(flags = it.flags or flag)) } }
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
        return save(c, video, Flight(FlightSource.PC, f.samples), sameStamp = true)
    }

    /** Everything kept of these videos goes (deleted). */
    fun forget(c: Context, keys: Set<String>) { files.forget(c, keys); DroneNames.files.forget(c, keys) }

    /** The public files of videos that aren't there any more go. [keys]: every public video there is, wherever its file is. */
    internal fun keepOnly(c: Context, keys: Collection<String>) { files.keepOnly(c, keys); DroneNames.files.keepOnly(c, keys) }
    internal fun anyPublic(c: Context) = files.anyPublic(c) || DroneNames.files.anyPublic(c)

    /** All of it goes: drone features were turned off and the owner wants nothing kept. (What a video was called stays: no flight.) */
    fun clear(c: Context) = files.clear(c)

    /* ---------- following the videos ---------- */

    /** Once, as the app starts (after [app.videobrowser.player.data.PrivacyShift.start]). Again: nothing more. */
    @Synchronized
    fun start(context: Context) {
        val c = context.applicationContext ?: context
        files.start(c)
        DroneNames.files.start(c)
        FlightTask.watch(c)
    }

    @Synchronized
    internal fun resetForTest() {
        files.resetForTest()
        DroneNames.files.resetForTest()
    }
}
