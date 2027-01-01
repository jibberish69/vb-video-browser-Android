package app.videobrowser.desk.render

import app.videobrowser.desk.J
import app.videobrowser.desk.DeskLibrary
import app.videobrowser.player.data.ClipCaption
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 🎞 The graphs, the captions and the command lines, as text. [FfmpegGraphRunTest] runs them. */
class FfmpegPlanTest {
    private fun ref(n: String) = VideoRef("vbdesk:$n", "$n.mp4", 100, 60_000)
    private val src = FfmpegPlan.Source("mov", 0, 1, 1920, 1080, 60_000, 30.0)
    private val opts = JobOptions(1080, ExportPlan.STANDARD)
    private fun edit(vararg p: EditPart, fade: Long = 0, blend: Boolean = false, layers: TimelineLayers = TimelineLayers()) =
        Edit("e", "My secret edit", p.toList(), fadeMs = fade, blend = blend, layers = layers)
    private fun plan(e: Edit, s: List<FfmpegPlan.Source> = e.parts.map { src }, looks: List<Look> = e.parts.map { Look() }, music: FfmpegPlan.Music? = null) = FfmpegPlan.edit(e, s, looks, opts, music)
    private fun FfmpegPlan.links() = FfmpegPlan.Links(inputs.map { "http://127.0.0.1:9/t/~i" }, inputs.map { null }, "http://127.0.0.1:9/t/~g")

    @Test fun `one part, as written`() {
        val p = plan(edit(EditPart(ref("a"), 10_000, 12_500)))
        assertEquals(
            "[0:0]trim=start=10.000000:end=12.500000,setpts=(PTS-10.000000/TB)/1.000000,scale=w=max(1\\,iw*sar):h=ih,setsar=1," +
                "scale=w=1920:h=1080:force_original_aspect_ratio=decrease:force_divisible_by=2,format=yuv420p,pad=w=1920:h=1080:x=(ow-iw)/2:y=(oh-ih)/2,setsar=1," +
                "fps=fps=30/1:start_time=0,tpad=stop_mode=clone:stop=75,trim=end_frame=75[v0];\n" +
                "[0:1]atrim=start=10.000000:end=12.500000,asetpts=PTS-10.000000/TB,aresample=48000:async=1:first_pts=0," +
                "aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo,apad=whole_len=120000,atrim=end_sample=120000,asetpts=N/SR/TB[a0];\n" +
                "[v0]null[vj];\n[a0]anull[aj];\n[aj]anull[a];\n[vj]format=yuv420p[v]",
            p.graph(null, seeking = false),
        )
        assertTrue(p.graph(null, seeking = true).startsWith("[0:0]trim=start=2.000000:end=4.500000,setpts=(PTS-2.000000/TB)"))
        assertEquals("8.000000", p.seekText(p.inputs[0]))
        assertEquals(2_500_000L, p.totalUs)
        assertNull(p.captions)
    }

    @Test fun `the command line for a sealed render and for a file, on 6 and on 7`() {
        val p = plan(edit(EditPart(ref("a"), 10_000, 12_500)))
        val head = "-hide_banner -nostdin -nostats -loglevel error -progress pipe:2"
        val limits = "-protocol_whitelist http,tcp -format_whitelist mov,mp4,m4a,matroska,webm,mp3,ogg,flac,wav"
        val clean = "-map [v] -map [a] -map_metadata -1 -map_chapters -1 -dn -sn"
        assertEquals(
            "$head $limits -f mov -i http://127.0.0.1:9/t/~i -filter_complex_script http://127.0.0.1:9/t/~g $clean " +
                "-c:v libx264 -crf 20 -preset medium -g 60 -c:a aac -b:a 192k -f mp4 -movflags +frag_keyframe+empty_moov+default_base_moof pipe:1",
            p.args(p.links(), 6, FfmpegPlan.Encoder.CPU, FfmpegPlan.Out.PIPE).joinToString(" "),
        )
        assertEquals(
            "$head -hwaccel d3d11va $limits -/ss http://127.0.0.1:9/t/~s -f mov -i http://127.0.0.1:9/t/~i -/filter_complex http://127.0.0.1:9/t/~g $clean " +
                "-c:v h264_nvenc -preset p5 -cq 23 -g 60 -c:a aac -b:a 192k -f mp4 -fd 1 fd:",
            p.args(FfmpegPlan.Links(listOf("http://127.0.0.1:9/t/~i"), listOf("http://127.0.0.1:9/t/~s"), "http://127.0.0.1:9/t/~g"), 7, FfmpegPlan.Encoder.NVENC, FfmpegPlan.Out.FILE, hwaccel = "d3d11va").joinToString(" "),
        )
        assertEquals("-c:v h264_qsv -global_quality 23", FfmpegPlan.Encoder.QSV.args(ExportPlan.STANDARD, false).joinToString(" "))
        assertEquals("-c:v h264_amf -quality balanced -rc cqp -qp_i 22 -qp_p 22", FfmpegPlan.Encoder.AMF.args(ExportPlan.STANDARD, false).joinToString(" "))
        assertEquals("-c:v hevc_nvenc -preset p5 -cq 28", FfmpegPlan.Encoder.NVENC.args(ExportPlan.SMALL, true).joinToString(" "))
    }

    @Test fun `every kind of plan drops the sources' extras, maps by hand, and ends in 8 bits`() {
        val a = EditPart(ref("a"), 0, 4_000, 2f, Zoom(2f, .5f, .5f))
        val b = EditPart(ref("b"), 1_000, 4_000, volume = .5f, clipCaptions = listOf(ClipCaption("c", 1_500, 2_000, "hi")))
        val plans = listOf(
            plan(edit(a, b)), plan(edit(a, b, fade = 400)), plan(edit(a, b, fade = 400, blend = true)),
            plan(edit(a, b, layers = TimelineLayers("T")), music = FfmpegPlan.Music(FfmpegPlan.Source("mp3", null, 0), .3f)),
            FfmpegPlan.grid(listOf(a, b, a), listOf(src, src, src), listOf(Look(), Look(), Look()), 1, opts),
        )
        for (p in plans) {
            for (e in FfmpegPlan.Encoder.entries) {
                val s = p.args(p.links(), 7, e, FfmpegPlan.Out.PIPE).joinToString(" ")
                assertTrue(s, " -map [v] -map [a] -map_metadata -1 -map_chapters -1 -dn -sn " in s)
                assertEquals("only the two", 2, Regex(" -map ").findAll(s).count())
            }
            val g = p.graph("http://127.0.0.1:9/t/~c", true)
            assertTrue(g, Regex("format=yuv420p\\[v]").containsMatchIn(g))
        }
        val kept = FfmpegPlan.edit(edit(a), listOf(src), listOf(Look()), opts, keepLocation = true)
        val s = kept.args(kept.links(), 7, FfmpegPlan.Encoder.CPU, FfmpegPlan.Out.FILE).joinToString(" ")
        assertTrue(s, " -map_metadata 0:g -map_chapters -1 -dn -sn " in s)
    }

    @Test fun `speed keeps the pitch, zoom takes its window, a look is turned then mirrored`() {
        assertEquals(listOf("atempo=2", "atempo=2", "atempo=1.500000"), FfmpegPlan.tempo(6f))
        assertEquals(listOf("atempo=0.5", "atempo=0.500000"), FfmpegPlan.tempo(.25f))
        assertEquals(emptyList<String>(), FfmpegPlan.tempo(1f))
        val e = edit(EditPart(ref("a"), 0, 4_000, 2f, Zoom(2f, 1f, 0f), volume = 2f))
        val g = plan(e, looks = listOf(Look("4:3", 90, true))).graph(null, false)
        assertTrue(g, "setpts=(PTS-0.000000/TB)/2.000000," in g)
        assertTrue(g, "scale=w=ih*1.333333:h=ih,setsar=1,transpose=1,hflip,crop=w=iw*0.500000:h=ih*0.500000:x=iw*0.500000:y=ih*0.000000," in g)
        assertTrue(g, "atempo=2.000000,volume=2.000000," in g)
    }

    @Test fun `fades take half on each side of a cut, a blend overlaps, on frame and sample grids`() {
        val a = EditPart(ref("a"), 0, 2_000); val b = EditPart(ref("b"), 0, 3_000)
        val f = plan(edit(a, b, a, fade = 1_000)).graph(null, false)
        assertTrue(f, "trim=end_frame=60,fade=t=out:st=1.500000:d=0.500000[v0]" in f)
        assertTrue(f, "trim=end_frame=90,fade=t=in:st=0:d=0.500000,fade=t=out:st=2.500000:d=0.500000[v1]" in f)
        assertTrue(f, "afade=t=in:st=0:d=0.500000:curve=tri[a2]" in f)
        assertTrue(f, "[v0][v1][v2]concat=n=3:v=1:a=0[vj]" in f)
        val x = plan(edit(a, b, a, fade = 1_000, blend = true))
        val g = x.graph(null, false)
        assertFalse(g, "fade=t=" in g)
        assertTrue(g, "[v0][v1]xfade=transition=fade:duration=1.000000:offset=1.000000[vx1];\n[vx1][v2]xfade=transition=fade:duration=1.000000:offset=3.000000[vj]" in g)
        assertTrue(g, "[ax1][a2]acrossfade=ns=48000:c1=tri:c2=tri[aj]" in g)
        assertEquals(5_000_000L, x.totalUs)
    }

    @Test fun `the size and the rate come from the videos, and nothing grows`() {
        val p = plan(edit(EditPart(ref("a"), 0, 1_000)), listOf(src.copy(width = 720, height = 1280, rate = 23.976)))
        assertEquals(listOf(720, 1280), listOf(p.width, p.height))
        assertEquals("24000/1001", p.fps.toString())
        assertEquals("60/1", FfmpegPlan.rate(listOf(240.0)).toString())
        assertEquals("30000/1001", FfmpegPlan.rate(listOf(24.0, 29.98)).toString())
        assertEquals("a phone's own not quite even 30", "30/1", FfmpegPlan.rate(listOf(30.02)).toString())
        assertEquals("50/1", FfmpegPlan.rate(listOf(25.0, 50.0)).toString())
        assertEquals("30/1", FfmpegPlan.rate(listOf(Double.NaN)).toString())
    }

    @Test fun `what can't be made says why, without a name`() {
        fun no(e: Edit, s: List<FfmpegPlan.Source> = e.parts.map { src }, want: String) = try { plan(e, s); fail(want) } catch (x: FfmpegPlan.Refused) { assertTrue(x.message, want in x.message!!) }
        no(edit(), want = "nothing in this edit")
        no(edit(*Array(25) { EditPart(ref("a"), 0, 1_000) }), want = "more than 24 parts")
        no(edit(EditPart(ref("a"), 61_500, 63_000)), want = "Part 1 starts after its video ends")
        no(edit(EditPart(ref("a"), 0, 1_000)), listOf(src.copy(video = null)), "no picture")
        no(edit(EditPart(ref("a"), 1_000, 1_000)), want = "times don't add up")
        // A little past the stated end plays to the end; further is cut there.
        assertEquals(10_500_000L, plan(edit(EditPart(ref("a"), 50_000, 60_500))).totalUs)
        assertEquals(10_000_000L, plan(edit(EditPart(ref("a"), 50_000, 70_000))).totalUs)
    }

    @Test fun `captions follow the phone's own clock, all that are on at once in one block`() {
        val e = edit(
            EditPart(ref("a"), 0, 4_000, 2f, clipCaptions = listOf(ClipCaption("c", 1_000, 3_000, "from the clip"))), EditPart(ref("b"), 0, 3_000),
            layers = TimelineLayers("The title", listOf(TimedCaption(1_000, 4_000, "fixed"))),
        )
        val ass = plan(e).captions!!
        assertTrue(ass, "PlayResX: 1920\nPlayResY: 1080\n" in ass)
        assertEquals(
            listOf(
                "Dialogue: 0,0:00:00.00,0:00:03.00,T,,0,0,0,,The title",
                "Dialogue: 0,0:00:00.50,0:00:01.00,C,,0,0,0,,from the clip",
                "Dialogue: 0,0:00:01.00,0:00:01.50,C,,0,0,0,,fixed\\Nfrom the clip",
                "Dialogue: 0,0:00:01.50,0:00:04.00,C,,0,0,0,,fixed",
            ),
            ass.lines().filter { it.startsWith("Dialogue") },
        )
    }

    @Test fun `nothing typed in a caption is a command, a line or an event`() {
        val j = '\u2060'
        assertEquals("a\\{\\${j}\\\\b1\\}b".replace("\\${j}\\\\b1", "\\b1"), FfmpegPlan.escape("a{\\b1}b"))
        assertEquals("\\${j}N \\${j}h \\x", FfmpegPlan.escape("\\N \\h \\x"))
        assertEquals("\\${j}\\{\\\\an8\\}".replace("\\\\an8", "\\an8"), FfmpegPlan.escape("\\{\\an8}"))
        val evil = "one\r\nDialogue: 0,0:00:00.00,9:00:00.00,C,,0,0,0,,two\u2028[Events]\u0000\u0085x"
        val ass = plan(edit(EditPart(ref("a"), 0, 4_000), layers = TimelineLayers("", listOf(TimedCaption(0, 2_000, evil))))).captions!!
        assertEquals(1, ass.lines().count { it.startsWith("Dialogue") })
        assertEquals(1, ass.lines().count { it == "[Events]" })
        assertFalse(ass.any { it == '\r' || it == '\u0000' || it == '\u0085' || it == '\u2028' })
        val long = FfmpegPlan.shorten("word ".repeat(80), 1920, 1080, .048, 4)
        assertTrue(long.endsWith("…") && long.length < 300)
        assertEquals("a\nb\nc\nd…", FfmpegPlan.shorten("a\nb\nc\nd\ne", 1920, 1080, .048, 4))
    }

    @Test fun `no caption, title, time or name is on the command line`() {
        val e = edit(EditPart(ref("QQsecretmid"), 12_345, 16_789), layers = TimelineLayers("My title", listOf(TimedCaption(0, 1_000, "my words"))))
        val p = plan(e)
        val s = p.args(p.links(), 7, FfmpegPlan.Encoder.CPU, FfmpegPlan.Out.FILE).joinToString(" ")
        for (w in listOf("secret", "title", "words", "12.345", "12345", "16.789", "10.345")) assertFalse(w, w in s)
    }

    @Test fun `a grid puts each video in its place, for as long as the shortest`() {
        val g = FfmpegPlan.grid(listOf(EditPart(ref("a"), 1_000, 9_000), EditPart(ref("b"), 57_000, 65_000), EditPart(ref("c"), 0, 8_000)), listOf(src, src, src.copy(audio = null)), List(3) { Look() }, 2, opts)
        assertEquals(listOf(1920, 1080), listOf(g.width, g.height))
        assertEquals(3_000_000L, g.totalUs)
        val t = g.graph(null, false)
        assertTrue(t, "[v0][v1][v2]xstack=inputs=3:layout=0_0|960_0|0_540:fill=black,format=yuv420p[v];\nanullsrc=r=48000:cl=stereo," in t)
        val tall = src.copy(width = 1080, height = 1920)
        assertEquals(1080 to 960, FfmpegPlan.grid(List(2) { EditPart(ref("a"), 0, 2_000) }, listOf(tall, tall), List(2) { Look() }, 0, opts).let { it.width to it.height })
        try { FfmpegPlan.grid(listOf(EditPart(ref("a"), 0, 2_000)), listOf(src), listOf(Look()), 0, opts); fail() } catch (_: FfmpegPlan.Refused) {}
    }

    /* ---------- 🎬 the phone's edits ---------- */

    @Test fun `an edit is read as the phone sends it, and one with a strange part is left out`() {
        val m1 = "Qn3bxyE-wyekfeUpTkrqRB"; val m2 = "pT0wq2vX8sY1nC4dE5fG6h"
        fun part(mid: String, more: String = "") = """{"mid":"$mid","start":1000,"end":5000,"speed":0.5,"vol":1.5,"zoom":{"s":2,"x":0.25,"y":0.75}$more}"""
        fun one(id: String, parts: String, layers: String = """{"title":"T","music":"","volume":0.3,"captions":[[0,900,"one"]]}""") =
            """{"id":"$id","name":"N","loop":true,"created":1,"updated":2,"fade":400,"blend":true,"layers":$layers,"parts":[$parts]}"""
        val cc = ""","clipCaptions":{"version":1,"timebase":"source-ms","cues":[{"id":"q","sourceStartMs":1500,"sourceEndMs":2000,"text":"cue"}]}"""
        val text = """{"area":"public","rev":"r","videos":[{"mid":"$m1","name":"a.mp4","size":1},{"mid":"$m2","name":"b.mp4","size":2}],"edits":[""" + listOf(
            one("good", part(m1, cc) + "," + part(m2)), one("gone", part("AAAAAAAAAAAAAAAAAAAAAA")), one("later", part(m1, cc.replace("\"version\":1", "\"version\":2"))),
            one("song", part(m1), """{"title":"","music":"","hasMusic":true,"captions":[]}"""), one("empty", ""),
        ).joinToString(",") + "]}"
        val list = DeskEdit.all(J.parse(text)!!, DeskLibrary.parse(text)!!.byMid)
        assertEquals(listOf("good", "song"), list.map { it.id })
        val e = list[0]
        assertEquals(listOf(m1, m2), e.videos.map { it.mid })
        assertEquals(EditPart(e.videos[0].ref, 1_000, 5_000, .5f, Zoom(2f, .25f, .75f), 1.5f, listOf(ClipCaption("q", 1_500, 2_000, "cue"))), e.edit.parts[0])
        assertEquals(TimelineLayers("T", listOf(TimedCaption(0, 900, "one"))), e.edit.layers)
        assertTrue(e.edit.blend && e.edit.fadeMs == 400L)
        assertNull("this phone doesn't say", e.music)
        assertEquals(true, list[1].music)
    }
}
