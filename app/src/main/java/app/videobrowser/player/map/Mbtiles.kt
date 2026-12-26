package app.videobrowser.player.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.LruCache
import app.videobrowser.player.reel.Waiting
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 🖼 A map background the owner picked: an `.mbtiles` file (a SQLite database of PNG, JPEG or WebP squares). The file is
 * anyone's, so SQLite never sees it: [SqliteReader] looks its squares up, with a time limit and an upper size for
 * everything, and what a file may be is only what map packs are: a table of squares, or a view that joins
 * two tables so that equal ones are kept once. A damaged file only means no picture. Nothing about it, nor which
 * squares are looked at, is logged. One thread at a time, never the main one.
 */
class Mbtiles private constructor(private val db: SqliteReader) : Closeable {
    /** In plain words for the owner. */
    class Unusable(message: String) : Exception(message)
    /** A question took longer than it may. */
    class Slow : Exception()

    var name = ""; private set
    /** Who made the map, to be named on it. */
    var credit = ""; private set
    var minZoom = 0; private set
    var maxZoom = 0; private set
    /** What part of the world it covers, if it says so. */
    var box: MercatorMath.Box? = null; private set

    private class Part(val type: String, val table: String, val root: Int, val sql: String?)

    private fun <T> ask(f: () -> T): T = try { db.ask(f) } catch (_: SqliteReader.Slow) { throw Slow() }

    /** Column [c] of [t]'s row [r]: a table without row numbers keeps those of its key first. */
    private fun value(t: MapSchema.Table, r: SqliteReader.Row, c: Int, most: Int): Any? {
        if (c == t.rowId) return r.id
        val k = t.key ?: return r.value(c, most)
        val i = k.indexOf(c)
        return r.value(if (i >= 0) i else k.size + t.columns.indices.count { it < c && it !in k }, most)
    }

    /** Finds a row of one table by some of its columns, the quickest way there is. */
    private inner class Finder(val root: Int, val table: MapSchema.Table, by: List<Int>, indexes: List<Pair<List<Int>, Int>>) {
        /** Page, and for each of its first columns which of the asked ones it is. */
        private val index: Pair<Int, List<Int>>?
        private val own: List<Int>?
        private val id = table.rowId >= 0 && by == listOf(table.rowId)
        /** No index: which row each key is in, for a small map only. */
        private val listed: Map<List<Any?>, Any>?
        val byZoom: Int?

        init {
            fun order(c: List<Int>) = if (c.size >= by.size && c.take(by.size).toSet() == by.toSet()) c.take(by.size).map(by::indexOf) else null
            own = table.key?.let(::order)
            // (Without row numbers an index leads to the table's key instead: no map pack has that, so it isn't read.)
            index = if (id || own != null || table.key != null) null else indexes.firstNotNullOfOrNull { (c, page) -> order(c)?.let { page to it } }
            byZoom = if (by.size == 3) (if (own?.first() == 0) root else index?.takeIf { it.second.first() == 0 }?.first) else null
            listed = if (id || own != null || index != null) null else HashMap<List<Any?>, Any>().also { m ->
                if (table.key != null) throw Slow()
                var long = 0L
                ask { db.each(root, true) { r ->
                    val k = by.map { word(value(r, it)) }
                    long += k.sumOf { (it as? String)?.length ?: 0 }
                    if (m.size >= MAX_LISTED || long > MAX_WORDS) throw Slow()
                    m.putIfAbsent(k, r.id); true
                } }
            }
        }

        fun find(key: List<Any?>): SqliteReader.Row? = when {
            key.any { it == null || it === SqliteReader.TOO_LONG } -> null
            id -> (key[0] as? Long)?.let { db.byId(root, it) }
            own != null -> db.byKey(root, own.map { key[it] })
            index != null -> db.byKey(index.first, index.second.map { key[it] })?.let { e -> (e.value(e.columns - 1) as? Long)?.let { db.byId(root, it) } }
            else -> (listed!![key.map(::word)] as? Long)?.let { db.byId(root, it) }
        }

        fun value(r: SqliteReader.Row, c: Int, most: Int = SqliteReader.MAX_KEY): Any? = value(table, r, c, most)
        private fun word(v: Any?): Any? = when (v) { is SqliteReader.Text -> "t" + String(v.b, Charsets.ISO_8859_1); is ByteArray -> "b" + String(v, Charsets.ISO_8859_1); else -> v }
    }

    /** Where the squares' numbers are (zoom, column, row), and where the pictures: the same table, or another with an equal column. */
    private lateinit var places: Finder
    private lateinit var numbers: List<Int>
    private var pictures: Finder? = null
    private var link = 0
    /** Which of the three numbers this file keeps as words ("7"). */
    private var worded = listOf(false, false, false)
    private var data = 0

    private fun check() {
        val parts = HashMap<String, Part>(); val indexes = ArrayList<Part>()
        ask {
            var n = 0
            db.each(1, true) { r ->
                if (++n > MAX_PARTS) throw Unusable(ODD)
                val name = r.text(1)?.lowercase()
                if (name != null) {
                    val p = Part(r.text(0) ?: "", r.text(2)?.lowercase() ?: "", (r.value(3) as? Long)?.toInt() ?: 0, r.text(4, MAX_SQL))
                    if (p.type == "index") { if (p.sql != null || r.value(4) == null) indexes += p } else parts[name] = p
                }
                true
            }
        }
        /** Table [name], with its indexes. */
        fun table(name: String): Pair<Part, MapSchema.Table> {
            val p = parts[name]?.takeIf { it.type == "table" } ?: throw Unusable(ODD)
            return p to (p.sql?.let(MapSchema::table) ?: throw Unusable(ODD))
        }
        fun finder(name: String, by: List<String>): Finder {
            val (p, t) = table(name)
            fun col(c: String) = t.columns.indexOf(c).also { if (it < 0) throw Unusable(ODD) }
            // Those SQLite made by itself have no text: they are the table's PRIMARY KEY and UNIQUE ones, in order.
            val unnamed = indexes.filter { it.table == name && it.sql == null }.map { it.root }
            val l = (if (unnamed.size == t.unique.size) t.unique.zip(unnamed) else emptyList()) +
                indexes.filter { it.table == name && it.sql != null }.mapNotNull { i -> MapSchema.index(i.sql!!)?.map(t.columns::indexOf)?.takeIf { c -> c.none { it in t.folded } }?.let { it to i.root } }
            return Finder(p.root, t, by.map(::col), l)
        }
        val tiles = parts["tiles"] ?: throw Unusable(NOT_A_MAP)
        val picture: Finder
        if (tiles.type == "view") {
            val v = tiles.sql?.let(MapSchema::view) ?: throw Unusable(ODD)
            val has = v.tables.map { table(it).second.columns }
            fun source(c: String): Pair<Int, String> {
                val (t, n) = v.from[c] ?: throw Unusable(ODD)
                return (t ?: has.indices.singleOrNull { n in has[it] } ?: throw Unusable(ODD)) to n
            }
            val at = ASKED.map(::source)
            val first = at[0].first
            if (at.any { it.first != first }) throw Unusable(ODD)
            places = finder(v.tables[first], at.map { it.second })
            numbers = at.map { places.table.columns.indexOf(it.second) }
            val d = source("tile_data")
            if (d.first != first) {
                val (a, b) = v.join ?: throw Unusable(ODD)
                link = places.table.columns.indexOf(if (first == 0) a else b)
                pictures = finder(v.tables[d.first], listOf(if (first == 0) b else a))
            }
            picture = pictures ?: places
            data = picture.table.columns.indexOf(d.second)
        } else {
            places = finder("tiles", ASKED)
            numbers = ASKED.map(places.table.columns::indexOf)
            picture = places
            data = picture.table.columns.indexOf("tile_data")
        }
        if (link < 0 || data < 0) throw Unusable(ODD)

        val meta = HashMap<String, String>()
        try {
            table("metadata").let { (p, t) ->
                val k = t.columns.indexOf("name"); val v = t.columns.indexOf("value")
                if (k >= 0 && v >= 0) ask {
                    var n = 0
                    db.each(p.root, t.key == null) { r ->
                        val key = words(string(value(t, r, k, SqliteReader.MAX_KEY)), 40).lowercase()
                        if (key in KNOWN) string(value(t, r, v, 4_000))?.let { meta[key] = it }
                        ++n < 200
                    }
                }
            }
        } catch (_: Unusable) { } catch (_: SqliteReader.Bad) { }
        name = words(meta["name"], 60)
        credit = words(meta["attribution"], 120)
        // A picture among the first squares, to see that there are any: one alone may be missing, or odd.
        var zoom: Long? = null; var rows = 0; var big = false
        ask {
            db.each(places.root, places.table.key == null) { r ->
                val v = picked(r)
                if (v === SqliteReader.TOO_LONG) big = true
                else if (v is ByteArray && picture(v)) {
                    val at = numbers.map { places.value(r, it) }
                    // (Numbers this wouldn't find again: "07", "seven".)
                    if (at.any { whole(it) == null || it is SqliteReader.Text && string(it) != whole(it).toString() }) throw Unusable(ODD)
                    zoom = whole(at[0]); worded = at.map { it is SqliteReader.Text }
                }
                zoom == null && ++rows < MOST_LOOKED
            }
        }
        val z = zoom ?: throw Unusable(when {
            rows == 0 -> "There is no map in that file."
            big -> "The squares of that map are too big: 1 MB each is the most."
            meta["format"]?.lowercase() == "webp" && !webp -> "That map is made of WebP pictures, which aren't safe to open with this phone's version of Android. Pick one made of PNG or JPEG."
            meta["format"]?.lowercase() in setOf("png", "jpg", "jpeg", "webp") -> DAMAGED
            else -> "That map isn't made of PNG, JPEG or WebP pictures. Pick a raster map (not a vector one)."
        })
        fun level(s: String?) = s?.trim()?.toIntOrNull()?.takeIf { it in 0..MAX_LEVEL }
        val a = level(meta["minzoom"]); val b = level(meta["maxzoom"])
        if (a != null && b != null && a <= b && z in a..b) { minZoom = a; maxZoom = b }
        else ask {
            var low: Long? = null; var high: Long? = null
            fun seen(z: Long?) { if (z != null) { low = minOf(z, low ?: z); high = maxOf(z, high ?: z) } }
            val by = places.byZoom
            when {
                by == null -> db.each(places.root, places.table.key == null) { r -> seen(whole(places.value(r, numbers[0]))); true }
                // (As words, "10" is before "9".)
                worded[0] -> for (n in 0L..MAX_LEVEL) if (db.byKey(by, listOf(number(n, 0))) != null) seen(n)
                else -> { seen(whole(db.edge(by, false)?.value(0))); seen(whole(db.edge(by, false, last = true)?.value(0))) }
            }
            minZoom = (low ?: 0L).coerceIn(0L, MAX_LEVEL.toLong()).toInt()
            maxZoom = (high ?: 0L).coerceIn(minZoom.toLong(), MAX_LEVEL.toLong()).toInt()
        }
        box = meta["bounds"]?.split(',')?.mapNotNull { it.trim().toDoubleOrNull()?.takeIf(Double::isFinite) }?.takeIf { it.size == 4 }?.let { (w, s, e, n) ->
            if (w !in -180.0..180.0 || e !in -180.0..180.0 || s !in -90.0..90.0 || n !in -90.0..90.0 || s >= n || w == e) null
            else MercatorMath.x(w).let { MercatorMath.Box(it, MercatorMath.y(n), MercatorMath.x(e).let { r -> if (r < it) r + 1 else r }, MercatorMath.y(s)) }
        }
    }
    private fun string(v: Any?): String? = when (v) { is SqliteReader.Text -> String(v.b, db.charset); is Long, is Double -> v.toString(); else -> null }

    /** A whole number, however it is written. */
    private fun whole(v: Any?): Long? = when (v) { is Long -> v; is Double -> v.toLong().takeIf { it.toDouble() == v }; is SqliteReader.Text -> string(v)?.trim()?.toLongOrNull(); else -> null }
    private fun words(n: Long) = SqliteReader.Text(n.toString().toByteArray(db.charset))
    /** [n] as this file has its number [i]. */
    private fun number(n: Long, i: Int): Any = if (worded[i]) words(n) else n

    /** What [r], a row of [places], has for a picture. */
    private fun picked(r: SqliteReader.Row): Any? {
        val p = pictures ?: return places.value(r, data, MAX_TILE)
        val id = places.value(r, link)
        // 7 in one table may be "7" in the other: SQLite takes them for the same.
        val there = p.find(listOf(id)) ?: whole(id)?.let { n -> p.find(listOf(if (id is SqliteReader.Text) n else words(n))) } ?: return null
        return p.value(there, data, MAX_TILE)
    }

    /** Square [x], [y] (counted from the north) at zoom [z] as its file has it, or null when it has none that is sane. */
    fun tile(z: Int, x: Int, y: Int): ByteArray? {
        if (z !in minZoom..maxZoom || x !in 0 until (1 shl z) || y !in 0 until (1 shl z)) return null
        // The rows are counted from the south.
        return ask { places.find(listOf(number(z.toLong(), 0), number(x.toLong(), 1), number(((1 shl z) - 1 - y).toLong(), 2)))?.let(::picked) as? ByteArray }?.takeIf(::picture)
    }

    override fun close() = db.close()

    companion object {
        /** No map's square is bigger. */
        const val MAX_TILE = 1024 * 1024
        const val MAX_LEVEL = 24
        const val MAX_SIDE = 2048
        @Volatile internal var timeLimitMs = 2_000L
        private const val MAX_PARTS = 200
        private const val MAX_SQL = 8_000
        /** A map without an index: more squares than this aren't gone through. */
        private const val MAX_LISTED = 50_000
        private const val MAX_WORDS = 8L * 1024 * 1024
        /** So many of the first squares are looked at for a picture. */
        private const val MOST_LOOKED = 200
        /** Before this a WebP picture could take over the app that shows it (CVE-2023-4863): no limit of ours helps there. */
        @Volatile internal var patched: () -> Boolean = { android.os.Build.VERSION.SECURITY_PATCH >= "2023-10-06" }
        private val webp get() = patched()
        private val ASKED = listOf("zoom_level", "tile_column", "tile_row")
        private val KNOWN = setOf("name", "attribution", "format", "minzoom", "maxzoom", "bounds")
        internal const val NOT_A_MAP = "That isn't an .mbtiles map."
        internal const val DAMAGED = "That map file is damaged."
        internal const val ODD = "That file isn't made the way map files are, so VB Player doesn't open it."

        /** Throws [Unusable]. */
        fun open(f: File): Mbtiles {
            val head = ByteArray(16)
            if (runCatching { RandomAccessFile(f, "r").use { it.readFully(head) } }.isFailure || !SqliteReader.isDatabase(head)) throw Unusable(NOT_A_MAP)
            val db = try { SqliteReader(f) { timeLimitMs } } catch (_: Exception) { throw Unusable(DAMAGED) }
            try { return Mbtiles(db).also { it.check() } }
            catch (e: Unusable) { db.close(); throw e }
            catch (_: Slow) { db.close(); throw Unusable("That map file is too slow to read. It may have no index.") }
            catch (_: Throwable) { db.close(); throw Unusable(DAMAGED) }
        }

        private fun picture(b: ByteArray) = b.size > 8 &&
            ((b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()) ||
                (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) ||
                (b.size > 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" && webp))

        /** What a file says of itself, as one short line without its links and marks. */
        internal fun words(s: String?, most: Int): String = (s ?: "").replace(Regex("<[^>]*>?"), "")
            .replace("&copy;", "©").replace("&amp;", "&").replace(Regex("[\\p{C}\\s]+"), " ").trim()
            .let { if (it.length > most) it.take(most).trimEnd() + "…" else it }

        /** A square's picture, no more than [side] pixels a side; null when it's none, or absurdly big. */
        fun picture(bytes: ByteArray, side: Int): Bitmap? = runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            val w = o.outWidth; val h = o.outHeight
            if (w !in 1..MAX_SIDE || h !in 1..MAX_SIDE) return null
            var less = 1
            while (maxOf(w, h) / less > side) less *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = less; inScaled = false })
        }.getOrNull()
    }
}

/** 🖼 The squares of [pack] the map needs now, read by a thread of its own and kept while there is room. */
class TileLoader(val pack: Mbtiles, private val onReady: () -> Unit, private val onBroken: () -> Unit) {
    private class Square(val picture: Bitmap?)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-map-tiles").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val kept = object : LruCache<Long, Square>(ROOM) {
        override fun sizeOf(key: Long, value: Square) = 1 + (value.picture?.byteCount ?: 0) / 1024
    }
    @Volatile private var wanted = LongArray(0)
    @Volatile private var closed = false
    @Volatile private var side = 512
    private var bad = 0

    fun get(z: Int, x: Int, y: Int): Bitmap? = kept.get(id(z, x, y))?.picture

    /** What is on the screen now ([id]s, the middle first). What was wanted before and isn't any more is not read. */
    fun want(ids: LongArray) {
        if (closed || ids.contentEquals(wanted)) return
        wanted = ids
        // So that all of them always fit: otherwise they'd push each other out for ever.
        side = if (ids.size * 1024 * 3 / 2 > ROOM) 256 else 512
        io.execute {
            for (i in ids) {
                if (closed || wanted !== ids) break
                if (kept.get(i) != null) continue
                val p = read(i)
                if (closed) break
                kept.put(i, Square(p))
                if (p != null) main.post { if (!closed) onReady() }
                if (bad >= GIVE_UP) { closed = true; main.post(onBroken); break }
            }
        }
    }

    private fun read(i: Long): Bitmap? = try {
        val b = pack.tile((i ushr 50).toInt(), (i ushr 25 and 0x1FFFFFF).toInt(), (i and 0x1FFFFFF).toInt())
        b?.let { Mbtiles.picture(it, side) }.also { if (it != null) bad = 0 }
    } catch (_: Mbtiles.Slow) { bad += 3; null } catch (_: Throwable) { bad++; null }

    fun close() {
        closed = true
        wanted = LongArray(0)
        io.execute { pack.close(); kept.evictAll() }
        io.shutdown()
    }

    companion object {
        /** In KB. */
        private const val ROOM = 96 * 1024
        /** More squares than this at once are never on a screen. */
        const val MOST = 300
        private const val GIVE_UP = 9
        fun id(z: Int, x: Int, y: Int) = (z.toLong() shl 50) or (x.toLong() shl 25) or y.toLong()
    }
}

/**
 * 🖼 The owner's map background: one file, copied into VB Player's own storage (the one picked may be
 * gone tomorrow) and looked at before it is used. It is picked from the phone; nothing is ever downloaded.
 */
object MapBackground {
    /** Copying: how much of how much (0: not known). */
    data class Copying(val done: Long, val of: Long)

    @Volatile var copying: Copying? = null; private set
    /** Why the last file couldn't be used, until another is picked. */
    @Volatile var problem: String? = null; private set
    /** Told on the main thread when any of this changes. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Goes up when the map there is becomes another, or none: a screen that was away can tell. */
    @Volatile var version = 0; private set

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-map-copy").apply { isDaemon = true } }
    @Volatile private var stop = false
    @Volatile internal var maxBytes = 32L * 1024 * 1024 * 1024
    @Volatile internal var spare = 500L * 1024 * 1024
    @Volatile internal var free: (File) -> Long = { it.usableSpace }

    private fun dir(c: Context) = File(c.filesDir, "maps")
    fun file(c: Context) = File(dir(c), "background.mbtiles")
    fun has(c: Context) = file(c).isFile

    /** The background, or null (none, or it can't be read any more). Off the main thread. */
    fun open(c: Context): Mbtiles? = if (!has(c)) null else runCatching { Mbtiles.open(file(c)) }.getOrNull()

    /** What a copy that was cut short (VB Player closed meanwhile) left behind goes. As the app starts: it may be GBs. */
    fun tidy(c: Context) {
        val app = c.applicationContext ?: c
        if (dir(app).isDirectory) io.execute { if (copying == null) clean(app) }
    }
    private fun clean(c: Context) { dir(c).listFiles()?.forEach { if (it.name.startsWith("incoming")) it.delete() } }

    private fun tell() { main.post { listeners.forEach { it() } } }

    fun pick(c: Context, uri: Uri) {
        val app = c.applicationContext ?: c
        if (copying != null) return
        stop = false; problem = null; copying = Copying(0, 0); tell()
        io.execute {
            val said = runCatching { bring(app, uri) }.getOrElse { UNREAD }
            problem = said.ifEmpty { null }; copying = null
            tell()
        }
    }
    fun cancel() { stop = true }

    /** The map goes back to a plain grid. */
    fun remove(c: Context) {
        val app = c.applicationContext ?: c
        io.execute { file(app).delete(); version++; problem = null; tell() }
    }

    /** What to say when it didn't work; empty when it did, or was stopped. What was there before stays until the new one is seen to be good. */
    private fun bring(c: Context, uri: Uri): String {
        dir(c).mkdirs(); clean(c)
        // (A name of its own: a read that never came back may still hold the one before.)
        val part = File(dir(c), "incoming-${System.nanoTime()}.part")
        try {
            // Another app hands the file over, and may never answer: ⏹ and a long silence end it all the same.
            Waiting.run(uri.toString(), { stop }) { w -> copy(c, uri, part, w) }?.ifEmpty { null }?.let { return it }
            if (stop) return ""
            Mbtiles.open(part).close()
            if (stop) return ""
            if (!part.renameTo(file(c))) return "The map couldn't be saved."
            version++
            return ""
        } catch (e: Mbtiles.Unusable) { return e.message ?: Mbtiles.DAMAGED }
        finally { part.delete() }
    }
    private const val BIG = "That map is too big."
    private const val FULL = "There isn't enough free space on the phone for that map."
    private const val UNREAD = "That file couldn't be read."

    /** Empty: copied whole (or stopped). */
    private fun copy(c: Context, uri: Uri, to: File, w: Waiting.Work): String {
        val size = runCatching {
            c.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null, w.signal)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        }.getOrNull()?.takeIf { it > 0 } ?: 0L
        val room = free(to.parentFile!!) - spare; val most = minOf(maxBytes, room)
        if (size > maxBytes) return BIG
        if (size > room) return FULL
        if (w.stopped()) return ""
        (c.contentResolver.openInputStream(uri) ?: return UNREAD).use { i ->
            if (w.stopped()) return ""
            to.outputStream().use { o ->
                val b = ByteArray(1 shl 16)
                var done = 0L; var told = 0L
                while (true) {
                    val n = i.read(b)
                    if (w.stopped() || n < 0) break
                    done += n
                    if (done > most) return if (most == maxBytes) BIG else FULL
                    // Not a database at all: seen at once, not after some GB.
                    if (done - n == 0L && n >= 16 && !SqliteReader.isDatabase(b)) return Mbtiles.NOT_A_MAP
                    o.write(b, 0, n)
                    if (done - told >= 8L * 1024 * 1024) { told = done; copying = Copying(done, size); tell() }
                }
            }
        }
        return ""
    }

    internal fun awaitForTest() { io.submit {}.get() }
    internal fun resetForTest(c: Context) {
        awaitForTest(); dir(c).deleteRecursively(); problem = null; copying = null; stop = false; listeners.clear(); Waiting.resetForTest()
        maxBytes = 32L * 1024 * 1024 * 1024; spare = 500L * 1024 * 1024; free = { it.usableSpace }
    }
}
