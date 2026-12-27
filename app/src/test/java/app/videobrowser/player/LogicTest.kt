package app.videobrowser.player

import app.videobrowser.player.player.SmartLists as SL
import app.videobrowser.player.player.CleanupMath as CM
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.player.BoostMath
import app.videobrowser.player.player.FocusMath
import app.videobrowser.player.player.WallMath
import app.videobrowser.player.player.Box
import app.videobrowser.player.player.FrameMath
import app.videobrowser.player.player.LookMath
import app.videobrowser.player.player.ClipNames
import app.videobrowser.player.player.NudgeMath
import app.videobrowser.player.player.ClipPlan
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.EditPlan.Mark
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.SkipRun
import app.videobrowser.player.player.TapMath
import app.videobrowser.player.player.TileMath
import app.videobrowser.player.player.WallQueue
import app.videobrowser.player.player.ZoomState
import app.videobrowser.player.util.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class LogicTest {

    private fun overlaps(a: Box, b: Box) = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    private fun checkTiles(boxes: List<Box>, w: Int, h: Int) {
        for (b in boxes) {
            assertTrue("inside: $b", b.left >= 0 && b.top >= 0 && b.right <= w && b.bottom <= h)
            assertTrue("not empty: $b", b.width > 0 && b.height > 0)
        }
        for (i in boxes.indices) for (j in i + 1 until boxes.size) assertFalse("$i overlaps $j", overlaps(boxes[i], boxes[j]))
    }

    @Test fun layoutsFillTheScreenWithoutOverlap() {
        for ((w, h) in listOf(1080 to 2400, 2400 to 1080)) {
            for (n in 1..4) for (grid in listOf(false, true)) {
                val boxes = TileMath.layout(n, w, h, 0.5f, 8, grid)
                assertEquals(n, boxes.size)
                checkTiles(boxes, w, h)
            }
        }
    }

    @Test fun twoVideosFollowTheDivider() {
        val up = TileMath.layout(2, 1000, 2000, 0.3f, 0, false)
        assertEquals(600, up[0].bottom)
        assertEquals(1000, up[0].width)
        val wide = TileMath.layout(2, 2000, 1000, 0.7f, 0, false)
        assertEquals(1400, wide[0].right)
        // Clamped to 15–85 %.
        assertEquals(1700, TileMath.layout(2, 1000, 2000, 0.99f, 0, false)[0].bottom)
    }

    @Test fun fourVideosAreRowsUprightAndTwoByTwoWide() {
        val rows = TileMath.layout(4, 1000, 2000, 0.5f, 0, false)
        assertTrue(rows.all { it.width == 1000 })
        val gridUp = TileMath.layout(4, 1000, 2000, 0.5f, 0, true)
        assertEquals(500, gridUp[0].width)
        val wide = TileMath.layout(4, 2000, 1000, 0.5f, 0, false)
        assertEquals(1000, wide[0].width)
        assertEquals(500, wide[0].height)
        val three = TileMath.layout(3, 2000, 1000, 0.5f, 0, false)
        assertTrue(three.all { it.height == 1000 })
    }

    @Test fun tapSides() {
        assertEquals(-1, TapMath.side(10f, 300))
        assertEquals(0, TapMath.side(150f, 300))
        assertEquals(1, TapMath.side(290f, 300))
    }

    @Test fun sideTapsAddUpWithinTheWindow() {
        val run = SkipRun(900)
        assertEquals(10, run.add(1, 10, 0))
        assertTrue(run.continues(1, 500))
        assertEquals(20, run.add(1, 10, 500))
        assertEquals(30, run.add(1, 10, 1300))
        // Too late: a new run.
        assertFalse(run.continues(1, 2300))
        assertEquals(10, run.add(1, 10, 2300))
        // Other side: a new run going back.
        assertEquals(-10, run.add(-1, 10, 2400))
        assertFalse(run.continues(0, 2500))
    }

    @Test fun fittedSizes() {
        // 16:9 picture in an upright tile: full width when fitting, full height when filling.
        assertEquals(1000 to 563, ZoomState.fitted(1000, 1000, 16f / 9f, fill = false))
        assertEquals(1778 to 1000, ZoomState.fitted(1000, 1000, 16f / 9f, fill = true))
        assertEquals(500 to 1000, ZoomState.fitted(1000, 1000, 0.5f, fill = false))
    }

    @Test fun picturesGrowWhenTheControlsAreAway() {
        // A 16:9 video in a wide 2×2 tile (20:9 phone held sideways) fills it: about 22 % bigger.
        val tileW = 1200; val tileH = 540
        val fit = ZoomState.picture(tileW, tileH, 16f / 9f, fill = false)
        val grown = ZoomState.picture(tileW, tileH, 16f / 9f, fill = false, enlarge = 1.4f)
        assertEquals(960 to 540, fit)
        assertEquals(tileW, grown.first) // fills the width; never past filling
        assertTrue(grown.second >= tileH)
        // In a tall tile, growth stops at 40 %.
        val tall = ZoomState.picture(1000, 1000, 16f / 9f, fill = false, enlarge = 1.4f)
        assertEquals(1400, tall.first)
        // Filling ignores the limit; enlarge below 1 changes nothing.
        assertEquals(ZoomState.fitted(1000, 1000, 16f / 9f, true), ZoomState.picture(1000, 1000, 16f / 9f, fill = true, enlarge = 1.4f))
        assertEquals(fit, ZoomState.picture(tileW, tileH, 16f / 9f, fill = false, enlarge = 0.5f))
        assertEquals(1f, ZoomState.coverRatio(1600, 900, 16f / 9f), 0.001f)
    }

    @Test fun pinchKeepsThePointUnderTheFingers() {
        val z = ZoomState()
        z.setSizes(1000f, 1000f, 1000f, 1000f)
        // Picture point under (800, 500) before.
        val before = (800f - 500f - z.tx) / z.k
        z.pinch(2f, 800f, 500f)
        val after = (800f - 500f - z.tx) / z.k
        assertEquals(2f, z.k, 0.001f)
        assertEquals(before, after, 0.01f)
    }

    @Test fun zoomNeverShowsEmptyEdges() {
        val z = ZoomState()
        z.setSizes(1000f, 1000f, 1000f, 1000f)
        z.pinch(2f, 500f, 500f)
        z.pan(10_000f, -10_000f)
        // Picture is 2000 wide in a 1000 tile: at most 500 either way.
        assertEquals(500f, z.tx, 0.01f)
        assertEquals(-500f, z.ty, 0.01f)
        z.pinch(0.1f, 500f, 500f)
        assertEquals(1f, z.k, 0.001f)
        assertEquals(0f, z.tx, 0.01f)
        z.pinch(100f, 0f, 0f)
        assertEquals(ZoomState.MAX, z.k, 0.001f)
    }

    @Test fun savedZoomRoundTrips() {
        val z = ZoomState()
        z.setSizes(1080f, 600f, 1080f, 608f)
        z.applyNormalized(3f, 0.3f, 0.6f)
        val (s, x, y) = z.normalized()
        assertEquals(3f, s, 0.001f)
        assertEquals(0.3f, x, 0.001f)
        assertEquals(0.6f, y, 0.001f)
        // The same saved zoom in a different tile size shows the same picture point.
        z.setSizes(500f, 300f, 500f, 281f)
        z.applyNormalized(s, x, y)
        assertEquals(0.3f, z.normalized().second, 0.001f)
    }

    @Test fun typedTimesAreRead() {
        val f = app.videobrowser.player.util.Format
        assertEquals(168_800L, f.parseTime("2:48.8"))
        assertEquals(168_800L, f.parseTime(" 2:48,8 "))
        assertEquals(168_000L, f.parseTime("2:48"))
        assertEquals(168_800L, f.parseTime("168.8"))
        assertEquals(3_723_500L, f.parseTime("1:02:03.5"))
        assertEquals(0L, f.parseTime("0"))
        for (bad in listOf("", "abc", "2:", ":5", "1:2:3:4", "2:75", "1:60:00", "-3")) assertEquals(bad, null, f.parseTime(bad))
        // What's shown reads back the same.
        assertEquals(168_800L, f.parseTime(f.precise(168_800)))
        assertEquals(app.videobrowser.player.player.ClipPlan.Times.Ok(168_800, 173_800), app.videobrowser.player.player.ClipPlan.readTimes("2:48.8", "2:53.8", 180_000))
        assertEquals(app.videobrowser.player.player.ClipPlan.Times.Ok(170_000, 180_000), app.videobrowser.player.player.ClipPlan.readTimes("2:50", "3:30", 180_000))
        assertTrue(app.videobrowser.player.player.ClipPlan.readTimes("2:53.8", "2:48.8", 180_000) is app.videobrowser.player.player.ClipPlan.Times.Wrong)
        assertTrue(app.videobrowser.player.player.ClipPlan.readTimes("2:48.8", "2:48.9", 180_000) is app.videobrowser.player.player.ClipPlan.Times.Wrong)
        assertTrue(app.videobrowser.player.player.ClipPlan.readTimes("3:10", "3:20", 180_000) is app.videobrowser.player.player.ClipPlan.Times.Wrong)
        assertTrue(app.videobrowser.player.player.ClipPlan.readTimes("x", "2:00", 0) is app.videobrowser.player.player.ClipPlan.Times.Wrong)
        assertEquals(app.videobrowser.player.player.ClipPlan.Times.Ok(10_000, 20_000), app.videobrowser.player.player.ClipPlan.readTimes("10", "20", 0))
    }

    @Test fun aCutOffPictureMovesAlongTheWayItIsCutOff() {
        val z = ZoomState()
        // Fitted in the tile: nothing out of sight, so a drag is a swipe either way.
        z.setSizes(1000f, 1000f, 1000f, 563f)
        assertFalse(z.cutOff)
        assertFalse(z.drags(50f, 0f))
        assertFalse(z.drags(0f, 50f))
        // A wide picture filling a square tile is cut off at its sides: a sideways drag moves it,
        // as far as its edge, without zooming in.
        z.setSizes(1000f, 1000f, 1778f, 1000f)
        assertTrue(z.cutOff)
        assertTrue(z.drags(50f, 10f))
        assertFalse("up and down are still swipes", z.drags(10f, 50f))
        z.pan(-10_000f, 0f)
        assertEquals(-389f, z.tx, 0.5f)
        assertEquals(0f, z.ty, 0.01f)
        assertEquals(1f, z.k, 0.001f)
        // A tall one cut off at its top and bottom: up and down.
        z.setSizes(1000f, 1000f, 1000f, 1400f)
        assertTrue(z.drags(0f, 50f))
        assertFalse(z.drags(50f, 0f))
        // A pixel over, from rounding, isn't cut off.
        z.setSizes(1000f, 1000f, 1001f, 563f)
        assertFalse(z.cutOff)
        // Zoomed in: any way, as before.
        z.setSizes(1000f, 1000f, 1000f, 563f)
        z.pinch(2f, 500f, 500f)
        assertTrue(z.drags(50f, 0f) && z.drags(0f, 50f))
    }

    @Test fun middleDoubleTapTogglesZoom() {
        val z = ZoomState()
        z.setSizes(1000f, 1000f, 1000f, 1000f)
        z.toggleAt(500f, 500f)
        assertEquals(2.5f, z.k, 0.001f)
        z.toggleAt(500f, 500f)
        assertEquals(1f, z.k, 0.001f)
    }

    data class C(val id: Int, val video: String)

    @Test fun wallPlaysEveryClipOnceBeforeRepeating() {
        val clips = (1..9).map { C(it, "v${it % 3}") }
        val q = WallQueue(clips, { it.video }, shuffle = true, random = Random(1))
        val seen = (1..9).map { q.next(emptySet())!!.id }.toSet()
        assertEquals(9, seen.size)
        assertTrue(q.next(emptySet()) != null) // starts over
    }

    @Test fun wallAvoidsVideosAlreadyShowing() {
        val clips = listOf(C(1, "a"), C(2, "a"), C(3, "b"), C(4, "c"))
        val q = WallQueue(clips, { it.video }, shuffle = false)
        assertEquals("b", q.next(setOf("a"))!!.video)
        // When every choice is on screen, it still gives one.
        assertTrue(q.next(setOf("a", "b", "c")) != null)
    }

    @Test fun aTileThatGetsAheadDoesNotDoubleAVideoOnScreen() {
        // Four videos with two clips each, as on a four-tile wall.
        val clips = listOf(C(1, "a"), C(2, "a"), C(3, "b"), C(4, "b"), C(5, "c"), C(6, "c"), C(7, "d"), C(8, "d"))
        val q = WallQueue(clips, { it.video }, shuffle = false)
        assertEquals(4, q.firstPicks(4).map { it.video }.toSet().size)
        // The "a" tile runs ahead: both of its clips are used this round while b, c and d still show.
        assertEquals("a", q.next(setOf("b", "c", "d"))!!.video)
        // Only b, c and d clips are left this round; it repeats an "a" clip instead of doubling one of them.
        assertEquals("a", q.next(setOf("b", "c", "d"))!!.video)
        // The other tiles still get their own videos.
        assertEquals("b", q.next(setOf("a", "c", "d"))!!.video)
    }

    @Test fun wallFirstPicksComeFromDifferentVideos() {
        val clips = listOf(C(1, "a"), C(2, "a"), C(3, "a"), C(4, "b"), C(5, "c"), C(6, "d"))
        val q = WallQueue(clips, { it.video }, shuffle = true, random = Random(7))
        val picks = q.firstPicks(4)
        assertEquals(4, picks.size)
        assertEquals(4, picks.map { it.video }.toSet().size)
        // Fewer clips than tiles.
        assertEquals(1, WallQueue(listOf(C(1, "a")), { it.video }).firstPicks(4).size)
        assertTrue(WallQueue(emptyList<C>(), { it.video }).firstPicks(4).isEmpty())
    }

    @Test fun clipsLoopPlaysEachVideosClipsInOrderThenTheNext() {
        val a = app.videobrowser.player.data.VideoRef("content://a", "a.mp4", 10)
        val b = app.videobrowser.player.data.VideoRef("content://b", "b.mp4", 20)
        fun clip(id: String, s: Long, e: Long, rep: Int = 1, on: Boolean = true) =
            app.videobrowser.player.data.Clip(id, s, e, repeat = rep, on = on)
        val clips = mapOf(
            a.key to listOf(clip("c2", 6_000, 7_500), clip("c1", 1_000, 2_500, rep = 2), clip("off", 3_000, 4_000, on = false), clip("tiny", 9_000, 9_050)),
            b.key to emptyList(),
        )
        val segs = app.videobrowser.player.player.ClipPlan.segments(listOf(a, b)) { clips[it.key] ?: emptyList() }
        // a: C–D after A–B (time order), A–B twice (its "Plays 2×"), off and too-short ones left out; b has none, so whole.
        assertEquals(listOf("a:c1", "a:c1", "a:c2", "b:whole"), segs.map { "${it.video.name.first()}:${it.clip?.id ?: "whole"}" })
        // Carrying on from 5 s in a: the next clip (C–D) from its start; from 6.5 s: 0.5 s into it.
        assertEquals(2 to 0L, app.videobrowser.player.player.ClipPlan.startAt(segs, 5_000))
        assertEquals(2 to 500L, app.videobrowser.player.player.ClipPlan.startAt(segs, 6_500))
        // Past a's last clip: back to the first.
        assertEquals(0 to 0L, app.videobrowser.player.player.ClipPlan.startAt(segs, 8_000))
        // A video without clips carries on where it was.
        val whole = app.videobrowser.player.player.ClipPlan.segments(listOf(b)) { emptyList() }
        assertEquals(0 to 4_000L, app.videobrowser.player.player.ClipPlan.startAt(whole, 4_000))
    }

    @Test fun swipesPickWhatTheyDo() {
        val k = app.videobrowser.player.player.SwipeMath
        val all = arrayOf(true, true, true)
        // Sideways: seek. Up/down: brightness on the left half, volume on the right.
        assertEquals(app.videobrowser.player.player.SwipeMath.Kind.SEEK, k.kind(80f, 10f, 500f, 1000, all[0], all[1], all[2]))
        assertEquals(app.videobrowser.player.player.SwipeMath.Kind.BRIGHTNESS, k.kind(5f, -60f, 200f, 1000, all[0], all[1], all[2]))
        assertEquals(app.videobrowser.player.player.SwipeMath.Kind.VOLUME, k.kind(5f, -60f, 800f, 1000, all[0], all[1], all[2]))
        // Each can be turned off.
        assertEquals(app.videobrowser.player.player.SwipeMath.Kind.NONE, k.kind(80f, 10f, 500f, 1000, false, true, true))
        assertEquals(app.videobrowser.player.player.SwipeMath.Kind.NONE, k.kind(5f, -60f, 200f, 1000, true, false, true))
        assertEquals(app.videobrowser.player.player.SwipeMath.Kind.NONE, k.kind(5f, -60f, 800f, 1000, true, true, false))
        // Across the whole width: the whole of a short video, at most 2 minutes of a long one.
        assertEquals("half the width of a 40 s video", 20_000L, k.seekTarget(0, 500f, 1000, 40_000))
        assertEquals(60_000L, k.seekTarget(0, 500f, 1000, 3_600_000))
        assertEquals("never past the end", 39_750L, k.seekTarget(30_000, 1000f, 1000, 40_000))
        assertEquals("never before the start", 0L, k.seekTarget(5_000, -1000f, 1000, 3_600_000))
        // Brightness: up the whole height adds all of it; volume steps likewise.
        assertEquals(0.75f, k.level(0.5f, -250f, 1000), 0.001f)
        assertEquals(0.01f, k.level(0.5f, 900f, 1000), 0.001f)
        assertEquals(13, k.volume(5, 15, -500f, 1000))
        assertEquals(0, k.volume(5, 15, 900f, 1000))
    }

    @Test fun decoderChoiceOrdersTheDecoders() {
        data class D(val name: String, val software: Boolean)
        val list = listOf(D("hw.avc", false), D("sw.avc", true), D("hw2.avc", false))
        val o = app.videobrowser.player.player.DecoderOrder
        assertEquals(list, o.order(list, o.AUTO, true) { it.software })
        assertEquals(listOf("hw.avc", "hw2.avc"), o.order(list, o.HARDWARE, true) { it.software }.map { it.name })
        assertEquals(listOf("sw.avc", "hw.avc", "hw2.avc"), o.order(list, o.SOFTWARE, true) { it.software }.map { it.name })
        // Hardware only, with nothing but software: still plays.
        val swOnly = listOf(D("sw.vp9", true))
        assertEquals(swOnly, o.order(swOnly, o.HARDWARE, true) { it.software })
        // Sound decoders are left alone.
        assertEquals(list, o.order(list, o.SOFTWARE, false) { it.software })
    }

    @Test fun zoomStopsAtTheChosenMaximum() {
        val z = ZoomState()
        z.setSizes(1000f, 500f, 1000f, 500f)
        z.maxK = 4f
        repeat(10) { z.pinch(2f, 500f, 250f) }
        assertEquals(4f, z.k, 0.001f)
        z.maxK = 16f
        repeat(10) { z.pinch(2f, 500f, 250f) }
        assertEquals(16f, z.k, 0.001f)
        // Lowering it brings the zoom down too.
        z.maxK = 8f
        assertEquals(8f, z.k, 0.001f)
    }

    @Test fun speedLabels() {
        assertEquals("2×", Format.speed(2f))
        assertEquals("1.5×", Format.speed(1.5f))
        assertEquals("0.25×", Format.speed(0.25f))
    }

    @Test fun formats() {
        assertEquals("0:05", Format.dur(5_400))
        assertEquals("1:02:03", Format.dur(3_723_000))
        assertEquals("1:05.3", Format.precise(65_300))
        assertEquals("+30 s", Format.jump(30))
        assertEquals("−10 s", Format.jump(-10))
        assertEquals("+1 min", Format.jump(60))
        assertEquals("+1 min 30 s", Format.jump(90))
        assertEquals("1080p", Format.res(1920, 1080))
        assertEquals("4K", Format.res(3840, 2160))
        assertEquals("1080p", Format.res(1080, 1920))
        assertEquals("1.5 GB", Format.size(1610612736))
        assertNotEquals("", Format.date(1_700_000_000_000))
    }

    private val va = VideoRef("content://media/1", "Beach Day.mp4", 1000, durationMs = 60_000)
    private val vb = VideoRef("content://media/2", "Lake.mov", 2000, durationMs = 30_000)

    @Test fun anEditsTimelineRunsThroughItsPartsAtTheirSpeeds() {
        val parts = listOf(
            EditPart(va, 10_000, 20_000),             // plays 10 s
            EditPart(vb, 0, 8_000, speed = 2f),       // plays 4 s
            EditPart(va, 40_000, 46_000, speed = 0.5f), // plays 12 s
        )
        assertEquals(26_000L, EditPlan.totalMs(parts))
        assertEquals(10_000L, EditPlan.startOf(parts, 1))
        assertEquals(14_000L, EditPlan.startOf(parts, 2))
        // The player's position in a part is in the video's time; at 2× it covers ground twice as fast.
        assertEquals(12_000L, EditPlan.timeAt(parts, 1, 4_000))
        assertEquals(10_000L + 2_000, EditPlan.locate(parts, 12_000).let { (i, o) -> EditPlan.timeAt(parts, i, o) })
        assertEquals(1 to 4_000L, EditPlan.locate(parts, 12_000))
        assertEquals(0 to 0L, EditPlan.locate(parts, -5))
        assertEquals(2 to 1_000L, EditPlan.locate(parts, 16_000))
        assertEquals("past the end: the end of the last part", 2 to 6_000L, EditPlan.locate(parts, 99_000))
        // Round trips at many points.
        for (t in 0L until 26_000L step 250) {
            val (i, o) = EditPlan.locate(parts, t)
            assertEquals(t.toDouble(), EditPlan.timeAt(parts, i, o).toDouble(), 2.0)
        }
    }

    @Test fun cuttingWithinAPartSplitsIt() {
        val parts = listOf(EditPart(va, 0, 60_000))
        val (out, next) = EditPlan.cut(parts, Mark(0, 20_000), Mark(0, 35_000))
        assertEquals(listOf(EditPart(va, 0, 20_000), EditPart(va, 35_000, 60_000)), out)
        assertEquals("plays on from the part after the cut", 1, next)
        // Marks in either order.
        assertEquals(out, EditPlan.cut(parts, Mark(0, 35_000), Mark(0, 20_000)).first)
        // A cut from the very start leaves no stub before it.
        val (fromStart, n2) = EditPlan.cut(parts, Mark(0, 0), Mark(0, 5_000))
        assertEquals(listOf(EditPart(va, 5_000, 60_000)), fromStart)
        assertEquals(0, n2)
        // Nor a sliver shorter than a part can be.
        assertEquals(listOf(EditPart(va, 5_000, 60_000)), EditPlan.cut(parts, Mark(0, 100), Mark(0, 5_000)).first)
        // To the very end: nothing comes after it.
        val (toEnd, n3) = EditPlan.cut(parts, Mark(0, 50_000), Mark(0, 60_000))
        assertEquals(listOf(EditPart(va, 0, 50_000)), toEnd)
        assertEquals(1, n3)
    }

    @Test fun cuttingAcrossPartsTrimsTheEndsAndDropsWhatIsBetween() {
        val z = Zoom(2f, 0.3f, 0.4f)
        val parts = listOf(
            EditPart(va, 0, 10_000),
            EditPart(vb, 0, 30_000, speed = 2f),
            EditPart(va, 30_000, 40_000, zoom = z),
            EditPart(vb, 5_000, 9_000),
        )
        val (out, next) = EditPlan.cut(parts, Mark(0, 6_000), Mark(2, 32_000))
        assertEquals(
            listOf(EditPart(va, 0, 6_000), EditPart(va, 32_000, 40_000, zoom = z), EditPart(vb, 5_000, 9_000)),
            out,
        )
        assertEquals(1, next)
        // Marks outside their part are kept inside it.
        assertEquals(parts.size, EditPlan.cut(parts, Mark(1, -50), Mark(1, -10)).first.size)
    }

    @Test fun partsCanBeTrimmedAtEitherEndAndMoved() {
        val parts = listOf(EditPart(va, 10_000, 20_000), EditPart(vb, 0, 5_000))
        assertEquals(EditPart(va, 14_000, 20_000), EditPlan.startAt(parts, 0, 14_000)?.get(0))
        assertEquals(EditPart(va, 10_000, 14_000), EditPlan.endAt(parts, 0, 14_000)?.get(0))
        assertEquals("nothing would be left", null, EditPlan.startAt(parts, 0, 19_950))
        assertEquals(null, EditPlan.endAt(parts, 0, 10_050))
        assertEquals(null, EditPlan.endAt(parts, 5, 1_000))
        assertEquals(listOf(parts[1], parts[0]), EditPlan.move(parts, 0, 1))
        assertEquals(listOf(parts[1], parts[0]), EditPlan.move(parts, 1, -1))
        assertEquals("already first", parts, EditPlan.move(parts, 0, -1))
    }

    @Test fun aClipsLoopBecomesTheSamePartsAsAnEdit() {
        val z = Zoom(1.5f, 0.5f, 0.5f)
        val clips = listOf(Clip("a", 40_000, 44_000, repeat = 2), Clip("b", 12_000, 17_500, zoom = z))
        val segments = ClipPlan.segments(listOf(va, vb)) { if (it == va) clips else emptyList() }
        val parts = EditPlan.fromSegments(segments) { it.durationMs }
        assertEquals(
            listOf(
                EditPart(va, 12_000, 17_500, zoom = z),
                EditPart(va, 40_000, 44_000), EditPart(va, 40_000, 44_000),
                EditPart(vb, 0, 30_000),
            ),
            parts,
        )
        // A whole video whose length isn't known yet is left out.
        val link = VideoRef("http://pc:8787/play/1", "Talk.mp4")
        assertEquals(emptyList<EditPart>(), EditPlan.fromSegments(ClipPlan.segments(listOf(link)) { emptyList() }) { it.durationMs })
    }

    @Test fun newEditsGetAFreeName() {
        assertEquals("Beach Day (edit)", EditPlan.defaultName(va, emptyList()))
        assertEquals("Beach Day (edit 2)", EditPlan.defaultName(va, listOf("beach day (edit)")))
        assertEquals("Beach Day (edit 3)", EditPlan.defaultName(va, listOf("Beach Day (edit)", "Beach Day (edit 2)")))
    }

    @Test fun aPicturesShapeTurnAndMirror() {
        val wide = 16f / 9f
        assertEquals(wide, LookMath.aspect(wide, Look())!!, 0.001f)
        assertEquals("forced 4:3", 4f / 3f, LookMath.aspect(wide, Look(shape = "4:3"))!!, 0.001f)
        assertEquals("turned sideways: upright", 9f / 16f, LookMath.aspect(wide, Look(turn = 90))!!, 0.001f)
        assertEquals(wide, LookMath.aspect(wide, Look(turn = 180))!!, 0.001f)
        assertEquals("forced, then turned", 3f / 4f, LookMath.aspect(wide, Look(shape = "4:3", turn = 270))!!, 0.001f)
        assertEquals("stretched over the tile", null, LookMath.aspect(wide, Look(shape = "stretch")))
        assertEquals(1920 to 1080, LookMath.shownSize(1920, 1080, Look()))
        assertEquals(1080 to 1920, LookMath.shownSize(1920, 1080, Look(turn = 90)))
        assertEquals("4:3 keeps the height", 1440 to 1080, LookMath.shownSize(1920, 1080, Look(shape = "4:3")))
        assertEquals(listOf(90, 180, 270, 0), listOf(0, 90, 180, 270).map { LookMath.nextTurn(it) })
        assertTrue(Look().isPlain && !Look(mirror = true).isPlain && Look(turn = 270).sideways && !Look(turn = 180).sideways)
    }

    @Test fun volumeBoostGoesUpTo200Percent() {
        assertEquals(0, BoostMath.gainMb(100))
        assertEquals("+6 dB", 602, BoostMath.gainMb(200))
        assertEquals(BoostMath.gainMb(200), BoostMath.gainMb(400))
        // Swiping up the whole height from 10 of 15: the top, then on into the boost (to 200 %).
        assertEquals(15 to 200, BoostMath.swipe(10, 100, 15, -1000f, 1000, boostAllowed = true))
        assertEquals("without the boost, the top is the top", 15 to 100, BoostMath.swipe(10, 100, 15, -1000f, 1000, boostAllowed = false))
        // From 150 %, down two steps' worth: back to the phone's top volume, no boost.
        assertEquals(15 to 100, BoostMath.swipe(15, 150, 15, 2000f / 15, 1000, boostAllowed = true))
        // One step up from the top: 125 %.
        assertEquals(15 to 125, BoostMath.swipe(15, 100, 15, -1000f / 15, 1000, boostAllowed = true))
        // Down to silent, and never below.
        assertEquals(0 to 100, BoostMath.swipe(3, 100, 15, 5000f, 1000, boostAllowed = true))
    }

    @Test fun aZoomedInFrameKeepsWhatShows() {
        // 2× in the middle of 1920×1080: the middle 960×540.
        assertEquals(listOf(480, 270, 1440, 810), FrameMath.crop(1920, 1080, 2f, 0.5f, 0.5f).toList())
        // 4× in the top-left corner: kept on the frame.
        assertEquals(listOf(0, 0, 480, 270), FrameMath.crop(1920, 1080, 4f, 0f, 0f).toList())
        assertEquals("not zoomed: all of it", listOf(0, 0, 640, 360), FrameMath.crop(640, 360, 1f, 0.2f, 0.9f).toList())
        assertEquals("Beach Day 1-23.jpg", FrameMath.fileName("Beach Day.mp4", 83_400))
        assertEquals("Concert 1-02-03.jpg", FrameMath.fileName("Concert.mkv", 3_723_000))
        assertEquals("a b 0-05.jpg", FrameMath.fileName("a/b.mp4", 5_000))
    }

    @Test fun exportsFitWithin1080pInEvenNumbers() {
        assertEquals(1920 to 1080, ExportPlan.outputSize(3840, 2160))
        assertEquals(1080 to 1920, ExportPlan.outputSize(2160, 3840))
        assertEquals("smaller ones stay as they are", 1280 to 720, ExportPlan.outputSize(1280, 720))
        assertEquals(640 to 480, ExportPlan.outputSize(640, 480))
        assertEquals("odd sizes made even", 852 to 480, ExportPlan.outputSize(853, 480))
        assertEquals("ultra-wide", 1920 to 818, ExportPlan.outputSize(2560, 1090))
        assertEquals("unknown", 1920 to 1080, ExportPlan.outputSize(0, 0))
    }

    @Test fun aPartsZoomBecomesACropThatStaysOnThePicture() {
        fun near(want: FloatArray, got: FloatArray) = want.indices.forEach { assertEquals(want[it], got[it], 0.001f) }
        // 2× in the middle: the middle half each way.
        near(floatArrayOf(-0.5f, 0.5f, -0.5f, 0.5f), ExportPlan.crop(Zoom(2f, 0.5f, 0.5f)))
        // 2× at the top-left corner: kept on the picture (left −1, top +1).
        near(floatArrayOf(-1f, 0f, 0f, 1f), ExportPlan.crop(Zoom(2f, 0f, 0f)))
        // 4× a quarter in from the right, near the bottom.
        near(floatArrayOf(0.25f, 0.75f, -0.75f, -0.25f), ExportPlan.crop(Zoom(4f, 0.75f, 0.75f)))
        // No zoom: the whole picture.
        near(floatArrayOf(-1f, 1f, -1f, 1f), ExportPlan.crop(Zoom(1f, 0.3f, 0.9f)))
    }

    @Test fun exportFileNamesAreSafeAndFree() {
        assertEquals("Beach Day (edit).mp4", ExportPlan.fileName("Beach Day (edit)"))
        assertEquals("a b c d.mp4", ExportPlan.fileName("a/b:c*d"))
        assertEquals("secret.mp4", ExportPlan.fileName("..secret"))
        assertEquals("Edit.mp4", ExportPlan.fileName(" ?? "))
        val taken = setOf("x.mp4", "x (2).mp4")
        assertEquals("x (3).mp4", ExportPlan.unique("x.mp4") { it in taken })
        assertEquals("y.mp4", ExportPlan.unique("y.mp4") { it in taken })
    }

    @Test fun theClipStripMapsTimesAndKeepsAAndBInOrder() {
        val tm = app.videobrowser.player.player.TrimMath
        // A strip from x=10 to x=110 showing 0–100 s.
        assertEquals(50_000L, tm.msAt(60f, 10f, 110f, 0, 100_000))
        assertEquals(0L, tm.msAt(-5f, 10f, 110f, 0, 100_000))
        assertEquals(100_000L, tm.msAt(500f, 10f, 110f, 0, 100_000))
        assertEquals(35f, tm.xAt(25_000, 10f, 110f, 0, 100_000), 0.01f)
        // Zoomed to 40–60 s: 50 s is in the middle.
        assertEquals(60f, tm.xAt(50_000, 10f, 110f, 40_000, 60_000), 0.01f)
        // A stays before B, B after A, both in the video.
        assertEquals(29_800L, tm.clampA(45_000, 30_000, 100_000))
        assertEquals(0L, tm.clampA(-3_000, -1, 100_000))
        assertEquals(30_200L, tm.clampB(10_000, 30_000, 100_000))
        assertEquals(100_000L, tm.clampB(150_000, 30_000, 100_000))
        // 🔍 Around the clip, with room either side; inside the video; at least 4 s.
        assertEquals(20_000L..40_000L, tm.zoomWindow(25_000, 35_000, 0, 100_000))
        assertEquals(0L..16_000L, tm.zoomWindow(1_000, 11_000, 0, 100_000))
        assertEquals(35_000L..65_000L, tm.zoomWindow(-1, -1, 50_000, 100_000))
        assertTrue(tm.zoomWindow(-1, -1, 1_000, 3_000).let { it.last - it.first <= 3_000 })
        // The nearer handle takes a touch; far from both, the strip does.
        assertEquals('A', tm.handleAt(52f, 50f, 80f, 20f))
        assertEquals('B', tm.handleAt(75f, 50f, 80f, 20f))
        assertEquals(null, tm.handleAt(200f, 50f, 80f, 20f))
        assertEquals('B', tm.handleAt(52f, null, 60f, 20f))
        // A handle held past an end of a close-up strip keeps going, within the video.
        assertEquals(110_000L, tm.msAtOpen(110f, 0f, 100f, 0, 100_000, 0, 600_000))
        assertEquals(5_000L, tm.msAtOpen(-50f, 0f, 100f, 10_000, 20_000, 0, 600_000))
        assertEquals(0L, tm.msAtOpen(-150f, 0f, 100f, 10_000, 20_000, 0, 600_000))
        assertEquals(600_000L, tm.msAtOpen(1_000f, 0f, 100f, 500_000, 600_000, 0, 600_000))
    }

    @Test fun anEndPastTheVideoIsCheckedAfterItIsTakenToTheEnd() {
        val cp = app.videobrowser.player.player.ClipPlan
        // 0:09.9 to 0:11 in a 10 s video: to its end would be 0.1 s, too short.
        assertTrue(cp.readTimes("0:09.9", "0:11", 10_000) is app.videobrowser.player.player.ClipPlan.Times.Wrong)
        val ok = cp.readTimes("0:08", "0:11", 10_000) as app.videobrowser.player.player.ClipPlan.Times.Ok
        assertEquals(10_000L, ok.end)
    }

    @Test fun fiveToTwelveVideosMakeAGridWithTheMostRoomForEach() {
        val tm = app.videobrowser.player.player.TileMath
        assertEquals(12, tm.MAX_TILES)
        // Sideways, twelve make 4×3; upright, two across.
        assertEquals(4, tm.columnsFor(12, 2200, 1080, 4))
        assertEquals(2, tm.columnsFor(12, 1080, 2200, 4))
        assertEquals(3, tm.columnsFor(9, 2200, 1080, 4))
        for ((w, h) in listOf(2200 to 1080, 1080 to 2200, 1200 to 1200)) for (n in 5..12) {
            val boxes = tm.layout(n, w, h, 0.5f, 4, false)
            assertEquals(n, boxes.size)
            // Inside the screen, all the same size, none on top of another.
            assertTrue(boxes.all { it.left >= 0 && it.top >= 0 && it.right <= w && it.bottom <= h && it.width > 0 && it.height > 0 })
            assertTrue("$n in ${w}x$h: ${boxes.map { it.width to it.height }.toSet()}", boxes.map { it.width }.toSet().let { it.max() - it.min() <= 1 })
            for (i in boxes.indices) for (j in i + 1 until boxes.size) {
                val a = boxes[i]; val b = boxes[j]
                assertTrue("$n: $a and $b overlap", a.right <= b.left || b.right <= a.left || a.bottom <= b.top || b.bottom <= a.top)
            }
        }
        // Five sideways: 3 + 2, the short row in the middle.
        val five = tm.layout(5, 2200, 1080, 0.5f, 4, false)
        assertEquals(3, tm.columnsFor(5, 2200, 1080, 4))
        assertTrue(five[3].left > 0 && 2200 - five[4].right == five[3].left)
    }

    @Test fun aDecoderFailingWellOnFromItsLastFailureGetsTriesOfItsOwn() {
        val dm = app.videobrowser.player.player.DecodeMath
        assertTrue("the first", dm.afresh(-1, 0))
        assertTrue("the same place again", !dm.afresh(40_000, 40_000))
        assertTrue("just on (it played a moment)", !dm.afresh(40_000, 44_000))
        assertTrue("well on", dm.afresh(40_000, 46_000))
        assertTrue("well back (sought back)", dm.afresh(40_000, 10_000))
        assertEquals(2, dm.TRIES)
    }

    @Test fun libraryFiltersGoByLengthShapeAsShownQualityAndHowFarWatched() {
        val lm = app.videobrowser.player.ui.LibraryMath
        val f = app.videobrowser.player.ui.LibraryMath.Filters()
        fun v(min: Double, w: Int, h: Int) = VideoRef("content://v", "v.mp4", 1, durationMs = (min * 60_000).toLong(), width = w, height = h)
        val clip = v(0.5, 1280, 720); val talk = v(5.0, 1920, 1080); val show = v(20.0, 3840, 2160); val film = v(95.0, 1920, 800)
        assertTrue("none: everything", lm.keep(clip, f) && !f.any)
        assertEquals(listOf(true, false, false, false), listOf(clip, talk, show, film).map { lm.keep(it, f.copy(length = "short")) })
        assertEquals(listOf(false, true, false, false), listOf(clip, talk, show, film).map { lm.keep(it, f.copy(length = "medium")) })
        assertEquals(listOf(false, false, true, false), listOf(clip, talk, show, film).map { lm.keep(it, f.copy(length = "long")) })
        assertEquals(listOf(false, false, false, true), listOf(clip, talk, show, film).map { lm.keep(it, f.copy(length = "film")) })
        assertTrue("length not known: only with no length filter", !lm.keep(v(0.0, 1920, 1080), f.copy(length = "short")))
        // Upright phone video: stored 1920×1080, turned 90°.
        val upright = v(1.0, 1920, 1080)
        assertTrue(lm.keep(upright, f.copy(shape = "wide")) && !lm.keep(upright, f.copy(shape = "tall")))
        assertTrue(lm.keep(upright, f.copy(shape = "tall"), rotation = 90) && !lm.keep(upright, f.copy(shape = "wide"), rotation = 270))
        assertTrue(lm.keep(v(1.0, 1080, 1080), f.copy(shape = "square")) && !lm.keep(upright, f.copy(shape = "square")))
        // Quality by the short side, however it's turned.
        assertTrue(lm.keep(upright, f.copy(quality = "fhd"), rotation = 90) && !lm.keep(upright, f.copy(quality = "4k")))
        assertTrue(lm.keep(show, f.copy(quality = "4k")) && !lm.keep(clip, f.copy(quality = "fhd")) && lm.keep(clip, f.copy(quality = "hd")))
        assertTrue("size not known", !lm.keep(v(1.0, 0, 0), f.copy(quality = "hd")))
        // Watched: never opened; left part way; opened and finished (back at the start).
        assertTrue(lm.keep(talk, f.copy(watched = "new")) && !lm.keep(talk, f.copy(watched = "new"), pos = 0, views = 1))
        assertTrue(lm.keep(talk, f.copy(watched = "started"), pos = 30_000, views = 1) && !lm.keep(talk, f.copy(watched = "started")))
        assertTrue(lm.keep(talk, f.copy(watched = "seen"), views = 2) && !lm.keep(talk, f.copy(watched = "seen"), pos = 5_000, views = 2))
        assertEquals("Over 30 min · 4K", lm.summary(app.videobrowser.player.ui.LibraryMath.Filters(length = "film", quality = "4k")))
        assertEquals("", lm.summary(f))
    }

    @Test fun aPinchChangesTheLibraryTilesOneStepAtATime() {
        val lm = app.videobrowser.player.ui.LibraryMath
        assertEquals(0, lm.pinchStep(1.1f))
        assertEquals("spread: bigger", -1, lm.pinchStep(1.4f))
        assertEquals("closed: smaller", 1, lm.pinchStep(0.7f))
        assertEquals(1, lm.nextColumns(2, -1))
        assertEquals("not below one", 1, lm.nextColumns(1, -1))
        assertEquals("up to four", 4, lm.nextColumns(4, 1))
    }

    @Test fun marksAreMomentsInOrderWithNextAndPrevious() {
        val mm = app.videobrowser.player.player.MarkMath
        assertEquals(listOf(10_000L, 40_000L), mm.add(listOf(40_000L), 10_000))
        assertEquals("the same moment twice: no", null, mm.add(listOf(40_000L), 40_600))
        assertEquals(listOf(0L), mm.add(emptyList(), -50))
        val marks = listOf(10_000L, 40_000L, 90_000L)
        assertEquals(40_000L, mm.next(marks, 10_000))
        assertEquals(null, mm.next(marks, 89_800))
        assertEquals("back from just after one: the one before it", 10_000L, mm.previous(marks, 40_500))
        assertEquals(40_000L, mm.previous(marks, 60_000))
        assertEquals(null, mm.previous(marks, 10_400))
        assertEquals(listOf(0.1f, 0.4f), mm.shares(marks, 100_000).toList().take(2))
        assertEquals("past the end: left out", 2, mm.shares(marks, 50_000).size)
        assertEquals(0, mm.shares(marks, 0).size)
    }

    @Test fun duplicatesAreTheSameSizeAndBytesOldestFirstMostRoomFirst() {
        fun v(n: String, size: Long, mod: Long, uri: String = "content://$n") = VideoRef(uri, n, size, modified = mod)
        val a = v("a", 100, 2); val a2 = v("a2", 100, 1); val b = v("b", 100, 3)
        val big = v("big", 900, 5); val big2 = v("big2", 900, 6); val lone = v("lone", 50, 1)
        val link = VideoRef("http://pc/x", "x", 100)
        val prints = mapOf(a to "p", a2 to "p", b to "q", big to "r", big2 to "r", lone to "s", link to "p")
        val g = app.videobrowser.player.data.Duplicates.find(listOf(a, a2, b, big, big2, lone, link), fingerprint = { prints[it] })
        assertEquals("the biggest saving first; the oldest of each first", listOf(listOf("big", "big2"), listOf("a2", "a")), g.map { it.map { v -> v.name } })
        assertTrue("unreadable: left out", app.videobrowser.player.data.Duplicates.find(listOf(a, a2), fingerprint = { null }).isEmpty())
    }

    @Test fun watchStatsSayTimeByDayAndInWords() {
        val sm = app.videobrowser.player.player.StatsMath
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val now = 1_795_000_000_000L // 2026-11-18 UTC
        assertEquals("2026-11-18", sm.day(now, utc))
        val week = sm.lastDays(mapOf("2026-11-18" to 600_000L, "2026-11-12" to 60_000L, "2026-11-01" to 9L), now, zone = utc)
        assertEquals(7, week.size)
        assertEquals("2026-11-12" to 60_000L, week.first())
        assertEquals("today last", "2026-11-18" to 600_000L, week.last())
        assertEquals(660_000L, week.sumOf { it.second })
        assertEquals("nothing", sm.said(0))
        assertEquals("under a minute", sm.said(30_000))
        assertEquals("45 min", sm.said(45 * 60_000L))
        assertEquals("2 h", sm.said(120 * 60_000L))
        assertEquals("2 h 5 min", sm.said(125 * 60_000L))
    }

    @Test fun timeWatchedAcrossMidnightCountsOnEachDay() {
        val sm = app.videobrowser.player.player.StatsMath
        val ny = java.util.TimeZone.getTimeZone("America/New_York")
        fun at(y: Int, m: Int, d: Int, h: Int, min: Int) = java.util.Calendar.getInstance(ny).apply {
            clear(); set(y, m - 1, d, h, min)
        }.timeInMillis
        val hour = 3_600_000L
        // 23:30 to 00:30: half an hour on each day.
        assertEquals(mapOf("2026-11-17" to hour / 2, "2026-11-18" to hour / 2), sm.split(at(2026, 11, 18, 0, 30), hour, ny))
        // Within one day: all of it on that day.
        assertEquals(mapOf("2026-11-18" to hour), sm.split(at(2026, 11, 18, 21, 0), hour, ny))
        // 23:00 to 01:00 two days later: across two midnights.
        assertEquals(mapOf("2026-11-16" to hour, "2026-11-17" to 24 * hour, "2026-11-18" to hour), sm.split(at(2026, 11, 18, 1, 0), 26 * hour, ny))
        // 8 March 2026, clocks go forward in New York: that day is 23 hours long.
        val dst = sm.split(at(2026, 3, 9, 1, 0), 25 * hour, ny)
        assertEquals(mapOf("2026-03-07" to hour, "2026-03-08" to 23 * hour, "2026-03-09" to hour), dst)
        assertEquals("nothing lost or added", 25 * hour, dst.values.sum())
        assertTrue(sm.split(at(2026, 11, 18, 1, 0), 0, ny).isEmpty())
    }

    @Test fun videosAlikeAtBothEndsButNotInTheMiddleAreNotCopies() {
        // 3 MB each: the same first and last megabyte, different footage between.
        val dir = java.nio.file.Files.createTempDirectory("vb-dupes").toFile()
        fun file(name: String, middle: Byte) = java.io.File(dir, name).apply {
            val b = ByteArray(3 shl 20) { (it % 251).toByte() }
            for (i in (1 shl 20) until (2 shl 20)) b[i] = middle
            writeBytes(b)
        }
        val a = file("a.mp4", 1); val b = file("b.mp4", 2); val c = file("c.mp4", 1)
        val vs = app.videobrowser.player.data.VaultStorage
        assertEquals("the ends alone would call all three the same", vs.fingerprint(a), vs.fingerprint(b))
        fun item(f: java.io.File) = app.videobrowser.player.data.VaultStorage.Item(f, f.length(), app.videobrowser.player.data.VaultStorage.Kind.MADE, VideoRef("file://" + f.path, f.name, f.length()))
        assertEquals("only the truly same: a and c", listOf(setOf("a.mp4", "c.mp4")), vs.duplicates(listOf(item(a), item(b), item(c))).map { g -> g.map { it.file.name }.toSet() })
        // The library's finder the same way.
        val refs = listOf(a, b, c).map { VideoRef("file://" + it.path, it.name, it.length()) }
        val byName = listOf(a, b, c).associateBy { it.name }
        val d = app.videobrowser.player.data.Duplicates.find(refs, { vs.fingerprint(byName.getValue(it.name)) }, { vs.wholeHash(byName.getValue(it.name)) })
        assertEquals(listOf(setOf("a.mp4", "c.mp4")), d.map { g -> g.map { it.name }.toSet() })
        dir.deleteRecursively()
    }

    @Test fun videosShareOneReadAheadBudget() {
        val bm = app.videobrowser.player.player.BufferMath
        val heap = 512L * 1024 * 1024
        assertEquals((heap * 0.4).toLong(), bm.perPlayer(heap, 1))
        assertEquals((heap * 0.4).toLong() / 12, bm.perPlayer(heap, 12))
        assertEquals("never less than this", bm.MIN_BYTES, bm.perPlayer(64L * 1024 * 1024, 12))
        val ceil = bm.ceiling(heap)
        assertEquals(heap / 2, ceil)
        // Past its share it stops reading ahead, but keeps a few seconds (up to twice its share).
        assertTrue(!bm.mayLoad(20_000_000, 10_000_000, 15_000_000, 60_000_000, ceil))
        assertTrue(bm.mayLoad(20_000_000, 1_000_000, 15_000_000, 60_000_000, ceil))
        assertTrue(bm.mayLoad(10_000_000, 10_000_000, 15_000_000, 60_000_000, ceil))
        // A decoder that can't keep up: the sound plays on, so it's always under 3 s ahead, while what
        // it read piles up. It stops at twice its share…
        assertTrue(!bm.mayLoad(30_000_000, 500_000, 15_000_000, 60_000_000, ceil))
        // …and nothing loads once all of them together hold the ceiling, not even within a share.
        assertTrue(!bm.mayLoad(1_000_000, 0, 15_000_000, ceil, ceil))
        // At 4×, 8 s read ahead plays in 2 s: below the 3 s it keeps, so it loads on.
        assertEquals(2_000_000L, bm.playoutUs(8_000_000, 4f))
        assertTrue(bm.mayLoad(20_000_000, bm.playoutUs(8_000_000, 4f), 15_000_000, 60_000_000, ceil))
        assertTrue(!bm.mayLoad(20_000_000, bm.playoutUs(8_000_000, 1f), 15_000_000, 60_000_000, ceil))
        // A big file from the PC at 3× on a small phone: the 64 MB ceiling holds 1.8 s of playing time,
        // less than Media3 waits for after a pause. Our limits stop it reading, so it plays what it has.
        val small = bm.ceiling(128L * 1024 * 1024)
        val held = bm.playoutUs(5_400_000, 3f)
        val canLoad = bm.mayLoad(small / 2, held, bm.perPlayer(128L * 1024 * 1024, 1), small, small)
        assertTrue(!canLoad)
        assertTrue("starts rather than waiting for ever", bm.startAnyway(held, canLoad))
        // Still allowed to read: it waits for Media3 as usual; and with nothing read, there's nothing to play.
        assertTrue(!bm.startAnyway(held, canLoad = true))
        assertTrue(!bm.startAnyway(0, canLoad = false))
    }

    @Test fun clipsSavedAsAVideoAreEachClipOnceWithItsZoom() {
        val ep = app.videobrowser.player.player.EditPlan
        val v = app.videobrowser.player.data.VideoRef("content://media/1", "Beach.mp4", 100, durationMs = 60_000)
        val z = app.videobrowser.player.data.Zoom(2f, 0.3f, 0.4f)
        val clips = listOf(
            app.videobrowser.player.data.Clip("1", 1_000, 4_000, repeat = 3, zoom = z),
            app.videobrowser.player.data.Clip("2", 10_000, 12_000, on = false),
            app.videobrowser.player.data.Clip("3", 20_000, 20_100),
            app.videobrowser.player.data.Clip("4", 30_000, 35_000),
        )
        val parts = ep.fromClips(clips.map { v to it })
        assertEquals("on, long enough, each once", listOf(1_000L to 4_000L, 30_000L to 35_000L), parts.map { it.start to it.end })
        assertEquals(z, parts[0].zoom)
        assertEquals("Beach (clips)", ep.defaultName(v, emptyList(), "clips"))
        assertEquals("Beach (clips 2)", ep.defaultName(v, listOf("beach (clips)"), "clips"))
    }

    @Test fun theWallQueueLeavesOutADeletedVideoFromThenOn() {
        val q = app.videobrowser.player.player.WallQueue(listOf("a1", "b1", "c1", "a2", "b2"), { it.take(1) }, shuffle = false)
        assertEquals("a1", q.next(emptySet()))
        q.drop(setOf("a"))
        val next = (0 until 12).map { q.next(emptySet()) }
        assertTrue("$next", next.none { it!!.startsWith("a") })
        assertEquals(listOf("b1", "c1", "b2"), next.take(3))
    }

    @Test fun theWallQueueTakesARenameInThisRoundAndLaterOnes() {
        val q = app.videobrowser.player.player.WallQueue(listOf("a1", "b1", "a2", "b2"), { it.take(1) }, shuffle = false)
        assertEquals("a1", q.next(emptySet()))
        q.replace { if (it.startsWith("a")) "z" + it.drop(1) else it }
        val next = (0 until 8).map { q.next(emptySet()) }
        assertTrue("$next", next.none { it!!.startsWith("a") })
        assertEquals(listOf("b1", "z2", "b2", "z1"), next.take(4))
    }

    @Test fun aTimelineIsBlocksOfClipsEachPlayedSoManyTimes() {
        val tm = app.videobrowser.player.player.TimelineMath
        val v = VideoRef("content://media/external/video/media/1", "A.mp4", 100)
        val w = VideoRef("content://media/external/video/media/2", "B.mp4", 200)
        val a = EditPart(v, 0, 1_000); val b = EditPart(w, 0, 2_000); val c = EditPart(v, 5_000, 6_000)
        // The same clip side by side is one block, however its video details read.
        assertEquals(listOf(a to 2, b to 1, a to 1), tm.blocks(listOf(a, a.copy(video = v.copy(durationMs = 9)), b, a)).map { it.part.copy(video = it.part.video.copy(durationMs = 0)) to it.repeat })
        // The same clip at another volume is its own block.
        assertEquals(listOf(1, 1, 2), tm.blocks(listOf(a, a.copy(volume = 0.5f), a, a)).map { it.repeat })
        var bl = tm.add(emptyList(), a)
        bl = tm.add(bl, b, 3)
        bl = tm.add(bl, b)
        assertEquals(listOf(1, 4), bl.map { it.repeat })
        bl = tm.add(bl, c)
        // Moved next to the same clip: joined, plays added up.
        bl = tm.tidy(tm.move(bl, 2, 0))
        assertEquals(listOf(c to 1, a to 1, b to 4), bl.map { it.part to it.repeat })
        assertEquals(listOf(c, a, b, b, b, b), tm.parts(bl))
        assertEquals(1_000L + 1_000L + 4 * 2_000L, tm.length(bl))
        assertEquals(listOf(a to 1, b to 4), tm.remove(bl, 0).map { it.part to it.repeat })
        assertEquals(99, tm.setRepeat(bl, 2, 500)[2].repeat)
        assertEquals(1, tm.setRepeat(bl, 2, 0)[2].repeat)
        assertEquals("Timeline 3", tm.newName(listOf("Timeline 1", "timeline 2", "Holiday")))
    }

    @Test fun tagsAreTidiedMatchedAndChangedForSeveralClips() {
        val tg = app.videobrowser.player.player.TagMath
        assertEquals(listOf("goals", "funny", "best of"), tg.parse(" Goals, #FUNNY ,,best   of, goals"))
        assertEquals("a long tag is cut short", 30, tg.parse("x".repeat(50)).single().length)
        assertTrue(tg.matches(listOf("goals"), "goal"))
        assertTrue(tg.matches(listOf("goals"), "#goals"))
        assertTrue("#word: the whole tag only", !tg.matches(listOf("goals"), "#goal"))
        // Common to all picked: {a}. Unticked: a goes; b (one clip's own) stays; c ticked: added.
        assertEquals(listOf("b", "c"), tg.apply(listOf("a", "b"), setOf("a"), setOf("c")))
        assertEquals(listOf("a", "b"), tg.apply(listOf("a", "b"), setOf("a"), setOf("a")))
    }

    @Test fun exportOptionsSetTheSizeTheQualityAndAboutHowBig() {
        val o = ExportPlan.Options(quality = ExportPlan.STANDARD)
        assertEquals(1920 to 1080, ExportPlan.outputSize(3840, 2160, o))
        assertEquals(3840 to 2160, ExportPlan.outputSize(3840, 2160, o.copy(size = 0)))
        assertEquals("never bigger than filmed", 1280 to 720, ExportPlan.outputSize(1280, 720, o.copy(size = 0)))
        assertEquals(1280 to 720, ExportPlan.outputSize(1920, 1080, o.copy(size = 720)))
        assertEquals("upright", 480 to 852, ExportPlan.outputSize(1080, 1920, o.copy(size = 480)))
        // More bits for better quality: 1080p at 30 a second, 0.08 bits a pixel.
        assertEquals(4_976_640, ExportPlan.videoBitrate(1920, 1080, ExportPlan.STANDARD))
        assertTrue(ExportPlan.videoBitrate(1920, 1080, ExportPlan.HIGH) > ExportPlan.videoBitrate(1920, 1080, ExportPlan.STANDARD))
        assertTrue(ExportPlan.videoBitrate(1920, 1080, ExportPlan.SMALL) < ExportPlan.videoBitrate(1920, 1080, ExportPlan.STANDARD))
        assertEquals("a tiny picture still gets enough", 400_000, ExportPlan.videoBitrate(160, 90, ExportPlan.SMALL))
        // A minute at 1080p: picture and sound.
        assertEquals((4_976_640L + 128_000) * 60 / 8, ExportPlan.estimateBytes(60_000, 1920, 1080, o))
        // 🖼 A GIF: small, about 10 pictures a second.
        val g = o.copy(gif = true)
        assertEquals(360 to 202, ExportPlan.outputSize(1920, 1080, g))
        assertEquals(480 to 270, ExportPlan.gifSize(1920, 1080, ExportPlan.HIGH))
        assertEquals("never bigger", 200 to 100, ExportPlan.gifSize(200, 100, ExportPlan.HIGH))
        assertEquals(10, ExportPlan.gifDelayCs(ExportPlan.STANDARD))
        assertEquals(50, ExportPlan.gifFrames(5_000, ExportPlan.STANDARD))
        assertEquals(51, ExportPlan.gifFrames(5_001, ExportPlan.STANDARD))
        assertEquals(50L * (360 * 202 / 2 + 800), ExportPlan.estimateBytes(5_000, 360, 202, g))
    }

    @Test fun sameAsSourceIsTheDefaultAndCopiesWhatNeedsNoRedrawing() {
        val o = ExportPlan.Options()
        assertEquals("the default", ExportPlan.SOURCE, o.quality)
        assertEquals("the videos' own size, even 4K", 3840 to 2160, ExportPlan.outputSize(3840, 2160, o))
        assertEquals("upright too", 1080 to 1920, ExportPlan.outputSize(1080, 1920, o))
        assertEquals("first in the list", ExportPlan.SOURCE, ExportPlan.qualities.first().first)
        // A GIF is always small, whatever the quality says.
        assertEquals(360 to 202, ExportPlan.outputSize(1920, 1080, o.copy(gif = true)))
        // Copied as it is only when nothing is redrawn.
        val v = VideoRef("content://media/1", "Beach.mp4", 60_000_000, durationMs = 60_000)
        val w = VideoRef("content://media/2", "Park.mp4", 30_000_000, durationMs = 30_000)
        val plain = listOf(EditPart(v, 1_000, 5_000), EditPart(w, 0, 3_000))
        val none: (VideoRef) -> Boolean = { true }
        assertTrue(ExportPlan.copyable(plain, 0, none))
        assertTrue(!ExportPlan.copyable(emptyList(), 0, none))
        assertTrue("a speed", !ExportPlan.copyable(listOf(EditPart(v, 0, 4_000, speed = 2f)), 0, none))
        assertTrue("a zoom", !ExportPlan.copyable(listOf(EditPart(v, 0, 4_000, zoom = Zoom(2f, 0.5f, 0.5f))), 0, none))
        assertTrue("not zoomed in is no zoom", ExportPlan.copyable(listOf(EditPart(v, 0, 4_000, zoom = Zoom(1f, 0.5f, 0.5f))), 0, none))
        assertTrue("a turn or shape", !ExportPlan.copyable(plain, 0) { it.uri != w.uri })
        assertTrue("fades between parts", !ExportPlan.copyable(plain, 500, none))
        assertTrue("a fade with one part fades nothing", ExportPlan.copyable(plain.take(1), 500, none))
        // About as big as the parts' shares of their files: 4 s of 1 MB/s, 3 s of 1 MB/s.
        assertEquals(7_000_000L, ExportPlan.copyBytes(plain))
        assertEquals("sizes not known", 0L, ExportPlan.copyBytes(listOf(EditPart(VideoRef("x", "x", 0), 0, 1_000))))
        // Made anew at the videos' quality: the fullest of theirs (8 Mbit/s less the sound), at least High.
        assertEquals(8_000_000 - ExportPlan.AUDIO_BITRATE, ExportPlan.sourceBitrate(listOf(v, w), 1280, 720))
        assertEquals("never under High", ExportPlan.videoBitrate(3840, 2160, ExportPlan.HIGH), ExportPlan.sourceBitrate(listOf(v), 3840, 2160))
        assertEquals("not known: High", ExportPlan.videoBitrate(1920, 1080, ExportPlan.HIGH), ExportPlan.sourceBitrate(emptyList(), 1920, 1080))
        // How much earlier the parts start, said.
        assertEquals("", ExportPlan.shiftSaid(30))
        assertEquals("0.6 s", ExportPlan.shiftSaid(633))
        assertEquals("1.0 s", ExportPlan.shiftSaid(1_000))
    }

    @Test fun aHighlightReelTakesAFewSecondsAroundEachMark() {
        // 2 s before, 3 s after; marks out of order are put in order.
        assertEquals(listOf(8_000L to 13_000L, 48_000L to 53_000L), EditPlan.highlights(listOf(50_000, 10_000), 600_000, 2_000, 3_000))
        assertEquals("overlapping moments joined", listOf(8_000L to 16_000L), EditPlan.highlights(listOf(10_000, 13_000), 600_000, 2_000, 3_000))
        assertEquals("touching ones too", listOf(8_000L to 18_000L), EditPlan.highlights(listOf(10_000, 15_000), 600_000, 2_000, 3_000))
        assertEquals("not before the start", listOf(0L to 4_000L), EditPlan.highlights(listOf(1_000), 600_000, 2_000, 3_000))
        assertEquals("not past the end", listOf(58_000L to 60_000L), EditPlan.highlights(listOf(60_000), 60_000, 2_000, 3_000))
        assertEquals("length not known: as asked", listOf(98_000L to 103_000L), EditPlan.highlights(listOf(100_000), 0, 2_000, 3_000))
        assertTrue(EditPlan.highlights(emptyList(), 60_000, 2_000, 3_000).isEmpty())
    }

    @Test fun aGridSavedAsOneVideoPutsEachInItsPlace() {
        assertEquals("2 side by side", 2 to 1, ExportPlan.gridLayout(2))
        assertEquals("3 in two rows", 2 to 2, ExportPlan.gridLayout(3))
        assertEquals(2 to 2, ExportPlan.gridLayout(4))
        assertEquals("wide places", 960 to 540, ExportPlan.gridCell(allUpright = false))
        assertEquals("upright when all are", 540 to 960, ExportPlan.gridCell(allUpright = true))
        // Top left corners, row by row, in Media3's −1..1 (y up).
        assertEquals(-1f to 1f, ExportPlan.gridAnchor(0, 2, 2))
        assertEquals(0f to 1f, ExportPlan.gridAnchor(1, 2, 2))
        assertEquals(-1f to 0f, ExportPlan.gridAnchor(2, 2, 2))
        assertEquals(0f to 0f, ExportPlan.gridAnchor(3, 2, 2))
        assertEquals("one row", 0f to 1f, ExportPlan.gridAnchor(1, 2, 1))
        // As long as asked, never past the shortest's end from where each is.
        assertEquals(30_000L, ExportPlan.gridLength(listOf(0, 10_000), listOf(120_000, 60_000), 30_000))
        assertEquals(20_000L, ExportPlan.gridLength(listOf(0, 40_000), listOf(120_000, 60_000), 30_000))
        assertEquals(0L, ExportPlan.gridLength(listOf(70_000), listOf(60_000), 30_000))
    }

    @Test fun recentlyDeletedShowsNamesAsTheyWereAndDaysLeft() {
        val t = app.videobrowser.player.data.Trash
        assertEquals("Trip.mp4", t.originalName(".trashed-1735000000-Trip.mp4"))
        assertEquals("as it is when not trashed", "Trip.mp4", t.originalName("Trip.mp4"))
        assertEquals(".trashed-x-Trip.mp4", t.originalName(".trashed-x-Trip.mp4"))
        val now = 1_000_000_000_000L
        assertEquals(30, t.daysLeft(now + 30L * 86_400_000L, now))
        assertEquals("part of a day is a day", 1, t.daysLeft(now + 3_600_000L, now))
        assertEquals(0, t.daysLeft(now - 1, now))
    }

    @Test fun shrinkingOffersSmallerSizesOnlyWhenWorthIt() {
        // A 4K video of 5 minutes at 40 Mbit/s (1.5 GB): both 1080p and 720p save plenty.
        val big = ExportPlan.shrinkChoices(3840, 2160, 1_500_000_000L, 300_000)
        assertEquals(listOf(1080, 720), big.map { it.first })
        assertTrue("about 1080p Standard", big[0].second in 150_000_000L..250_000_000L)
        assertTrue(big[1].second < big[0].second)
        // Already 1080p: only 720p; already small for its size: nothing.
        assertEquals(listOf(720), ExportPlan.shrinkChoices(1920, 1080, 600_000_000L, 300_000).map { it.first })
        assertTrue("would save less than a fifth", ExportPlan.shrinkChoices(1920, 1080, 80_000_000L, 300_000).isEmpty())
        assertTrue("720p has nothing smaller here", ExportPlan.shrinkChoices(1280, 720, 900_000_000L, 300_000).isEmpty())
        assertTrue("unknown sizes", ExportPlan.shrinkChoices(0, 0, 1L, 1L).isEmpty())
    }

    @Test fun scenesStayInsideTheMainPart() {
        val scenes = listOf(0L..30_000L, 30_000L..90_000L, 90_000L..170_000L, 170_000L..180_000L)
        assertEquals(scenes, app.videobrowser.player.player.SceneMath.within(scenes, null))
        assertEquals("the intro and the credits go; the edges are cut",
            listOf(40_000L..90_000L, 90_000L..160_000L), app.videobrowser.player.player.SceneMath.within(scenes, 40_000L..160_000L))
    }

    @Test fun theMainPartIsGuessedFromSceneChangesNearTheEnds() {
        val d = 1_200_000L // 20 minutes
        // Changes at 0:20 and 1:05 (the intro), in the middle, and at 18:30 and 19:40 (the credits).
        val cuts = listOf(20_000L, 65_000L, 400_000L, 800_000L, 1_110_000L, 1_180_000L)
        assertEquals(65_000L to 1_110_000L, app.videobrowser.player.player.MainPartMath.suggest(cuts, d))
        assertEquals("nothing to go by: all of it", 0L to d, app.videobrowser.player.player.MainPartMath.suggest(listOf(600_000L), d))
        // A series: 45 s off the start, 1:20 off the end.
        assertEquals(45_000L..1_120_000L, app.videobrowser.player.player.MainPartMath.series(d, 45_000, 80_000))
        assertEquals("too short for that", null, app.videobrowser.player.player.MainPartMath.series(60_000, 45_000, 80_000))
    }

    @Test fun clipsGatherByCategoryAcrossVideos() {
        val v1 = VideoRef("content://x/1", "B video.mp4", 1, durationMs = 60_000)
        val v2 = VideoRef("content://x/2", "A video.mp4", 1, durationMs = 60_000)
        fun clip(id: String, start: Long, tags: List<String>, on: Boolean = true) = Clip(id, start, start + 5_000, tags = tags, on = on)
        val clips = listOf(
            app.videobrowser.player.data.ClipRef(v1, clip("a", 10_000, listOf("goals"))),
            app.videobrowser.player.data.ClipRef(v2, clip("b", 30_000, listOf("goals", "funny"))),
            app.videobrowser.player.data.ClipRef(v2, clip("c", 5_000, listOf("goals"))),
            app.videobrowser.player.data.ClipRef(v1, clip("d", 20_000, listOf("funny"), on = false)),
            app.videobrowser.player.data.ClipRef(v1, clip("e", 40_000, emptyList())),
        )
        val cats = app.videobrowser.player.player.CategoryMath.byCategory(clips)
        assertEquals(listOf("goals", "funny"), cats.map { it.first })
        assertEquals("by video name, then time", listOf("c", "b", "a"), cats[0].second.map { it.clip.id })
        assertEquals("the one that's off is left out", listOf("b"), cats[1].second.map { it.clip.id })
        assertEquals(3, app.videobrowser.player.player.CategoryMath.parts(cats[0].second).size)
    }

    @Test fun aPartsVolumeMakesItsSoundQuieterOrLouderWithoutWrappingRound() {
        fun at(v: Int, g: Float) = app.videobrowser.player.edits.LevelSound.scaled(v.toShort(), g).toInt()
        assertEquals(1_000, at(1_000, 1f))
        assertEquals(500, at(1_000, 0.5f))
        assertEquals(0, at(1_000, 0f))
        assertEquals("150 %", 1_500, at(1_000, 1.5f))
        assertEquals("200 %", -2_000, at(-1_000, 2f))
        assertEquals("held at the loudest", 32_767, at(30_000, 2f))
        assertEquals(-32_768, at(-30_000, 2f))
    }

    @Test fun nudgeStepsAreShownSignedAndTypedInSeconds() {
        assertEquals(listOf("−1 s", "−0.1", "+0.1", "+1 s"), NudgeMath.COARSE.mapIndexed { i, s -> NudgeMath.label(i, s) })
        assertEquals("finer inside a clip", listOf("−0.5", "−0.05", "+0.05", "+0.5"), NudgeMath.FINE.mapIndexed { i, s -> NudgeMath.label(i, s) })
        assertEquals(-3_000L, NudgeMath.signed(0, 3_000))
        assertEquals(250L, NudgeMath.parse("0.25"))
        assertEquals("the button's sign, whatever is typed", 1_500L, NudgeMath.parse("-1.5"))
        assertEquals(2_000L, NudgeMath.parse("2 s"))
        assertEquals(null, NudgeMath.parse("0"))
        assertEquals(null, NudgeMath.parse("soon"))
        assertEquals(listOf(3_000L, 100L, 100L, 1_000L), NudgeMath.decode(NudgeMath.encode(listOf(3_000L, 100L, 100L, 1_000L)), NudgeMath.COARSE))
        assertEquals("unreadable: the usual", NudgeMath.COARSE, NudgeMath.decode("1,2", NudgeMath.COARSE))
    }

    @Test fun aClipWithoutANameIsCalledByResolutionLengthAndItsVideosFirstLetters() {
        val v = app.videobrowser.player.data.VideoRef("content://x/1", "Concert - Front Row.mp4", 1, durationMs = 600_000, width = 1280, height = 720)
        val c = app.videobrowser.player.data.Clip("c1", 30_000, 113_400)
        assertEquals("720p 01:23 Conce", ClipNames.auto(v, c))
        assertEquals("a name given wins", "Encore", ClipNames.shown(v, c.copy(name = "Encore")))
        assertEquals("360p", ClipNames.resolution(640, 360))
        assertEquals("480p", ClipNames.resolution(854, 480))
        assertEquals("upright: by the shorter side", "1080p", ClipNames.resolution(1080, 1920))
        assertEquals("4K", ClipNames.resolution(3840, 2160))
        assertEquals("size unknown: left out", "", ClipNames.resolution(0, 0))
        assertEquals("75:05", ClipNames.length(4_505_900))
        assertEquals("short names stay whole", "Cat", ClipNames.short("Cat.mov"))
    }

    @Test fun blendedPartsOverlapAndCrossfade() {
        val lens = listOf(4_000L, 3_000L, 2_000L)
        // 1 s blends: each starts a second before the one before ends.
        assertEquals(listOf(0L, 3_000L, 5_000L), EditPlan.blendStarts(lens, 1_000))
        assertEquals("4 + 3 + 2 less two blends", 7_000L, EditPlan.blendTotal(lens, 1_000))
        // The first: whole, then down over its last second; the second: up, then down.
        assertEquals(1f, EditPlan.blendWeight(lens, 0, 0, 1_000))
        assertEquals(0.5f, EditPlan.blendWeight(lens, 0, 3_500, 1_000), 0.001f)
        assertEquals(0.5f, EditPlan.blendWeight(lens, 1, 500, 1_000), 0.001f)
        assertEquals("the two add up to all of it", 1f, EditPlan.blendWeight(lens, 0, 3_250, 1_000) + EditPlan.blendWeight(lens, 1, 250, 1_000), 0.001f)
        assertEquals("the last isn't faded at its end", 1f, EditPlan.blendWeight(lens, 2, 2_000, 1_000))
        // A short part: its blends take at most half of it.
        assertEquals(500L, EditPlan.blendOf(listOf(1_000L, 5_000L), 1, 2_000))
        assertEquals("one part: nothing to blend", 0L, EditPlan.blendOf(listOf(3_000L), 1, 1_000))
    }

    @Test fun fadesDarkenEachSideOfAChangeOfPart() {
        // Three parts of 4 s, 1 s fades: half a second each side of each change.
        assertEquals("the start isn't faded", 1f, EditPlan.fadeLevel(0, 3, 0, 4_000, 1_000))
        assertEquals(1f, EditPlan.fadeLevel(0, 3, 2_000, 4_000, 1_000))
        assertEquals(0.5f, EditPlan.fadeLevel(0, 3, 3_750, 4_000, 1_000), 0.01f)
        assertEquals(0f, EditPlan.fadeLevel(1, 3, 0, 4_000, 1_000))
        assertEquals(0.5f, EditPlan.fadeLevel(1, 3, 250, 4_000, 1_000), 0.01f)
        assertEquals("nor the end", 1f, EditPlan.fadeLevel(2, 3, 3_999, 4_000, 1_000))
        assertEquals("no fade", 1f, EditPlan.fadeLevel(1, 3, 0, 4_000, 0))
        assertEquals("one part: nothing to fade between", 1f, EditPlan.fadeLevel(0, 1, 3_999, 4_000, 1_000))
        // A short part: each fade takes at most half of it.
        assertEquals(250f / 300f, EditPlan.fadeLevel(1, 3, 250, 600, 1_000), 0.01f)
    }

    @Test fun smartListsSearchAndNumberedNames() {
        val sl = SL
        val day = 24L * 60 * 60 * 1000
        val now = 100 * day
        val short = VideoRef("content://media/external/video/media/1", "Trip.mp4", 10, durationMs = 5 * 60_000)
        val long = short.copy(name = "Film.mp4", durationMs = 2 * 60 * 60_000L)
        assertTrue(sl.keep("long", long, SL.Known(), now) && !sl.keep("long", short, SL.Known(), now))
        assertTrue(sl.keep("never", short, SL.Known(views = 0), now) && !sl.keep("never", short, SL.Known(views = 2), now))
        assertTrue(sl.keep("clips", short, SL.Known(clips = 1), now) && !sl.keep("clips", short, SL.Known(), now))
        assertTrue(sl.keep("changed", short, SL.Known(lastChange = now - 3 * day), now))
        assertTrue("a month ago isn't recent", !sl.keep("changed", short, SL.Known(lastChange = now - 30 * day), now))
        // 🔎 Every word somewhere: the name, a tag, a clip's name or category.
        assertTrue(sl.matches(listOf("trip", "goal"), "Trip.mp4", emptyList(), listOf("The goal", "funny")))
        assertTrue(sl.matches(listOf("beach"), "Trip.mp4", listOf("Beach"), emptyList()))
        assertTrue(!sl.matches(listOf("trip", "snow"), "Trip.mp4", listOf("Beach"), listOf("goal")))
        val rm = app.videobrowser.player.player.RenameMath
        assertEquals(listOf("Show 1", "Show 2", "Show 3"), rm.numbered(" Show ", 3))
        assertEquals("padded so they sort", listOf("Show 01", "Show 12"), rm.numbered("Show", 12).let { listOf(it.first(), it.last()) })
    }

    @Test fun aStretchCutOutOfAVideoMovesWhatComesAfterIt() {
        val km = app.videobrowser.player.player.KeptMath
        val kept = km.without(20_000, 50_000, 100_000)
        assertEquals(listOf(0L..20_000L, 50_000L..100_000L), kept)
        assertEquals(5_000L, km.map(kept, 5_000))
        assertEquals("left out", null, km.map(kept, 30_000))
        assertEquals("30 s earlier", 40_000L, km.map(kept, 70_000))
        assertEquals(30_000L to 45_000L, km.mapSpan(kept, 60_000, 75_000))
        assertEquals("a clip across the cut doesn't survive it", null, km.mapSpan(kept, 10_000, 60_000))
        // Cut from the very start, or to the very end: one part left; everything: none.
        assertEquals(listOf(50_000L..100_000L), km.without(0, 50_000, 100_000))
        assertEquals(listOf(0L..20_000L), km.without(20_000, 100_000, 100_000))
        assertTrue(km.without(0, 100_000, 100_000).isEmpty())
        assertTrue(km.whole(200, 99_800, 100_000) && !km.whole(5_000, 100_000, 100_000))
        // Several at once: any order, overlapping ones as one.
        assertEquals(listOf(0L..10_000L, 30_000L..60_000L, 70_000L..100_000L), km.withoutAll(listOf(60_000L..70_000L, 10_000L..25_000L, 20_000L..30_000L), 100_000))
        assertEquals(30_000L, km.removedMs(listOf(60_000L..70_000L, 10_000L..25_000L, 20_000L..30_000L), 100_000))
    }

    @Test fun freeUpSpacePicksFinishedStaleAndBigVideos() {
        val day = 24L * 60 * 60 * 1000
        val now = 1_000 * day
        fun v(n: String, size: Long, modified: Long = now - 200 * day) = VideoRef("content://media/external/video/media/$n", "$n.mp4", size, modified = modified)
        val done = v("done", 300); val half = v("half", 500); val loved = v("loved", 900); val fresh = v("fresh", 700, now - day); val never = v("never", 100)
        val seen = mapOf(
            done.key to CM.Seen(views = 2, pos = 0, last = now - 2 * day, done = now - 2 * day),
            never.key to CM.Seen(views = 3, pos = 0, last = now - 120 * day),
            half.key to CM.Seen(views = 1, pos = 40_000, last = now - 100 * day),
            loved.key to CM.Seen(views = 5, pos = 0, last = now - 300 * day, fav = true, done = now - 300 * day),
        )
        val all = listOf(done, half, loved, fresh, never, v("empty", -1))
        fun names(k: CM.Kind) = CM.pick(all, { seen[it.key] }, k, now).map { it.name.removeSuffix(".mp4") }
        assertEquals("played to the end (clip loops alone don't count), favourites kept out", listOf("done"), names(CM.Kind.WATCHED))
        assertEquals("not opened in three months; a new file isn't stale", listOf("half", "never"), names(CM.Kind.STALE))
        assertEquals("biggest first, sizes known", listOf("loved", "fresh", "half", "done", "never"), names(CM.Kind.BIGGEST))
        assertEquals(800L, CM.total(listOf(done, half, v("empty", -1))))
    }

    @Test fun aTimelinesClipIsTrimmedInPlace() {
        val tm = app.videobrowser.player.player.TimelineMath
        val v = VideoRef("content://media/external/video/media/1", "A.mp4", durationMs = 60_000)
        val a = EditPart(v, 10_000, 15_000)
        val b = EditPart(v, 20_000, 22_000)
        val bl = listOf(app.videobrowser.player.player.TimelineMath.Block(a, 2), app.videobrowser.player.player.TimelineMath.Block(b, 1))
        assertEquals(listOf(11_000L to 14_000L to 2, 20_000L to 22_000L to 1), tm.trim(bl, 0, 11_000, 14_000).map { it.part.start to it.part.end to it.repeat })
        assertEquals("at least a moment long", 21_000L + EditPlan.MIN_PART_MS, tm.trim(bl, 1, 21_000, 21_000)[1].part.end)
        assertEquals("inside the video", 58_000L to 60_000L, tm.trim(bl, 1, 58_000, 70_000, 60_000)[1].part.let { it.start to it.end })
        // Trimmed into the clip next to it: one block, its plays added up.
        assertEquals(listOf(a to 3), tm.trim(bl, 1, 10_000, 15_000).map { it.part to it.repeat })
    }

    @Test fun aGifWithAPartWhosePicturesCantBeReadIsNotSaved() {
        val g = app.videobrowser.player.edits.GifPlan
        assertEquals(null, g.unreadPart(intArrayOf(10, 10), intArrayOf(10, 9)))
        assertEquals("the second gave none", 1, g.unreadPart(intArrayOf(10, 10), intArrayOf(10, 0)))
        assertEquals("a part too short to be asked for any is fine", null, g.unreadPart(intArrayOf(10, 0, 5), intArrayOf(10, 0, 5)))
        // The trimmed part, worked out before it may join its neighbour.
        val v = VideoRef("content://media/external/video/media/1", "A.mp4", durationMs = 60_000)
        assertEquals(58_000L to 60_000L, app.videobrowser.player.player.TimelineMath.trimmed(EditPart(v, 0, 1_000), 58_000, 70_000, 60_000).let { it.start to it.end })
    }

    @Test fun gifsAreWrittenSoOtherReadersShowThemExactly() {
        val w = 200; val h = 150
        val rnd = Random(7)
        val pictures = listOf(
            IntArray(w * h) { 0xFFFF0000.toInt() },
            IntArray(w * h) { i -> (0xFF shl 24) or ((i % w) shl 16) or ((i / w) shl 8) or 128 },
            // Noise: every pixel a new string, so the code table fills up and starts again many times.
            IntArray(w * h) { (0xFF shl 24) or rnd.nextInt(0x1000000) },
        )
        val out = java.io.ByteArrayOutputStream()
        val gif = app.videobrowser.player.player.GifEncoder(out, w, h)
        pictures.forEach { gif.add(it, 10) }
        gif.finish()
        val bytes = out.toByteArray()
        assertEquals("GIF89a", String(bytes, 0, 6, Charsets.US_ASCII))
        assertTrue("loops", String(bytes, Charsets.ISO_8859_1).contains("NETSCAPE2.0"))
        // Java's own GIF reader (by name: the app is built against Android's classes, which lack it).
        System.setProperty("java.awt.headless", "true")
        val imageIO = Class.forName("javax.imageio.ImageIO")
        val readerClass = Class.forName("javax.imageio.ImageReader")
        val imageClass = Class.forName("java.awt.image.BufferedImage")
        val reader = (imageIO.getMethod("getImageReadersByFormatName", String::class.java).invoke(null, "gif") as Iterator<*>).next()
        val stream = imageIO.getMethod("createImageInputStream", Any::class.java).invoke(null, java.io.ByteArrayInputStream(bytes))
        readerClass.getMethod("setInput", Any::class.java).invoke(reader, stream)
        assertEquals(3, readerClass.getMethod("getNumImages", Boolean::class.javaPrimitiveType).invoke(reader, true))
        val getRGB = imageClass.getMethod("getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        for ((n, px) in pictures.withIndex()) {
            val img = readerClass.getMethod("read", Int::class.javaPrimitiveType).invoke(reader, n)
            assertEquals(w, imageClass.getMethod("getWidth").invoke(img))
            assertEquals(h, imageClass.getMethod("getHeight").invoke(img))
            // Read back exactly as written: each pixel its colour from the picture's own table.
            val (palette, index) = app.videobrowser.player.player.GifPalette.quantize(px)
            val want = IntArray(w * h) { palette[index[it].toInt() and 0xFF] }
            val got = IntArray(w * h) { (getRGB.invoke(img, it % w, it / w) as Int) and 0xFFFFFF }
            org.junit.Assert.assertArrayEquals("picture $n", want, got)
            assertTrue("picture $n: 256 colours at most", palette.size <= 256)
        }
        // And near the picture's own colours: red stays red; the smooth one within a few steps.
        val (red, _) = app.videobrowser.player.player.GifPalette.quantize(pictures[0])
        assertEquals(listOf(0xFF0000), red.toList())
        val (pal, idx) = app.videobrowser.player.player.GifPalette.quantize(pictures[1])
        val worst = pictures[1].indices.maxOf { i ->
            val a = pictures[1][i]; val b = pal[idx[i].toInt() and 0xFF]
            val dr = kotlin.math.abs((a shr 16 and 255) - (b shr 16 and 255))
            val dg = kotlin.math.abs((a shr 8 and 255) - (b shr 8 and 255))
            val db = kotlin.math.abs((a and 255) - (b and 255))
            maxOf(dr, maxOf(dg, db))
        }
        assertTrue("worst off by $worst", worst <= 16)
    }

    @Test fun theLibrarySplitsIntoSectionsByDateOrFolder() {
        val lm = app.videobrowser.player.ui.LibraryMath
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val now = 1_795_000_000_000L // a Friday afternoon, November 2026 (UTC)
        val day = 86_400_000L
        assertEquals("Today", lm.dateSection(now - 3_600_000, now, utc))
        assertEquals("Yesterday", lm.dateSection(now - day, now, utc))
        assertEquals("This week", lm.dateSection(now - 4 * day, now, utc))
        assertEquals("September 2026", lm.dateSection(now - 60 * day, now, utc))
        assertEquals("Date unknown", lm.dateSection(0, now, utc))
        fun v(name: String, modified: Long, folder: String = "Camera") = VideoRef("content://media/$name", name, modified = modified, folder = folder)
        val list = listOf(v("a", now - 1_000), v("b", now - 60 * day, "Download"), v("c", now - 2_000, "Download"), v("d", now - 61 * day))
        // By date: newest section first, each video staying in its order.
        val byDate = lm.rows(list, "date", now)
        assertEquals(listOf("Today", "a", "c", "September 2026", "b", "d"), byDate.map { if (it is VideoRef) it.name else (it as app.videobrowser.player.ui.LibraryMath.Header).title })
        assertEquals(2, (byDate[0] as app.videobrowser.player.ui.LibraryMath.Header).count)
        assertEquals("oldest first", "September 2026", (lm.rows(list, "date", now, oldestFirst = true)[0] as app.videobrowser.player.ui.LibraryMath.Header).title)
        // By folder: by name; links from the PC together.
        val byFolder = lm.rows(list + VideoRef("http://192.168.1.2:8000/v/1", "pc.mp4"), "folder", now)
        assertEquals(listOf("Camera", "Download", "From the PC"), byFolder.filterIsInstance<app.videobrowser.player.ui.LibraryMath.Header>().map { it.title })
        assertEquals("no sections: the list as it is", list, lm.rows(list, "none", now))
        // 👆 Dragging across a tile: where along the picture is where in the video, in sixtieths.
        assertEquals(0L, lm.scrubMs(-20f, 300, 600_000))
        assertEquals(300_000L, lm.scrubMs(150f, 300, 600_000))
        assertEquals("never the very end", 599_000L, lm.scrubMs(400f, 300, 600_000))
    }

    @Test fun videosInSyncFollowTheLeaderAndThePhoneStrugglingIsNoticed() {
        val sm = app.videobrowser.player.player.SyncMath
        // Kept apart as they were: the leader started 2 s in, the other 5 s in.
        assertEquals(13_000L, sm.target(10_000, 2_000, 5_000))
        assertEquals(app.videobrowser.player.player.SyncMath.Fix.NONE, sm.fix(30, playing = true))
        assertEquals("a little off while playing: catch up gently", app.videobrowser.player.player.SyncMath.Fix.NUDGE, sm.fix(200, playing = true))
        assertEquals(app.videobrowser.player.player.SyncMath.Fix.JUMP, sm.fix(-900, playing = true))
        assertEquals("paused: always the same frame", app.videobrowser.player.player.SyncMath.Fix.JUMP, sm.fix(100, playing = false))
        assertEquals("ahead: a little slower", 0.95f, sm.speed(1f, 50), 0.001f)
        assertEquals("never more than 8 % off", 0.92f, sm.speed(1f, 100), 0.001f)
        assertEquals("behind: a little faster", 2f * 1.08f, sm.speed(2f, -300), 0.001f)
        assertEquals(1.5f, sm.speed(1.5f, 10), 0.001f)
        val st = app.videobrowser.player.player.StruggleMath
        assertEquals(20.0, st.rate(40, 2_000), 1e-9)
        assertTrue(st.struggling(listOf(1.0, 12.0, 20.0), playing = 3))
        assertTrue("once isn't enough", !st.struggling(listOf(0.0, 20.0, 2.0), playing = 3))
        assertTrue("one video alone is just one video", !st.struggling(listOf(20.0, 20.0), playing = 1))
        assertTrue(st.tooMany(9, 8))
        assertTrue("unknown: never said", !st.tooMany(12, null))
    }

    @Test fun theSameVideoKeptTwiceIsFoundByItsLengthAndBothEnds() {
        val dir = java.nio.file.Files.createTempDirectory("vbstore").toFile()
        val rnd = Random(3)
        val body = ByteArray(3_000_000).also { rnd.nextBytes(it) }
        fun file(name: String, bytes: ByteArray, at: Long) = java.io.File(dir, name).apply { writeBytes(bytes); setLastModified(at) }
        val a = file("a.mp4", body, 1_000_000)
        val b = file("b.mp4", body, 2_000_000)
        val c = file("c.mp4", body.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }, 3_000_000) // same length, last byte differs
        val d = file("d.mp4", body.copyOf(2_000_000), 4_000_000)
        val vs = app.videobrowser.player.data.VaultStorage
        fun item(f: java.io.File) = app.videobrowser.player.data.VaultStorage.Item(f, f.length(), app.videobrowser.player.data.VaultStorage.Kind.MADE, VideoRef("file://" + f.path, f.name, f.length()))
        val groups = vs.duplicates(listOf(item(c), item(b), item(a), item(d)))
        assertEquals("one pair: a and b, the first saved first", listOf(listOf("a.mp4", "b.mp4")), groups.map { g -> g.map { it.file.name } })
        assertEquals(vs.fingerprint(a), vs.fingerprint(b))
        assertNotEquals(vs.fingerprint(a), vs.fingerprint(c))
        dir.deleteRecursively()
    }

    @Test fun scrubbingSlowsOffTheBarAndStepsAFrame() {
        val sm = app.videobrowser.player.player.ScrubMath
        assertEquals(1f, sm.fineness(10f))
        assertEquals(0.5f, sm.fineness(60f))
        assertEquals(0.25f, sm.fineness(120f))
        assertEquals(0.1f, sm.fineness(400f))
        assertEquals("", sm.label(1f))
        assertEquals(33L, sm.frameMs(30f))
        assertEquals(17L, sm.frameMs(60f))
        assertEquals(42L, sm.frameMs(23.976f))
        assertEquals("unknown: 30 a second", 33L, sm.frameMs(-1f))
    }

    @Test fun scenesChangeWhereThePictureStandsOut() {
        val sm = app.videobrowser.player.player.SceneMath
        val black = IntArray(100) { 0 }
        val white = IntArray(100) { 255 }
        val grey = IntArray(100) { 128 }
        assertEquals(0.0, sm.difference(black, black), 1e-9)
        assertEquals(1.0, sm.difference(black, white), 1e-9)
        assertTrue(sm.difference(grey, IntArray(100) { 132 }) < 0.05)
        assertEquals(listOf(255, 0, 0, 0, 128, 0), sm.colours(intArrayOf(0xFFFF0000.toInt(), 0xFF008000.toInt())).toList())
        // Red to green: as bright as each other, but a cut all the same.
        val red = sm.colours(IntArray(100) { 0xFFFF0000.toInt() })
        val green = sm.colours(IntArray(100) { 0xFF008000.toInt() })
        assertTrue(sm.difference(red, green) > sm.FLOOR * 2)
        // Pictures every half second; small changes all along, big ones at 10 s and 20 s, and two close
        // together at 30 s (the bigger kept).
        val times = LongArray(80) { it * 500L }
        val diffs = DoubleArray(80) { 0.02 + (it % 3) * 0.005 }
        diffs[20] = 0.6; diffs[40] = 0.5; diffs[60] = 0.4; diffs[61] = 0.7
        assertEquals(listOf(10_000L, 20_000L, 30_500L), sm.cuts(times, diffs))
        // A calm video's wobble never counts.
        assertTrue(sm.cuts(times, DoubleArray(80) { 0.02 + (it % 7) * 0.01 }).isEmpty())
        assertEquals(sm.FLOOR, sm.threshold(DoubleArray(10) { 0.01 }), 1e-9)
        // Scenes: between the cuts; a short one joins the one before.
        assertEquals(listOf(0L..10_000L, 10_000L..20_000L, 20_000L..40_000L), sm.scenes(listOf(10_000L, 20_000L), 40_000L))
        assertEquals(listOf(0L..10_500L, 10_500L..40_000L), sm.scenes(listOf(10_000L, 10_500L), 40_000L))
        assertEquals(500L, sm.step(60_000L))
        assertEquals(1_500L, sm.step(1_800_000L))
    }

    @Test fun shelvesShowWhatsStartedAndNotFinished() {
        val sh = app.videobrowser.player.ui.ShelfMath
        assertTrue(sh.unfinished(70_000, 180_000))
        assertTrue("the last few seconds: finished", !sh.unfinished(175_000, 180_000))
        assertTrue("3 % of a long one left: finished", !sh.unfinished(3_500_000, 3_600_000))
        assertEquals(388, sh.share(70_000, 180_000))
        assertEquals("2 min left", sh.left(70_000, 180_000))
        assertEquals("a minute left", sh.left(150_000, 180_000))
    }

    @Test fun keepOnlyLeavesWhatIsBetweenAAndB() {
        val ep = app.videobrowser.player.player.EditPlan
        val v = app.videobrowser.player.data.VideoRef("content://media/1", "Match.mp4", 100, durationMs = 1_200_000)
        val w = app.videobrowser.player.data.VideoRef("content://media/2", "Goal.mp4", 200, durationMs = 60_000)
        // One part: the first 4 minutes; keep 1:00–2:00 of it.
        val one = listOf(app.videobrowser.player.data.EditPart(v, 0, 240_000))
        assertEquals(listOf(60_000L to 120_000L), ep.keep(one, EditPlan.Mark(0, 60_000), EditPlan.Mark(0, 120_000)).map { it.start to it.end })
        // Either order.
        assertEquals(listOf(60_000L to 120_000L), ep.keep(one, EditPlan.Mark(0, 120_000), EditPlan.Mark(0, 60_000)).map { it.start to it.end })
        // Across parts: the end of the first, the start of the second.
        val two = one + app.videobrowser.player.data.EditPart(w, 10_000, 50_000)
        val kept = ep.keep(two, EditPlan.Mark(0, 200_000), EditPlan.Mark(1, 20_000))
        assertEquals(listOf(200_000L to 240_000L, 10_000L to 20_000L), kept.map { it.start to it.end })
    }

    @Test fun autoFrameFindsWhatMovesFacesFirstAndGlides() {
        val w = 40; val h = 30
        fun picture(bx: Int, by: Int) = IntArray(w * h) { i -> val x = i % w; val y = i / w; if (x in bx until bx + 6 && y in by until by + 6) 230 else 40 }
        // A bright square that moved: the spot is where it is now.
        val before = picture(5, 5); val now = picture(28, 18)
        val spot = FocusMath.subject(now, before, w, h)!!
        assertTrue("across: ${spot.x}", spot.x > 0.6f)
        assertTrue("down: ${spot.y}", spot.y > 0.5f)
        // A flat picture: nothing to go by.
        assertEquals(null, FocusMath.subject(IntArray(w * h) { 90 }, null, w, h))
        // Faces: between them, the bigger counting more, a little below the eyes.
        val f = FocusMath.faces(listOf(Triple(20f, 10f, 10f), Triple(80f, 10f, 30f)), 100, 100)!!
        assertEquals(0.65f, f.x, 0.001f)
        assertEquals(0.2f, f.y, 0.001f)
        assertEquals(null, FocusMath.faces(emptyList(), 100, 100))
        // Aiming: an unsure guess moves only part of the way; gliding gets there and stops.
        assertEquals(0.535f, FocusMath.aim(0.5f, 0.6f, 0f), 0.0001f)
        assertEquals(0.6f, FocusMath.aim(0.5f, 0.6f, 1f), 0.0001f)
        var x = 0.2f
        repeat(200) { x = FocusMath.glide(x, 0.8f) }
        assertEquals(0.8f, x, 0.0001f)
        assertEquals(100, FocusMath.grey(intArrayOf(0xff646464.toInt()))[0])
    }

    @Test fun aWallSwipeLeftIsTheNextClipAndRightTheOneBefore() {
        assertEquals(1, WallMath.step(-100f, 400))
        assertEquals(-1, WallMath.step(100f, 400))
        assertEquals(0, WallMath.step(99f, 400))
        assertEquals(0, WallMath.step(-99f, 400))
        assertEquals(0, WallMath.step(-500f, 0))
    }

    @Test fun aWallTileRemembersItsWayBackAndForward() {
        val t = app.videobrowser.player.player.WallTrail<String>()
        val all = { _: String -> true }
        assertFalse(t.canGoBack("a", all))
        assertNull(t.back("a", emptyList(), all))
        // a, b, c shown; d is queued behind c.
        t.passed("a"); t.passed("b")
        assertEquals("b", t.back("c", listOf("d"), all))
        assertEquals("a", t.back("b", emptyList(), all))
        assertNull("nothing before the first", t.back("a", emptyList(), all))
        // Forward again: the same clips, in the same order, then new ones.
        assertEquals(listOf("b", "c", "d", null), List(4) { t.nextAhead(all) })
    }

    @Test fun theWayBackLeavesOutWhatMayNotShowAndFollowsRenames() {
        val t = app.videobrowser.player.player.WallTrail<String>(most = 3)
        for (c in listOf("a", "b", "c", "d")) t.passed(c)
        t.passed("d") // the same clip again: once
        val notD = { c: String -> c != "d" }
        assertEquals("c", t.back("e", emptyList(), notD))
        t.replace { if (it == "b") "B" else it }
        assertEquals("B", t.back("c", emptyList()) { true })
        assertFalse("only the last three were kept", t.canGoBack("B") { true })
        t.drop { it == "c" }
        assertEquals("c is gone from the way forward too", "e", t.nextAhead { true })
        // The one showing isn't its own clip before.
        t.clear(); t.passed("x")
        assertFalse(t.canGoBack("x") { true })
        // Changed or gone meanwhile: as they are now, both ways.
        t.clear(); t.passed("a"); t.passed("b"); t.putAhead(listOf("c", "d"))
        t.refresh { when (it) { "a" -> null; "b" -> "B"; "c" -> null; else -> it } }
        assertEquals("d", t.nextAhead { true })
        assertEquals("B", t.back("e", emptyList()) { true })
        assertFalse(t.canGoBack("B") { true })
        t.dropAhead()
        assertNull(t.nextAhead { true })
        t.clear(); t.passed("x")
        assertNull(t.back("x", emptyList()) { true })
    }

    @Test fun aWallInOrderGoesOnAfterTheClipPicked() {
        val q = WallQueue(listOf("a", "b", "c", "d"), { it }, shuffle = false)
        assertEquals("a", q.next(emptyList()))
        q.goOnAfter { it == "c" }
        assertEquals("d", q.next(emptyList()))
        assertEquals("round again", "a", q.next(emptyList()))
        q.goOnAfter { it == "d" }
        assertEquals("a", q.next(emptyList()))
        q.goOnAfter { it == "gone" }
        assertEquals("b", q.next(emptyList()))
    }

    @Test fun clipsStepRoundAVideosClipsAndPastRepeats() {
        val CS = app.videobrowser.player.player.ClipSteps
        assertEquals(0, CS.beside(3, 2, 1))
        assertEquals(2, CS.beside(3, 0, -1))
        assertEquals(1, CS.beside(3, 0, 1))
        assertEquals("not in the list any more", 0, CS.beside(3, -1, 1))
        assertEquals(2, CS.beside(3, -1, -1))
        assertEquals(-1, CS.beside(0, -1, 1))
        // A clip that repeats takes several places: a a b c c c
        val loop = "aabccc"
        fun before(at: Int) = CS.clipBefore(loop.length, at) { a, b -> loop[a] == loop[b] }
        assertEquals(3, before(0)); assertEquals(3, before(1))
        assertEquals(0, before(2))
        assertEquals(2, before(3)); assertEquals(2, before(5))
        assertEquals("only one clip: its start", 0, CS.clipBefore(3, 2) { _, _ -> true })
        assertEquals(0, CS.clipBefore(1, 0) { a, b -> a == b })
        assertEquals(0, CS.clipBefore(0, 0) { a, b -> a == b })
    }

    @Test fun aWallTileMovesOnAfterSoManyPlaysOrSeconds() {
        val W = app.videobrowser.player.player.WallAdvance
        assertFalse(W.NEVER.lastPlay(100))
        assertTrue(W.ONCE.lastPlay(1))
        val three = app.videobrowser.player.player.WallAdvance(plays = 3)
        assertEquals(listOf(false, false, true, true), (1..4).map { three.lastPlay(it) })
        assertFalse("seconds are counted, not plays", app.videobrowser.player.player.WallAdvance(secs = 10).lastPlay(9))
        for (a in W.choices) assertEquals(a, W.of(a.code))
        for (bad in listOf("", "p", "p0", "p-1", "sx", "x3", "s99999")) assertEquals(bad, W.NEVER, W.of(bad))
        assertEquals("each choice reads differently", W.choices.size, W.choices.map { it.label() }.toSet().size)
    }

    @Test fun aWallSwipeSkipsPastAQuarterAndAPlaylistWallStartsWithItsRememberedTiles() {
        assertFalse(WallMath.skips(-99f, 400))
        assertTrue(WallMath.skips(-100f, 400))
        assertTrue(WallMath.skips(150f, 400))
        assertFalse(WallMath.skips(500f, 0))
        assertEquals(6, WallMath.startTiles(6, 4, 20, 12))
        assertEquals(4, WallMath.startTiles(0, 4, 20, 12))
        assertEquals(3, WallMath.startTiles(6, 4, 3, 12))
        assertEquals(12, WallMath.startTiles(30, 4, 40, 12))
    }

    @Test fun twoUprightVideosShareAPlaceSideBySideWhenThatShowsMore() {
        val tall = 9f / 16f
        val wide = 16f / 9f
        val TM = app.videobrowser.player.player.TileMath
        // Each upright one joins the first upright one still on its own.
        assertEquals(listOf(listOf(0, 2), listOf(1), listOf(3, 4)), TM.pairs(listOf(tall, wide, tall, tall, tall)))
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), TM.pairs(listOf(0f, wide, tall)))
        // A wide screen with four videos, two of them upright: three places, the two upright side by side in one.
        val aspects = listOf(tall, wide, tall, wide)
        val boxes = TM.layoutPaired(aspects, 2340, 1080, 0.5f, 0, false)
        assertEquals(boxes[0].top, boxes[2].top)
        assertEquals(boxes[0].bottom, boxes[2].bottom)
        assertEquals(boxes[0].right, boxes[2].left)
        val plain = TM.layout(4, 2340, 1080, 0.5f, 0, false)
        assertTrue(aspects.indices.sumOf { TM.shownArea(boxes[it], aspects[it]) } >= TM.PAIR_MIN_SHARE * aspects.indices.sumOf { TM.shownArea(plain[it], aspects[it]) })
        // Four upright on a wide screen: two places, two side by side in each, far more picture.
        val four = TM.layoutPaired(List(4) { tall }, 2340, 1080, 0.5f, 0, false)
        assertEquals(listOf(0, 0, 0, 0), four.map { it.top })
        assertTrue(four.sumOf { TM.shownArea(it, tall) } > 3 * TM.layout(4, 2340, 1080, 0.5f, 0, false).sumOf { TM.shownArea(it, tall) })
        // Shapes not known yet, or only one upright: the usual grid.
        assertEquals(plain, TM.layoutPaired(listOf(0f, 0f, 0f, 0f), 2340, 1080, 0.5f, 0, false))
        assertEquals(plain, TM.layoutPaired(listOf(tall, wide, wide, wide), 2340, 1080, 0.5f, 0, false))
        // Two videos keep their own split.
        assertEquals(TM.layout(2, 1080, 2340, 0.5f, 0, false), TM.layoutPaired(listOf(tall, tall), 1080, 2340, 0.5f, 0, false))
    }

    @Test fun aLongNameIsCutBetweenCharactersToWhatADiskTakes() {
        val hands = "\uD83D\uDC69\u200D\uD83D\uDE80"
        for (n in listOf("\u65c5".repeat(100), "\uD83C\uDFD6".repeat(100), hands.repeat(40), "\u00e9".repeat(300), "x" + "\uD83C\uDFD6".repeat(100))) {
            for (f in listOf(ExportPlan.fileName(n), app.videobrowser.player.edits.VideoFiles.safeName("$n.mp4", null))) {
                // Room is left for Android's ".pending-1234567890-" in front and " (2)" behind.
                assertTrue(f, f.toByteArray().size + 25 <= 255 && f.length > 40)
                assertEquals("no half character", f, String(f.toByteArray()))
                assertTrue(f, f.endsWith(".mp4") && !f.removeSuffix(".mp4").endsWith("\u200d"))
            }
        }
        assertEquals("\u65c5\u884c \uD83C\uDFD6.mp4", ExportPlan.fileName("\u65c5\u884c \uD83C\uDFD6"))
        assertEquals("y".repeat(100) + ".mp4", ExportPlan.fileName("y".repeat(150)))
        assertEquals("half a character is left out", "ab.mp4", ExportPlan.fileName("a\uD83Cb"))
    }

    @Test fun clipsTakenOffTheWallLeaveEveryRoundAndComeBackInThisOne() {
        for (shuffle in listOf(false, true)) {
            val q = WallQueue((1..6).toList(), { "$it" }, shuffle = shuffle, random = Random(3))
            val first = List(3) { q.next(emptyList())!! }
            q.dropWhere { it == first[1] || it == 6 }
            val left = ((1..6) - setOf(first[1], 6))
            val rest = List(left.count { it !in first }) { q.next(emptyList())!! }
            assertEquals("this round goes on with those it hadn't shown", left.filter { it !in first }.sorted(), rest.sorted())
            assertEquals("and the next has only those left", left.sorted(), List(left.size) { q.next(emptyList())!! }.sorted())
            q.add(listOf(6, left[0]))
            val back = List(left.size + 1) { q.next(emptyList())!! }
            assertTrue("$back", 6 in back)
            assertEquals("not twice", 1, List(left.size + 1) { q.next(emptyList())!! }.count { it == left[0] })
        }
        val one = WallQueue(listOf(1), { "$it" })
        one.dropWhere { true }
        assertNull(one.next(emptyList()))
        one.add(listOf(2))
        assertEquals(2, one.next(emptyList()))
    }

    @Test fun theVaultTakesAsManyAsThereIsRoomFor() {
        val f = app.videobrowser.player.data.VaultBatch::fitting
        assertEquals(listOf(0, 1, 2), f(listOf(5, 5, 5), 15))
        assertEquals("a long one doesn't hold up the short ones after it", listOf(0, 2), f(listOf(5, 50, 5), 12))
        assertEquals("one already copied needs none", listOf(1), f(listOf(5, 0), 0))
        assertEquals(emptyList<Int>(), f(listOf(5), -1))
    }
}
