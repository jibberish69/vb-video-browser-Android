package app.videobrowser.player.map

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.provider.OpenableColumns
import android.util.LruCache
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 🖼 A map background the owner picked: an `.mbtiles` file (a SQLite database of PNG or JPEG squares),
 * read with Android's own SQLite. The file is anyone's, so it is only ever read, every question has a
 * time limit and an upper size, a database that could work things out by itself (functions, endless
 * views) is turned down, and a damaged one only means no picture. Nothing about it, nor which squares are
 * looked at, is logged. One thread at a time, never the main one.
 */
class Mbtiles private constructor(private val db: SQLiteDatabase) : Closeable {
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

    private fun <T> ask(sql: String, args: Array<String> = emptyArray(), limitMs: Long = timeLimitMs, f: (Cursor) -> T): T {
        val signal = CancellationSignal()
        val late = watch.schedule({ signal.cancel() }, limitMs, TimeUnit.MILLISECONDS)
        try { return db.rawQuery(sql, args, signal).use(f) }
        catch (_: OperationCanceledException) { throw Slow() }
        finally { late.cancel(false) }
    }

    private fun check() {
        runCatching { ask("PRAGMA trusted_schema=OFF") { it.moveToFirst() } }
        runCatching { ask("PRAGMA mmap_size=0") { it.moveToFirst() } }
        var tiles = false
        ask("SELECT type, lower(name), length(sql), substr(sql, 1, $MAX_SQL) FROM sqlite_master LIMIT ${MAX_PARTS + 1}") { c ->
            var n = 0
            while (c.moveToNext()) {
                if (++n > MAX_PARTS || c.getLong(2) > MAX_SQL) throw Unusable(ODD)
                val sql = c.getString(3) ?: continue
                if (!plain(c.getString(0) ?: "", sql)) throw Unusable(ODD)
                if (c.getString(1) == "tiles") tiles = true
            }
        }
        if (!tiles) throw Unusable(NOT_A_MAP)
        val meta = HashMap<String, String>()
        runCatching {
            ask("SELECT substr(name, 1, 40), substr(value, 1, 500) FROM metadata WHERE length(value) < 100000 LIMIT 100") { c ->
                while (c.moveToNext()) meta[(c.getString(0) ?: continue).lowercase()] = c.getString(1) ?: continue
            }
        }.onFailure { if (it is Slow) throw it }
        name = words(meta["name"], 60)
        credit = words(meta["attribution"], 120)
        // One square, to see that there are pictures in it.
        val (zoom, head, long) = ask("SELECT zoom_level, substr(tile_data, 1, 16), length(tile_data) FROM tiles LIMIT 1") { c ->
            if (!c.moveToFirst()) throw Unusable("There is no map in that file.")
            Triple(c.getInt(0), c.getBlob(1) ?: ByteArray(0), c.getLong(2))
        }
        if (!picture(head)) throw Unusable(if (long > 0 && meta["format"]?.lowercase() in setOf("png", "jpg", "jpeg")) DAMAGED else "That map isn't made of PNG or JPEG pictures. Pick a raster map (not a vector one).")
        fun level(s: String?) = s?.trim()?.toIntOrNull()?.takeIf { it in 0..MAX_LEVEL }
        val a = level(meta["minzoom"]); val b = level(meta["maxzoom"])
        if (a != null && b != null && a <= b && zoom in a..b) { minZoom = a; maxZoom = b }
        else ask("SELECT min(zoom_level), max(zoom_level) FROM tiles") { c ->
            c.moveToFirst()
            minZoom = c.getInt(0).coerceIn(0, MAX_LEVEL); maxZoom = c.getInt(1).coerceIn(minZoom, MAX_LEVEL)
        }
        box = meta["bounds"]?.split(',')?.mapNotNull { it.trim().toDoubleOrNull()?.takeIf(Double::isFinite) }?.takeIf { it.size == 4 }?.let { (w, s, e, n) ->
            if (w !in -180.0..180.0 || e !in -180.0..180.0 || s !in -90.0..90.0 || n !in -90.0..90.0 || s >= n || w == e) null
            else MercatorMath.x(w).let { MercatorMath.Box(it, MercatorMath.y(n), MercatorMath.x(e).let { r -> if (r < it) r + 1 else r }, MercatorMath.y(s)) }
        }
    }

    /** Square [x], [y] (counted from the north) at zoom [z] as its file has it, or null when it has none that is sane. */
    fun tile(z: Int, x: Int, y: Int): ByteArray? {
        if (z !in minZoom..maxZoom || x !in 0 until (1 shl z) || y !in 0 until (1 shl z)) return null
        // The rows are counted from the south. The numbers go apart from the text, which is all that Android may log.
        val at = arrayOf(z.toString(), x.toString(), ((1 shl z) - 1 - y).toString())
        return ask("SELECT tile_data FROM tiles WHERE zoom_level = CAST(? AS INTEGER) AND tile_column = CAST(? AS INTEGER) AND tile_row = CAST(? AS INTEGER) AND length(tile_data) <= $MAX_TILE LIMIT 1", at) { c ->
            if (c.moveToFirst()) c.getBlob(0)?.takeIf { it.size <= MAX_TILE && picture(it) } else null
        }
    }

    override fun close() { runCatching { db.close() } }

    companion object {
        /** More than Android hands over from a database at once. */
        const val MAX_TILE = 1024 * 1024
        const val MAX_LEVEL = 24
        const val MAX_SIDE = 2048
        @Volatile internal var timeLimitMs = 2_000L
        private const val MAX_PARTS = 200
        private const val MAX_SQL = 4_000
        internal const val NOT_A_MAP = "That isn't an .mbtiles map."
        internal const val DAMAGED = "That map file is damaged."
        internal const val ODD = "That file has more in it than a map, so VB Player doesn't open it."
        private val MAGIC = "SQLite format 3\u0000".toByteArray()

        private val watch: ScheduledExecutorService by lazy { Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-map-watch").apply { isDaemon = true } } }

        /** Throws [Unusable]. */
        fun open(f: File): Mbtiles {
            val head = ByteArray(MAGIC.size)
            val whole = runCatching { RandomAccessFile(f, "r").use { it.readFully(head) } }.isSuccess
            if (!whole || !head.contentEquals(MAGIC)) throw Unusable(NOT_A_MAP)
            // (Android's own way with a damaged database is to delete it. This one leaves it.)
            val db = try { SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS) { } }
                catch (_: Exception) { throw Unusable(DAMAGED) }
            val m = Mbtiles(db)
            try { m.check(); return m }
            catch (e: Unusable) { m.close(); throw e }
            catch (_: Slow) { m.close(); throw Unusable("That map file is too slow to read. It may have no index.") }
            catch (_: Throwable) { m.close(); throw Unusable(DAMAGED) }
        }

        private val WORD = Regex("\\b(with|recursive|generated|virtual|trigger)\\b", RegexOption.IGNORE_CASE)
        private val CALL = Regex("([A-Za-z0-9_]+)[\\s\"'`\\]]*\\(")
        private val WORKED_OUT = Regex("\\bas[\\s\"'`\\]]*\\(", RegexOption.IGNORE_CASE)
        private val MAY = setOf("as", "on", "and", "or", "in", "select", "using", "from", "join", "where", "by", "tiles", "not")

        /**
         * Nothing in it is worked out by a function or without end: a table of plain columns, an index, or a view that
         * joins tables. (A view that calls something, or adds texts up, could fill the memory in one step, which no time limit stops.)
         */
        internal fun plain(type: String, sql: String): Boolean = when (type) {
            "trigger" -> true // Only writing sets one off.
            "view" -> "||" !in sql && "/*" !in sql && "--" !in sql && !WORD.containsMatchIn(sql) && CALL.findAll(sql).all { it.groupValues[1].lowercase() in MAY }
            else -> "/*" !in sql && "--" !in sql && !Regex("\\b(generated|virtual)\\b", RegexOption.IGNORE_CASE).containsMatchIn(sql) && !WORKED_OUT.containsMatchIn(sql)
        }

        private fun picture(b: ByteArray) = b.size > 8 &&
            ((b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()) ||
                (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()))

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
 * 🖼 The owner's map background: one file, copied into VB Player's own storage (Android's SQLite needs a file it
 * can reach) after a look at what it is. It is picked from the phone; nothing is ever downloaded.
 */
object MapBackground {
    /** Copying: how much of how much (0: not known). */
    data class Copying(val done: Long, val of: Long)

    @Volatile var copying: Copying? = null; private set
    /** Why the last file couldn't be used, until another is picked. */
    @Volatile var problem: String? = null; private set
    /** Told on the main thread when any of this changes. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-map-copy").apply { isDaemon = true } }
    @Volatile private var stop = false
    @Volatile internal var maxBytes = 32L * 1024 * 1024 * 1024
    @Volatile internal var spare = 500L * 1024 * 1024
    @Volatile internal var free: (File) -> Long = { it.usableSpace }

    private fun dir(c: Context) = File(c.filesDir, "maps")
    fun file(c: Context) = File(dir(c), "background.mbtiles")
    private fun part(c: Context) = File(dir(c), "incoming.part")
    fun has(c: Context) = file(c).isFile

    /** The background, or null (none, or it can't be read any more). Off the main thread. */
    fun open(c: Context): Mbtiles? = if (!has(c)) null else runCatching { Mbtiles.open(file(c)) }.getOrNull()

    /** What a copy that was cut short (VB Player closed meanwhile) left behind goes. */
    fun tidy(c: Context) {
        val app = c.applicationContext ?: c
        io.execute { if (copying == null) part(app).delete() }
    }

    private fun tell() { main.post { listeners.forEach { it() } } }

    fun pick(c: Context, uri: Uri) {
        val app = c.applicationContext ?: c
        if (copying != null) return
        stop = false; problem = null; copying = Copying(0, 0); tell()
        io.execute {
            val said = runCatching { bring(app, uri) }.getOrElse { "That file couldn't be read." }
            problem = said.ifEmpty { null }; copying = null
            tell()
        }
    }
    fun cancel() { stop = true }

    /** The map goes back to a plain grid. */
    fun remove(c: Context) {
        val app = c.applicationContext ?: c
        io.execute { file(app).delete(); problem = null; tell() }
    }

    /** What to say when it didn't work; empty when it did, or was stopped. What was there before stays until the new one is seen to be good. */
    private fun bring(c: Context, uri: Uri): String {
        val part = part(c)
        dir(c).mkdirs(); part.delete()
        try {
            val size = runCatching {
                c.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
            }.getOrNull()?.takeIf { it > 0 } ?: 0L
            val room = free(dir(c)) - spare
            if (size > maxBytes) return BIG
            if (size > room) return FULL
            val s = c.contentResolver.openInputStream(uri) ?: return "That file couldn't be read."
            copy(s, part, size, minOf(maxBytes, room))?.let { return it }
            if (stop) return ""
            settle(part)
            Mbtiles.open(part).close()
            if (stop) return ""
            return if (part.renameTo(file(c))) "" else "The map couldn't be saved."
        } catch (e: Mbtiles.Unusable) { return e.message ?: Mbtiles.DAMAGED }
        finally { part.delete(); File(part.path + "-wal").delete(); File(part.path + "-shm").delete(); File(part.path + "-journal").delete() }
    }
    private const val BIG = "That map is too big."
    private const val FULL = "There isn't enough free space on the phone for that map."

    private fun copy(from: InputStream, to: File, size: Long, most: Long): String? = from.use { i ->
        to.outputStream().use { o ->
            val b = ByteArray(1 shl 16)
            var done = 0L; var told = 0L
            while (!stop) {
                val n = i.read(b)
                if (n < 0) break
                done += n
                if (done > most) return if (most == maxBytes) BIG else FULL
                // Not a database at all: seen at once, not after some GB.
                if (done - n == 0L && n >= 16 && !String(b, 0, 15, Charsets.ISO_8859_1).startsWith("SQLite format 3")) return Mbtiles.NOT_A_MAP
                o.write(b, 0, n)
                if (done - told >= 8L * 1024 * 1024) { told = done; copying = Copying(done, size); tell() }
            }
            null
        }
    }

    /** A database last written with a write-ahead log can't be opened for reading only: this copy says it has none (and none came along). */
    private fun settle(f: File) = runCatching {
        RandomAccessFile(f, "rw").use { r ->
            r.seek(18)
            if (r.read() == 2 && r.read() == 2) { r.seek(18); r.write(1); r.write(1) }
        }
    }

    internal fun awaitForTest() { io.submit {}.get() }
    internal fun resetForTest(c: Context) {
        awaitForTest(); dir(c).deleteRecursively(); problem = null; copying = null; stop = false; listeners.clear()
        maxBytes = 32L * 1024 * 1024 * 1024; spare = 500L * 1024 * 1024; free = { it.usableSpace }
    }
}
