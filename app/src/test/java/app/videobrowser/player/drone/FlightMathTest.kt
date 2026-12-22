package app.videobrowser.player.drone

import app.videobrowser.player.drone.DroneKit.flight
import app.videobrowser.player.drone.DroneKit.flown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🛩 What a flight's samples say (docs/ROADMAP-5.md §6.4). */
class FlightMathTest {
    private fun near(want: LongRange, got: LongRange?, by: Long = 1_000) =
        assertTrue("$got, not about $want", got != null && got.first in want.first - by..want.first + by && got.last in want.last - by..want.last + by)

    @Test fun metresBetweenPlacesFarApartAndClose() {
        assertEquals("Paris to London", 343_500.0, FlightMath.haversine(48.8566, 2.3522, 51.5074, -0.1278), 1_000.0)
        assertEquals("a degree of latitude", 111_195.0, FlightMath.haversine(0.0, 0.0, 1.0, 0.0), 5.0)
        assertEquals("across the date line", 22_239.0, FlightMath.haversine(0.0, 179.9, 0.0, -179.9), 5.0)
        assertEquals(0.0, FlightMath.haversine(47.0, 8.0, 47.0, 8.0), 0.0)
    }

    @Test fun takeoffAndLandingGo() {
        // At 5 m 7.5 s in, and again 7.5 s before the end.
        near(7_500L..82_500L, FlightMath.mainPart(DroneKit.whole(90), 90_000))
    }

    /** Off a cliff and down into the valley: the takeoff is where it leaves its height, not where it is first above it. */
    @Test fun belowWhereItTookOffIsFlyingToo() {
        val s = flight(90, height = { t -> -minOf(40.0, maxOf(0.0, (t - 5) * 2)) }, north = { t -> flown(t, 10.0, 5.0) })
        near(7_500L..90_000L, FlightMath.mainPart(s, 90_000))
        assertEquals(84_000.0, FlightMath.summary(s)!!.airMs.toDouble(), 2_000.0)
        // Back up again and down where it began.
        val back = flight(90, height = { t -> -minOf(40.0, maxOf(0.0, (t - 5) * 2), maxOf(0.0, (85 - t) * 2)) }, north = { t -> flown(minOf(t, 70.0), 10.0, 5.0) })
        near(7_500L..82_500L, FlightMath.mainPart(back, 90_000))
        // Landed where it took off, and the barometer has drifted a little below.
        val drift = DroneKit.whole(90).map { if (it.t > 80_000 && it.height < 30) it.copy(height = it.height - 30) else it }
        near(7_500L..82_500L, FlightMath.mainPart(drift, 90_000), 2_000)
    }

    /** No heights in the file: by the speed alone. */
    @Test fun withoutHeightsTheStillEndsGo() {
        val s = flight(80, height = { null }, north = { t -> flown(minOf(t, 60.0), 12.0, 6.0) })
        near(12_000L..60_000L, FlightMath.mainPart(s, 80_000), 1_500)
    }

    @Test fun aLowHoverAfterTakeoffCountsToo() {
        // Up to 4 m and stays there, moving: the climb is over at 3 m and more.
        val s = flight(60, height = { minOf(4.0, it) }, north = { flown(it, 4.0, 3.0) })
        near(4_000L..60_000L, FlightMath.mainPart(s, 60_000), 1_500)
    }

    @Test fun stillEndsInTheAirGo() {
        val s = flight(80, height = { 30.0 }, north = { t -> flown(minOf(t, 60.0), 12.0, 6.0) })
        near(12_000L..60_000L, FlightMath.mainPart(s, 80_000), 1_500)
        // The camera turning while nothing else moves is part of it.
        val g = flight(80, height = { 30.0 }, north = { t -> flown(t, 12.0, 6.0) }, pitch = { t -> -90 + minOf(t, 10.0) * 9 })
        near(12_000L..80_000L, FlightMath.mainPart(g, 80_000), 1_500)
    }

    @Test fun atMostAMinuteAndAtLeastThreeSeconds() {
        val s = flight(200, height = { 30.0 }, north = { flown(it, 100.0, 6.0) })
        assertEquals(60_000L..200_000L, FlightMath.mainPart(s, 200_000))
        assertNull(FlightMath.mainPart(flight(60, height = { 30.0 }, north = { flown(it, 2.0, 6.0) }), 60_000))
        assertNull("hovering all the way is what was filmed", FlightMath.mainPart(flight(200, height = { 30.0 }), 200_000))
    }

    @Test fun aFlightInTwoFiles() {
        val first = flight(60, height = { minOf(40.0, it * 2) }, north = { flown(it, 5.0, 5.0) })
        val last = flight(60, height = { minOf(40.0, maxOf(0.0, (55 - it) * 2)) }, north = { flown(minOf(it, 30.0), 0.0, 5.0) })
        near(2_500L..60_000L, FlightMath.mainPart(first, 60_000, first = true, last = false))
        near(0L..52_500L, FlightMath.mainPart(last, 60_000, first = false, last = true))
        assertNull("one in the middle", FlightMath.mainPart(DroneKit.whole(90), 90_000, first = false, last = false))
    }

    @Test fun tooShortOrNeverUp() {
        assertNull(FlightMath.mainPart(DroneKit.whole(24, top = 8.0), 24_000))
        assertNull("on the ground", FlightMath.mainPart(flight(60, height = { 0.2 }), 60_000))
        assertNull("heights not known", FlightMath.mainPart(flight(60, height = { null }), 60_000))
        assertNull(FlightMath.mainPart(emptyList(), 60_000))
        assertNull("only a place", FlightMath.mainPart(listOf(FlightSample(0, 1, 1)), 60_000))
    }

    @Test fun lostGpsLeavesTheHeights() {
        val s = DroneKit.whole(90).mapIndexed { i, p -> if (i % 40 < 30) p.copy(lat = FlightSample.NONE, lon = FlightSample.NONE) else p }
        near(7_500L..82_500L, FlightMath.mainPart(s, 90_000))
        assertNull("no telling whether it stood still", FlightMath.mainPart(flight(80, { 30.0 }, { null }), 80_000))
    }

    @Test fun revealByTheGimbal() {
        val s = flight(60, height = { 30.0 }, north = { it * 3 }, pitch = { t -> if (t < 20) -80.0 else if (t < 25) -80 + (t - 20) * 16 else 0.0 })
        val m = FlightMath.moments(s, 60_000).single()
        assertEquals(FlightMath.Why.REVEAL, m.why)
        assertTrue("${m.range}", 23_000 in m.range && m.range.last - m.range.first in 3_000..10_000)
        // A flick of a second, and a tilt that takes twenty, aren't.
        assertTrue(FlightMath.moments(flight(60, { 30.0 }, { it * 3 }, { t -> if (t < 20) -80.0 else 0.0 }), 60_000).isEmpty())
        assertTrue(FlightMath.moments(flight(60, { 30.0 }, { it * 3 }, { t -> -80 + maxOf(0.0, minOf(40.0, t - 15)) * 2 }), 60_000).isEmpty())
    }

    @Test fun revealByClimbing() {
        val s = flight(60, height = { t -> 10 + maxOf(0.0, minOf(6.0, t - 30)) * 4 }, north = { it * 3 })
        val m = FlightMath.moments(s, 60_000).single()
        assertEquals(FlightMath.Why.REVEAL, m.why)
        near(30_000L..36_000L, m.range, 1_500)
        assertTrue("the takeoff is none", FlightMath.moments(DroneKit.whole(90), 90_000).none { it.range.first < 7_000 })
    }

    @Test fun fastPass() {
        val fast = { t: Double -> flown(minOf(t, 30.0), 0.0, 3.0) + flown(minOf(t, 34.0), 30.0, 14.0) + flown(t, 34.0, 3.0) }
        val m = FlightMath.moments(flight(60, { 12.0 }, fast), 60_000).single()
        assertEquals("🛩 Fast pass", m.why.label)
        near(30_000L..34_000L, m.range, 1_500)
        assertTrue("too high up to feel it", FlightMath.moments(flight(60, { 80.0 }, fast), 60_000).isEmpty())
        val long = FlightMath.moments(flight(60, { 12.0 }, { it * 14 }), 60_000).single()
        assertEquals(10_000L, long.range.last - long.range.first)
    }

    @Test fun theFigures() {
        val s = FlightMath.summary(DroneKit.whole(90))!!
        assertEquals(40, s.maxHeightM)
        assertEquals(78_000.0, s.airMs.toDouble(), 2_000.0)
        assertEquals(300.0, s.metres!!, 15.0)
        assertEquals("1:18 in the air, up to 40 m, 300 m flown", FlightMath.say(FlightMath.Summary(78_400, 40, 300.2)))
        assertEquals("4:12 in the air, up to 87 m, 1.9 km flown", FlightMath.say(FlightMath.Summary(252_000, 87, 1_900.0)))
        assertEquals("1:00:01 in the air", FlightMath.say(FlightMath.Summary(3_601_000, null, null)))
        assertNull(FlightMath.summary(listOf(FlightSample(0, 1, 1))))
    }

    @Test fun aJumpOfTheGpsIsNoSpeed() {
        val s = flight(20, { 30.0 }, { t -> if (t == 10.0) 5_000.0 else 0.0 })
        assertTrue(FlightMath.withSpeed(s).none { it.speed != FlightSample.NONE && it.speedMs > 60 })
        assertTrue(FlightMath.summary(s)!!.metres!! < 1.0)
    }

    @Test fun aSpeedTheFileGaveStands() = assertEquals(123, FlightMath.withSpeed(flight(5, { 9.0 }, { it * 9 }).map { it.copy(speed = 123) })[4].speed)
}
