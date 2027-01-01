package app.videobrowser.player.dedupe

import app.videobrowser.player.dedupe.PHashMath.Two
import app.videobrowser.player.dedupe.PHashMath.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PHashMathTest {
    private fun print(seed: Int, ms: Long, w: Int = 192, h: Int = 108, noise: Int = 0) = PHashMath.print(PHashMath.grey(CopiesRig.picture(seed, ms, w, h, noise), w, h))
    /** The same picture, noisy as a low bitrate leaves it, at a quarter of the width and height. */
    private fun smaller(seed: Int): PHashMath.Print {
        val big = CopiesRig.picture(seed, 0, 192, 108, noise = 8)
        val rgb = IntArray(48 * 27 * 3) { i ->
            val x = i / 3 % 48 * 4; val y = i / 3 / 48 * 4
            (0 until 16).sumOf { big[((y + it / 4) * 192 + x + it % 4) * 3 + i % 3] } / 16
        }
        return PHashMath.print(PHashMath.grey(rgb, 48, 27))
    }
    private val times = PHashMath.times(60_000)

    @Test fun aSmallerCopyOfAPictureIsWithinFourBitsAndOthersFarApart() {
        val near = (1..20).map { PHashMath.distance(print(it, 0), smaller(it)) }
        assertTrue("$near", near.max() <= 4)
        val apart = (1..20).map { PHashMath.distance(print(it, 0), print(it + 40, 0)) }
        assertTrue("$apart", apart.average() > 20)
        val turned = PHashMath.grey(IntArray(48 * 27 * 3) { i -> i / 3 % 48 * 5 }, 48, 27)
        assertEquals("brighter to the right all the way: no bit", 0L, PHashMath.print(turned).bits)
        assertEquals(64, PHashMath.distance(PHashMath.print(turned), PHashMath.print(turned.map { 255 - it }.toIntArray())))
    }

    @Test fun flatPicturesAreWeak() {
        assertTrue(PHashMath.print(IntArray(72) { 3 }).weak)
        assertTrue("noise is no picture", PHashMath.print(IntArray(72) { 120 + it % 5 }).weak)
        assertTrue("nor is a timestamp on black", PHashMath.print(IntArray(72) { if (it < 3) 255 else 0 }).weak)
        assertFalse(print(1, 0).weak)
        assertEquals("a dark screen's noise makes no bits", 0L, PHashMath.print(IntArray(72) { 3 + it % 2 }).bits)
    }

    @Test fun findsThatTheCopyStarts750MsLater() {
        val copy = times.map { print(3, it + 750, 48, 27, 3) }
        val probes = PHashMath.probes(copy).map { times[it] to copy[it] }
        assertEquals(5, probes.size)
        assertEquals(750L, PHashMath.offset(probes, { print(3, it) }))
        assertEquals(null, PHashMath.offset(probes, { print(3, it) }, stop = { true }))
    }

    @Test fun aSceneThatHardlyMovesIsNotShifted() {
        val still = print(3, 0)
        assertEquals(0L, PHashMath.offset(times.take(5).map { it to still }, { t -> if (t % 3000 == 0L && t != 3_000L) still else still.copy(bits = still.bits xor 1L) }))
    }

    @Test fun judges() {
        val same = times.map { Two(print(3, it, 48, 27, 3), print(3, it)) }
        assertEquals(Verdict.SAME, PHashMath.judge(same))
        assertEquals(Verdict.DIFFERENT, PHashMath.judge(times.map { Two(print(3, it), print(9, it)) }))
        val dark = PHashMath.Print(0, true)
        assertEquals("ten that show something are enough", Verdict.SAME, PHashMath.judge(same.take(10) + List(9) { Two(dark, dark) }))
        assertEquals("nine aren't", Verdict.UNSURE, PHashMath.judge(same.take(9) + List(10) { Two(dark, dark) }))
        assertEquals("three may be off or missing", Verdict.SAME, PHashMath.judge(same.take(16) + List(3) { Two(null, dark) }))
        assertEquals("not four", Verdict.DIFFERENT, PHashMath.judge(same.take(15) + List(4) { Two(null, dark) }))
        assertFalse(PHashMath.ruledOut(same))
        assertTrue(PHashMath.ruledOut(times.map { Two(print(3, it), print(9, it)) }))
    }
}
