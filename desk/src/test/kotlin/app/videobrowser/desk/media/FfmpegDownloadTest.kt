package app.videobrowser.desk.media

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** ⬇ Get ffmpeg (ROADMAP-5 §9.4), against a server of the test's own. */
class FfmpegDownloadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val asked = CopyOnWriteArrayList<Pair<String, Map<String, List<String>>>>()
    private var answer: (HttpExchange) -> Unit = {}
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x -> asked += x.requestURI.toString() to x.requestHeaders.toMap(); answer(x); x.close() }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    @After fun tearDown() = server.stop(0)

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun zip(vararg e: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { o ->
        ZipOutputStream(o).use { z -> for ((n, t) in e) { z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    }.toByteArray()

    private val good = zip("ff-7/README.txt" to "r", "ff-7/bin/ffmpeg.exe" to "FFMPEG", "ff-7/bin/ffplay.exe" to "PLAY", "ff-7/bin/ffprobe.exe" to "PROBE", "../../evil.exe" to "E")
    private fun pin(b: ByteArray = good, url: String = "$base/v7/ff.zip") = FfmpegDownload.Pin("7.1", url, b.size.toLong(), sha(b), sha("FFMPEG".toByteArray()), sha("PROBE".toByteArray()))
    private val dir: Path by lazy { tmp.root.toPath().resolve("vb") }
    private fun files(): List<String> = Files.walk(tmp.root.toPath()).use { s -> s.filter(Files::isRegularFile).map { tmp.root.toPath().relativize(it).toString() }.sorted().toList() }
    private fun send(x: HttpExchange, b: ByteArray) { x.sendResponseHeaders(200, b.size.toLong()); x.responseBody.write(b) }
    private fun move(x: HttpExchange, to: String) { x.responseHeaders.add("Location", to); x.responseHeaders.add("Set-Cookie", "who=you"); x.sendResponseHeaders(302, -1) }
    private fun refused(p: FfmpegDownload.Pin = pin(), cancelled: () -> Boolean = { false }) {
        try { FfmpegDownload(dir, p, { it.host == "127.0.0.1" }).get(cancelled = cancelled); fail() } catch (_: FfmpegDownload.Failed) {}
        assertEquals(emptyList<String>(), files())
        assertEquals("no folder left either", 0, Files.list(dir.resolve("tools")).use { it.count() })
    }

    @Test fun `the two programs are kept and nothing else, and the request says nothing about anyone`() {
        answer = { x -> if (x.requestURI.path == "/v7/ff.zip") move(x, "/cdn/ff.zip?sig=a%2Bb") else send(x, good) }
        val d = FfmpegDownload(dir, pin(), { it.host == "127.0.0.1" }).get()
        assertEquals(dir.resolve("tools").resolve("ffmpeg-7.1"), d)
        assertEquals(listOf("vb/tools/ffmpeg-7.1/ffmpeg.exe", "vb/tools/ffmpeg-7.1/ffprobe.exe"), files())
        assertEquals("the signed address is asked as given", "/cdn/ff.zip?sig=a%2Bb", asked[1].first)
        for ((_, h) in asked) {
            assertFalse(h.keys.any { it.equals("Cookie", true) || it.equals("Authorization", true) || it.equals("Referer", true) })
            assertTrue(h.getValue("User-agent").single().startsWith("Java-http-client/"))
        }
        // Again (a repair): the folder is replaced.
        FfmpegDownload(dir, pin(), { it.host == "127.0.0.1" }).get()
        assertEquals(2, files().size)
    }

    @Test fun `another file, a longer one or a cut one leaves nothing`() {
        answer = { send(it, good.copyOf().also { b -> b[40] = (b[40] + 1).toByte() }) }
        refused()
        answer = { send(it, good + 1) }
        refused()
        answer = { send(it, good.copyOf(good.size - 1)) }
        refused()
        answer = { x -> x.sendResponseHeaders(200, good.size.toLong()); x.responseBody.write(good, 0, 20) }
        refused()
        answer = { it.sendResponseHeaders(404, -1) }
        refused()
        answer = { send(it, good) }
        refused(cancelled = { true })
    }

    @Test fun `a zip without both programs, with one twice or a changed one is refused`() {
        for (z in listOf(zip("ffmpeg.exe" to "FFMPEG"), zip("a/ffmpeg.exe" to "FFMPEG", "b/ffmpeg.exe" to "FFMPEG", "ffprobe.exe" to "PROBE"), zip("ffmpeg.exe" to "OTHER", "ffprobe.exe" to "PROBE"))) {
            answer = { send(it, z) }
            refused(pin(z))
        }
    }

    @Test fun `at most two redirects, and only to the hosts listed`() {
        answer = { x -> x.requestURI.path.removePrefix("/").toIntOrNull().let { n -> if (n == null) move(x, "/1") else if (n < 3) move(x, "/${n + 1}") else send(x, good) } }
        refused()
        assertEquals(listOf("/v7/ff.zip", "/1", "/2"), asked.map { it.first })
        asked.clear()
        answer = { move(it, "http://localhost:${server.address.port}/ff.zip") }
        refused()
        assertEquals(1, asked.size)
    }

    @Test fun `by default only https to the listed hosts`() {
        for (u in listOf(base, "http://github.com/x.zip", "https://github.com.evil.example/x.zip", "https://github.com:8443/x.zip", "https://me@github.com/x.zip")) {
            try { FfmpegDownload(dir, pin(url = u)).get(); fail(u) } catch (_: FfmpegDownload.Failed) {}
        }
        assertTrue(asked.isEmpty())
    }
}
