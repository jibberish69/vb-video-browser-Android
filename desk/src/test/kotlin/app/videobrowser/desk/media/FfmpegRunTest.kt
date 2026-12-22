package app.videobrowser.desk.media

import app.videobrowser.desk.LoopbackProxy
import app.videobrowser.desk.render.FfmpegPlan
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/** 🎬 How every ffmpeg is started (ROADMAP-5 §1.8), and what it is asked for (§9.4). */
class FfmpegRunTest {
    @get:Rule val tmp = TemporaryFolder()
    private val proxy = LoopbackProxy(FakePhone(emptyMap()), opaque = true).also { it.start() }
    @After fun tearDown() = proxy.close()

    private fun fake(p: Process) = Ffmpeg(Path.of("/f/ffmpeg"), Path.of("/f/ffprobe"), launcher = { _, _, _ -> p })
    private fun real(l: Ffmpeg.Launcher = Ffmpeg.Launcher.Real) = Ffmpeg(TestFfmpeg.exe!!, TestFfmpeg.probe!!, launcher = l)

    @Test fun `only links on this PC may be read, and only plain words passed`() {
        val f = fake(FakeProcess())
        val link = proxy.document("x".toByteArray())
        for (bad in listOf(
            listOf("-i", "C:\\Users\\me\\a.mp4"), listOf("-i", "/home/me/a.mp4"), listOf("-i", "http://192.168.1.5/a"), listOf("-i", "https://example.com/a.m3u8"),
            listOf("-i"), listOf("-i", "http://127.0.0.1:80@evil.example/x"), listOf("-f", "lavfi", "-i", "movie=/etc/passwd"),
            listOf("-/filter_complex", "/tmp/graph.txt"), listOf("-filter_complex_script", "graph.txt"), listOf("a b"), listOf("caf\u00e9"), listOf("a\nb"), listOf(""),
        )) try { f.start(bad, private = false); fail("$bad") } catch (_: IllegalArgumentException) {}
        f.start(listOf("-f", "mov", "-i", link, "-f", "null", "-"), private = false).close()
    }

    @Test fun `private work needs VB Desk's own copy, unchanged at each launch`() {
        val exe = tmp.newFile("ffmpeg").toPath().also { Files.write(it, byteArrayOf(1, 2, 3)) }
        val probe = tmp.newFile("ffprobe").toPath().also { Files.write(it, byteArrayOf(4)) }
        val started = AtomicInteger()
        val l = Ffmpeg.Launcher { _, _, _ -> started.incrementAndGet(); FakeProcess() }
        try { Ffmpeg(exe, probe, null, l).start(listOf("-version"), private = true); fail() } catch (_: Ffmpeg.NotTrusted) {}
        val own = Ffmpeg(exe, probe, Ffmpeg.Hashes(Ffmpeg.sha256(exe), Ffmpeg.sha256(probe)), l)
        own.start(listOf("-version"), private = true)
        own.start(listOf("-version"), private = true, probe = true)
        assertEquals(2, started.get())
        Files.write(exe, byteArrayOf(1, 2, 4))
        try { own.start(listOf("-version"), private = true); fail() } catch (_: Ffmpeg.NotTrusted) {}
        assertEquals(2, started.get())
        try { own.start(listOf("-version"), private = true, probe = true, stdout = tmp.root.toPath().resolve("x")); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun `the environment has no proxy and no report file, whatever this PC sets`() {
        val r = Recorder { _, env, _ -> env(HashMap()); FakeProcess() }
        r.dirty += mapOf("http_proxy" to "http://p", "HTTP_PROXY" to "http://p", "Https_Proxy" to "p", "ALL_PROXY" to "p", "NO_PROXY" to "x", "FFREPORT" to "file=log", "PATH" to "/bin")
        Ffmpeg(Path.of("/f/ffmpeg"), Path.of("/f/ffprobe"), launcher = r).start(listOf("-version"), private = false)
        assertEquals(mapOf("PATH" to "/bin", "no_proxy" to "*"), r.envs.single())
    }

    @Test fun `a proxy set on this PC never sees what ffmpeg reads`() {
        TestFfmpeg.need()
        val hits = AtomicInteger()
        ServerSocket(0).use { s ->
            Thread { while (!s.isClosed) runCatching { s.accept().close(); hits.incrementAndGet() } }.apply { isDaemon = true }.start()
            val r = Recorder().apply { for (k in listOf("http_proxy", "HTTP_PROXY", "all_proxy")) dirty[k] = "http://127.0.0.1:${s.localPort}" }
            val link = proxy.file(TestFfmpeg.clock(tmp.root.toPath().resolve("a.mp4"), 1))
            assertNotNull(real(r).source(link, "mov", private = false))
            assertEquals(0, hits.get())
            // The same without the cleaning goes to the proxy: the test would see it.
            val p = ProcessBuilder(TestFfmpeg.probe.toString(), "-v", "quiet", link).apply { environment().keys.removeIf { it.lowercase().endsWith("_proxy") }; environment()["http_proxy"] = "http://127.0.0.1:${s.localPort}" }.start()
            p.waitFor()
            assertTrue(hits.get() > 0)
        }
    }

    @Test fun `a playlist or a list of files called a video is refused, by VB Desk and by ffmpeg`() {
        val hit = AtomicInteger()
        ServerSocket(0).use { s ->
            Thread { while (!s.isClosed) runCatching { s.accept().close(); hit.incrementAndGet() } }.apply { isDaemon = true }.start()
            val secret = tmp.newFile("secret.txt").toPath()
            val lists = listOf(
                "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\nhttp://127.0.0.1:${s.localPort}/x.ts\n#EXT-X-ENDLIST\n",
                "ffconcat version 1.0\nfile '$secret'\n",
            )
            for (l in lists) {
                assertNull(Ffmpeg.format(l.toByteArray()))
                if (TestFfmpeg.exe == null) continue
                val link = proxy.document(l.toByteArray())
                for (f in listOf("mov", "matroska", "mp3", "ogg", "flac", "wav")) assertNull("$f", real().source(link, f, private = false)?.takeIf { it.video != null })
                // Even asked for by name, neither is on the list of formats allowed.
                for (f in listOf("hls", "concat")) assertTrue(real().read(listOf("-v", "error") + Ffmpeg.INPUT_LIMITS + listOf("-f", f, "-i", link, "-f", "null", "-"), private = false).first != 0)
            }
            assertEquals(0, hit.get())
        }
    }

    @Test fun `what a file is comes from its first bytes`() {
        fun f(vararg b: Int) = Ffmpeg.format(ByteArray(16) { b.getOrElse(it) { 0 }.toByte() })
        assertEquals("mov", Ffmpeg.format("\u0000\u0000\u0000\u0020ftypisom".toByteArray()))
        assertEquals("mov", Ffmpeg.format("\u0000\u0000\u0000\u0008wide".toByteArray()))
        assertEquals("matroska", f(0x1a, 0x45, 0xdf, 0xa3))
        assertEquals("mp3", Ffmpeg.format("ID3\u0004".toByteArray()))
        assertEquals("mp3", f(0xff, 0xfb))
        assertEquals("wav", Ffmpeg.format("RIFF1234WAVEfmt ".toByteArray()))
        assertEquals("flac", Ffmpeg.format("fLaC".toByteArray()))
        assertEquals("ogg", Ffmpeg.format("OggS".toByteArray()))
        assertNull(f(0xff, 0xf1)) // AAC without a container
        assertNull(Ffmpeg.format(ByteArray(0)))
    }

    @Test fun `ffmpeg that hangs is stopped, and its progress is read`() {
        val hung = FakeProcess(java.io.PipedInputStream(java.io.PipedOutputStream()), java.io.ByteArrayInputStream("out_time_us=1500000\nsecret name\nout_time_us=N/A\n".toByteArray()), 0, 60_000)
        val t0 = System.nanoTime()
        try { fake(hung).start(listOf("-version"), private = false).waitFor(100); fail() } catch (_: Ffmpeg.TimedOut) {}
        assertTrue(hung.killed)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000)
        val run = fake(FakeProcess(err = "out_time_us=1500000\nsecret name\nout_time_us=N/A\nprogress=end\n")).start(listOf("-version"), private = false)
        assertEquals(0, run.waitFor())
        assertEquals(1_500_000L, run.progressUs)
    }

    /* ---------- 🔎 FfmpegProbeTest ---------- */

    private val list = "Encoders:\n V..... = Video\n ------\n V....D h264_nvenc           NVIDIA NVENC H.264 encoder\n V..... h264_qsv             x\n V....D libx264              x\n V....D libx265              x\n A....D aac                  AAC\n"

    private fun pc(version: String, working: Set<String>) = Recorder { a, _, _ ->
        when {
            "-version" in a -> FakeProcess("ffmpeg version $version Copyright (c) 2000-2025\n")
            "-encoders" in a -> FakeProcess(list)
            "-hwaccels" in a -> FakeProcess("Hardware acceleration methods:\ncuda\nd3d11va\n")
            else -> FakeProcess(code = if (a[a.indexOf("-c:v") + 1] in working) 0 else 1)
        }
    }

    @Test fun `a listed coder that doesn't work is left out, down to the processor`() {
        val a = pc("7.1.1-essentials_build-www.gyan.dev", setOf("h264_nvenc", "libx264", "libx265"))
        val can = Ffmpeg(Path.of("/f/ffmpeg"), Path.of("/f/ffprobe"), launcher = a).probe()!!
        assertEquals(listOf(FfmpegPlan.Encoder.NVENC, FfmpegPlan.Encoder.CPU), can.h264)
        assertEquals(FfmpegPlan.Encoder.NVENC, can.best)
        assertEquals(listOf(FfmpegPlan.Encoder.CPU), can.hevc)
        assertEquals(7, can.version)
        assertTrue(can.d3d11va)
        // AMF isn't even listed, so it isn't tried.
        assertFalse(a.argv.any { "h264_amf" in it })
        assertEquals(FfmpegPlan.Encoder.CPU, Ffmpeg(Path.of("/f/ffmpeg"), Path.of("/f/ffprobe"), launcher = pc("n6.0", setOf("libx264"))).probe()!!.best)
        assertNull(Ffmpeg(Path.of("/f/ffmpeg"), Path.of("/f/ffprobe"), launcher = pc("5.1.4", setOf("libx264"))).probe())
        assertNull(Ffmpeg(Path.of("/f/ffmpeg"), Path.of("/f/ffprobe"), launcher = pc("7.0.1", emptySet())).probe())
    }

    @Test fun `versions as builds write them`() {
        for ((t, v) in listOf("ffmpeg version 6.1.1-3ubuntu5 C" to 6, "ffmpeg version n7.1-184-g C" to 7, "ffmpeg version 8.0-full_build" to 8, "ffmpeg version N-118000-gabc" to null, "nonsense" to null))
            assertEquals(t, v, Ffmpeg.version(t))
    }

    @Test fun `the owner's own comes first, private work takes only VB Desk's, and nothing is tried twice`() {
        val mine = tmp.newFolder("mine").toPath(); val onPath = tmp.newFolder("path").toPath(); val dir = tmp.newFolder("vb").toPath()
        val own = dir.resolve("tools").resolve("ffmpeg-7.1").also(Files::createDirectories)
        for ((i, d) in listOf(mine, onPath, own).withIndex()) for (n in listOf("ffmpeg", "ffprobe")) Files.write(d.resolve(n), byteArrayOf(i.toByte(), n.length.toByte()))
        val pin = FfmpegDownload.Pin("7.1", "https://github.com/x.zip", 1, "0", Ffmpeg.sha256(own.resolve("ffmpeg")), Ffmpeg.sha256(own.resolve("ffprobe")))
        val r = pc("7.1", setOf("libx264"))
        fun tools(p: FfmpegDownload.Pin? = pin, path: String = "$onPath") = FfmpegTools(dir, p, path, r, "")
        assertEquals(onPath.resolve("ffmpeg"), tools().find(false)!!.ffmpeg.exe)
        assertEquals(own.resolve("ffmpeg"), tools().find(true)!!.ffmpeg.exe)
        assertNull(tools(null).find(true))
        assertFalse(tools(null).canDownload)
        assertNull("a relative place on PATH is not looked in", tools(null, "relative:.").find(false))
        tools().choose(mine.toString())
        assertEquals(mine.resolve("ffmpeg"), tools().find(false)!!.ffmpeg.exe)
        val n = r.argv.size
        assertEquals(mine.resolve("ffmpeg"), tools().find(false)!!.ffmpeg.exe)
        assertEquals("known from media.json", n, r.argv.size)
        Files.write(mine.resolve("ffmpeg"), byteArrayOf(9))
        tools().find(false)
        assertTrue("another program: tried again", r.argv.size > n)
    }

    @Test fun `VB Desk's own copy that isn't what it fetched is never run, for any work`() {
        val dir = tmp.newFolder("vb").toPath()
        val own = dir.resolve("tools").resolve("ffmpeg-7.1").also(Files::createDirectories)
        for (n in listOf("ffmpeg", "ffprobe")) Files.write(own.resolve(n), byteArrayOf(n.length.toByte()))
        val pin = FfmpegDownload.Pin("7.1", "https://github.com/x.zip", 1, "0", Ffmpeg.sha256(own.resolve("ffmpeg")), Ffmpeg.sha256(own.resolve("ffprobe")))
        val r = pc("7.1", setOf("libx264"))
        fun tools(path: String = "") = FfmpegTools(dir, pin, path, r, "")
        for (bad in listOf("ffmpeg", "ffprobe")) {
            val good = Files.readAllBytes(own.resolve(bad))
            Files.write(own.resolve(bad), byteArrayOf(66))
            for (private in listOf(true, false)) assertNull("$bad $private", tools().find(private))
            assertNull("found on PATH either", tools("$own").find(false))
            assertTrue("$bad was started", r.argv.isEmpty())
            Files.write(own.resolve(bad), good)
        }
        // A library put next to it would be loaded into it.
        val extra = Files.write(own.resolve("version.dll"), byteArrayOf(1))
        for (private in listOf(true, false)) assertNull(tools().find(private))
        assertTrue(r.argv.isEmpty())
        Files.delete(extra)
        val f = tools().find(true)!!.ffmpeg
        // And at every start after that.
        val n = r.argv.size
        for (change in listOf<() -> Unit>({ Files.write(own.resolve("version.dll"), byteArrayOf(1)) }, { Files.delete(own.resolve("version.dll")); Files.write(own.resolve("ffmpeg"), byteArrayOf(66)) })) {
            change()
            for (private in listOf(true, false)) try { f.start(listOf("-version"), private); fail() } catch (_: Ffmpeg.NotTrusted) {}
        }
        assertEquals(n, r.argv.size)
    }

    @Test fun `every start asks Windows for no crash report, keeping what else is set`() {
        TestFfmpeg.need()
        var mode = 0x0004
        val before = Crashes.set
        Crashes.set = { m -> mode.also { mode = m } }
        try { assertEquals(0, real().start(listOf("-version"), private = false).waitFor()) } finally { Crashes.set = before }
        assertEquals(0x8007, mode)
        if (System.getProperty("os.name").startsWith("Linux")) assertNull(before)
    }

    @Test fun `without a pinned build there is nothing to offer`() {
        assertNull("set PIN only with values taken from a real download (ROADMAP-5 §9.4), then change this test", FfmpegDownload.PIN)
    }
}
