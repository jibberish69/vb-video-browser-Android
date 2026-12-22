package app.videobrowser.player

import android.os.Environment
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskImport
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.Mp4Index
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

/** 📥 `POST /v1/jobs/import` (docs/ROADMAP-5.md §9.3): what a PC made joins the phone's library whole, once, or not at all. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeskImportTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: JobsRig
    private val k = ByteArray(32) { (it * 5 + 1).toByte() }
    private val video: ByteArray = javaClass.getResourceAsStream("/fixtures/fragmented-five-seconds.mp4")!!.use { it.readBytes() }

    @Before fun setUp() { rig = JobsRig(tmp.root); assertTrue(VaultKey.set(rig.ctx, k)); inside.deleteRecursively(); movies.deleteRecursively() }
    @After fun tearDown() = rig.stop()

    private val inside get() = VideoFiles.fromAppsDir(rig.ctx)
    @Suppress("DEPRECATION")
    private val movies get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), VideoFiles.FOLDER)
    private fun files(d: File) = d.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
    private fun staging() = files(DeskImport.stagingDir(rig.ctx))

    private fun ask(id: String, area: String) = JSONObject().put("fileId", id).put("store", "render").put("area", area)
    private fun status(id: String, area: String) = rig.post("/v1/jobs/import/status", ask(id, area))
    private fun import(id: String, area: String) = rig.post("/v1/jobs/import", ask(id, area))

    /** A file key as VB Desk asks for one: the id and the key. */
    private fun fileKey(): Pair<String, ByteArray> = rig.send("POST", "/v1/filekey").json.let { it.getString("fileId") to DeskMath.unb64u(it.getString("key"))!! }

    /** Sealed as VB Desk's `PrivateSealWriter` leaves it: the padded meta in its reserved place. */
    private fun sealed(id: String, key: ByteArray, plain: ByteArray = video, name: String = "Our trip.mp4", size: Int = plain.size): ByteArray {
        val raw = VaultCrypto.unhex(id)!!
        val meta = JSONObject().put("name", name).put("size", size).put("durationMs", 5000).put("width", 160).put("height", 90).put("modified", 1)
        val out = ByteArrayOutputStream()
        out.write(VaultCrypto.reservedHeader(raw))
        out.write(VaultCrypto.sealReservedMeta(key, raw, meta.toString().toByteArray()))
        VaultCrypto.sealChunks(key, raw, plain.inputStream(), out)
        return out.toByteArray()
    }

    private val answered = HashSet<String>()
    private var fetches = 0

    /** The PC: sends what the phone asks for from [has], until the phone has finished. [cut]: ends the first body early. */
    private fun serve(has: Map<String, ByteArray>, cut: Int = 0, each: () -> Unit = {}) {
        var short = cut
        val end = System.currentTimeMillis() + 40_000
        while (!rig.import.idle()) {
            check(System.currentTimeMillis() < end)
            for (e in rig.events(type = "fetch")) {
                val b = e.getJSONObject("body")
                if (!answered.add(b.getString("reqId"))) continue
                fetches++
                each()
                assertEquals("only opaque ids", setOf("reqId", "fileId", "start", "end", "store"), b.keys().asSequence().toSet())
                val f = has[b.getString("fileId")]
                val path = "/v1/put/" + b.getString("reqId")
                if (f == null) { rig.send("POST", path, ByteArray(0), mapOf("X-VB-Error" to "missing")); continue }
                if (short-- > 0) { rig.send("POST", path, ByteArray(0), mapOf("X-VB-Error" to "io")); continue }
                val from = b.getInt("start"); val to = minOf(b.getInt("end"), f.size - 1)
                rig.send("POST", path, f.copyOfRange(from, to + 1), mapOf("X-VB-Total" to "${f.size}"))
            }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
    }
    private fun deleted() = rig.events(type = "store.delete").map { it.getJSONObject("body").toString() }

    @Test fun aPrivateOneJoinsThePrivateAreaWithItsLengthAndAnIndex() {
        rig.open(PinKind.REAL)
        val (id, key) = fileKey()
        assertEquals(204, import(id, "private").code)
        serve(mapOf(id to sealed(id, key)))
        val f = files(inside).single()
        assertEquals("Our trip.mp4", f.name)
        val ref = Store.all(Store.Viewer(private = true, decoy = false)).single().ref
        assertEquals(f.length(), ref.size)
        assertTrue("its length", ref.durationMs in 4_950..5_100)
        assertTrue("an index was added", f.length() > video.size)
        assertEquals(1, String(f.readBytes(), Charsets.ISO_8859_1).split("co64").size / 2)
        assertTrue(Store.isPrivate(ref.key))
        assertTrue("nothing of it in the open", files(movies).isEmpty())
        assertTrue(staging().isEmpty())
        assertEquals(listOf(JSONObject().put("fileId", id).put("store", "render").toString()), deleted())
        // Asked for again: no second one, and the PC hears once more that it may delete its copy.
        val was = fetches
        assertEquals(204, import(id, "private").code)
        serve(emptyMap())
        assertEquals(was, fetches)
        assertEquals(1, files(inside).size)
    }

    @Test fun aNameThatIsTakenIsNeverWrittenOver() {
        rig.open(PinKind.REAL)
        inside.mkdirs()
        File(inside, "Our trip.mp4").writeText("another video")
        val (id, key) = fileKey()
        import(id, "private"); serve(mapOf(id to sealed(id, key)))
        assertEquals("another video", File(inside, "Our trip.mp4").readText())
        assertEquals(listOf("Our trip (2).mp4", "Our trip.mp4"), files(inside).map { it.name })
    }

    @Test fun onlyAnIdGivenToThisPcInThisScopeMayComeIn() {
        rig.open(PinKind.REAL)
        val (id, _) = fileKey()
        val backup = "00112233445566778899aabbccddeeff"
        for (o in listOf(ask(backup, "private"), ask("x", "private"), ask(id, "private").put("store", "backup")))
            assertEquals(rig.unknown(), rig.post("/v1/jobs/import", o).seen)
        rig.open(PinKind.REAL, rig.second)
        assertEquals("another PC's", 404, rig.post("/v1/jobs/import", ask(id, "private"), rig.second).code)
        rig.lock()
        assertEquals(rig.unknown(), import(id, "private").seen)
        rig.open(PinKind.REAL)
        assertEquals("an old scope's", rig.unknown(), import(id, "private").seen)
        assertEquals(400, rig.post("/v1/jobs/import", JSONObject().put("fileId", id)).code)
    }

    @Test fun aDamagedOneNeverComesInAndThePcKeepsIt() {
        rig.open(PinKind.REAL)
        val bad = listOf<(String, ByteArray) -> ByteArray>(
            { i, y -> sealed(i, y).also { b -> b[b.size / 2] = (b[b.size / 2] + 1).toByte() } },
            { i, y -> sealed(i, y).let { it.copyOf(it.size - 1000) } },
            { i, y -> sealed(i, y, size = video.size + 1) },
            { i, y -> sealed(i, y, plain = video.copyOf(video.size - 5000)) },
            { i, _ -> sealed(i, ByteArray(32)) },
            { _, _ -> fileKey().let { (i, y) -> sealed(i, y) } },
            { _, _ -> ByteArray(100) },
        )
        for ((n, b) in bad.withIndex()) {
            val (id, key) = fileKey()
            assertEquals(204, import(id, "private").code)
            serve(mapOf(id to b(id, key)))
            assertTrue("$n", files(inside).isEmpty() && staging().isEmpty() && deleted().isEmpty())
        }
        assertTrue(Store.all(Store.Viewer(private = true, decoy = false)).isEmpty())
    }

    @Test fun lockedMeanwhileNothingIsLeftOfIt() {
        rig.open(PinKind.REAL)
        val (id, key) = fileKey()
        import(id, "private")
        rig.until { rig.events.queued(rig.device().id) > 0 }
        rig.lock()
        rig.until { rig.import.idle() }
        assertTrue(rig.events(type = "fetch").isEmpty())
        serve(mapOf(id to sealed(id, key)))
        assertTrue(files(inside).isEmpty() && staging().isEmpty() && deleted().isEmpty())
        // While its bytes were on their way.
        rig.open(PinKind.REAL)
        val (id2, key2) = fileKey()
        import(id2, "private")
        serve(mapOf(id2 to sealed(id2, key2))) { rig.lock() }
        assertTrue(files(inside).isEmpty() && staging().isEmpty() && deleted().isEmpty())
    }

    @Test fun theDecoyDoesTheSameAndKeepsNothing() {
        fun once(kind: PinKind, plain: ByteArray): List<Any> {
            rig.open(kind)
            val was = fetches
            val (id, key) = fileKey()
            val r = import(id, "private")
            serve(mapOf(id to sealed(id, key, plain = plain)))
            val said = deleted().map { it.replace(id, "ID") }
            rig.events.forget(rig.device().id)
            rig.lock()
            return listOf(r.seen, fetches - was, said)
        }
        assertEquals(once(PinKind.REAL, video), once(PinKind.DECOY, video))
        assertEquals("the decoy's was dropped", 1, files(inside).size)
        // Nor does a file that isn't a video tell them apart.
        assertEquals(once(PinKind.REAL, ByteArray(5000)), once(PinKind.DECOY, ByteArray(5000)))
        assertTrue(staging().isEmpty())
    }

    /** An ordinary MP4, as VB Desk writes a public save. */
    private val ordinary: ByteArray by lazy { File(tmp.root, "o.mp4").apply { writeBytes(video); Mp4Index.finish(this) }.readBytes() }
    private fun id() = VaultCrypto.hex(VaultCrypto.randomBytes(16))

    @Test fun aPublicOneGoesInMoviesAndThePcIsToldTooThatItMayDeleteIt() {
        val id = id()
        rig.send("GET", "/v1/jobs")
        assertEquals(204, import(id, "public").code)
        serve(mapOf(id to ordinary), cut = 2)
        val f = files(movies).single()
        assertArrayEquals(ordinary, f.readBytes())
        assertTrue(f.name, f.name.startsWith("VB Desk ") && f.name.endsWith(".mp4"))
        assertEquals("the pieces that failed were asked for again", 3, fetches)
        assertTrue(staging().isEmpty())
        assertEquals(1, deleted().size)
        assertEquals(204, import(id, "public").code)
        serve(emptyMap())
        assertEquals(1, files(movies).size)
    }

    @Test fun aPublicOneCutShortOrGoneNeverShows() {
        rig.send("GET", "/v1/jobs")
        val cut = id(); val gone = id()
        import(cut, "public"); serve(mapOf(cut to ordinary.copyOf(ordinary.size - 100)))
        import(gone, "public"); serve(emptyMap())
        assertTrue(files(movies).isEmpty() && staging().isEmpty() && deleted().isEmpty())
        // Whole this time: asked for again, it comes.
        import(cut, "public"); serve(mapOf(cut to ordinary))
        assertEquals(1, files(movies).size)
    }

    private fun booked(id: String, vararg made: File) = rig.ctx.getSharedPreferences("desk_imports", 0).edit()
        .putString(id, JSONObject().put("size", ordinary.size).put("at", System.currentTimeMillis()).put("made", org.json.JSONArray(made.map { it.path })).toString()).commit()

    @Test fun vbPlayerClosedInTheMiddleLeavesNoHalfFileAndMakesNoSecondOne() {
        rig.send("GET", "/v1/jobs")
        DeskImport.stagingDir(rig.ctx).mkdirs()
        File(DeskImport.stagingDir(rig.ctx), ".vb-import-1.part").writeText("half")
        // Closed right after the file was put in place, before that was written down.
        val id = id()
        movies.mkdirs(); File(movies, "Trip.mp4").writeBytes(ordinary)
        booked(id, File(movies, ".vb-a.part"), File(movies, "Trip.mp4"))
        import(id, "public"); serve(mapOf(id to ordinary))
        assertEquals(listOf("Trip.mp4"), files(movies).map { it.name })
        assertEquals(1, deleted().size)
        assertTrue("the half file is gone", staging().isEmpty())
        // Closed just before: it's fetched again.
        val id2 = id()
        val half = File(movies, ".vb-b.part").apply { writeText("half") }
        val others = File(movies, ".vb-c.part").apply { writeText("another import's or export's, still being made") }
        booked(id2, half, File(movies, "Other.mp4"))
        import(id2, "public"); serve(mapOf(id2 to ordinary))
        assertFalse("what was left half made is gone", half.exists())
        assertTrue("and only that", others.delete())
        assertEquals(2, files(movies).size)
        assertFalse(File(movies, "Other.mp4").exists())
    }

    @Test fun whatWasHalfPutInMoviesGoesAtTheNextStart() {
        rig.send("GET", "/v1/jobs")
        movies.mkdirs()
        val half = File(movies, ".vb-b.part").apply { writeText("half") }
        val other = File(movies, ".vb-c.part").apply { writeText("not an import's") }
        val whole = File(movies, "Whole.mp4").apply { writeBytes(ordinary) }
        booked(id(), half, File(movies, "Other.mp4")); booked(id(), File(movies, ".vb-d.part"), whole)
        DeskImport.discardInterrupted(rig.ctx)
        assertEquals(listOf(other, whole), files(movies))
    }

    /** A sealed file whose description is [meta], whatever it says. */
    private fun described(id: String, meta: ByteArray, key: ByteArray = k) =
        ByteArrayOutputStream().also { VaultCrypto.seal(key, meta, video.inputStream(), it, VaultCrypto.unhex(id)!!) }.toByteArray()

    @Test fun aFileMadeToBreakTheReaderEndsItsOwnImportAlone() {
        val deep = ("[".repeat(200_000)).toByteArray()
        val inPlace = ("{\"size\":${video.size},\"name\":" + "[".repeat(3000) + "]".repeat(900)).toByteArray()
        fun once(kind: PinKind): List<Any> {
            rig.open(kind)
            val key = if (kind == PinKind.REAL) k else app.videobrowser.player.desk.DecoyKey.get(rig.ctx)
            val out = listOf(deep, inPlace, " ".toByteArray(), "{\"size\":${video.size}}".padEnd(5000).toByteArray()).map { meta ->
                val (id, _) = fileKey()
                import(id, "private"); serve(mapOf(id to described(id, meta, key)))
                status(id, "private").seen
            } + run {
                // Unauthenticated: a header that asks for 64 MiB at a time.
                val (id, y) = fileKey()
                val b = sealed(id, y); java.nio.ByteBuffer.wrap(b).putInt(20, 64 shl 20)
                import(id, "private"); serve(mapOf(id to b))
                status(id, "private").seen
            }
            assertTrue(files(inside).isEmpty() && staging().isEmpty() && deleted().isEmpty())
            rig.lock()
            return out
        }
        val real = once(PinKind.REAL)
        assertTrue("$real", real.all { "\"failed\"" in it.toString() && "\"bad\"" in it.toString() })
        assertEquals(real, once(PinKind.DECOY))
        // The next one is as ever.
        rig.open(PinKind.REAL)
        val (id, key) = fileKey()
        import(id, "private"); serve(mapOf(id to sealed(id, key)))
        assertEquals(1, files(inside).size)
    }

    @Test fun thePcMayDeleteItsCopyOnlyOnceThePhonesIsSaved() {
        rig.open(PinKind.REAL)
        val (id, key) = fileKey()
        // Nothing can be saved: a folder where the new saved data would be written.
        val inTheWay = File(rig.ctx.filesDir, "videos.json.tmp").apply { delete(); assertTrue(mkdirs()); File(this, "x").writeText("x") }
        import(id, "private"); serve(mapOf(id to sealed(id, key)))
        assertEquals("the video stays", 1, files(inside).size)
        assertTrue("the PC keeps its own", deleted().isEmpty())
        assertEquals("""{"state":"failed","reason":"failed"}""", status(id, "private").text)
        val was = fetches
        import(id, "private"); serve(emptyMap())
        assertTrue(deleted().isEmpty())
        inTheWay.deleteRecursively()
        import(id, "private"); serve(emptyMap())
        assertEquals("nothing is fetched again", was, fetches)
        assertEquals(1, files(inside).size)
        assertEquals(1, deleted().size)
        assertTrue("Our trip.mp4" in File(rig.ctx.filesDir, "videos.json").readText())
    }

    @Test fun namesLongerThanADiskTakesAreShortenedBetweenCharacters() {
        // (A computer set to plain ASCII can't have such a file at all.)
        org.junit.Assume.assumeTrue(java.nio.charset.Charset.forName(System.getProperty("sun.jnu.encoding")!!).newEncoder().canEncode('\u65c5'))
        rig.open(PinKind.REAL)
        val names = listOf("\u65c5".repeat(100), "\uD83C\uDFD6".repeat(60), "e".repeat(300))
        for (n in names) repeat(2) {
            val (id, key) = fileKey()
            import(id, "private"); serve(mapOf(id to sealed(id, key, name = "$n.mp4")))
        }
        val got = files(inside).map { it.name }
        assertEquals("$got", 6, got.size)
        for (g in got) {
            assertTrue(g, g.endsWith(".mp4") && g.toByteArray().size <= 230)
            assertFalse(g, "\uFFFD" in String(g.toByteArray()) || "?" in String(g.toByteArray()))
        }
        assertEquals(3, got.count { it.endsWith(" (2).mp4") })
    }

    @Test fun thePcIsToldHowItWentAndNobodyElse() {
        rig.send("GET", "/v1/jobs")
        val id = id()
        assertEquals("""{"state":"unknown"}""", status(id, "public").text)
        import(id, "public")
        assertEquals("""{"state":"fetching"}""", status(id, "public").text)
        serve(emptyMap())
        assertEquals("""{"state":"failed","reason":"gone"}""", status(id, "public").text)
        import(id, "public"); serve(mapOf(id to ordinary.copyOf(ordinary.size - 100)))
        assertEquals("""{"state":"failed","reason":"bad"}""", status(id, "public").text)
        import(id, "public"); serve(mapOf(id to ordinary), cut = 99)
        assertEquals("""{"state":"failed","reason":"unreachable"}""", status(id, "public").text)
        val trip = ask(id, "public").put("name", "Trip to Rome.mp4")
        assertEquals(204, rig.post("/v1/jobs/import", trip).code)
        serve(mapOf(id to ordinary))
        assertEquals("""{"state":"done"}""", status(id, "public").text)
        assertEquals(listOf("Trip to Rome.mp4"), files(movies).map { it.name })
        rig.send("GET", "/v1/jobs", id = rig.second)
        // Private: an id that may not be imported may not be asked about.
        assertEquals(rig.unknown(), status(id, "private").seen)
        rig.open(PinKind.REAL)
        assertEquals(rig.unknown(), status(id(), "private").seen)
        val (mine, _) = fileKey()
        import(mine, "private"); serve(emptyMap())
        val real = status(mine, "private").seen
        rig.lock()
        assertEquals(rig.unknown(), status(mine, "private").seen)
        rig.open(PinKind.DECOY)
        val (theirs, _) = fileKey()
        import(theirs, "private"); serve(emptyMap())
        assertEquals(real, status(theirs, "private").seen)
    }
}
