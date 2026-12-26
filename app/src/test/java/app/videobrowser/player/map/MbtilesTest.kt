package app.videobrowser.player.map

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** 🖼 Map files anyone may have made. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MbtilesTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val dir get() = File(app.cacheDir, "mbtiles").apply { mkdirs() }

    @Before fun setUp() { MapBackground.resetForTest(app) }
    @After fun tearDown() { MapBackground.resetForTest(app); Mbtiles.timeLimitMs = 2_000; dir.deleteRecursively() }

    companion object {
        fun png(c: Int, side: Int = 256): ByteArray = ByteArrayOutputStream().also { o ->
            Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(c) }.compress(Bitmap.CompressFormat.PNG, 100, o)
        }.toByteArray()

        fun make(f: File, tiles: Boolean = true, meta: Map<String, String> = mapOf("name" to "Two squares", "format" to "png", "minzoom" to "1", "maxzoom" to "1"), more: (SQLiteDatabase) -> Unit = {}): File {
            f.delete()
            SQLiteDatabase.openOrCreateDatabase(f, null).use { d ->
                d.execSQL("CREATE TABLE metadata (name text, value text)")
                for ((k, v) in meta) d.execSQL("INSERT INTO metadata VALUES (?, ?)", arrayOf(k, v))
                if (tiles) {
                    d.execSQL("CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)")
                    d.execSQL("CREATE UNIQUE INDEX tile_index on tiles (zoom_level, tile_column, tile_row)")
                    // Red in the north-west and blue in the south-east: rows count from the south.
                    d.execSQL("INSERT INTO tiles VALUES (1, 0, 1, ?)", arrayOf(png(Color.RED)))
                    d.execSQL("INSERT INTO tiles VALUES (1, 1, 0, ?)", arrayOf(png(Color.BLUE)))
                }
                more(d)
            }
            return f
        }
    }

    private fun turnedDown(f: File): String = try { Mbtiles.open(f).close(); "" } catch (e: Mbtiles.Unusable) { e.message!! }
    private fun colour(m: Mbtiles, z: Int, x: Int, y: Int) = m.tile(z, x, y)?.let { Mbtiles.picture(it, 256) }?.getPixel(5, 5)

    @Test fun twoSquares() {
        Mbtiles.open(make(File(dir, "a.mbtiles"))).use { m ->
            assertEquals("Two squares", m.name); assertEquals(1, m.minZoom); assertEquals(1, m.maxZoom)
            assertEquals(Color.RED, colour(m, 1, 0, 0)); assertEquals(Color.BLUE, colour(m, 1, 1, 1))
            assertNull(m.tile(1, 1, 0)); assertNull(m.tile(0, 0, 0)); assertNull(m.tile(1, 2, 0)); assertNull(m.tile(1, -1, 0)); assertNull(m.tile(30, 0, 0))
        }
    }

    @Test fun whatItSaysOfItselfIsOnlyText() {
        val f = make(File(dir, "a.mbtiles"), meta = mapOf("name" to "A\nmap" + "x".repeat(400), "minzoom" to "-4", "maxzoom" to "99999999999",
            "attribution" to "<a href=\"https://example.com/?here\">&copy; OpenStreetMap</a> contributors", "bounds" to "179,-20,-179,-10"))
        Mbtiles.open(f).use { m ->
            assertEquals("© OpenStreetMap contributors", m.credit)
            assertTrue(m.name.startsWith("A map") && m.name.length <= 61)
            assertEquals("from its squares, when what it says is nonsense", 1 to 1, m.minZoom to m.maxZoom)
            assertEquals("across the 180th meridian", 2.0 / 360, m.box!!.let { it.maxX - it.minX }, 1e-9)
        }
        for (b in listOf("NaN,1,2,3", "1,2,3", "0,50,10,40", "-500,0,500,10", "")) Mbtiles.open(make(f, meta = mapOf("bounds" to b))).use { assertNull(b, it.box) }
    }

    @Test fun squaresKeptOnceAndJoinedByAView() {
        val f = make(File(dir, "a.mbtiles"), tiles = false) { d ->
            d.execSQL("CREATE TABLE map (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_id TEXT)")
            d.execSQL("CREATE TABLE images (tile_data blob, tile_id text)")
            d.execSQL("INSERT INTO map VALUES (1, 0, 1, 'a')"); d.execSQL("INSERT INTO images VALUES (?, 'a')", arrayOf(png(Color.RED)))
            d.execSQL("CREATE VIEW tiles AS SELECT map.zoom_level AS zoom_level, map.tile_column AS tile_column, map.tile_row AS tile_row, images.tile_data AS tile_data FROM map JOIN images ON (images.tile_id = map.tile_id)")
        }
        Mbtiles.open(f).use { assertEquals(Color.RED, colour(it, 1, 0, 0)) }
    }

    /** A database that works things out: endless, or as big as it likes in one step. */
    @Test fun aDatabaseThatDoesMoreThanHoldAMapIsTurnedDown() {
        for (view in listOf(
            "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n) SELECT 1 AS zoom_level, i AS tile_column, 0 AS tile_row, x'89504E470D0A1A0A00' AS tile_data FROM n",
            "SELECT 1 AS zoom_level, 0 AS tile_column, 1 AS tile_row, zeroblob(900000000) AS tile_data",
            "SELECT 1 AS zoom_level, 0 AS tile_column, 1 AS tile_row, \"zeroblob\" (900000000) AS tile_data",
            "SELECT 1 AS zoom_level, 0 AS tile_column, 1 AS tile_row, zeroblob/**/(900000000) AS tile_data",
            "SELECT 1 AS zoom_level, 0 AS tile_column, 1 AS tile_row, name || name AS tile_data FROM metadata",
            "SELECT DISTINCT a.name AS zoom_level, b.name AS tile_column, a.name AS tile_row, b.value AS tile_data FROM metadata a JOIN metadata b ON a.name = b.name",
            "SELECT a.name AS zoom_level, b.name AS tile_column, a.name AS tile_row, b.value AS tile_data FROM metadata a JOIN metadata b ON a.name = b.name ORDER BY b.value",
            "SELECT a.name AS zoom_level, b.name AS tile_column, a.name AS tile_row, b.value AS tile_data FROM metadata a, metadata b",
        )) assertEquals(view, Mbtiles.ODD, turnedDown(make(File(dir, "v.mbtiles"), tiles = false) { it.execSQL("CREATE VIEW tiles AS $view") }))
        assertEquals(Mbtiles.ODD, turnedDown(make(File(dir, "p.mbtiles")) { d -> repeat(250) { d.execSQL("CREATE TABLE t$it (a)") } }))
    }

    /** SQLite before 3.29 or so reads a view that the file calls a table, and makes any virtual table it names. */
    @Test fun aViewUnderAnotherNameIsTurnedDown() {
        val view = "CREATE VIEW tiles AS SELECT 1 AS zoom_level, 0 AS tile_column, 1 AS tile_row, zeroblob(900000000) AS tile_data"
        for ((type, sql) in listOf("table" to view, "trigger" to view, "index" to view, "table" to "CREATE VIRTUAL TABLE tiles USING fts4(zoom_level, tile_column, tile_row, tile_data)")) {
            val f = make(File(dir, "w.mbtiles")) { d ->
                d.execSQL("PRAGMA writable_schema=ON")
                d.execSQL("UPDATE sqlite_master SET type=?, sql=? WHERE name='tiles'", arrayOf(type, sql))
            }
            // (Written as it should be, or this shows nothing.)
            assertTrue(sql.take(30) in String(f.readBytes(), Charsets.ISO_8859_1))
            assertTrue("$type $sql", turnedDown(f).isNotEmpty())
        }
    }

    @Test fun thousandsOfPartsAreNotGoneThrough() {
        val f = make(File(dir, "many.mbtiles")) { d ->
            d.beginTransaction(); repeat(6_000) { d.execSQL("CREATE TABLE t$it (a)") }; d.setTransactionSuccessful(); d.endTransaction()
        }
        val at = System.nanoTime()
        assertEquals(Mbtiles.ODD, turnedDown(f))
        assertTrue("${(System.nanoTime() - at) / 1e6} ms", System.nanoTime() - at < 500_000_000)
    }

    @Test fun aMapThatTakesTooLongIsTurnedDown() {
        val f = make(File(dir, "s.mbtiles"))
        Mbtiles.timeLimitMs = 0
        assertTrue(turnedDown(f).contains("too slow"))
    }

    /** The other ways packs are made: see each for whose it is. */
    @Test fun ordinaryPacksOpen() {
        val red = png(Color.RED); val blue = png(Color.BLUE)
        fun two(d: SQLiteDatabase, t: String, r: Any, b: Any) { d.execSQL("INSERT INTO $t VALUES (1, 0, 1, ?)", arrayOf(r)); d.execSQL("INSERT INTO $t VALUES (1, 1, 0, ?)", arrayOf(b)) }
        val packs = mapOf<String, (SQLiteDatabase) -> Unit>(
            "a key of its own" to { d -> d.execSQL("CREATE TABLE tiles (zoom_level INTEGER NOT NULL, tile_column INTEGER NOT NULL, tile_row INTEGER NOT NULL, tile_data BLOB NOT NULL, PRIMARY KEY (zoom_level, tile_column, tile_row))"); two(d, "tiles", red, blue) },
            "without row numbers" to { d -> d.execSQL("CREATE TABLE IF NOT EXISTS tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, PRIMARY KEY (zoom_level, tile_column, tile_row)) WITHOUT ROWID"); two(d, "tiles", red, blue) },
            "a unique rule" to { d -> d.execSQL("CREATE TABLE \"tiles\" (\"zoom_level\" INTEGER, [tile_column] INTEGER, `tile_row` INTEGER, tile_data BLOB, CONSTRAINT one UNIQUE (zoom_level, tile_column, tile_row))"); two(d, "tiles", red, blue) },
            "no index" to { d -> d.execSQL("CREATE TABLE tiles (zoom_level, tile_column, tile_row, tile_data)"); two(d, "tiles", red, blue) },
            "an index in another order" to { d -> d.execSQL("CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)"); d.execSQL("CREATE INDEX i ON tiles (tile_column, tile_row, zoom_level)"); two(d, "tiles", red, blue) },
            "mbutil's and TileMill's view" to { d ->
                d.execSQL("CREATE TABLE map (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_id TEXT, grid_id TEXT)")
                d.execSQL("CREATE TABLE images (tile_data blob, tile_id text)"); d.execSQL("CREATE TABLE grid_key (grid_id TEXT, key_name TEXT)")
                d.execSQL("CREATE UNIQUE INDEX map_index ON map (zoom_level, tile_column, tile_row)"); d.execSQL("CREATE UNIQUE INDEX images_id ON images (tile_id)")
                d.execSQL("INSERT INTO map VALUES (1, 0, 1, 'ff01', NULL)"); d.execSQL("INSERT INTO map VALUES (1, 1, 0, 'aa02', NULL)")
                d.execSQL("INSERT INTO images VALUES (?, 'ff01')", arrayOf(red)); d.execSQL("INSERT INTO images VALUES (?, 'aa02')", arrayOf(blue))
                d.execSQL("CREATE VIEW tiles AS\n SELECT\n map.zoom_level AS zoom_level,\n map.tile_column AS tile_column,\n map.tile_row AS tile_row,\n images.tile_data AS tile_data\n FROM map\n JOIN images ON images.tile_id = map.tile_id")
            },
            "Planetiler's view" to { d ->
                d.execSQL("create table tiles_shallow (zoom_level integer, tile_column integer, tile_row integer, tile_data_id integer, primary key(zoom_level,tile_column,tile_row)) without rowid")
                d.execSQL("create table tiles_data (tile_data_id integer primary key, tile_data blob)")
                d.execSQL("insert into tiles_shallow values (1, 0, 1, 7)"); d.execSQL("insert into tiles_shallow values (1, 1, 0, 9)")
                d.execSQL("insert into tiles_data values (7, ?)", arrayOf(red)); d.execSQL("insert into tiles_data values (9, ?)", arrayOf(blue))
                d.execSQL("create view tiles AS select tiles_shallow.zoom_level as zoom_level, tiles_shallow.tile_column as tile_column, tiles_shallow.tile_row as tile_row, tiles_data.tile_data as tile_data from tiles_shallow join tiles_data on tiles_shallow.tile_data_id = tiles_data.tile_data_id")
            },
            "a view of one table" to { d ->
                d.execSQL("CREATE TABLE tiles_with_hash (zoom_level integer NOT NULL, tile_column integer NOT NULL, tile_row integer NOT NULL, tile_data blob, tile_hash text)"); d.execSQL("CREATE UNIQUE INDEX h on tiles_with_hash (zoom_level, tile_column, tile_row)")
                d.execSQL("INSERT INTO tiles_with_hash VALUES (1, 0, 1, ?, 'x')", arrayOf(red)); d.execSQL("INSERT INTO tiles_with_hash VALUES (1, 1, 0, ?, 'y')", arrayOf(blue))
                d.execSQL("CREATE VIEW tiles AS SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles_with_hash")
            },
        )
        for ((what, build) in packs) for (said in listOf(true, false)) {
            val f = make(File(dir, "o.mbtiles"), tiles = false, meta = if (said) mapOf("minzoom" to "1", "maxzoom" to "1") else emptyMap(), more = build)
            assertEquals(what, "", turnedDown(f))
            Mbtiles.open(f).use { m ->
                assertEquals(what, 1 to 1, m.minZoom to m.maxZoom)
                assertEquals(what, Color.RED, colour(m, 1, 0, 0)); assertEquals(what, Color.BLUE, colour(m, 1, 1, 1)); assertNull(what, m.tile(1, 1, 0))
            }
        }
    }

    private fun joined(name: String, ids: String = "TEXT", build: (SQLiteDatabase) -> Unit) = make(File(dir, name), tiles = false) { d ->
        d.execSQL("CREATE TABLE map (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_id $ids)"); d.execSQL("CREATE UNIQUE INDEX m ON map (zoom_level, tile_column, tile_row)")
        d.execSQL("CREATE VIEW tiles AS SELECT map.zoom_level AS zoom_level, map.tile_column AS tile_column, map.tile_row AS tile_row, images.tile_data AS tile_data FROM map JOIN images ON images.tile_id = map.tile_id")
        build(d)
    }

    @Test fun oneOddFirstSquareIsNotTheWholeMap() {
        val big = png(Color.RED).copyOf(Mbtiles.MAX_TILE + 1)
        fun both(m: Mbtiles) { assertEquals(Color.RED, colour(m, 1, 0, 0)); assertEquals(Color.BLUE, colour(m, 1, 1, 1)) }
        Mbtiles.open(joined("a.mbtiles") { d ->
            d.execSQL("CREATE TABLE images (tile_id TEXT PRIMARY KEY, tile_data BLOB)")
            d.execSQL("INSERT INTO map VALUES (1, 1, 1, 'gone'), (1, 0, 1, 'r'), (1, 1, 0, 'b')")
            d.execSQL("INSERT INTO images VALUES ('r', ?)", arrayOf(png(Color.RED))); d.execSQL("INSERT INTO images VALUES ('b', ?)", arrayOf(png(Color.BLUE)))
        }).use { both(it); assertNull(it.tile(1, 1, 0)) }
        for (first in listOf(big, ByteArray(400) { 7 }, null)) Mbtiles.open(make(File(dir, "b.mbtiles"), tiles = false, meta = emptyMap()) { d ->
            d.execSQL("CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)"); d.execSQL("CREATE UNIQUE INDEX t ON tiles (zoom_level, tile_column, tile_row)")
            d.execSQL("INSERT INTO tiles VALUES (1, 1, 1, ?)", arrayOf(first)); d.execSQL("INSERT INTO tiles VALUES (1, 0, 1, ?)", arrayOf(png(Color.RED))); d.execSQL("INSERT INTO tiles VALUES (1, 1, 0, ?)", arrayOf(png(Color.BLUE)))
        }).use(::both)
        val said = turnedDown(make(File(dir, "c.mbtiles"), tiles = false) { d ->
            d.execSQL("CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)")
            repeat(300) { d.execSQL("INSERT INTO tiles VALUES (9, $it, 1, ?)", arrayOf(if (it == 0) big else ByteArray(9))) }
        })
        assertTrue(said, said.contains("too big"))
    }

    /** 7 in one table and "7" in the other. */
    @Test fun idsWrittenInTwoWays() {
        for ((a, b) in listOf("TEXT" to "INTEGER", "INTEGER" to "TEXT", "TEXT" to "INTEGER PRIMARY KEY")) for (index in listOf(true, false)) Mbtiles.open(joined("i.mbtiles", a) { d ->
            d.execSQL("CREATE TABLE images (tile_data BLOB, tile_id $b)"); if (index) d.execSQL("CREATE INDEX x ON images (tile_id)")
            d.execSQL("INSERT INTO map VALUES (1, 0, 1, 7), (1, 1, 0, 12)")
            d.execSQL("INSERT INTO images VALUES (?, 7)", arrayOf(png(Color.RED))); d.execSQL("INSERT INTO images VALUES (?, 12)", arrayOf(png(Color.BLUE)))
        }).use { assertEquals("$a $b", Color.RED, colour(it, 1, 0, 0)); assertEquals(Color.BLUE, colour(it, 1, 1, 1)) }
    }

    @Test fun anIndexInAnotherOrderIsNotSearched() {
        val ids = listOf("a", "B", "c", "D", "e", "F", "g", "H", "_", "i", "J")
        Mbtiles.open(joined("n.mbtiles") { d ->
            d.execSQL("CREATE TABLE images (tile_id TEXT COLLATE NOCASE, tile_data BLOB)"); d.execSQL("CREATE UNIQUE INDEX x ON images (tile_id)")
            ids.forEachIndexed { i, id -> d.execSQL("INSERT INTO map VALUES (1, ${i % 2}, ${i / 2}, '$id')"); d.execSQL("INSERT INTO images VALUES (?, ?)", arrayOf(id, png(Color.rgb(i, 0, 0)))) }
            ids.forEachIndexed { i, id -> d.execSQL("INSERT INTO map VALUES (4, $i, 15, '$id')") }
            d.execSQL("UPDATE metadata SET value = '4' WHERE name = 'maxzoom'")
        }).use { m -> ids.indices.forEach { assertEquals(ids[it], Color.rgb(it, 0, 0), colour(m, 4, it, 0)) } }
    }

    @Test fun numbersKeptAsWords() {
        for (said in listOf(true, false)) for (key in listOf("CREATE UNIQUE INDEX t ON tiles (zoom_level, tile_column, tile_row)", "SELECT 1")) for (code in listOf("UTF-8", "UTF-16le")) {
            val f = File(dir, "w.mbtiles").apply { delete() }
            SQLiteDatabase.openOrCreateDatabase(f, null).use { d ->
                d.execSQL("PRAGMA encoding='$code'"); d.execSQL("CREATE TABLE metadata (name text, value text)")
                if (said) d.execSQL("INSERT INTO metadata VALUES ('minzoom', '9'), ('maxzoom', '10')")
                d.execSQL("CREATE TABLE tiles (zoom_level TEXT, tile_column TEXT, tile_row TEXT, tile_data BLOB)"); if (key != "SELECT 1") d.execSQL(key)
                d.execSQL("INSERT INTO tiles VALUES (9, 7, 511, ?)", arrayOf(png(Color.RED))); d.execSQL("INSERT INTO tiles VALUES (10, 14, 1023, ?)", arrayOf(png(Color.BLUE)))
            }
            Mbtiles.open(f).use { m ->
                assertEquals(9 to 10, m.minZoom to m.maxZoom)
                assertEquals("$said $key $code", Color.RED, colour(m, 9, 7, 0)); assertEquals(Color.BLUE, colour(m, 10, 14, 0)); assertNull(m.tile(9, 8, 0))
            }
        }
        assertEquals("not \"07\"", Mbtiles.ODD, turnedDown(make(File(dir, "z.mbtiles"), tiles = false) { d ->
            d.execSQL("CREATE TABLE tiles (zoom_level TEXT, tile_column TEXT, tile_row TEXT, tile_data BLOB)"); d.execSQL("INSERT INTO tiles VALUES ('07', '1', '1', ?)", arrayOf(png(Color.RED)))
        }))
    }

    @Test fun webpSquares() {
        fun webp(c: Int, side: Int) = ByteArrayOutputStream().also { o -> Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(c) }.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, o) }.toByteArray()
        val f = make(File(dir, "p.mbtiles"), tiles = false, meta = mapOf("format" to "webp")) { d ->
            d.execSQL("CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)")
            for ((x, side) in listOf(0 to 256, 1 to 3000, 2 to 1024)) d.execSQL("INSERT INTO tiles VALUES (2, $x, 3, ?)", arrayOf(webp(Color.RED, side)))
        }
        val was = Mbtiles.patched
        try {
            Mbtiles.patched = { true }
            Mbtiles.open(f).use { m ->
                assertEquals(Color.RED, colour(m, 2, 0, 0))
                assertNull("bigger than any map's", Mbtiles.picture(m.tile(2, 1, 0)!!, 256)); assertEquals(256, Mbtiles.picture(m.tile(2, 2, 0)!!, 256)!!.width)
            }
            Mbtiles.patched = { false }
            assertTrue(turnedDown(f), turnedDown(f).contains("WebP"))
        } finally { Mbtiles.patched = was }
    }

    /** One picture or word as big as it likes is left where it is. */
    @Test fun oneHugeValueIsNotRead() {
        val f = make(File(dir, "h.mbtiles"), meta = mapOf("minzoom" to "1", "maxzoom" to "2")) { d ->
            d.execSQL("INSERT INTO tiles VALUES (2, 0, 3, zeroblob(60000000))")
            d.execSQL("INSERT INTO metadata VALUES ('attribution', CAST(zeroblob(60000000) AS text))")
        }
        // (Android's own library has no name for this, the JVM the tests run on does.)
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val count = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val me = Thread.currentThread().id; val before = count.invoke(bean, me) as Long
        Mbtiles.open(f).use { m -> assertNull(runCatching { m.tile(2, 0, 0) }.getOrNull()); assertEquals("", m.credit) }
        val used = count.invoke(bean, me) as Long - before
        assertTrue("$used bytes", used < 20_000_000)
    }

    @Test fun squaresThatAreTooBigOrNoPicture() {
        val f = make(File(dir, "a.mbtiles"), meta = mapOf("minzoom" to "1", "maxzoom" to "3")) { d ->
            d.execSQL("INSERT INTO tiles VALUES (2, 0, 3, ?)", arrayOf(png(Color.RED).copyOf(Mbtiles.MAX_TILE + 1)))
            d.execSQL("INSERT INTO tiles VALUES (2, 1, 3, ?)", arrayOf(ByteArray(500) { 7 }))
            d.execSQL("INSERT INTO tiles VALUES (2, 2, 3, NULL)"); d.execSQL("INSERT INTO tiles VALUES (2, 3, 3, 'words')")
            d.execSQL("INSERT INTO tiles VALUES (3, 0, 7, ?)", arrayOf(png(Color.RED).copyOf(60)))
            d.execSQL("INSERT INTO tiles VALUES (3, 1, 7, ?)", arrayOf(png(Color.RED, side = 3000)))
            d.execSQL("INSERT INTO tiles VALUES (3, 2, 7, ?)", arrayOf(png(Color.GREEN, side = 1024)))
        }
        Mbtiles.open(f).use { m ->
            for (x in 0..3) assertNull("$x", runCatching { m.tile(2, x, 0) }.getOrNull())
            assertNull("bigger than any map's", Mbtiles.picture(m.tile(3, 1, 0)!!, 256))
            assertEquals("made smaller as it's read", 256, Mbtiles.picture(m.tile(3, 2, 0)!!, 256)!!.width)
            m.tile(3, 0, 0)?.let { b -> Mbtiles.picture(b, 256) } // (A cut-off picture: whatever comes, nothing falls over.)
            assertEquals(Color.RED, colour(m, 1, 0, 0))
        }
    }

    @Test fun vectorMapsAndOtherFiles() {
        val vector = make(File(dir, "v.mbtiles"), tiles = false, meta = mapOf("format" to "pbf")) { d ->
            d.execSQL("CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)")
            d.execSQL("INSERT INTO tiles VALUES (0, 0, 0, ?)", arrayOf(byteArrayOf(0x1f, 0x8b.toByte()) + ByteArray(50)))
        }
        assertTrue(turnedDown(vector).contains("vector"))
        assertEquals(Mbtiles.NOT_A_MAP, turnedDown(make(File(dir, "n.mbtiles"), tiles = false)))
        assertEquals(Mbtiles.NOT_A_MAP, turnedDown(File(dir, "t.mbtiles").apply { writeText("hello") }))
        assertEquals(Mbtiles.NOT_A_MAP, turnedDown(File(dir, "none")))
    }

    @Test fun aDamagedFileIsSurvivedAndLeftAlone() {
        val good = make(File(dir, "a.mbtiles")) { d -> repeat(300) { d.execSQL("INSERT INTO tiles VALUES (9, $it, 0, ?)", arrayOf(png(Color.RED))) } }.readBytes()
        val r = java.util.Random(5)
        val f = File(dir, "d.mbtiles")
        repeat(40) { n ->
            val b = if (n < 8) good.copyOf(100 + r.nextInt(good.size - 100)) else good.copyOf().also { b -> repeat(1 + n * 20) { b[16 + r.nextInt(b.size - 16)] = r.nextInt().toByte() } }
            f.writeBytes(b)
            // Turned down in words, or opened, with squares that are there or not. Never anything else.
            try { Mbtiles.open(f).use { m -> for (x in 0..40) runCatching { m.tile(minOf(9, m.maxZoom), x, 511) } } } catch (_: Mbtiles.Unusable) { }
            assertTrue("$n: not deleted, not changed", f.isFile && f.readBytes().contentEquals(b))
        }
    }

    /* ---------- bringing one in ---------- */

    private fun pick(b: ByteArray): String? {
        val u = Uri.parse("content://files/${System.nanoTime()}")
        shadowOf(app.contentResolver).registerInputStream(u, ByteArrayInputStream(b))
        MapBackground.pick(app, u); MapBackground.awaitForTest()
        assertNull(MapBackground.copying)
        return MapBackground.problem
    }
    private fun left() = File(app.filesDir, "maps").list().orEmpty().toList()

    @Test fun aGoodOneIsKeptAndABadOneChangesNothing() {
        val good = make(File(dir, "a.mbtiles")).readBytes()
        assertNull(pick(good)); assertEquals(listOf("background.mbtiles"), left())
        MapBackground.open(app)!!.use { assertEquals("Two squares", it.name) }
        assertEquals(Mbtiles.NOT_A_MAP, pick("not a map at all, just words".toByteArray()))
        assertNotNull(pick(good.copyOf(good.size / 3)))
        MapBackground.open(app)!!.use { assertEquals("the one before stays", "Two squares", it.name) }
        assertEquals("nothing half done is left", listOf("background.mbtiles"), left())
        MapBackground.remove(app); MapBackground.awaitForTest()
        assertFalse(MapBackground.has(app)); assertNull(MapBackground.open(app))
    }

    @Test fun itNeverFillsThePhone() {
        val good = make(File(dir, "a.mbtiles")).readBytes()
        MapBackground.free = { MapBackground.spare + good.size - 1 }
        assertTrue(pick(good)!!.contains("free space")); assertTrue(left().isEmpty())
        MapBackground.free = { Long.MAX_VALUE }; MapBackground.maxBytes = good.size - 1L
        assertTrue(pick(good)!!.contains("too big")); assertTrue(left().isEmpty())
    }

    /** Most tools leave a file that says it has a write-ahead log. */
    @Test fun aFileLastWrittenWithALogOpens() {
        val b = make(File(dir, "a.mbtiles")).readBytes(); b[18] = 2; b[19] = 2
        assertNull(pick(b))
        MapBackground.open(app)!!.use { assertEquals(Color.RED, colour(it, 1, 0, 0)) }
    }

    /** ⏹ Stop works while the other app says nothing, and another file can be picked after. */
    @Test fun aReadThatNeverComesCanBeStopped() {
        val never = java.util.concurrent.CountDownLatch(1); val begun = java.util.concurrent.CountDownLatch(1)
        val u = Uri.parse("content://files/never")
        shadowOf(app.contentResolver).registerInputStream(u, object : java.io.InputStream() {
            override fun read(): Int { begun.countDown(); never.await(); return -1 }
            override fun read(b: ByteArray, off: Int, len: Int) = read()
        })
        try {
            MapBackground.pick(app, u)
            assertTrue(begun.await(10, java.util.concurrent.TimeUnit.SECONDS)); assertNotNull(MapBackground.copying)
            MapBackground.cancel()
            val end = System.nanoTime() + 8_000_000_000
            while (MapBackground.copying != null && System.nanoTime() < end) Thread.sleep(20)
            assertNull("stopped", MapBackground.copying)
            assertNull(pick(make(File(dir, "a.mbtiles")).readBytes()))
        } finally { never.countDown() }
    }

    @Test fun whatACopyCutShortLeftGoes() {
        val f = File(app.filesDir, "maps/incoming.part").apply { parentFile!!.mkdirs(); writeText("half") }
        MapBackground.tidy(app); MapBackground.awaitForTest()
        assertFalse(f.exists())
    }
}
