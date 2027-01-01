package app.videobrowser.player.map

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.LinkedHashMap

/**
 * 🖼 Reads tables out of a SQLite file, without SQLite. A map file is anyone's, and SQLite itself does what a file
 * tells it to: it works out views and functions, and takes in the whole schema first, however big, in steps nobody
 * can stop. This only looks things up. Nothing in the file is ever carried out, only the pages a question
 * needs are read, each value has an upper size, every way through the pages an end, and every question a time limit.
 *
 * The format in short (SQLite's own "Database File Format" has it in full): pages in trees, a table's by row number, an index's by
 * its columns. Anything that isn't as it should be throws [Bad]. One thread at a time.
 */
internal class SqliteReader(f: File, private val limitMs: () -> Long) : Closeable {
    class Bad(message: String = "damaged") : Exception(message)
    /** The question took too long. */
    class Slow : Exception()

    private val file = RandomAccessFile(f, "r")
    private val size: Int
    /** The part of each page that is used. */
    private val used: Int
    private val pages: Long
    val charset: java.nio.charset.Charset
    private var end = 0L

    private val kept = object : LinkedHashMap<Int, Page>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, Page>) = this.size * this@SqliteReader.size > CACHE
    }

    init {
        try {
            val h = ByteArray(100)
            file.seek(0); file.readFully(h)
            if (!isDatabase(h)) throw Bad()
            size = u16(h, 16).let { if (it == 1) 65536 else it }
            if (size !in 512..65536 || size and (size - 1) != 0) throw Bad()
            used = size - (h[20].toInt() and 255)
            if (used < 480 || h[21].toInt() != 64 || h[22].toInt() != 32 || h[23].toInt() != 32) throw Bad()
            pages = file.length() / size
            charset = when (i32(h, 56)) { 0, 1 -> Charsets.UTF_8; 2 -> Charsets.UTF_16LE; 3 -> Charsets.UTF_16BE; else -> throw Bad() }
        } catch (e: java.io.EOFException) { file.close(); throw Bad() } catch (e: Throwable) { file.close(); throw e }
    }

    override fun close() { kept.clear(); runCatching { file.close() } }

    /** One question: [f] in the time it may take. */
    fun <T> ask(f: () -> T): T {
        end = System.nanoTime() + limitMs() * 1_000_000
        try { return f() }
        catch (_: IndexOutOfBoundsException) { throw Bad() } catch (_: java.io.EOFException) { throw Bad() }
    }
    private fun tick() { if (System.nanoTime() - end > 0) throw Slow() }

    /* ---------- pages ---------- */

    private class Page(val b: ByteArray, val at: Int) {
        val kind = b[at].toInt()
        val cells = u16(b, at + 3)
        val inner = kind == 2 || kind == 5
        private val table = at + if (inner) 12 else 8
        fun cell(i: Int) = u16(b, table + 2 * i)
    }

    private fun raw(n: Int): ByteArray {
        tick()
        if (n < 1 || n > pages) throw Bad()
        return ByteArray(size).also { file.seek((n - 1L) * size); file.readFully(it) }
    }

    private fun page(n: Int, table: Boolean): Page {
        tick()
        val p = kept[n] ?: Page(raw(n), if (n == 1) 100 else 0).also { kept[n] = it }
        if (p.kind != (if (table) 5 else 2) && p.kind != (if (table) 13 else 10) || p.cells > (size - 8) / 2) throw Bad()
        return p
    }

    /** A number of 7 bits a byte, and where it ends. */
    private var after = 0
    private fun varint(b: ByteArray, from: Int): Long {
        var v = 0L; var i = from
        repeat(8) { val x = b[i++].toInt(); v = (v shl 7) or (x and 127).toLong(); if (x >= 0) { after = i; return v } }
        v = (v shl 8) or (b[i++].toLong() and 255)
        after = i
        return v
    }

    /* ---------- rows ---------- */

    /** A row's or an index entry's values, read when they are asked for. */
    inner class Row internal constructor(private val b: ByteArray, private val at: Int, private val long: Long, table: Boolean, val id: Long) {
        private val here: Int
        private val kinds: LongArray
        private val places: LongArray
        /** The pages with the rest of it, as far as they were needed. */
        private var chain: ArrayList<ByteArray>? = null

        init {
            val most = if (table) used - 35 else (used - 12) * 64 / 255 - 23
            val least = (used - 12) * 32 / 255 - 23
            here = if (long <= most) long.toInt() else { val k = least + ((long - least) % (used - 4)).toInt(); if (k <= most) k else least }
            if (long < 1 || long > Int.MAX_VALUE || at + here + (if (here < long) 4 else 0) > used) throw Bad()
            // What each value is, first of all.
            val head0 = bytes(0, minOf(9, long.toInt()))
            val head = varint(if (head0.size < 9) head0.copyOf(9) else head0, 0); var i = after
            if (head > minOf(long, MAX_HEAD.toLong()) || head < i) throw Bad()
            val h = bytes(0, head.toInt()).copyOf(head.toInt() + 9)
            val k = ArrayList<Long>(); val p = ArrayList<Long>(); var place = head
            while (i < head) {
                val t = varint(h, i); i = after
                if (t < 0 || t == 10L || t == 11L) throw Bad()
                k += t; p += place; place += length(t)
                if (place > long || place < 0) throw Bad()
            }
            kinds = k.toLongArray(); places = p.toLongArray()
        }

        private fun length(t: Long): Long = when (t) { 0L, 8L, 9L -> 0; in 1L..4L -> t; 5L -> 6; 6L, 7L -> 8; else -> (t - 12) / 2 }

        private fun bytes(from: Int, n: Int): ByteArray {
            val out = ByteArray(n)
            var done = 0
            if (from < here) { done = minOf(n, here - from); System.arraycopy(b, at + from, out, 0, done) }
            while (done < n) {
                val k = from + done - here
                val c = chain ?: ArrayList<ByteArray>().also { chain = it }
                while (c.size <= k / (used - 4)) c += raw(if (c.isEmpty()) i32(b, at + here) else i32(c.last(), 0))
                val some = minOf(n - done, used - 4 - k % (used - 4))
                System.arraycopy(c[k / (used - 4)], 4 + k % (used - 4), out, done, some)
                done += some
            }
            return out
        }

        val columns get() = kinds.size

        /** Null, a Long, a Double, [Text] or a ByteArray. Longer than [most] bytes: [TOO_LONG], and not read. (A column added later isn't in older rows.) */
        fun value(i: Int, most: Int = MAX_KEY): Any? {
            val t = kinds.getOrNull(i) ?: return null
            val n = length(t)
            // What it begins after has to be gone through as well.
            if (n > most || places[i] > MAX_BEFORE) return TOO_LONG
            if (t == 0L) return null
            if (t == 8L || t == 9L) return t - 8
            val x = bytes(places[i].toInt(), n.toInt())
            if (t < 8) {
                var v = if (t == 7L) 0L else (x[0].toLong() shr 7)
                for (y in x) v = (v shl 8) or (y.toLong() and 255)
                return if (t == 7L) Double.fromBits(v) else v
            }
            return if (t % 2 == 0L) x else Text(x)
        }
        fun text(i: Int, most: Int = MAX_KEY): String? = when (val v = value(i, most)) { is Text -> String(v.b, charset); is Long -> v.toString(); is Double -> v.toString(); else -> null }
    }
    class Text(val b: ByteArray)

    private fun tableRow(p: Page, i: Int): Row {
        val c = p.cell(i)
        val long = varint(p.b, c); val id = varint(p.b, after)
        return Row(p.b, after, long, true, id)
    }
    private fun indexRow(p: Page, i: Int): Row {
        val c = p.cell(i) + if (p.inner) 4 else 0
        val long = varint(p.b, c)
        return Row(p.b, after, long, false, 0)
    }
    private fun rowId(p: Page, i: Int): Long { val c = p.cell(i); if (p.inner) return varint(p.b, c + 4); varint(p.b, c); return varint(p.b, after) }
    private fun below(p: Page, i: Int) = if (i < p.cells) i32(p.b, p.cell(i)) else i32(p.b, p.at + 8)

    /** The first of [n] for which [f] holds, or [n]. */
    private inline fun first(n: Int, f: (Int) -> Boolean): Int { var a = 0; var b = n; while (a < b) { val m = (a + b) / 2; if (f(m)) b = m else a = m + 1 }; return a }

    /** Row [id] of the table at page [root]. */
    fun byId(root: Int, id: Long): Row? {
        var n = root
        repeat(DEEP) {
            val p = page(n, true)
            val i = first(p.cells) { rowId(p, it) >= id }
            if (!p.inner) return if (i < p.cells && rowId(p, i) == id) tableRow(p, i) else null
            n = below(p, i)
        }
        throw Bad()
    }

    /** An entry of the index at page [root] (or a row of a table without row numbers) that begins with [key]. */
    fun byKey(root: Int, key: List<Any?>): Row? {
        var n = root
        repeat(DEEP) {
            val p = page(n, false)
            var found: Row? = null
            val i = first(p.cells) { k ->
                val r = indexRow(p, k)
                var c = 0
                for (j in key.indices) { c = compare(r.value(j), key[j]); if (c != 0) break }
                if (c == 0) found = r
                c >= 0
            }
            found?.let { return it }
            if (!p.inner) return null
            n = below(p, i)
        }
        throw Bad()
    }

    /** The first or the last entry there is. */
    fun edge(root: Int, table: Boolean, last: Boolean = false): Row? {
        var n = root
        repeat(DEEP) {
            val p = page(n, table)
            if (!p.inner) return if (p.cells == 0) null else (if (last) p.cells - 1 else 0).let { if (table) tableRow(p, it) else indexRow(p, it) }
            n = below(p, if (last) p.cells else 0)
        }
        throw Bad()
    }

    /** All rows in order, until [f] says false. It ends in any case: at the time limit if the pages go round. */
    fun each(root: Int, table: Boolean, f: (Row) -> Boolean) { walk(root, table, 0, f) }
    private fun walk(n: Int, table: Boolean, deep: Int, f: (Row) -> Boolean): Boolean {
        if (deep >= DEEP) throw Bad()
        val p = page(n, table)
        for (i in 0 until p.cells) {
            if (p.inner && !walk(below(p, i), table, deep + 1, f)) return false
            tick()
            if (!p.inner) { if (!f(if (table) tableRow(p, i) else indexRow(p, i))) return false }
            else if (!table && !f(indexRow(p, i))) return false
        }
        return !p.inner || walk(below(p, p.cells), table, deep + 1, f)
    }

    companion object {
        /** A key, a name: nothing longer is looked at. */
        const val MAX_KEY = 1000
        private const val MAX_HEAD = 20_000
        private const val MAX_BEFORE = 4 * 1024 * 1024L
        private const val CACHE = 4 * 1024 * 1024
        private const val DEEP = 24
        val TOO_LONG = Any()
        private val MAGIC = "SQLite format 3\u0000".toByteArray()

        fun isDatabase(b: ByteArray) = b.size >= 16 && (0 until 16).all { b[it] == MAGIC[it] }
        private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 255 shl 8) or (b[i + 1].toInt() and 255)
        private fun i32(b: ByteArray, i: Int) = (u16(b, i) shl 16) or u16(b, i + 2)

        /** As SQLite orders them: nothing, numbers, words, bytes. */
        fun compare(a: Any?, b: Any?): Int {
            fun rank(v: Any?) = when (v) { null -> 0; is Long, is Double -> 1; is Text -> 2; is ByteArray -> 3; else -> throw Bad() }
            val r = rank(a) - rank(b)
            if (r != 0) return r
            return when (a) {
                is Long -> if (b is Long) a.compareTo(b) else a.toDouble().compareTo(b as Double)
                is Double -> a.compareTo((b as Number).toDouble())
                is Text -> bytes(a.b, (b as Text).b)
                is ByteArray -> bytes(a, b as ByteArray)
                else -> 0
            }
        }
        private fun bytes(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) if (a[i] != b[i]) return (a[i].toInt() and 255) - (b[i].toInt() and 255)
            return a.size - b.size
        }
    }
}

/**
 * 🖼 What a map file says its tables are: `CREATE TABLE`, `CREATE INDEX` and the one `CREATE VIEW` that map packs use,
 * read as words. What is written in any other way is not guessed at: null.
 */
internal object MapSchema {
    /** [unique]: the columns of each PRIMARY KEY and UNIQUE that has an index of its own, in order. [rowId]: the column that is the row number. [folded]: columns whose words are ordered some other way than byte by byte (NOCASE), so an index over one can't be searched here. */
    class Table(val columns: List<String>, val rowId: Int, val unique: List<List<Int>>, val key: List<Int>?, val folded: Set<Int>)
    /** `tiles`: which column of which table each of its four is; [join]: a column of each that are equal, when there are two. */
    class View(val tables: List<String>, val from: Map<String, Pair<Int?, String>>, val join: Pair<String, String>?)

    private class Word(val s: String, val quoted: Boolean) { fun isWord(w: String) = !quoted && s.equals(w, true) }

    private fun words(sql: String): List<Word>? {
        val out = ArrayList<Word>(); var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when {
                c.isWhitespace() -> i++
                sql.startsWith("--", i) -> i = sql.indexOf('\n', i).let { if (it < 0) sql.length else it }
                sql.startsWith("/*", i) -> i = sql.indexOf("*/", i + 2).let { if (it < 0) sql.length else it + 2 }
                c == '"' || c == '`' || c == '\'' || c == '[' -> {
                    val end = if (c == '[') ']' else c; val b = StringBuilder(); i++
                    while (true) {
                        if (i >= sql.length) return null
                        if (sql[i] == end) { if (c != '[' && i + 1 < sql.length && sql[i + 1] == end) i++ else break }
                        b.append(sql[i++])
                    }
                    i++; out += Word(b.toString(), true)
                }
                c.isLetterOrDigit() || c == '_' || c == '$' -> { val a = i; while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] == '_' || sql[i] == '$')) i++; out += Word(sql.substring(a, i), false) }
                else -> { out += Word(c.toString(), false); i++ }
            }
        }
        while (out.isNotEmpty() && out.last().isWord(";")) out.removeAt(out.lastIndex)
        return out
    }

    /** Goes through the words, one form at a time. */
    private class Reader(val w: List<Word>) {
        var i = 0
        val done get() = i >= w.size
        fun has(vararg s: String): Boolean { if (s.indices.all { w.getOrNull(i + it)?.isWord(s[it]) == true }) { i += s.size; return true }; return false }
        fun need(vararg s: String) { if (!has(*s)) throw Odd() }
        fun name(): String { val x = w.getOrNull(i) ?: throw Odd(); if (!x.quoted && !(x.s[0].isLetterOrDigit() || x.s[0] == '_')) throw Odd(); i++; return x.s.lowercase() }
        fun names(): List<String> { need("("); val l = ArrayList<String>(); do { l += name(); has("ASC") } while (has(",")); need(")"); return l }
        /** To the end of the brackets just begun. */
        fun close() { var d = 1; while (d > 0) { if (done) throw Odd(); if (has("(")) d++ else if (has(")")) d-- else i++ } }
    }
    private class Odd : Exception()
    private inline fun <T> read(sql: String, f: Reader.() -> T): T? = try { words(sql)?.let { Reader(it).f() } } catch (_: Odd) { null }

    fun table(sql: String): Table? = read(sql) {
        need("CREATE", "TABLE"); name(); need("(")
        val columns = ArrayList<String>(); val whole = ArrayList<Boolean>(); val unique = ArrayList<List<String>>(); var primary: List<String>? = null; var down = false; val folded = HashSet<Int>()
        var limits = false
        while (true) {
            val named = has("CONSTRAINT"); if (named) name()
            when {
                has("PRIMARY", "KEY") -> { limits = true; val a = i; try { primary = names(); unique += primary!! } catch (_: Odd) { i = a; need("("); close(); down = true } }
                has("UNIQUE") -> { limits = true; val a = i; try { unique += names() } catch (_: Odd) { i = a; need("("); close(); unique += listOf("") } }
                has("CHECK") || has("FOREIGN") -> limits = true
                named || limits -> throw Odd()
                else -> {
                    val n = name(); columns += n
                    whole += w.getOrNull(i)?.s.equals("INTEGER", true) && w.getOrNull(i + 1).let { it == null || !it.isWord("(") && (it.quoted.not() && it.s.uppercase() in AFTER_TYPE) }
                }
            }
            // The rest of it, up to its comma.
            while (!done && !(w[i].isWord(",") || w[i].isWord(")"))) when {
                has("PRIMARY", "KEY") -> { if (has("DESC")) down = true else has("ASC"); primary = listOf(columns.last()); unique += primary!! }
                has("UNIQUE") -> unique += listOf(columns.last())
                // Worked out, not kept: the columns after it are elsewhere.
                has("GENERATED") || has("AS") -> throw Odd()
                has("COLLATE") -> { if (!name().equals("binary", true)) { down = true; folded += columns.lastIndex } }
                has("(") -> close()
                else -> i++
            }
            if (has(")")) break
            need(",")
        }
        var keyed = false
        while (!done) { if (has("WITHOUT", "ROWID")) keyed = true else if (!has("STRICT")) need(",") }
        fun places(l: List<String>) = l.map { columns.indexOf(it) }
        val row = primary?.singleOrNull()?.let(columns::indexOf)?.takeIf { it >= 0 && whole[it] && !keyed && !down } ?: -1
        // In an order this doesn't read: its indexes aren't used, and without row numbers neither is the table.
        if (down && keyed || keyed && primary == null) throw Odd()
        Table(columns, row, if (down) emptyList() else unique.filterNot { row >= 0 && it == primary || keyed && it == primary }.map(::places), if (keyed) places(primary!!) else null, folded)
    }
    private val AFTER_TYPE = setOf("PRIMARY", "NOT", "NULL", "UNIQUE", "CHECK", "DEFAULT", "CONSTRAINT", "REFERENCES", "COLLATE", ",", ")")

    /** The columns of an index over all rows, as they are. */
    fun index(sql: String): List<String>? = read(sql) {
        need("CREATE"); has("UNIQUE"); need("INDEX"); name(); need("ON"); name()
        names().also { if (!done) throw Odd() }
    }

    fun view(sql: String): View? = read(sql) {
        need("CREATE", "VIEW"); name()
        val given = if (w.getOrNull(i)?.isWord("(") == true) names() else null
        need("AS", "SELECT")
        val picked = ArrayList<Triple<String?, String, String>>()
        do {
            val a = name(); val b = if (has(".")) name() else null
            val c = b ?: a; val named = if (has("AS")) name() else if (done || w[i].isWord(",") || w[i].isWord("FROM")) c else name()
            picked += Triple(if (b != null) a else null, c, named)
        } while (has(","))
        need("FROM")
        val tables = ArrayList<String>(); val called = ArrayList<String>()
        fun source() { val n = name(); tables += n; called += if (has("AS")) name() else if (done || listOf("JOIN", "INNER", "LEFT", "ON", "USING", "WHERE", ",").any { w[i].isWord(it) }) n else name() }
        source()
        var join: Pair<String, String>? = null
        if (!done) {
            val comma = has(",")
            if (!comma) { if (has("LEFT")) has("OUTER") else has("INNER"); need("JOIN") }
            source()
            if (!comma && has("USING")) names().let { join = (it.singleOrNull() ?: throw Odd()).let { n -> n to n } }
            else {
                need(if (comma) "WHERE" else "ON")
                val br = has("(")
                val a = name(); need("."); val x = name(); need("="); val b = name(); need("."); val y = name()
                if (br) need(")")
                join = when (a to b) { called[0] to called[1] -> x to y; called[1] to called[0] -> y to x; else -> throw Odd() }
            }
        }
        if (!done || called.distinct().size != called.size || given != null && given.size != picked.size) throw Odd()
        View(tables, picked.withIndex().associate { (k, p) ->
            (given?.get(k) ?: p.third) to ((p.first?.let { t -> called.indexOf(t).also { if (it < 0) throw Odd() } }) to p.second)
        }, join)
    }
}
