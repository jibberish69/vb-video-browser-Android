package app.videobrowser.player.map

import android.app.Application
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Random

/** 🖼 What [SqliteReader] says is in a file, against what SQLite put there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SqliteReaderTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val dir get() = File(app.cacheDir, "reader").apply { mkdirs() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun make(page: Int, code: String = "UTF-8"): File = File(dir, "$page-$code.db").also { f ->
        f.delete()
        val r = Random(page.toLong())
        SQLiteDatabase.openOrCreateDatabase(f, null).use { d ->
            d.execSQL("PRAGMA page_size=$page"); d.execSQL("PRAGMA encoding='$code'"); d.execSQL("VACUUM")
            d.execSQL("CREATE TABLE t (id INTEGER PRIMARY KEY, k, n INTEGER, b BLOB)")
            d.execSQL("CREATE INDEX i ON t (k, n)")
            d.execSQL("CREATE TABLE w (n INTEGER, s TEXT, b BLOB, PRIMARY KEY (n, s)) WITHOUT ROWID")
            d.beginTransaction()
            repeat(1_500) { n ->
                val k: Any? = when (n % 5) { 0 -> null; 1 -> r.nextLong(); 2 -> r.nextDouble() * 1e6; 3 -> "wörd ${r.nextInt()}" + "x".repeat(r.nextInt(300)); else -> ByteArray(r.nextInt(400)).also(r::nextBytes) }
                // Round every size at which a row goes over to another page.
                val b = ByteArray(if (n % 50 == 0) r.nextInt(3 * page + 9_000) else r.nextInt(page + 50).coerceAtMost(3_000)).also(r::nextBytes)
                val id = r.nextInt(1_000_000) * (if (n % 7 == 0) -1L else 5_000_000_000L)
                d.execSQL("INSERT OR IGNORE INTO t VALUES (?, ?, ?, ?)", arrayOf(id, k, (r.nextLong() shr r.nextInt(64)) / 2_000 * 2_000 + n, b)) // (Each number once.)
                d.execSQL("INSERT OR IGNORE INTO w VALUES (?, ?, ?)", arrayOf(r.nextInt(40), "s${r.nextInt()}", b.take(r.nextInt(900)).toByteArray()))
            }
            d.setTransactionSuccessful(); d.endTransaction()
        }
    }

    private fun Cursor.any(i: Int): Any? = when (getType(i)) { Cursor.FIELD_TYPE_NULL -> null; Cursor.FIELD_TYPE_INTEGER -> getLong(i); Cursor.FIELD_TYPE_FLOAT -> getDouble(i); Cursor.FIELD_TYPE_STRING -> getString(i); else -> getBlob(i) }
    private fun same(what: String, r: SqliteReader, want: Any?, got: Any?) {
        when (want) {
            is ByteArray -> assertArrayEquals(what, want, got as ByteArray)
            is String -> assertEquals(what, want, String((got as SqliteReader.Text).b, r.charset))
            else -> assertEquals(what, want, got)
        }
    }

    @Test fun itReadsWhatSqliteWrote() {
        for ((page, code) in listOf(512 to "UTF-8", 1024 to "UTF-16le", 4096 to "UTF-8", 4096 to "UTF-16be", 65536 to "UTF-8")) {
            val f = make(page, code)
            SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
                val roots = HashMap<String, Int>()
                d.rawQuery("SELECT name, rootpage FROM sqlite_master", null).use { while (it.moveToNext()) roots[it.getString(0)] = it.getInt(1) }
                assertEquals(page.toLong(), d.pageSize)
                SqliteReader(f) { 20_000 }.use { r ->
                    var n = 0
                    r.ask {
                        d.rawQuery("SELECT id, k, n, b FROM t ORDER BY id", null).use { c ->
                            r.each(roots["t"]!!, true) { row ->
                                assertTrue(c.moveToNext()); n++
                                assertEquals(c.getLong(0), row.id); assertNull(row.value(0))
                                for (i in 1..3) same("$page $n $i", r, c.any(i), row.value(i, 1_000_000))
                                val there = r.byId(roots["t"]!!, row.id)!!
                                same("$page $n", r, c.any(3), there.value(3, 1_000_000))
                                // And by its key, as an index would have it.
                                val key = listOf(row.value(1), row.value(2))
                                assertEquals(row.id, r.byKey(roots["i"]!!, key)!!.value(2))
                                true
                            }
                            assertTrue(!c.moveToNext()); assertTrue(n > 1_400)
                        }
                        n = 0
                        d.rawQuery("SELECT n, s, b FROM w ORDER BY n, s", null).use { c ->
                            r.each(roots["w"]!!, false) { row ->
                                assertTrue(c.moveToNext()); n++
                                for (i in 0..2) same("$page w $n $i", r, c.any(i), row.value(i, 1_000_000))
                                val b = c.getBlob(2)
                                assertArrayEquals(b, r.byKey(roots["w"]!!, listOf(row.value(0), row.value(1)))!!.value(2, 1_000_000) as ByteArray)
                                true
                            }
                            assertTrue(!c.moveToNext()); assertTrue(n > 1_400)
                        }
                        assertNull(r.byId(roots["t"]!!, 3)); assertNull(r.byKey(roots["i"]!!, listOf("no".let { SqliteReader.Text(it.toByteArray(r.charset)) })))
                        d.rawQuery("SELECT min(id), max(id) FROM t", null).use { it.moveToNext(); assertEquals(it.getLong(0) to it.getLong(1), r.edge(roots["t"]!!, true)!!.id to r.edge(roots["t"]!!, true, last = true)!!.id) }
                        val long = r.byId(roots["t"]!!, d.rawQuery("SELECT id FROM t ORDER BY length(b) DESC", null).use { it.moveToNext(); it.getLong(0) })!!
                        assertSame(SqliteReader.TOO_LONG, long.value(3, 500))
                    }
                }
            }
        }
    }

    /** Whatever is in a file, it ends: with rows, [SqliteReader.Bad] or [SqliteReader.Slow]. */
    @Test fun nonsenseEnds() {
        val good = make(512).readBytes()
        val r = Random(11); val f = File(dir, "bad.db")
        var bad = 0
        repeat(150) { n ->
            f.writeBytes(good.copyOf().also { b -> repeat(1 + n * 4) { b[(if (it % 4 == 0) r.nextInt(600) else r.nextInt(b.size)).coerceAtLeast(16)] = r.nextInt().toByte() } })
            val at = System.nanoTime()
            try {
                SqliteReader(f) { 300 }.use { x ->
                    for (root in 1..12) for (table in listOf(true, false)) try {
                        x.ask { x.each(root, table) { row -> for (i in 0 until minOf(row.columns, 50)) row.value(i, 100_000); true } }
                        x.ask { x.byId(root, r.nextLong()); x.byKey(root, listOf(r.nextLong(), null)) }
                    } catch (_: SqliteReader.Bad) { bad++ } catch (_: SqliteReader.Slow) { }
                }
            } catch (_: SqliteReader.Bad) { bad++ }
            assertTrue("$n", System.nanoTime() - at < 20_000_000_000)
        }
        assertTrue(bad > 100)
        // Pages that lead back to themselves.
        val round = good.copyOf().also { b -> for (i in 512 until 1024) b[i] = 0; b[512] = 5; b[512 + 11] = 2 }
        f.writeBytes(round)
        SqliteReader(f) { 1_000 }.use { x -> assertTrue(runCatching { x.ask { x.each(2, true) { true } } }.exceptionOrNull() is SqliteReader.Bad) }
    }

    @Test fun whatATableAndAViewSay() {
        val t = MapSchema.table("CREATE TABLE a (id INTEGER PRIMARY KEY, \"b, c\" TEXT DEFAULT (1 + (2)) UNIQUE, d VARCHAR(20) CHECK (d > 0), /* ) */ e, UNIQUE (e, d), FOREIGN KEY (e) REFERENCES x (y))")!!
        assertEquals(listOf("id", "b, c", "d", "e"), t.columns); assertEquals(0, t.rowId); assertEquals(listOf(listOf(1), listOf(3, 2)), t.unique); assertNull(t.key)
        assertEquals("(only INTEGER is the row number)", -1, MapSchema.table("CREATE TABLE a (id INT PRIMARY KEY)")!!.rowId)
        assertEquals(listOf(1, 0), MapSchema.table("CREATE TABLE a (x, y, z, PRIMARY KEY (y, x)) WITHOUT ROWID")!!.key)
        for (s in listOf("CREATE TABLE a AS SELECT 1", "CREATE VIRTUAL TABLE a USING fts4(b)", "CREATE TABLE a (b, c AS (b * 2))", "CREATE TABLE a (b", "CREATE TABLE a (b DESC PRIMARY KEY) x", "", "CREATE TABLE a (\"b)")) assertNull(s, MapSchema.table(s))
        assertEquals(listOf("x", "y"), MapSchema.index("CREATE UNIQUE INDEX i ON a (x, \"y\" ASC)"))
        for (s in listOf("CREATE INDEX i ON a (x DESC)", "CREATE INDEX i ON a (x) WHERE x > 1", "CREATE INDEX i ON a (lower(x))", "CREATE INDEX i ON a (x COLLATE NOCASE)")) assertNull(s, MapSchema.index(s))
        val pick = "CREATE VIEW v AS SELECT m.z AS a, i.d AS b FROM m "
        for (s in listOf("JOIN i ON m.k = i.j", "INNER JOIN i ON (i.j = m.k)", "LEFT JOIN i ON i.j = m.k", ", i WHERE m.k = i.j"))
            MapSchema.view(pick + s).let { v -> assertNotNull(s, v); assertEquals(s, "k" to "j", v!!.join); assertEquals(0 to "z", v.from["a"]); assertEquals(1 to "d", v.from["b"]) }
        for (s in listOf("JOIN i", "JOIN i ON m.k = i.j LIMIT 1", "JOIN i ON m.k = i.j AND 1", "JOIN i ON m.k > i.j", "JOIN i ON m.k = i.j UNION SELECT 1, 2", "JOIN i ON m.k = m.k", "JOIN (SELECT 1) i ON m.k = i.j")) assertNull(s, MapSchema.view(pick + s))
    }
}
