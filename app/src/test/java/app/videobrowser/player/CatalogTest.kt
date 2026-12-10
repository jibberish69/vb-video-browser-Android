package app.videobrowser.player

import app.videobrowser.player.catalog.CatalogMath
import app.videobrowser.player.catalog.CatalogMath.Kind
import app.videobrowser.player.catalog.CatalogMath.Look
import app.videobrowser.player.catalog.FoundMath
import app.videobrowser.player.data.VideoRef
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

    @Test fun anOlderScanCannotExtendAStretchPastTheNewVideoEnd() {
        val looks = (0 until 20).map { i ->
            val active = i < 8 || i in 11..16
            Look(i * 1000L, if (active) 0.9f else 0f, 0f, if (active) 0.4f else 0f, false)
        }
        assertEquals(listOf(CatalogMath.Stretch(0, 5_500, Kind.ACTION), CatalogMath.Stretch(0, 5_500, Kind.CLOSE_HIPS)),
            CatalogMath.stretches(looks, durationMs = 5_500))
        assertTrue("a scan with no samples left says nothing about the shorter video",
            CatalogMath.stretches(looks.drop(6), durationMs = 5_500).isEmpty())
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

    private fun video(name: String, modified: Long, durationMs: Long = 120_000) =
        VideoRef("content://media/$name", name, 1000, durationMs = durationMs, modified = modified)

    private fun st(a: Long, b: Long, k: Kind) = CatalogMath.Stretch(a, b, k)

    @Test fun foundListsEachKindOnceAndOrdersNewestVideosOrLongestFirst() {
        val older = video("older.mp4", 1_000)
        val newer = video("newer.mp4", 2_000)
        val a = listOf(
            st(0, 60_000, Kind.ACTION),
            st(10_000, 20_000, Kind.CLOSE_GENITALS),
            st(12_000, 19_000, Kind.CLOSE_HIPS), // the same moments as the groin's: listed once among the close-ups
            st(40_000, 45_000, Kind.CLOSE_HIPS),
            st(50_000, 51_500, Kind.CLOSE_GENITALS), // too short to list
        )
        val b = listOf(st(5_000, 35_000, Kind.ACTION), st(20_000, 44_000, Kind.CLOSE_GENITALS))
        val videos = listOf(older to a, newer to b)
        val close = FoundMath.items(videos, FoundMath.Show.CLOSE_UPS)
        assertEquals(listOf(10_000L to Kind.CLOSE_GENITALS, 40_000L to Kind.CLOSE_HIPS, 20_000L to Kind.CLOSE_GENITALS), close.map { it.stretch.startMs to it.stretch.kind })
        assertEquals("the hips on their own list both", 2, FoundMath.items(videos, FoundMath.Show.HIPS).size)
        assertEquals(2, FoundMath.items(videos, FoundMath.Show.ACTION).size)
        // Newest videos first, each in time order; or the longest first.
        assertEquals(listOf("newer.mp4" to 20_000L, "older.mp4" to 10_000L, "older.mp4" to 40_000L),
            FoundMath.sorted(close, FoundMath.Order.NEWEST).map { it.video.name to it.stretch.startMs })
        assertEquals(listOf(24_000L, 10_000L, 5_000L), FoundMath.sorted(close, FoundMath.Order.LONGEST).map { it.stretch.lengthMs })
    }

    @Test fun aVerdictHoldsWhenTheVideoIsLookedThroughAgainAndIsKeptAsText() {
        val v = video("a.mp4", 1)
        val s = st(10_000, 20_000, Kind.ACTION)
        var all = FoundMath.set(emptyList(), v.key, s, up = false, scenes = listOf(0, 0, 10_000, 0, 0))
        // Looked through again: a little different, still the same stretch.
        val again = st(11_000, 21_000, Kind.ACTION)
        assertEquals(false, FoundMath.verdictFor(all, v.key, again)?.up)
        assertEquals(null, FoundMath.verdictFor(all, v.key, st(10_000, 20_000, Kind.CLOSE_HIPS)))
        assertEquals(null, FoundMath.verdictFor(all, "other|1", s))
        assertEquals("✂ Keep the action leaves it out", listOf(29_500L..40_500L), FoundMath.keep(listOf(again, st(30_000, 40_000, Kind.ACTION)), 60_000, setOf(Kind.ACTION), all, v.key))
        assertEquals(listOf(again), FoundMath.turnedDown(all, v.key, listOf(again, st(0, 10_000, Kind.BREAK))))
        // 👍 in its place; then taken back.
        all = FoundMath.set(all, v.key, again, up = true, scenes = listOf(0, 0, 10_000, 0, 0))
        assertEquals(1, all.size)
        assertEquals(5, FoundMath.ratings(all).single().first)
        assertTrue(FoundMath.set(all, v.key, s, up = null, scenes = emptyList()).isEmpty())
        // Kept as text, whatever the video's name holds.
        val odd = "tab\there|new\nline 100% ü|42"
        val kept = listOf(FoundMath.Verdict(odd, 1_000, 5_000, Kind.CLOSE_GENITALS, up = false, scenes = listOf(1, 2, 3, 4, 5)))
        assertEquals(kept, FoundMath.decode(FoundMath.encode(kept)))
        assertTrue("damaged lines are left out", FoundMath.decode("X\tACTION\t1\t2\tk\t0\nD\tNOPE\t1\t2\tk\t0\nD\tACTION\t5\t2\tk\t0").isEmpty())
    }

    @Test fun anEditOfWhatWasFoundJoinsWhatMeetsAndClipsAreNotSavedTwice() {
        val a = video("a.mp4", 1, durationMs = 30_000)
        val b = video("b.mp4", 2)
        val items = listOf(
            FoundMath.Item(a, st(100, 5_000, Kind.CLOSE_GENITALS)),
            FoundMath.Item(b, st(10_000, 15_000, Kind.CLOSE_HIPS)),
            FoundMath.Item(a, st(5_200, 9_000, Kind.CLOSE_HIPS)), // meets the first once widened: joins it
            FoundMath.Item(a, st(28_000, 30_000, Kind.CLOSE_HIPS)),
        )
        val parts = FoundMath.parts(items, padMs = 300)
        assertEquals(listOf(Triple("a.mp4", 0L, 9_300L), Triple("b.mp4", 9_700L, 15_300L), Triple("a.mp4", 27_700L, 30_000L)),
            parts.map { Triple(it.video.name, it.startMs, it.endMs) })
        assertEquals(2, FoundMath.parts(items, max = 2).size)
        // 🏷 None where the video has one already (within a second), none twice.
        val clips = FoundMath.clips(items + items.take(1)) { key -> if (key == b.key) listOf(10_400L..15_600L) else emptyList() }
        assertEquals(listOf(100L, 5_200L, 28_000L), clips.map { it.startMs })
        assertEquals(listOf("close-up", "groin"), clips.first().tags)
        assertEquals(listOf("action"), FoundMath.tagsOf(Kind.ACTION))
    }

    @Test fun aStretchBridgingTwoPartsJoinsThemAllAndVerdictsFollowARename() {
        val v = video("a.mp4", 1, durationMs = 60_000)
        // Two close-ups of the groin and, between them, one of the hips touching both (listed longest first).
        val items = listOf(
            FoundMath.Item(v, st(0, 10_000, Kind.CLOSE_GENITALS)),
            FoundMath.Item(v, st(12_000, 22_000, Kind.CLOSE_GENITALS)),
            FoundMath.Item(v, st(9_000, 13_000, Kind.CLOSE_HIPS)),
        )
        assertEquals("one part: nothing plays twice", listOf(0L to 22_300L), FoundMath.parts(items, padMs = 300).map { it.startMs to it.endMs })
        // ✏ Renamed: its verdicts go with it, the others stay.
        val none = listOf(0L, 0L, 0L, 0L, 0L)
        val vs = listOf(FoundMath.Verdict("old|1", 0, 10_000, Kind.ACTION, false, none), FoundMath.Verdict("other|1", 0, 10_000, Kind.ACTION, true, none))
        assertEquals(listOf("new|1", "other|1"), FoundMath.moved(vs, "old|1", "new|1").map { it.key })
    }

    @Test fun turningDownOneCloseUpLeavesAnotherThatStartsWithIt() {
        val v = video("a.mp4", 1, durationMs = 60_000)
        val groin = st(10_000, 30_000, Kind.CLOSE_GENITALS)
        val hips = st(10_000, 14_000, Kind.CLOSE_HIPS)
        val down = FoundMath.set(emptyList(), v.key, hips, up = false, scenes = listOf(0, 0, 0, 0, 0))
        // 🎯 Keep only the close-ups: the groin's stays (widened by half a second), only the hips' turned down goes.
        assertEquals(listOf(9_500L..30_500L), FoundMath.keep(listOf(groin, hips), 60_000, CatalogMath.CLOSE_UPS, down, v.key))
        // Both turned down: nothing.
        val both = FoundMath.set(down, v.key, groin, up = false, scenes = listOf(0, 0, 0, 0, 0))
        assertTrue(FoundMath.keep(listOf(groin, hips), 60_000, CatalogMath.CLOSE_UPS, both, v.key).isEmpty())
    }
}
