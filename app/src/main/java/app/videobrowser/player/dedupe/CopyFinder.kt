package app.videobrowser.player.dedupe

import android.content.Context
import android.content.SharedPreferences
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/** 🛩 Which videos may be a smaller copy of another (docs/ROADMAP-5.md §7.2, steps 0, 1 and 5). Pure. */
object CopyFinder {
    /** Two videos to compare. [named]: their DJI names say they are the same recording. */
    data class Candidate(val copy: VideoRef, val original: VideoRef, val named: Boolean)

    const val ALBUM_FOLDER = "DJI Album"
    private const val SMALLER = 1.4
    private const val RATIO = 0.02

    private val ALBUM = Regex("^dji_fly_(\\d{8})_(\\d{6})_(\\d+)_.*\\.(mp4|mov)$", RegexOption.IGNORE_CASE)
    private val DATED = Regex("^DJI_(\\d{14})_(\\d+)_.*\\.(mp4|mov)$", RegexOption.IGNORE_CASE)
    private val PLAIN = Regex("^DJI_(\\d+)\\.(mp4|mov)$", RegexOption.IGNORE_CASE)

    private fun short(v: VideoRef) = minOf(v.width, v.height)
    private fun pixels(v: VideoRef) = v.width.toLong() * v.height
    private fun bitrate(v: VideoRef) = if (v.durationMs > 0) v.size.toDouble() / v.durationMs else 0.0
    /** Upright or on its side: some copies are turned, others only say so. */
    private fun ratio(v: VideoRef) = maxOf(v.width, v.height).toDouble() / short(v)

    internal val originalFirst = compareByDescending<VideoRef>(::pixels).thenByDescending(::bitrate).thenBy { it.modified }.thenBy { it.uri }

    /** The original of the two first: the larger picture, then the higher bitrate, then the older file. */
    fun ordered(a: VideoRef, b: VideoRef): Pair<VideoRef, VideoRef> = if (originalFirst.compare(a, b) <= 0) a to b else b to a

    /** The same size: the same file twice, which 🧹 Kept twice is for. */
    private fun sameFile(a: VideoRef, b: VideoRef) = a.uri == b.uri || a.size == b.size

    /**
     * An album save and an original with the same time to the second and the same number.
     * [recorded]: when a video says it was filmed, as its file has it.
     */
    fun named(album: VideoRef, original: VideoRef, recorded: (VideoRef) -> String?, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val a = ALBUM.find(album.name)?.groupValues ?: return false
        val time = a[1] + a[2]
        val n = a[3].toLongOrNull() ?: return false
        DATED.find(original.name)?.groupValues?.let { return it[1] == time && it[2].toLongOrNull() == n }
        val plain = PLAIN.find(original.name)?.groupValues ?: return false
        return plain[1].toLongOrNull() == n && recorded(original)?.let { time in localTimes(it, zone) } == true
    }

    private val STAMP = DateTimeFormatter.ofPattern("uuuuMMddHHmmss")

    /** `20261220T190005.000Z` as the times it can mean here: DJI writes its own clock's time there, other cameras UTC. */
    internal fun localTimes(recorded: String, zone: ZoneId): Set<String> {
        val digits = recorded.substringBefore('.').filter { it.isDigit() }.takeIf { it.length == 14 } ?: return emptySet()
        val local = runCatching { LocalDateTime.parse(digits, STAMP).atZone(ZoneOffset.UTC).withZoneSameInstant(zone).format(STAMP) }.getOrNull()
        return setOfNotNull(digits, local)
    }

    private fun tolerance(durationMs: Long) = maxOf(1_500L, durationMs / 100)

    /** Alike in length and shape, and one clearly smaller (or saved by DJI's app). */
    fun alike(a: VideoRef, b: VideoRef): Boolean {
        if (a.durationMs <= 0 || b.durationMs <= 0 || short(a) <= 0 || short(b) <= 0) return false
        if (abs(a.durationMs - b.durationMs) > tolerance(maxOf(a.durationMs, b.durationMs))) return false
        if (abs(ratio(a) - ratio(b)) > RATIO) return false
        return maxOf(short(a), short(b)) >= SMALLER * minOf(short(a), short(b)) || a.folder == ALBUM_FOLDER || b.folder == ALBUM_FOLDER
    }

    /**
     * The pairs of [videos] (files on the phone) worth comparing, one by one as they are asked for:
     * those paired by name first, then the newest videos', the closest in length first. [wanted] leaves
     * out pairs nobody needs. In a big library there can be hundreds of thousands: never gathered in a
     * list, and none come once [stop] says so.
     *
     * [done]: videos already held against every other then there: passed over, though each other video
     * may still be held against them ([wanted] knows which have met). [finished] is told when all of a video's pairs have been asked for and
     * dealt with, so the next search can go on from there. (Pairs by name come each time: they are few.)
     */
    fun candidates(
        videos: List<VideoRef>, recorded: (VideoRef) -> String?, zone: ZoneId = ZoneId.systemDefault(), stop: () -> Boolean = { false },
        done: (VideoRef) -> Boolean = { false }, finished: (VideoRef) -> Unit = {},
        wanted: (VideoRef, VideoRef) -> Boolean = { _, _ -> true },
    ): Sequence<Candidate> = sequence {
        val all = videos.filter { it.onPhone && it.size > 0 && !it.uri.startsWith("android.resource:") }.distinctBy { it.key }
        fun pair(a: VideoRef, b: VideoRef, named: Boolean) = ordered(a, b).let { (original, copy) -> Candidate(copy, original, named) }
        val named = HashSet<Set<String>>()
        // By their number: each album save is only held against originals that can be its own.
        val originals = HashMap<Long, MutableList<VideoRef>>()
        val albums = all.filter { ALBUM.matches(it.name) }
        if (albums.isNotEmpty()) for (o in all) {
            val n = (DATED.find(o.name)?.groupValues?.get(2) ?: PLAIN.find(o.name)?.groupValues?.get(1))?.toLongOrNull() ?: continue
            originals.getOrPut(n) { ArrayList() } += o
        }
        for (a in albums) for (o in originals[ALBUM.find(a.name)!!.groupValues[3].toLongOrNull()].orEmpty()) {
            if (stop()) return@sequence
            if (!sameFile(a, o) && wanted(a, o) && named(a, o, recorded, zone) && named.add(setOf(a.key, o.key))) yield(pair(a, o, true))
        }
        val byLength = all.filter { it.durationMs > 0 }.sortedBy { it.durationMs }
        val place = HashMap<String, Int>().apply { byLength.forEachIndexed { i, v -> put(v.key, i) } }
        val rank = HashMap<String, Int>()
        val newest = byLength.sortedByDescending { it.modified }
        // Before all that aren't done: those leave a done video's pairs to whoever is new.
        newest.forEachIndexed { i, v -> rank[v.key] = if (done(v)) Int.MAX_VALUE else i }
        for ((r, a) in newest.withIndex()) {
            if (rank[a.key] == Int.MAX_VALUE) continue
            // Outwards from its own length, down and up, whichever is closer; a pair is the newer one's.
            var down = place.getValue(a.key) - 1
            var up = down + 2
            while (true) {
                if (stop()) return@sequence
                val x = byLength.getOrNull(down)?.takeIf { a.durationMs - it.durationMs <= tolerance(a.durationMs) }
                val y = byLength.getOrNull(up)?.takeIf { it.durationMs - a.durationMs <= tolerance(it.durationMs) }
                val b = if (x == null && y == null) break
                    else if (y == null || (x != null && a.durationMs - x.durationMs <= y.durationMs - a.durationMs)) { down--; x!! } else { up++; y }
                if (rank.getValue(b.key) > r && alike(a, b) && !sameFile(a, b) && (named.isEmpty() || setOf(a.key, b.key) !in named) && wanted(a, b)) yield(pair(a, b, false))
            }
            finished(a)
        }
    }
}

/**
 * 🛩 What was found out about each pair: `copies.xml` for two public videos, by their keys; a pair
 * with a private video in it apart from that, by `HMAC(Dk, key)` alone (docs/ROADMAP-5.md §7.4, §7.5).
 * Any thread.
 */
object CopyPairs {
    enum class State {
        /** The same video: offered. */
        SAME,
        /** Its clips were moved and the copy kept: offered again only once it has something new. */
        MOVED,
        /** Compared, and not the same. */
        DIFFERENT,
        /** Too dark or too plain to say: never offered. */
        UNSURE,
        /** The owner said Not the same: kept apart for good. */
        APART,
        /** Couldn't be read, [Entry.tries] times. */
        UNREAD,
    }

    /** [copy] and [original]: keys, or in the private list the names [DerivedKey.name] gives them. */
    data class Entry(
        val copy: String, val original: String, val state: State, val offsetMs: Long = 0, val tries: Int = 0,
        /** The original was read all the way through and shows all that the copy does ([KeepCheck.pictures]): only then is deleting the copy offered. */
        val whole: Boolean = false,
        /** Not [whole]: why, said of the original ("its sound isn't..."); never a name. */
        val why: String = "",
    ) {
        fun of(a: String, b: String) = (copy == a && original == b) || (copy == b && original == a)
        fun has(keys: Set<String>) = copy in keys || original in keys
        internal fun map(f: (String) -> String) = copy(copy = f(copy), original = f(original))
    }

    /** One list as it was last read, and where each pair is in it: asked for hundreds of thousands of times a night. */
    private class Kept(val text: String, val list: List<Entry>) {
        val at: Map<String, Map<String, Entry>> by lazy {
            HashMap<String, HashMap<String, Entry>>().also { m ->
                for (e in list.asReversed()) { m.getOrPut(e.copy) { HashMap() }[e.original] = e; m.getOrPut(e.original) { HashMap() }[e.copy] = e }
            }
        }
        fun find(a: String, b: String) = at[a]?.get(b)
    }
    private val kept = HashMap<String, Kept>()

    /** Of pairs found not to be the same, this many are remembered (the newest found): the rest are looked at again some night. */
    internal const val MOST = 3_000
    private fun few(l: List<Entry>): List<Entry> {
        val over = l.count { it.state == State.DIFFERENT || it.state == State.UNSURE } - MOST
        if (over <= 0) return l
        var n = 0
        return l.filterNot { (it.state == State.DIFFERENT || it.state == State.UNSURE) && n++ < over }
    }

    private const val PAIRS = "pairs"
    private const val DK = "dk"
    private val lock = Any()
    private fun public(c: Context): SharedPreferences = c.getSharedPreferences("copies", Context.MODE_PRIVATE)
    private fun private(c: Context): SharedPreferences = c.getSharedPreferences("copies_private", Context.MODE_PRIVATE)

    private val names = HashMap<String, String>()
    private var namedBy: String? = null

    /** [DerivedKey.name], remembered (asked for the whole library). Null: this phone can keep no `Dk`, so nothing private is kept. */
    fun name(c: Context, key: String): String? = synchronized(lock) {
        val id = DerivedKey.id(c) ?: return null
        if (id != namedBy || names.size > 20_000) { names.clear(); namedBy = id }
        names[key] ?: DerivedKey.name(c, key)?.also { names[key] = it }
    }

    fun publicPairs(c: Context): List<Entry> = publicKept(c).list
    private fun publicKept(c: Context): Kept = synchronized(lock) { read("public", public(c)) }

    fun privatePairs(c: Context): List<Entry> = privateKept(c)?.list.orEmpty()
    private fun privateKept(c: Context): Kept? = synchronized(lock) {
        val p = private(c)
        // Named with a key that's gone: nothing in there can be found again.
        if (!p.contains(PAIRS) || p.getString(DK, null) != DerivedKey.id(c)) null else read("private", p)
    }

    private fun savePublic(c: Context, l: List<Entry>) { public(c).edit().putString(PAIRS, encode(few(l))).commit() }
    private fun savePrivate(c: Context, l: List<Entry>) { private(c).edit().putString(PAIRS, encode(few(l))).putString(DK, DerivedKey.id(c)).commit() }

    /** What is known of these two videos (by their keys), wherever it's kept. */
    fun find(c: Context, a: String, b: String): Entry? = synchronized(lock) {
        publicKept(c).find(a, b)?.let { return it }
        val l = privateKept(c)
        if (l == null || l.list.isEmpty()) return null
        val x = name(c, a) ?: return null
        val y = name(c, b) ?: return null
        l.find(x, y)?.map { if (it == x) a else b }
    }

    /** Keeps [e] (with the videos' keys) where it belongs: with the private ones when either is private now. */
    fun put(c: Context, e: Entry) { synchronized(lock) {
        publicPairs(c).let { l -> if (l.any { it.of(e.copy, e.original) }) savePublic(c, l.filterNot { it.of(e.copy, e.original) }) }
        val old = privatePairs(c)
        if (old.isNotEmpty()) {
            val x = name(c, e.copy); val y = name(c, e.original)
            if (x != null && y != null && old.any { it.of(x, y) }) savePrivate(c, old.filterNot { it.of(x, y) })
        }
        if (isPrivate(e)) { toPrivate(c, listOf(e)); return }
        savePublic(c, publicPairs(c) + e)
        // Hidden while it was being written: its privacy shift may have come before it.
        if (isPrivate(e)) becamePrivate(c, setOf(e.copy, e.original))
    } }

    private fun isPrivate(e: Entry) = Store.isPrivate(e.copy) || Store.isPrivate(e.original)

    private fun toPrivate(c: Context, l: List<Entry>) {
        val named = l.mapNotNull { e ->
            val x = name(c, e.copy); val y = name(c, e.original)
            if (x == null || y == null) null else e.copy(copy = x, original = y)
        }
        if (named.isNotEmpty()) savePrivate(c, privatePairs(c).filterNot { o -> named.any { it.of(o.copy, o.original) } } + named)
    }

    /* ---------- a video changes sides, is renamed or goes ---------- */

    fun becamePrivate(c: Context, keys: Set<String>) { synchronized(lock) {
        val (go, stay) = publicPairs(c).partition { it.has(keys) }
        if (go.isEmpty()) return
        // The private ones first: stopped in between, the next start does the rest.
        toPrivate(c, go)
        savePublic(c, stay)
    } }

    /** Pairs of two of [public]'s videos that are still kept with the private ones come back. */
    fun becamePublic(c: Context, public: Set<String>) { synchronized(lock) {
        val l = privatePairs(c)
        if (l.isEmpty()) return
        val byName = HashMap<String, String>()
        for (k in public) if (!Store.isPrivate(k)) name(c, k)?.let { byName[it] = k }
        val (go, stay) = l.partition { it.copy in byName && it.original in byName }
        if (go.isEmpty()) return
        val back = go.map { e -> e.map { byName.getValue(it) } }
        savePublic(c, publicPairs(c).filterNot { o -> back.any { it.of(o.copy, o.original) } } + back)
        savePrivate(c, stay)
    } }

    /** ✏ The video [from] is now [to]. */
    fun renamed(c: Context, from: String, to: String) { synchronized(lock) {
        if (from == to) return
        val l = privatePairs(c)
        if (l.isNotEmpty()) {
            val x = name(c, from); val y = name(c, to)
            if (x != null && y != null && l.any { it.has(setOf(x)) }) savePrivate(c, l.map { e -> e.map { if (it == x) y else it } }.filter { it.copy != it.original })
        }
        val (hit, stay) = publicPairs(c).partition { it.has(setOf(from)) }
        if (hit.isEmpty()) return
        val (hide, show) = hit.map { e -> e.map { if (it == from) to else it } }.filter { it.copy != it.original }.partition(::isPrivate)
        toPrivate(c, hide)
        savePublic(c, stay + show)
    } }

    fun gone(c: Context, keys: Set<String>) { synchronized(lock) {
        publicPairs(c).let { l -> if (l.any { it.has(keys) }) savePublic(c, l.filterNot { it.has(keys) }) }
        val l = privatePairs(c)
        if (l.isEmpty()) return
        val x = keys.mapNotNullTo(HashSet()) { name(c, it) }
        if (l.any { it.has(x) }) savePrivate(c, l.filterNot { it.has(x) })
    } }

    /** Pairs of videos no longer in the library go; what the owner said stays while either is there. [library]: every public key. */
    fun prune(c: Context, library: Set<String>) { synchronized(lock) {
        val l = publicPairs(c)
        val stay = l.filter { if (it.state == State.APART) it.has(library) else it.copy in library && it.original in library }
        if (stay.size != l.size) savePublic(c, stay)
    } }

    private fun encode(l: List<Entry>) = JSONArray().apply {
        l.forEach { e -> put(JSONObject().put("c", e.copy).put("o", e.original).put("s", e.state.name).put("d", e.offsetMs).put("t", e.tries).put("all", e.whole).put("y", e.why)) }
    }.toString()

    /** What can't be read is left out. */
    private fun read(which: String, p: SharedPreferences): Kept {
        val text = p.getString(PAIRS, null) ?: "[]"
        kept[which]?.takeIf { it.text === text || it.text == text }?.let { return it }
        return Kept(text, parse(text)).also { kept[which] = it }
    }

    private fun parse(text: String): List<Entry> {
        val a = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            runCatching { a.getJSONObject(i).let { Entry(it.getString("c"), it.getString("o"), State.valueOf(it.getString("s")), it.optLong("d"), it.optInt("t"), it.optBoolean("all"), it.optString("y")) } }.getOrNull()
        }
    }

    /* ---------- how far the search has come ---------- */

    /**
     * On which night each video was last held against every other ([done]), since which night each has
     * been there all along ([since]), and how many nights one that couldn't be read was tried ([bad]):
     * two have met when the one was there on the other's night. By [nameOf] alone, public or private: nothing in it says which video, or on
     * which side. Kept from night to night, so that each goes on where the last one stopped.
     */
    class Progress {
        var night = 0
        val done = HashMap<String, Int>()
        val since = HashMap<String, Int>()
        val bad = HashMap<String, Int>()

        /** A new night, with these videos to look at. [all]: Android shows every video, so one that isn't here is gone. */
        fun begin(here: Set<String>, all: Boolean) {
            night++
            since.keys.retainAll(here)
            for (n in here) since.getOrPut(n) { night }
            if (all) { done.keys.retainAll(here); bad.keys.retainAll(here) }
        }
        fun met(a: String, b: String) = after(a, b) || after(b, a)
        private fun after(a: String, b: String): Boolean { return (done[a] ?: return false) >= (since[b] ?: return false) }
    }

    /** What [Progress] calls a video: enough of its [name]. */
    fun nameOf(c: Context, key: String): String? = name(c, key)?.take(16)

    private const val SEARCH = "search"
    private fun search(c: Context) = c.getSharedPreferences("copies_search", Context.MODE_PRIVATE)

    /** Null: this phone can keep no `Dk`, so nothing is remembered. */
    fun progress(c: Context): Progress? = synchronized(lock) {
        val id = DerivedKey.id(c) ?: return null
        val p = search(c)
        val out = Progress()
        if (p.getString(DK, null) == id) runCatching {
            val o = JSONObject(p.getString(SEARCH, "{}")!!)
            out.night = o.getInt("night")
            for ((k, m) in listOf("done" to out.done, "since" to out.since, "bad" to out.bad)) o.getJSONObject(k).let { b -> b.keys().forEach { m[it] = b.getInt(it) } }
        }
        out
    }

    fun saveProgress(c: Context, g: Progress) { synchronized(lock) {
        search(c).edit().putString(SEARCH, JSONObject().put("night", g.night).put("done", JSONObject(g.done.toMap())).put("since", JSONObject(g.since.toMap())).put("bad", JSONObject(g.bad.toMap())).toString())
            .putString(DK, DerivedKey.id(c)).commit()
    } }

    internal fun resetForTest(c: Context) { synchronized(lock) {
        names.clear(); namedBy = null; kept.clear()
        search(c).edit().clear().commit()
        public(c).edit().clear().commit(); private(c).edit().clear().commit()
    } }
}

/** 🖼 Each video's key-frame prints, kept so they are read once: `filesDir/phash/` (docs/ROADMAP-5.md §7.4). */
internal object PrintFiles : PrivacyShift.FileStep(
    "picture prints", { File(it.filesDir, "phash") },
    { key -> MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) } + ".txt" }, ".txt",
) {
    /** [durationMs], [width] and [height] as read from the file, for a private video whose record says nothing of them. */
    class Prints(val durationMs: Long, val width: Int, val height: Int, val frames: List<PHashMath.Print?>)

    private fun file(c: Context, key: String) = if (Store.isPrivate(key)) privateFile(c, key) else publicFile(c, key)

    fun load(c: Context, key: String): Prints? = runCatching {
        val l = file(c, key)!!.readLines()
        val (d, w, h) = l[0].split(' ')
        Prints(d.toLong(), w.toInt(), h.toInt(), l.getOrElse(1) { "" }.split(',').filter { it.isNotEmpty() }.map { s ->
            if (s == "-") null else PHashMath.Print(java.lang.Long.parseUnsignedLong(s.trimEnd('w'), 16), s.endsWith('w'))
        })
    }.getOrNull()

    fun save(c: Context, key: String, p: Prints) {
        val f = file(c, key) ?: return
        val public = f == publicFile(c, key)
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText("${p.durationMs} ${p.width} ${p.height}\n" + p.frames.joinToString(",") { if (it == null) "-" else java.lang.Long.toHexString(it.bits) + if (it.weak) "w" else "" })
            if (!tmp.renameTo(f)) tmp.delete()
        }
        // Hidden while it was being written.
        if (public && Store.isPrivate(key)) becamePrivate(c, setOf(key))
    }

    /** Public prints of videos no longer in the library go. */
    fun keepOnly(c: Context, keys: Set<String>) {
        val keep = keys.mapTo(HashSet()) { publicFile(c, it).name }
        File(c.filesDir, "phash").listFiles()?.forEach { if (it.isFile && it.name !in keep) it.delete() }
    }
}
