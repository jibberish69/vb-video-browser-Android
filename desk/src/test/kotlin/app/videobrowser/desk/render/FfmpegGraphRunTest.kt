package app.videobrowser.desk.render

import app.videobrowser.desk.LoopbackProxy
import app.videobrowser.desk.media.FakePhone
import app.videobrowser.desk.media.Ffmpeg
import app.videobrowser.desk.media.SevenBySix
import app.videobrowser.desk.media.TestFfmpeg
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.JobOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/**
 * 🎞 The plans run by a real ffmpeg (skipped where there is none), reading through the loopback
 * links, and what came out measured: each source's brightness tells its own time, so a wrong cut,
 * speed or blend shows.
 */
class FfmpegGraphRunTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir: Path by lazy { tmp.root.toPath() }
    @Before fun need() = TestFfmpeg.need()

    private val a by lazy { TestFfmpeg.clock(dir.resolve("a.mp4"), 8) }
    private val b by lazy { TestFfmpeg.clock(dir.resolve("b.mkv"), 8, 180, 320, silent = true) }
    private val mids = listOf("AAAAAAAAAAAAAAAAAAAAAA", "BBBBBBBBBBBBBBBBBBBBBB", "CCCCCCCCCCCCCCCCCCCCCC")
    private fun ref(i: Int) = VideoRef("vbdesk:${mids[i]}", "v$i", 1, 8_000)

    private fun render(files: List<Path>, seven: Boolean = false, out: FfmpegPlan.Out = FfmpegPlan.Out.FILE, make: (List<FfmpegPlan.Source>) -> FfmpegPlan): Path {
        val f = Ffmpeg(TestFfmpeg.exe!!, TestFfmpeg.probe!!, launcher = if (seven) SevenBySix else Ffmpeg.Launcher.Real)
        LoopbackProxy(FakePhone(files.withIndex().associate { (i, p) -> mids[i] to Files.readAllBytes(p) }), opaque = true).use { p ->
            p.start()
            val sources = files.mapIndexed { i, x -> f.source(p.steady(mids[i]), Ffmpeg.format(Files.readAllBytes(x))!!, private = false)!! }
            val plan = make(sources)
            val caps = plan.captions?.let { p.document(it.toByteArray()) }
            val links = FfmpegPlan.Links(
                plan.inputs.map { p.steady(mids[order[it.part.let { n -> if (n < 0) order.lastIndex else n }]]) },
                plan.inputs.map { if (seven && it.seekMs > 0) p.document(plan.seekText(it).toByteArray()) else null }, p.document(plan.graph(caps, seven).toByteArray()),
            )
            val to = dir.resolve("out${n++}.mp4").also(Files::createFile)
            val run = f.start(plan.args(links, if (seven) 7 else 6, FfmpegPlan.Encoder.CPU, out), private = false, stdout = to)
            assertEquals("ffmpeg made it", 0, run.waitFor(60_000))
            assertTrue("progress ${run.progressUs} of ${plan.totalUs}", run.progressUs > plan.totalUs * 8 / 10)
            val seen = TestFfmpeg.look(to)
            assertEquals(seen, listOf("video", "audio"), Regex("\"codec_type\": \"(\\w+)\"").findAll(seen).map { it.groupValues[1] }.toList())
            for (w in listOf("\"location", "secret title", "+37.0")) assertFalse(seen, w in seen)
            val secs = Regex("\"duration\": \"([0-9.]+)\"").findAll(seen).map { it.groupValues[1].toDouble() }.toList()
            // In pieces, picture and sound start two frames in, together.
            for (d in secs) assertEquals(plan.totalUs / 1e6, d, if (out == FfmpegPlan.Out.PIPE) .1 else .06)
            return to
        }
    }
    private var n = 0
    /** Which file each input reads. */
    private var order = listOf(0)

    private fun edit(parts: List<EditPart>, fade: Long = 0, blend: Boolean = false, layers: TimelineLayers = TimelineLayers()) = Edit("e", "e", parts, fadeMs = fade, blend = blend, layers = layers)
    private val opts = JobOptions(1080, ExportPlan.HIGH)

    /** Full-range brightness of a source moment, as [TestFfmpeg.brightness] sees it. */
    private fun bright(t: Double) = t * 20 * 255 / 219

    @Test fun `cuts, speeds and order come out at the right moments, reading from the start or from a seek`() {
        order = listOf(0, 0, 0)
        val e = edit(listOf(EditPart(ref(0), 5_000, 7_000), EditPart(ref(0), 1_000, 5_000, 2f), EditPart(ref(0), 3_000, 4_000, .5f)))
        for (seven in listOf(false, true)) {
            val y = TestFfmpeg.brightness(render(listOf(a), seven) { s -> FfmpegPlan.edit(e, List(3) { s[0] }, List(3) { Look() }, opts) })
            // The part at double speed keeps all its frames: 60 a second.
            assertEquals(360, y.size)
            for ((frame, t) in listOf(0 to 5.0, 30 to 6.0, 59 to 6.97, 60 to 1.0, 90 to 3.0, 119 to 4.93, 120 to 3.0, 150 to 3.5, 179 to 3.97))
                assertEquals("frame $frame, seeking $seven", bright(t), y[frame * 2], 2.5)
        }
    }

    @Test fun `parts through black, blended, and with a video that has no sound and stands upright`() {
        order = listOf(0, 1)
        val parts = listOf(EditPart(ref(0), 4_000, 6_000), EditPart(ref(1), 6_000, 8_000))
        fun make(fade: Long, blend: Boolean) = render(listOf(a, b)) { s -> FfmpegPlan.edit(edit(parts, fade, blend), s, s.map { Look() }, opts) }
        val black = make(1_000, false)
        val y = TestFfmpeg.brightness(black)
        assertEquals(120, y.size)
        assertTrue("dark at the cut: ${y[59]} ${y[60]}", y[59] < 12 && y[60] < 12)
        assertEquals(bright(5.0), y[30], 4.0)
        val sound = TestFfmpeg.loudness(black)
        assertTrue("$sound", sound[8] > .08 && sound[19] < .03 && sound.drop(22).all { it < .01 })
        val mix = TestFfmpeg.brightness(make(1_000, true))
        assertEquals(90, mix.size)
        // Half way through the blend: half of each (the upright one fills the middle 101 of 320, black beside it).
        assertTrue("${mix[45]} between ${mix[29]} and ${mix[75]}", mix[45] < mix[29] && mix[45] > mix[75])
    }

    @Test fun `zoom, turn and mirror show the right part of the picture`() {
        // Bright on the right half only.
        val half = dir.resolve("half.mp4")
        TestFfmpeg.sh(TestFfmpeg.exe.toString(), "-loglevel", "error", "-y", "-f", "lavfi", "-i", "color=c=black:s=320x180:r=30,drawbox=x=160:y=0:w=160:h=180:c=white:t=fill", "-t", "2", "-pix_fmt", "yuv420p", half.toString())
        order = listOf(0)
        fun y(look: Look, zoom: Zoom?, top: Double, bottom: Double) =
            TestFfmpeg.brightness(render(listOf(half)) { s -> FfmpegPlan.edit(edit(listOf(EditPart(ref(0), 0, 1_000, zoom = zoom))), s, listOf(look), opts) }, top, bottom)[10]
        assertTrue(y(Look(), Zoom(2f, 1f, .5f), 0.0, 1.0) > 240)
        assertTrue(y(Look(mirror = true), Zoom(2f, 1f, .5f), 0.0, 1.0) < 10)
        // Turned a quarter clockwise, the right half is at the bottom.
        assertTrue(y(Look(turn = 90), null, 0.55, 0.95) > 240)
        assertTrue(y(Look(turn = 90), null, 0.05, 0.45) < 10)
        assertTrue(y(Look(turn = 270), null, 0.05, 0.45) > 240)
    }

    @Test fun `captions are drawn when they are on, whatever is typed`() {
        order = listOf(0)
        val evil = "{\\an8\\fs200}a:b'c,[d];e\\N %{x} \uD83D\uDE00"
        val e = edit(listOf(EditPart(ref(0), 7_000, 8_000), EditPart(ref(0), 7_000, 8_000)), layers = TimelineLayers("", listOf(TimedCaption(500, 1_500, evil))))
        order = listOf(0, 0)
        val low = TestFfmpeg.brightness(render(listOf(a)) { s -> FfmpegPlan.edit(e, listOf(s[0], s[0]), List(2) { Look() }, opts) }, .8, .92)
        // The same without captions, frame by frame.
        val bare = TestFfmpeg.brightness(render(listOf(a)) { s -> FfmpegPlan.edit(e.copy(layers = TimelineLayers()), listOf(s[0], s[0]), List(2) { Look() }, opts) }, .8, .92)
        for (f in 0..59) {
            val drawn = kotlin.math.abs(low[f] - bare[f]) > 5
            assertEquals("frame $f: ${low[f]} ${bare[f]}", f in 15..44, drawn)
        }
    }

    @Test fun `music plays under the whole of it, again from its start when it is short`() {
        val song = dir.resolve("s.mp3")
        TestFfmpeg.sh(TestFfmpeg.exe.toString(), "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=880", "-t", "1", song.toString())
        order = listOf(0, 1)
        val made = render(listOf(b, song)) { s ->
            assertEquals("mp3", s[1].format)
            FfmpegPlan.edit(edit(listOf(EditPart(ref(0), 0, 4_000))), listOf(s[0]), listOf(Look()), opts, FfmpegPlan.Music(s[1], .5f))
        }
        val l = TestFfmpeg.loudness(made)
        assertEquals("$l", 40.0, l.size.toDouble(), 1.0)
        assertTrue("$l", l.drop(1).dropLast(2).count { it > .04 } >= 34)
    }

    @Test fun `a grid plays them together, and a sealed render's stream is whole too`() {
        order = listOf(0, 1, 0)
        val parts = listOf(EditPart(ref(0), 2_000, 4_000), EditPart(ref(1), 6_000, 8_000), EditPart(ref(0), 6_000, 8_000))
        val made = render(listOf(a, b), seven = true, out = FfmpegPlan.Out.PIPE) { s -> FfmpegPlan.grid(parts, listOf(s[0], s[1], s[0]), List(3) { Look() }, 0, opts) }
        val lower = TestFfmpeg.brightness(made, .6, .9)
        assertEquals(60, lower.size)
        // Bottom left: the third video at 7 s; bottom right: nothing.
        assertEquals(bright(7.0) / 2, lower[30], 6.0)
        assertTrue(TestFfmpeg.loudness(made)[10] > .08)
    }
}
