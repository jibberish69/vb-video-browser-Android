package app.videobrowser.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import app.videobrowser.player.desk.Mp4Index
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 🎞 A private save from the PC arrives as a fragmented MP4: it's given one index, in place, so the player can seek in it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(UnstableApi::class)
class Mp4IndexTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(): File = File(tmp.root, "in-${System.nanoTime()}.mp4").also { f ->
        javaClass.getResourceAsStream("/fixtures/fragmented-five-seconds.mp4")!!.use { i -> f.outputStream().use { i.copyTo(it) } }
    }

    private class Found(val seekable: Boolean, val durationUs: Long, val at2s: Long)

    /** What the player itself (Media3) finds in the file. */
    private fun played(f: File, x: Extractor): Found {
        var map: SeekMap? = null
        x.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = DiscardingTrackOutput()
            override fun endTracks() {}
            override fun seekMap(m: SeekMap) { map = m }
        })
        RandomAccessFile(f, "r").use { r ->
            val reader = DataReader { b, off, len -> r.read(b, off, len).let { if (it < 0) C.RESULT_END_OF_INPUT else it } }
            val hold = PositionHolder()
            var input = DefaultExtractorInput(reader, 0, r.length())
            while (map == null) when (x.read(input, hold)) {
                Extractor.RESULT_SEEK -> { r.seek(hold.position); input = DefaultExtractorInput(reader, hold.position, r.length()) }
                Extractor.RESULT_END_OF_INPUT -> break
            }
        }
        return map!!.let { Found(it.isSeekable, it.durationUs, it.getSeekPoints(2_500_000).first.position) }
    }

    @Test fun afterwardsThePlayerSeeksInItAndKnowsItsLength() {
        val f = fixture()
        val before = played(f, FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
        assertFalse("as it came, it can't be sought in", before.seekable)
        assertEquals(C.TIME_UNSET, before.durationUs)
        val info = Mp4Index.finish(f)!!
        assertTrue("${info.durationMs}", info.durationMs in 4_950..5_100)
        assertEquals(160 to 90, info.width to info.height)
        val after = played(f, Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
        assertTrue(after.seekable)
        assertTrue("${after.durationUs}", after.durationUs in 4_950_000..5_100_000)
        assertTrue("a moment in the middle is found in the middle", after.at2s in f.length() / 5..f.length() * 4 / 5)
    }

    @Test fun noPictureOrSoundIsTouchedAndASecondLookChangesNothing() {
        val f = fixture()
        val was = f.readBytes()
        val moov = String(was, Charsets.ISO_8859_1).indexOf("moov") - 4
        Mp4Index.finish(f)
        val now = f.readBytes()
        assertArrayEquals(was.copyOfRange(0, moov), now.copyOfRange(0, moov))
        assertArrayEquals(was.copyOfRange(moov + 16, was.size), now.copyOfRange(moov + 16, was.size))
        assertTrue(now.size > was.size)
        assertNotNull(Mp4Index.finish(f))
        assertArrayEquals(now, f.readBytes())
    }

    @Test fun aFileCutShortIsRefusedAndLeftAlone() {
        val whole = fixture()
        for (cut in listOf(1L, 1000L, whole.length() / 2, whole.length() - 10)) {
            val f = fixture()
            RandomAccessFile(f, "rw").use { it.setLength(whole.length() - cut) }
            val was = f.readBytes()
            assertNull("$cut", Mp4Index.finish(f))
            assertArrayEquals(was, f.readBytes())
        }
        val none = File(tmp.root, "none.mp4").apply { writeText("this is not a video at all, whatever its name says") }
        assertNull(Mp4Index.finish(none))
        // An ordinary one too: its index names pictures past its end.
        val f = fixture(); Mp4Index.finish(f)
        val b = f.readBytes()
        val at = String(b, Charsets.ISO_8859_1).lastIndexOf("co64") + 12
        b[at + 4] = 0x7f
        f.writeBytes(b)
        assertNull(Mp4Index.finish(f))
    }

    private fun run(vararg a: String): String {
        val p = ProcessBuilder(*a).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(60, TimeUnit.SECONDS)); assertEquals(out, 0, p.exitValue())
        return out
    }

    private fun shape(f: File, how: List<String>, flags: String, late: List<String>) {
        run("/usr/bin/ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=96x64:rate=30",
            *late.toTypedArray(), "-f", "lavfi", "-i", "sine=sample_rate=48000", "-t", "6", *how.toTypedArray(), "-pix_fmt", "yuv420p", "-c:a", "aac",
            "-f", "mp4", "-movflags", flags, f.path)
    }

    /** Samples of sound the player is told to skip at the start, in the file [samples] read last. */
    private var lead = 0

    /** Every sample Media3 gives the player, by kind of track: when, and how big. */
    private fun samples(f: File, x: Extractor): Map<Int, List<Pair<Long, Int>>> {
        val out = HashMap<Int, ArrayList<Pair<Long, Int>>>()
        lead = 0
        x.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : androidx.media3.extractor.ForwardingTrackOutput(DiscardingTrackOutput()) {
                override fun format(format: androidx.media3.common.Format) { if (type == C.TRACK_TYPE_AUDIO) lead = maxOf(format.encoderDelay, 0) }
                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { out.getOrPut(type) { ArrayList() } += timeUs to size }
            }
            override fun endTracks() {}
            override fun seekMap(m: SeekMap) {}
        })
        RandomAccessFile(f, "r").use { r ->
            val reader = DataReader { b, off, len -> r.read(b, off, len).let { if (it < 0) C.RESULT_END_OF_INPUT else it } }
            val hold = PositionHolder()
            var input = DefaultExtractorInput(reader, 0, r.length())
            while (true) when (x.read(input, hold)) {
                Extractor.RESULT_SEEK -> { r.seek(hold.position); input = DefaultExtractorInput(reader, hold.position, r.length()) }
                Extractor.RESULT_END_OF_INPUT -> break
            }
        }
        return out
    }

    /** An edit "to the end" says so in a file in pieces only: with one index it gets its length, or a player shows next to nothing. */
    @Test fun thePlayerGetsEverySampleOfAFileWithAnEditList() {
        assumeTrue(File("/usr/bin/ffmpeg").exists())
        for (late in listOf("0", "1.5")) {
            val f = File(tmp.root, "e$late.mp4")
            shape(f, listOf("-c:v", "libx264", "-g", "60"), "+frag_keyframe+empty_moov+default_base_moof+delay_moov", listOf("-itsoffset", late))
            val was = samples(f, FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
            assertNotNull(Mp4Index.finish(f))
            val now = samples(f, Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
            assertEquals(180, now.getValue(C.TRACK_TYPE_VIDEO).size)
            for (kind in listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)) {
                val a = was.getValue(kind); val b = now.getValue(kind)
                assertEquals("$late $kind", a.map { it.second }, b.map { it.second })
                val wait = b[1].first - a[1].first
                // The sound's 1024 samples of lead-in: skipped by the player, so all of it is that much later. And a
                // wait before it, which the reader of files in pieces passes over.
                val want = if (kind == C.TRACK_TYPE_VIDEO) 0L else if (late == "1.5") 1_478_000L else lead * 1_000_000L / 48_000
                assertEquals("$late $kind", want, wait)
                if (late == "0" && kind == C.TRACK_TYPE_AUDIO) assertEquals(1024, lead)
                for (k in a.indices.drop(1)) assertTrue("$late $kind $k", abs(b[k].first - a[k].first - wait) < 2_000)
            }
        }
    }

    /** Lists that can't be carried over exactly: refused, never guessed at. */
    @Test fun anEditListOfAnotherKindIsRefusedAndTheFileLeftAlone() {
        val one = 0x10000
        // Ten pictures of 100 ms.
        fun file(vararg edits: Int, wide: Boolean = false) = made(1, 1, 10, 1, media = 10, step = 100, edits = edits, wide = wide)
        fun list(f: File): List<Int> = f.readBytes().let { b -> val a = String(b, Charsets.ISO_8859_1).lastIndexOf("elst"); val n = java.nio.ByteBuffer.wrap(b).getInt(a - 4); (a + 4 until a - 4 + n step 4).map { java.nio.ByteBuffer.wrap(b).getInt(it) } }
        for ((what, e) in mapOf(
            "half speed" to intArrayOf(0, 0, one / 2), "standing still" to intArrayOf(0, 0, 0), "two stretches" to intArrayOf(300, 0, one, 0, 500, one),
            "ends early" to intArrayOf(500, 0, one), "starts past the end" to intArrayOf(0, 1000, one), "nothing but a wait" to intArrayOf(500, -1, one), "a wait at the end" to intArrayOf(0, 0, one, 500, -1, one),
        )) {
            val f = file(*e); val b = f.readBytes()
            assertNull(what, Mp4Index.finish(f))
            assertArrayEquals(what, b, f.readBytes())
        }
        fun after(f: File): List<Int> { assertNotNull(Mp4Index.finish(f)); return list(f) }
        assertEquals(listOf(0, 1, 1000, 0, one), after(file(0, 0, one)))
        assertEquals("less what it skips", listOf(0, 1, 800, 200, one), after(file(0, 200, one)))
        assertEquals("said already", listOf(0, 1, 800, 200, one), after(file(800, 200, one)))
        assertEquals("after a wait", listOf(0, 2, 700, -1, one, 1000, 0, one), after(file(700, -1, one, 0, 0, one)))
        // Too long for 32 bits: the same in 64.
        val long = made(1, 1, 10, 1, media = 10, step = 1_000_000_000, edits = intArrayOf(700, -1, one, 0, 5, one), wide = true)
        val all = 10_000_000_000L - 5
        assertEquals(listOf(1 shl 24, 2, 0, 700, -1, -1, one, (all shr 32).toInt(), all.toInt(), 0, 5, one), after(long))
        assertEquals(10_000_000_000L + 695, Mp4Index.finish(long)!!.durationMs)
    }

    /** ffmpeg reads the same pictures and sounds at the same moments before and after, in several shapes of file. */
    @Test fun ffmpegFindsTheSameFramesAtTheSameTimes() {
        assumeTrue(File("/usr/bin/ffmpeg").exists() && File("/usr/bin/ffprobe").exists())
        val shapes = listOf(
            listOf("-c:v", "libx264", "-g", "60"),
            listOf("-c:v", "libx264", "-g", "20", "-bf", "0"),
            listOf("-c:v", "libx264", "-g", "250", "-bf", "3", "-r", "30000/1001"),
            listOf("-c:v", "libx264", "-g", "1"),
        )
        // As VB Desk's ffmpeg writes them, and with an edit list in the index (delay_moov), the sound on time and late.
        val pieces = "+frag_keyframe+empty_moov+default_base_moof"
        val files = shapes.map { Triple(it, pieces, emptyList<String>()) } +
            listOf("0", "1.5", "0.35").flatMap { late -> shapes.map { Triple(it, "$pieces+delay_moov", listOf("-itsoffset", late)) } }
        files.forEachIndexed { i, (how, flags, late) ->
            val f = File(tmp.root, "s$i.mp4")
            shape(f, how, flags, late)
            fun frames(kind: String) = run("/usr/bin/ffprobe", "-v", "error", "-select_streams", kind, "-show_entries", "packet=pts_time,size,flags,data_hash",
                "-show_data_hash", "md5", "-of", "csv=p=0", f.path).trim().lines().map { it.trim(',').split(',') }
            val was = listOf("v", "a").associateWith(::frames)
            assertNotNull(Mp4Index.finish(f))
            for (kind in was.keys) {
                val a = was.getValue(kind); val b = frames(kind)
                assertEquals(a.size, b.size)
                for (k in a.indices) {
                    assertTrue("$i $kind $k: ${a[k]} ${b[k]}", abs(a[k][0].toDouble() - b[k][0].toDouble()) < 0.002)
                    // Sound from before the edit's start (the encoder's lead-in) is now marked as not to be heard.
                    val lead = b[k][0].toDouble() < 0
                    assertEquals("$i $kind $k", a[k].drop(1).map { if (lead) it.replace("K__", "KD_") else it }, b[k].drop(1).map { if (lead) it.replace("K__", "KD_") else it })
                }
            }
            assertEquals("", run("/usr/bin/ffmpeg", "-hide_banner", "-v", "error", "-i", f.path, "-f", "null", "-"))
        }
    }

    /** Boxes of a file, to change one of. */
    private fun at(b: ByteArray, type: String, nth: Int = 0): Int { var i = -1; repeat(nth + 1) { i = String(b, Charsets.ISO_8859_1).indexOf(type, i + 1) }; assertTrue(i > 0); return i }

    /** Everything a fragment can say wrongly: never "stays as it came". */
    @Test fun aBrokenFragmentIsRefusedAndTheFileLeftAlone() {
        val good = fixture().readBytes()
        fun put(b: ByteArray, at: Int, v: Int) { java.nio.ByteBuffer.wrap(b).putInt(at, v) }
        val bad = mapOf<String, (ByteArray) -> Unit>(
            "an unknown track" to { b -> put(b, at(b, "tfhd", 1) + 8, 77) },
            "more samples than its table" to { b -> put(b, at(b, "trun", 1) + 8, 5_000_000) },
            "pictures past the end" to { b -> put(b, at(b, "trun", 1) + 12, 0x70000000) },
            "pictures before the start" to { b -> put(b, at(b, "trun", 0) + 12, -0x70000000) },
            "a box longer than its place" to { b -> put(b, at(b, "traf", 1) - 4, 0x00FFFFFF) },
            "no defaults" to { b -> put(b, at(b, "trex") + 8, 99) },
            "time running back" to { b -> val a = at(b, "tfdt", 2); put(b, a + 8, 0); put(b, a + 12, 1) },
            "no fragment header" to { b -> b[at(b, "tfhd", 1)] = 'x'.code.toByte() },
        )
        for ((what, change) in bad) {
            val b = good.copyOf().also(change)
            val f = fixture().apply { writeBytes(b) }
            assertNull(what, Mp4Index.finish(f))
            assertArrayEquals(what, b, f.readBytes())
        }
    }

    private class Bytes { val o = java.io.ByteArrayOutputStream(); val d = java.io.DataOutputStream(o) }
    private fun box(type: String, vararg inside: ByteArray): ByteArray = Bytes().run { d.writeInt(8 + inside.sumOf { it.size }); d.writeBytes(type); inside.forEach(d::write); o.toByteArray() }
    private fun ints(vararg v: Int): ByteArray = Bytes().run { v.forEach(d::writeInt); o.toByteArray() }

    /** A fragmented file by hand: [tracks] tracks, each run said to hold [count] samples of [size] bytes, [runs] of them. */
    private fun made(tracks: Int, runs: Int, count: Int, size: Int, media: Int = 8, step: Int = 1, edits: IntArray? = null, wide: Boolean = false): File {
        val list = edits?.let { box("edts", box("elst", ints(0, it.size / 3, *it))) } ?: ByteArray(0)
        val v1 = 1 shl 24
        fun trak(id: Int) = box("trak", box("tkhd", if (wide) ints(v1, 0, 0, 0, 0, id) else ints(0, 0, 0, id), ByteArray(if (wide) 28 else 24), ints(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000), ints(160 shl 16, 90 shl 16)), list,
            box("mdia", box("mdhd", if (wide) ints(v1, 0, 0, 0, 0, 1000, 0, 0, 0) else ints(0, 0, 0, 1000, 0, 0)), box("hdlr", ints(0, 0), "vide".toByteArray(), ByteArray(13)),
                box("minf", box("stbl", box("stsd", ints(0, 0)), box("stts", ints(0, 0)), box("stsc", ints(0, 0)), box("stsz", ints(0, 0, 0)), box("stco", ints(0, 0))))))
        val moov = box("moov", box("mvhd", if (wide) ints(v1, 0, 0, 0, 0, 1000, 0, 0) else ints(0, 0, 0, 1000, 0), ByteArray(80)), *Array(tracks) { trak(it + 1) },
            box("mvex", *Array(tracks) { box("trex", ints(0, it + 1, 1, step, size, 0)) }))
        val moof = box("moof", box("mfhd", ints(0, 1)), *Array(tracks) { t -> box("traf", box("tfhd", ints(0x020000, t + 1)), *Array(runs) { box("trun", ints(1, count, 0)) }) })
        return File(tmp.root, "made-${System.nanoTime()}.mp4").apply { writeBytes(box("ftyp", "isom".toByteArray(), ints(0)) + moov + moof + box("mdat", ByteArray(media))) }
    }

    /** Bytes of memory this thread asked for during [f] (the desktop JVM counts them; Android's own classes don't name it). */
    private fun allocated(f: () -> Unit): Long {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val count = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val id = Thread.currentThread().id
        val was = count.invoke(bean, id) as Long; f(); return count.invoke(bean, id) as Long - was
    }

    @Test fun aSmallFileThatClaimsALotCostsLittle() {
        Mp4Index.finish(fixture())
        val claims = listOf(
            made(1, 1, 50_000_000, 0), made(1, 1, 50_000_000, 1), made(20, 1, 3_000_000, 1), made(2, 200, 40_000, 0),
            // Every run over the same bytes.
            made(1, 2000, 4096, 1, media = 4096), made(500, 1, 1, 1), made(1, 100_000, 0, 1),
        )
        for ((i, f) in claims.withIndex()) {
            val b = f.readBytes()
            assertTrue("$i: ${allocated { assertNull("$i", Mp4Index.finish(f)) } / 1024} KiB", allocated { assertNull("$i", Mp4Index.finish(f)) } < 8L shl 20)
            assertArrayEquals(b, f.readBytes())
        }
        // Said rightly, the same shape is a video.
        assertNotNull(Mp4Index.finish(made(1, 1, 8, 1)))
    }

    /** Six hours at 120 pictures a second with sound at 48 kHz, as VB Desk writes them: two seconds to a fragment. */
    @Test fun aLongRenderAtAHighRateStillFits() {
        val hours = 6; val fps = 120; val secs = 2
        val f = File(tmp.root, "long.mp4")
        val one = made(1, 1, 1, 1).readBytes()
        val ftyp = one.copyOf(16)
        fun trak(id: Int, kind: String, scale: Int) = box("trak", box("tkhd", ints(0, 0, 0, id), ByteArray(24), ints(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000), ints(160 shl 16, 90 shl 16)),
            box("mdia", box("mdhd", ints(0, 0, 0, scale, 0, 0)), box("hdlr", ints(0, 0), kind.toByteArray(), ByteArray(13)),
                box("minf", box("stbl", box("stsd", ints(0, 0)), box("stts", ints(0, 0)), box("stsc", ints(0, 0)), box("stsz", ints(0, 0, 0)), box("stco", ints(0, 0))))))
        val video = fps * secs; val sound = 94
        val n = hours * 3600 / secs
        java.io.BufferedOutputStream(f.outputStream(), 1 shl 20).use { o ->
            o.write(ftyp)
            o.write(box("moov", box("mvhd", ints(0, 0, 0, 1000, 0), ByteArray(80)), trak(1, "vide", 15360), trak(2, "soun", 48000),
                box("mvex", box("trex", ints(0, 1, 1, 0, 0, 0)), box("trex", ints(0, 2, 1, 0, 0, 0)))))
            // Sizes and picture offsets for every sample, as with B-frames.
            val v = ints(*IntArray(video * 2) { if (it % 2 == 0) 1 else (it / 2 % 4) * 128 }); val s = ints(*IntArray(sound) { 1 })
            for (i in 0 until n) {
                fun moof(at: Int) = box("moof", box("mfhd", ints(0, i + 1)),
                    box("traf", box("tfhd", ints(0x020028, 1, 128, 0x1010000)), box("tfdt", ints(0, i * video * 128)), box("trun", ints(0xA05, video, at, 0x2000000), v)),
                    box("traf", box("tfhd", ints(0x020028, 2, 1024, 0x2000000)), box("tfdt", ints(0, i * sound * 1024)), box("trun", ints(0x201, sound, at + video), s)))
                o.write(moof(moof(0).size + 8)); o.write(box("mdat", ByteArray(video + sound)))
            }
        }
        val spent = allocated { val i = Mp4Index.finish(f)!!; assertTrue("${i.durationMs}", i.durationMs in hours * 3600_000L..hours * 3600_000L * 1003 / 1000) }
        assertTrue("${spent shr 20} MiB in all", spent < 128L shl 20)
        val p = played(f, Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED))
        assertTrue(p.seekable)
    }
}
