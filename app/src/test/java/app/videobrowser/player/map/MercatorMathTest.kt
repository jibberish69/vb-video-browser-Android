package app.videobrowser.player.map

import app.videobrowser.player.drone.FlightMath
import app.videobrowser.player.drone.FlightSample
import app.videobrowser.player.map.MercatorMath.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MercatorMathTest {
    private fun at(lat: Double, lon: Double, t: Long = 0) = FlightSample(t, (lat * 1e7).toInt(), (lon * 1e7).toInt())
    private fun line(vararg p: Pair<Double, Double>) = FlightLine.of(p.mapIndexed { i, (la, lo) -> at(la, lo, i * 500L) })!!

    @Test fun placesAreWhereWebMapsHaveThem() {
        assertEquals(0.5, MercatorMath.x(0.0), 1e-12); assertEquals(0.5, MercatorMath.y(0.0), 1e-12)
        assertEquals("the edge of web maps", 0.0, MercatorMath.y(85.0511287798066), 1e-9)
        // Zurich at zoom 10 is the square 536, 358 on every web map.
        assertEquals(536, (MercatorMath.x(8.54) * 1024).toInt()); assertEquals(358, (MercatorMath.y(47.37) * 1024).toInt())
        for ((la, lo) in listOf(47.123456 to 8.765432, -33.9 to 151.2, 89.9 to -179.9)) {
            assertEquals(la, MercatorMath.lat(MercatorMath.y(la)), 1e-7); assertEquals(lo, MercatorMath.lon(MercatorMath.x(lo)), 1e-7)
        }
        assertEquals("47.12346° N, 8.76543° E", MercatorMath.place(MercatorMath.x(8.765432), MercatorMath.y(47.123456)))
        assertEquals("33.90000° S, 70.50000° W", MercatorMath.place(MercatorMath.x(-70.5) + 3, MercatorMath.y(-33.9)))
    }

    @Test fun thePolesAreFarButNotInfinitelyFar() {
        for (la in listOf(90.0, -90.0, 89.999)) assertTrue(MercatorMath.y(la).isFinite() && abs(MercatorMath.y(la)) < 2.1)
        val l = line(89.95 to 10.0, 90.0 to 10.0, 89.95 to -170.0)
        assertTrue(l.box.minY.isFinite())
        val z = MercatorMath.zoomFor(l.box, 1000.0, 1000.0, 256.0, 0.0)
        assertTrue("$z", z in 0.0..MercatorMath.MAX_ZOOM)
    }

    @Test fun aFlightAcrossThe180thMeridianGoesOn() {
        val l = line(-17.0 to 179.9990, -17.0 to 179.9998, -17.0 to -179.9994, -17.0 to -179.9990)
        assertTrue("it doesn't go round the world: ${l.box}", l.box.maxX - l.box.minX < 1e-4)
        // Tapped or a clip in the middle of the step across: there, not in Africa.
        val (x, _) = l.at(750)
        assertTrue("${MercatorMath.lon(x)}", abs(MercatorMath.lon(x)) > 179.999)
        val b = MercatorMath.around(listOf(l.box, line(-17.0 to -179.5).box, line(-17.0 to 179.5).box))!!
        assertEquals(1.0 / 360, b.maxX - b.minX, 1e-6)
        assertEquals(180.0, abs(MercatorMath.lon(b.midX)), 1e-2)
    }

    @Test fun theBoxIsTheSmallestWithAllOfThem() {
        fun b(from: Double, to: Double) = Box(from, 0.4, to, 0.5)
        fun span(vararg l: Box) = MercatorMath.around(l.toList())!!.let { it.minX to it.maxX }
        assertNull(MercatorMath.around(emptyList()))
        span(b(0.3, 0.3)).let { (a, c) -> assertEquals(0.3, a, 1e-12); assertEquals(0.3, c, 1e-12) }
        span(b(0.2, 0.25), b(0.4, 0.45)).let { (a, c) -> assertEquals(0.2, a, 1e-12); assertEquals(0.45, c, 1e-12) }
        span(b(0.95, 0.96), b(0.05, 0.06)).let { (a, c) -> assertEquals(0.95, a, 1e-12); assertEquals(1.06, c, 1e-12) }
        // One across the meridian covers part of what looks like the widest gap.
        span(b(0.9, 1.3), b(0.05, 0.1), b(0.5, 0.6)).let { (a, c) -> assertEquals(0.9, a, 1e-12); assertEquals(1.6, c, 1e-12) }
        // Counted from another turn: the same place.
        span(b(-0.05, 0.05)).let { (a, c) -> assertEquals(0.95, a, 1e-12); assertEquals(1.05, c, 1e-12) }
        span(b(0.0, 0.6), b(0.5, 1.1)).let { (a, c) -> assertEquals(1.0, c - a, 1e-12) }
    }

    @Test fun itFitsInTheScreen() {
        val box = line(47.0 to 8.0, 47.01 to 8.03).box
        val z = MercatorMath.zoomFor(box, 800.0, 600.0, 256.0, 0.0)
        val world = 256 * Math.pow(2.0, z)
        assertTrue((box.maxX - box.minX) * world <= 800.001 && (box.maxY - box.minY) * world <= 600.001)
        assertTrue("and fills it one way", (box.maxX - box.minX) * world > 799 || (box.maxY - box.minY) * world > 599)
        val one = MercatorMath.zoomFor(line(47.0 to 8.0).box, 800.0, 600.0, 256.0, 0.0)
        assertEquals("one place: ${MercatorMath.MIN_SPAN_M} m around it", 200.0, 600 * MercatorMath.metresAcross(MercatorMath.y(47.0)) / (256 * Math.pow(2.0, one)), 0.01)
        assertEquals(0.0, MercatorMath.zoomFor(box, 0.0, -5.0, 256.0, 0.0), 0.0)
    }

    @Test fun theScaleBarIsTrue() {
        // 200 m by the scale bar's reckoning are 200 m on the ground.
        val y = MercatorMath.y(47.0)
        val d = 200 / MercatorMath.metresAcross(y)
        assertEquals(200.0, FlightMath.haversine(47.0, 8.0, 47.0, MercatorMath.lon(MercatorMath.x(8.0) + d)), 0.5)
        assertEquals(50.0, MercatorMath.scaleBar(1.0, 99.0), 1e-9); assertEquals(100.0, MercatorMath.scaleBar(1.0, 100.0), 1e-9)
        assertEquals(1000.0, MercatorMath.scaleBar(10.0, 110.0), 1e-9); assertEquals(0.0, MercatorMath.scaleBar(0.0, 100.0), 0.0)
        assertEquals("5 km", MercatorMath.distance(5000.0)); assertEquals("200 m", MercatorMath.distance(200.0)); assertEquals("0.5 m", MercatorMath.distance(0.5))
    }

    @Test fun aLineIsCutAtTheEdges() {
        val o = DoubleArray(4)
        assertTrue(MercatorMath.cut(-1e9, 50.0, 1e9, 50.0, 0.0, 0.0, 100.0, 100.0, o)); assertEquals(listOf(0.0, 50.0, 100.0, 50.0), o.toList())
        assertFalse(MercatorMath.cut(-60.0, 50.0, 40.0, 150.0, 0.0, 0.0, 100.0, 100.0, o))
        assertTrue(MercatorMath.cut(5.0, 5.0, 5.0, 5.0, 0.0, 0.0, 100.0, 100.0, o)); assertEquals(listOf(5.0, 5.0, 5.0, 5.0), o.toList())
        assertFalse(MercatorMath.cut(200.0, 5.0, 200.0, 5.0, 0.0, 0.0, 100.0, 100.0, o))
    }

    @Test fun whatHasNoPlaceIsLeftOut() {
        assertNull(FlightLine.of(emptyList())); assertNull(FlightLine.of(listOf(FlightSample(0), FlightSample(500))))
        val one = FlightLine.of(listOf(FlightSample(0), at(47.0, 8.0, 500), FlightSample(1000)))!!
        assertTrue(one.single); assertEquals(one.at(0), one.at(99_000))
        assertEquals(0, one.level(10).boxes.size)
        // Half a second without GPS: one line. A minute: two.
        fun pieces(gap: Long): Int { val l = FlightLine.of(listOf(at(47.0, 8.0, 0), at(47.001, 8.0, 500), at(47.002, 8.0, 500 + gap), at(47.003, 8.0, 1000 + gap)))!!
            var n = 0; l.stretches(l.level(21), Box(0.0, 0.0, 1.0, 1.0)) { _, _ -> n++ }; return n }
        assertEquals(3, pieces(1_000)); assertEquals(2, pieces(60_000))
    }

    @Test fun farOffALongFlightIsAFewPoints() {
        val l = FlightLine.of(List(36_000) { i -> at(47.0 + i * 1e-6, 8.0 + (i % 200) * 1e-6, i * 500L) })!!
        assertEquals(36_000, l.level(21).index.size)
        assertTrue("${l.level(8).index.size}", l.level(8).index.size in 2..60)
        for (z in 0..21) { val x = l.level(z).index; assertEquals(0, x.first()); assertEquals(35_999, x.last()) }
        // And near by, only the pieces on the screen are gone through.
        var n = 0; l.stretches(l.level(21), Box(l.x[100], l.y[100], l.x[100], l.y[100])) { _, _ -> n++ }
        assertTrue("$n", n in 1..FlightLine.PIECE * 8)
    }

    @Test fun thinningNeverStraysFar() {
        val r = java.util.Random(7)
        var la = 47.0; var lo = 8.0
        val l = FlightLine.of(List(5_000) { i -> la += r.nextGaussian() * 2e-5; lo += r.nextGaussian() * 2e-5; at(la, lo, i * 500L) })!!
        for (z in listOf(10, 14, 17)) {
            val x = l.level(z).index; val least = 1.0 / (256.0 * Math.pow(2.0, z.toDouble()))
            for (k in 1 until x.size) for (i in x[k - 1]..x[k]) assertTrue(Math.hypot(l.x[i] - l.x[x[k - 1]], l.y[i] - l.y[x[k - 1]]) <= least || i == x[k])
        }
    }
}
