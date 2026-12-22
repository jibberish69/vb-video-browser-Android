package app.videobrowser.player.dedupe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/** 🖼 Whether a copy's pictures are only the original's made smaller. (The limits themselves were measured with ffmpeg; see [PictureMatch].) */
class PictureMatchTest {
    /** A landscape at any size, u and v from 0 to 1: hills, and fields each of its own colour. [on]: drawn over it. */
    private fun land(u: Double, v: Double): Int {
        val s = 110 + 40 * sin(9 * u + 3 * sin(5 * v)) + 18 * sin(70 * u) * sin(55 * v)
        val f = ((u * 40).toInt() * 31 + (v * 24).toInt() * 17) % 23
        fun c(x: Double) = x.toInt().coerceIn(0, 255)
        return (c(s + f) shl 16) or (c(s + 14 - f / 2) shl 8) or c(s - 30 + f / 3)
    }
    private fun picture(w: Int, h: Int, noise: Int = 0, ground: (Double, Double) -> Int = ::land, look: (Int) -> Int = { it }, on: (Double, Double) -> Int? = { _, _ -> null }): FloatArray {
        val r = java.util.Random(w.toLong())
        val c = PictureMatch.Cells(w, h)
        val line = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val u = (x + .5) / w; val v = (y + .5) / h
                var p = look(on(u, v) ?: ground(u, v))
                if (noise > 0) p = listOf(16, 8, 0).fold(0) { a, k -> a or (((p shr k and 255) + r.nextInt(2 * noise + 1) - noise).coerceIn(0, 255) shl k) }
                line[x] = p
            }
            c.line(y, line, 0)
        }
        return c.done()
    }
    private val sky = { _: Double, v: Double -> val b = (150 + 60 * v).toInt(); ((b - 40) shl 16) or (b shl 8) or 230 }
    private val night = { u: Double, v: Double -> if (((u * 90).toInt() * 7 + (v * 60).toInt() * 11) % 97 == 0) 0x302418 else 0x0A0B12 }

    @Test fun eachCellIsTheAverageOfWhatIsInIt() {
        for ((w, h) in listOf(3840 to 2160, 1280 to 720, 1000 to 563, 640 to 360, 100 to 50)) {
            picture(w, h, ground = { _, _ -> 0x643C14 }).let { c -> assertEquals("$w", 100f, c.toList().chunked(3).minOf { it[0] }, .02f); assertEquals(60f, c.toList().chunked(3).maxOf { it[1] }, .02f); assertEquals(20f, c.last(), .02f) }
            // Half black, half white, wherever the pixels end.
            picture(w, h, ground = { u, _ -> if (u < .5) 0 else 0xFFFFFF }).let { c -> assertEquals(127.5f, c.average().toFloat(), 1f); assertEquals(0f, c[0], 0f); assertEquals(255f, c.last(), .02f) }
        }
    }

    @Test fun aSmallerCopyIsTheSame() {
        for (ground in listOf(::land, sky, night)) {
            val o = picture(3840, 2160, ground = ground)
            for ((w, h) in listOf(1920 to 1080, 1280 to 720, 640 to 360)) assertTrue("$w", PictureMatch.same(picture(w, h, noise = 6, ground = ground), o))
        }
    }

    @Test fun whateverIsDrawnOnItOrDoneToItIsSeen() {
        fun grey(p: Int) = (((p shr 16 and 255) + (p shr 8 and 255) + (p and 255)) / 3).let { (it shl 16) or (it shl 8) or it }
        fun brighter(p: Int) = listOf(16, 8, 0).fold(0) { a, k -> a or (((p shr k and 255) + 16).coerceAtMost(255) shl k) }
        for ((name, ground) in mapOf("land" to ::land, "sky" to sky, "night" to night)) {
            val o = picture(1920, 1080, ground = ground)
            fun seen(what: String, c: FloatArray) = assertFalse("$name: $what ${PictureMatch.off(c, o)}", PictureMatch.same(c, o))
            // Strokes 2 pixels wide and 10 high, of 1080: small text.
            seen("small text", picture(1280, 720, ground = ground) { u, v -> val x = (u * 1920).toInt(); val y = (v * 1080).toInt(); if (y in 700..709 && x in 300..380 && x % 6 < 2) 0xFFFFFF else null })
            seen("a sticker", picture(1280, 720, ground = ground) { u, v -> if (u * 1920 in 903.0..911.0 && v * 1080 in 500.0..508.0) 0xFF0000 else null })
            seen("a covered part", picture(1280, 720, ground = ground) { u, v -> if (u in .6..0.65 && v in .6..0.67) 0x3C5078 else null })
            seen("black and white", picture(1280, 720, ground = ground, look = ::grey))
            seen("brighter", picture(1280, 720, ground = ground, look = ::brighter))
        }
    }

    @Test fun aDarkPictureWithoutItsColourIsSeen() {
        // Each cell is off by less than a true copy's may be; all of them together aren't.
        val o = picture(1920, 1080, ground = { _, _ -> 0x0A0C12 })
        val c = picture(1280, 720, ground = { _, _ -> 0x0E0E0E })
        assertTrue(c.zip(o).all { (x, y) -> kotlin.math.abs(x - y) < 5 }); assertFalse(PictureMatch.same(c, o))
        assertTrue(PictureMatch.same(picture(1280, 720, ground = { _, _ -> 0x0A0C11 }), o))
    }

    /* ---------- along the video ---------- */

    private val plain = FloatArray(PictureMatch.W * PictureMatch.H * 3) { 100f }
    private val captioned = plain.copyOf().also { a -> for (i in 3000..3300) a[i] = 220f }
    private fun ask(ms: Long, offset: Long = 0, keepMs: Long = ms + offset, stop: () -> Boolean = { false }, keep: (Long) -> FloatArray? = { plain }, goes: (Long) -> FloatArray?) = KeepCheck.closely(keepMs, ms, offset, goes, keep, stop)

    @Test fun textThatShowsForTwoSecondsIsAlwaysSeen() {
        for (ms in listOf(20_000L, 5 * 60_000L, 9 * 60_000L + 333, KeepCheck.LONGEST_MS)) {
            assertNull(ask(ms) { plain })
            var from = 0L
            while (from + 2_000 <= ms) { assertEquals("$from of $ms", KeepCheck.DRAWN, ask(ms) { t -> if (t in from..from + 2_000) captioned else plain }); from += 777 }
        }
        assertEquals(KeepCheck.TOO_LONG, ask(KeepCheck.LONGEST_MS + 1) { plain })
    }

    @Test fun thePictureBesideIsTriedButNotAnotherMoment() {
        fun at(t: Long) = FloatArray(plain.size) { i -> ((i / 3 % PictureMatch.W * 9 + t / 40 * 25) % 200).toFloat() }
        assertNull("half a picture later all along", ask(30_000, keep = { at(it - 20) }) { at(it) })
        assertNull("with its offset", ask(30_000, 750, keep = { at(it - 750) }) { at(it) })
        assertNotNull(ask(30_000, keep = { at(it + 150) }) { at(it) })
    }

    @Test fun whatCantBeReadIsNo() {
        assertNotNull(ask(30_000) { t -> if (t > 20_000) null else plain }); assertNotNull(ask(30_000, keep = { t -> if (t > 20_000) null else plain }) { plain })
        assertNotNull(ask(0) { plain }); assertNotNull(ask(30_000, stop = { true }) { plain })
    }
}
