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
import java.io.RandomAccessFile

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
        )) assertEquals(view, Mbtiles.ODD, turnedDown(make(File(dir, "v.mbtiles"), tiles = false) { it.execSQL("CREATE VIEW tiles AS $view") }))
        assertEquals(Mbtiles.ODD, turnedDown(make(File(dir, "p.mbtiles")) { d -> repeat(250) { d.execSQL("CREATE TABLE t$it (a)") } }))
    }

    @Test fun aQuestionWithoutEndIsStopped() {
        Mbtiles.timeLimitMs = 300
        // Plain joins only, but more rows than could ever be gone through.
        val f = make(File(dir, "s.mbtiles"), tiles = false) { d ->
            d.execSQL("CREATE TABLE n (i integer)"); repeat(300) { d.execSQL("INSERT INTO n VALUES ($it)") }
            d.execSQL("CREATE VIEW tiles AS SELECT a.i AS zoom_level, b.i AS tile_column, c.i AS tile_row, d.i AS tile_data FROM n a, n b, n c, n d, n e WHERE a.i + b.i + c.i + d.i + e.i = 99999")
        }
        val at = System.nanoTime()
        assertTrue(turnedDown(f).contains("too slow"))
        assertTrue("in seconds: ${(System.nanoTime() - at) / 1e9}", System.nanoTime() - at < 5_000_000_000)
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

    /** Most tools leave a file that says it has a write-ahead log, which nobody can open for reading only. */
    @Test fun aFileLastWrittenWithALogOpens() {
        val b = make(File(dir, "a.mbtiles")).readBytes(); b[18] = 2; b[19] = 2
        assertNull(pick(b))
        assertEquals(1.toByte(), RandomAccessFile(MapBackground.file(app), "r").use { it.seek(18); it.readByte() })
        MapBackground.open(app)!!.use { assertEquals(Color.RED, colour(it, 1, 0, 0)) }
    }

    @Test fun whatACopyCutShortLeftGoes() {
        val f = File(app.filesDir, "maps/incoming.part").apply { parentFile!!.mkdirs(); writeText("half") }
        MapBackground.tidy(app); MapBackground.awaitForTest()
        assertFalse(f.exists())
    }
}
