package app.videobrowser.player

import app.videobrowser.player.catalog.CatalogMath
import app.videobrowser.player.catalog.CatalogMath.Kind
import app.videobrowser.player.catalog.CatalogMath.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🔎 The scene catalog: what the detector's answer says, and how a video splits into action, breaks and close-ups. */
class CatalogTest {
    /** A detector answer with [boxes] (label, score, centre x, centre y, width, height in pixels of 320). */
    private fun answer(count: Int, vararg boxes: List<Any>): FloatArray {
        val rows = 4 + CatalogMath.LABELS.size
        val out = FloatArray(rows * count)
        boxes.forEachIndexed { i, b ->
            out[i] = (b[2] as Number).toFloat(); out[count + i] = (b[3] as Number).toFloat()
            out[2 * count + i] = (b[4] as Number).toFloat(); out[3 * count + i] = (b[5] as Number).toFloat()
            out[(4 + CatalogMath.LABELS.indexOf(b[0] as String)) * count + i] = (b[1] as Number).toFloat()
        }
        return out
    }

    @Test fun theDetectorsAnswerIsReadAndOverlappingBoxesKeepTheSurest() {
        val out = answer(10,
            listOf("BUTTOCKS_EXPOSED", 0.9f, 160, 160, 200, 200),
            listOf("BUTTOCKS_EXPOSED", 0.7f, 165, 160, 200, 200), // the same region again, less sure
            listOf("FACE_FEMALE", 0.8f, 40, 40, 40, 40),
            listOf("FEET_EXPOSED", 0.2f, 300, 300, 20, 20), // too unsure
        )
        val r = CatalogMath.regions(out, 10)
        assertEquals(listOf("BUTTOCKS_EXPOSED", "FACE_FEMALE"), r.map { it.label })
        val hips = r.first()
        assertEquals(0.9f, hips.score, 1e-6f)
        assertEquals((200f / 320) * (200f / 320), hips.area, 1e-4f)
        val look = CatalogMath.look(5000, r)
        assertEquals(0.9f, look.nudity, 1e-6f)
        assertTrue("a close-up of the hips", look.hips > 0.25f)
        assertEquals(0f, look.genitals, 0f)
        assertTrue(!look.faceOnly)
        assertTrue("only a face", CatalogMath.look(0, r.filter { it.label == "FACE_FEMALE" }).faceOnly)
    }

    private fun looks(vararg nudity: Float, genitals: (Int) -> Float = { 0f }) =
        nudity.mapIndexed { i, n -> Look(i * 1000L, n, genitals(i), 0f, false) }

    @Test fun aVideoSplitsIntoActionAndBreaksWithShortGapsBridgedAndOddFramesIgnored() {
        // 0-4 s talk, 5-14 s action with one dark frame at 9 s and a 2 s dip at 11-12 s, 15-19 s talk, 20-21 s a flash.
        val n = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0.8f, 0.9f, 0.9f, 0.8f, 0f, 0.9f, 0.1f, 0.1f, 0.8f, 0.9f, 0f, 0f, 0f, 0f, 0f, 0.9f, 0.9f, 0f, 0f)
        val s = CatalogMath.stretches(looks(*n), durationMs = 24_000)
        val action = s.filter { it.kind == Kind.ACTION }
        assertEquals("one stretch: the odd frame and the short dip don't split it; the flash is too short", 1, action.size)
        assertEquals(5_000L, action[0].startMs)
        assertEquals(15_000L, action[0].endMs)
        assertEquals(listOf(0L to 5_000L, 15_000L to 24_000L), s.filter { it.kind == Kind.BREAK }.map { it.startMs to it.endMs })
        // ✂ Keep the action: just that, widened a little.
        assertEquals(listOf(4_500L..15_500L), CatalogMath.keep(s, 24_000))
        assertTrue("turned down", CatalogMath.keep(s, 24_000, dropped = setOf(5_000L)).isEmpty())
    }

    @Test fun closeUpsAreFoundWhereTheRegionFillsAQuarterOfTheFrame() {
        val n = FloatArray(12) { 0.9f }
        val s = CatalogMath.stretches(looks(*n) { i -> if (i in 3..7) 0.4f else 0.05f }, durationMs = 12_000)
        val close = s.filter { it.kind == Kind.CLOSE_GENITALS }
        assertEquals(listOf(3_000L to 8_000L), close.map { it.startMs to it.endMs })
        assertTrue(s.none { it.kind == Kind.CLOSE_HIPS })
    }

    @Test fun anUprightFrameIsFittedIntoTheSquareAndItsBoxesMappedBack() {
        val f = CatalogMath.fit(1080, 1920)
        assertEquals(180, f.w); assertEquals(320, f.h); assertEquals(70, f.padX); assertEquals(0, f.padY)
        // A box covering the middle of the picture inside the square...
        val inSquare = CatalogMath.Region("BUTTOCKS_EXPOSED", 0.9f, (70 + 45) / 320f, 0.25f, (70 + 135) / 320f, 0.75f)
        val back = CatalogMath.inFrame(inSquare, f)
        // ...is the middle half of the frame itself.
        assertEquals(0.25f, back.x1, 1e-3f); assertEquals(0.75f, back.x2, 1e-3f)
        assertEquals(0.25f, back.y1, 1e-3f); assertEquals(0.75f, back.y2, 1e-3f)
        assertEquals(1000L, CatalogMath.step(20 * 60_000L))
        assertEquals(2000L, CatalogMath.step(80 * 60_000L))
    }

    @Test fun lookedAtEveryThreeSecondsTheActionRunsToTheEnd() {
        // A long video, looked at every 3 s, action all the way: it runs to the very end, no break after it.
        val looks = (0 until 40).map { Look(it * 3000L, 0.9f, 0f, 0f, false) }
        val s = CatalogMath.stretches(looks, durationMs = 120_000, stepMs = 3000)
        assertEquals(listOf(0L to 120_000L), s.filter { it.kind == Kind.ACTION }.map { it.startMs to it.endMs })
        assertTrue(s.none { it.kind == Kind.BREAK })
    }

    @Test fun theBandUnderTheBarShowsActionThenCloseUpsAndLeavesBreaksBare() {
        val s = listOf(
            CatalogMath.Stretch(0, 10_000, Kind.BREAK),
            CatalogMath.Stretch(10_000, 50_000, Kind.ACTION),
            CatalogMath.Stretch(20_000, 30_000, Kind.CLOSE_HIPS),
            CatalogMath.Stretch(50_000, 100_000, Kind.BREAK),
        )
        val spans = CatalogMath.spans(s, 100_000)
        assertEquals(listOf(Triple(0.1f, 0.5f, CatalogMath.ACTION_COLOUR), Triple(0.2f, 0.3f, CatalogMath.CLOSE_COLOUR)), spans)
        assertTrue(CatalogMath.spans(s, 0).isEmpty())
    }

    @Test fun onlyTheCloseUpsCanBeKeptJoinedWhereTheyOverlap() {
        val s = listOf(
            CatalogMath.Stretch(0, 60_000, Kind.ACTION),
            CatalogMath.Stretch(10_000, 20_000, Kind.CLOSE_HIPS),
            CatalogMath.Stretch(19_000, 25_000, Kind.CLOSE_GENITALS),
            CatalogMath.Stretch(40_000, 45_000, Kind.CLOSE_HIPS),
        )
        assertEquals(listOf(9_500L..25_500L, 39_500L..45_500L), CatalogMath.keep(s, 60_000, kinds = CatalogMath.CLOSE_UPS))
        assertEquals(listOf(0L..60_000L), CatalogMath.keep(s, 60_000))
    }

    @Test fun aShortSeekOfTheOwnersIntoABreakLetsItPlay() {
        val breaks = listOf(CatalogMath.Stretch(10_000, 30_000, Kind.BREAK))
        val k = CatalogMath.BreakSkipper()
        k.next(breaks, 8_000, true, false)
        // Two seconds ahead, to a mark inside the break: that is the owner's choice.
        k.userMoved()
        assertEquals(null, k.next(breaks, 10_500, true, false))
        assertEquals(null, k.next(breaks, 10_700, true, false))
        // Without it, playing on into a break jumps over it.
        val p = CatalogMath.BreakSkipper()
        p.next(breaks, 9_800, true, false)
        assertEquals(30_000L, p.next(breaks, 10_000, true, false))
    }

    @Test fun breaksArePlayedOverOnlyWhenPlayingRunsIntoThem() {
        val breaks = listOf(
            CatalogMath.Stretch(0, 10_000, Kind.BREAK),
            CatalogMath.Stretch(30_000, 32_000, Kind.BREAK), // too short to bother
            CatalogMath.Stretch(50_000, 70_000, Kind.BREAK),
        )
        val k = CatalogMath.BreakSkipper()
        // From the start: the opening break is jumped over.
        assertEquals(10_000L, k.next(breaks, 0, playing = true, seeking = false))
        assertEquals(null, k.next(breaks, 10_200, true, false))
        assertEquals("short ones play", null, k.next(breaks, 30_000.also { k.next(breaks, 29_800, true, false) }, true, false))
        // Playing on into the next one.
        k.next(breaks, 49_800, true, false).let { assertEquals(null, it) }
        assertEquals(70_000L, k.next(breaks, 50_000, true, false))
        // Seeking back into it: it plays, all the way through.
        assertEquals(null, k.next(breaks, 55_000, true, false))
        assertEquals(null, k.next(breaks, 55_200, true, false))
        assertEquals(null, k.next(breaks, 60_000.also { (55_400L..59_800L step 200).forEach { p -> k.next(breaks, p, true, false) } }, true, false))
        // Out of it, then back in by playing again later (looped round): skipped again.
        k.next(breaks, 71_000, true, false)
        k.reset()
        assertEquals(10_000L, k.next(breaks, 200, true, false))
        // Paused in a break, or a break near its end: play on.
        k.reset(); k.next(breaks, 0, false, false)
        assertEquals(null, k.next(breaks, 200, false, false))
        k.reset(); k.next(breaks, 68_400, true, false)
        assertEquals(null, k.next(breaks, 68_600, true, false))
        // Dragging the bar into a break: it's theirs to watch.
        k.reset(); k.next(breaks, 49_800, true, false)
        assertEquals(null, k.next(breaks, 50_000, true, true))
        assertEquals(null, k.next(breaks, 50_200, true, false))
    }

    @Test fun newVideosAreLookedThroughNewestFirstSkippingTheLookedAtPrivateAndRemote() {
        fun v(n: Int, modified: Long, uri: String = "content://media/external/video/media/$n", dur: Long = 60_000) =
            app.videobrowser.player.data.VideoRef(uri, "v$n.mp4", 1, durationMs = dur, modified = modified)
        val all = listOf(
            v(1, 100), v(2, 500), v(3, 300), v(4, 900),
            v(5, 800, uri = "http://pc/media/5.mp4"), // the PC's
            v(6, 700, dur = 0), // length not known yet
        )
        val scanned = setOf(all[2].key) // v3 looked at already
        val private = setOf(all[3].key) // v4 in the private area
        val picked = app.videobrowser.player.catalog.AutoScan.pick(all, { it in scanned }, { it in private })
        assertEquals(listOf("v2.mp4", "v1.mp4"), picked.map { it.name })
        assertEquals(listOf("v2.mp4"), app.videobrowser.player.catalog.AutoScan.pick(all, { it in scanned }, { it in private }, max = 1).map { it.name })
    }

    @Test fun nothingSeenMeansNoStretches() {
        assertTrue(CatalogMath.stretches(emptyList(), 10_000).isEmpty())
        assertTrue(CatalogMath.keep(emptyList(), 10_000).isEmpty())
    }
}
