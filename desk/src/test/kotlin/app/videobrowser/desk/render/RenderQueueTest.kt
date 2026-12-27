package app.videobrowser.desk.render

import app.videobrowser.desk.DeskLibrary
import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.J
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.PrivateArea
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.StubPhone
import app.videobrowser.desk.media.FakeProcess
import app.videobrowser.desk.media.Ffmpeg
import app.videobrowser.desk.media.FfmpegDownload
import app.videobrowser.desk.media.FfmpegTools
import app.videobrowser.desk.media.Recorder
import app.videobrowser.desk.media.TestFfmpeg
import app.videobrowser.desk.screens.JobsText
import app.videobrowser.desk.secure.CaptureGuard
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.TimedCaption
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.JobOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** 🎬 Renders from the phone's links to a file or a sealed one, against [StubPhone] and this machine's ffmpeg. */
class RenderQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(120)

    private val mid = "pT0wq2vX8sY1nC4dE5fG6h"
    private val phone = StubPhone().apply { changesWaitMs = 500; features = features + listOf("filekey", "jobs") }
    private val me = DesktopIdentity.create()
    private val anyAddress: (InetAddress) -> Boolean = { true }
    private val mainPool = Executors.newSingleThreadExecutor()
    private val main = mainPool.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val client: PhoneClient = run {
        val p = PhoneClient.Pairing(me, "127.0.0.1", phone.port, anyAddress)
        PhoneClient(me, p.pair(p.look(), phone.code, "VB Desk on TEST"), anyAddress)
    }
    private val area = PrivateArea(
        scope, Dispatchers.IO, client = { client }, features = { phone.features }, publicRev = { "r1" }, publicChanged = {},
        guard = CaptureGuard(true) { _, _ -> true }.apply { windows = { listOf(7L) } }, decode = { null }, tickMs = 10,
    )
    private val home: Path by lazy { tmp.newFolder("home").toPath() }
    private val store: Path by lazy { tmp.newFolder("store").toPath() }
    private val videos: Path by lazy { tmp.newFolder("videos").toPath() }
    private val log by lazy { RenderLog(home) { Sealer.Plain }.also { it.folder = videos } }
    private val vault = VaultCrypto.newKey()
    /** The ids the phone gave keys for. */
    private val ids = CopyOnWriteArrayList<String>()
    /** Stands in for ffmpeg when it answers. */
    @Volatile private var act: (List<String>) -> Process? = { null }
    private val rec = Recorder { a, env, out -> act(a)?.also { env(HashMap()) } ?: Ffmpeg.Launcher.Real.start(a, env, out) }
    private var queue: RenderQueue? = null
    /** The phone was let go of: its folder can't be asked for any more. */
    @Volatile private var noStore = false
    @Volatile private var clock = 1_000_000L
    /** The mids the phone calls private now. */
    @Volatile private var gone = ""
    private fun imports() = phone.calls.filter { it.path == "/v1/jobs/import" }.map { J.parse(it.text)!!.str("fileId") }
    /** A public save, made. */
    private fun saved(q: RenderQueue, name: String = "QQname"): RenderQueue.Row {
        phone.files[mid] = phone.privateFiles.getValue(mid)
        q.start(ask(name))
        waitFor("made ${q.rows.value}") { q.rows.value.first().state == RenderQueue.State.DONE }
        return q.rows.value.first()
    }
    private lateinit var library: String

    @Before fun setUp() {
        TestFfmpeg.need()
        val bytes = Files.readAllBytes(TestFfmpeg.clock(tmp.root.toPath().resolve("in.mp4"), 6))
        library = """{"area":"private","rev":"p1","generated":2,"videos":[{"mid":"$mid","name":"QQhidden.mp4","size":${bytes.size},"durationMs":6000}],"playlists":[],"edits":[],"folders":[]}"""
        phone.privateLibrary = library
        phone.privateRev = "p1"
        phone.privateFiles[mid] = bytes
        phone.extra += { c ->
            when {
                c.path == "/v1/filekey" -> {
                    val id = VaultCrypto.randomBytes(16)
                    ids += VaultCrypto.hex(id)
                    StubPhone.Reply.json(200, """{"fileId":"${VaultCrypto.hex(id)}","key":"${Base64.getUrlEncoder().withoutPadding().encodeToString(VaultCrypto.fileKey(vault, id))}"}""")
                }
                c.path == "/v1/renders/check" -> StubPhone.Reply.json(200, """{"private":[$gone]}""")
                c.path == "/v1/jobs/import" -> StubPhone.Reply.json(200, "{}")
                else -> null
            }
        }
    }

    @After fun tearDown() {
        queue?.close()
        runCatching { onMain { area.dropClient(client, "quit") } }
        scope.cancel(); client.close(); phone.close(); mainPool.shutdownNow()
    }

    private fun <T> onMain(f: () -> T): T = runBlocking(main) { f() }
    private fun waitFor(what: String, ms: Long = 30_000, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!ok()) { if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what"); Thread.sleep(10) }
    }
    private fun open() {
        onMain { area.openPad(); phone.realPin.forEach { area.pad.press(it) }; area.submit() }
        waitFor("open") { onMain { area.isOpen && area.mirror?.rev == "p1" } }
    }

    /** VB Desk's own ffmpeg, as if it had been fetched: this machine's, "pinned". */
    private fun tools(own: Boolean = true): FfmpegTools {
        val d = home.resolve("tools").resolve("ffmpeg-9")
        if (own) { Files.createDirectories(d); Files.copy(TestFfmpeg.exe!!, d.resolve("ffmpeg")); Files.copy(TestFfmpeg.probe!!, d.resolve("ffprobe")) }
        val pin = if (own) FfmpegDownload.Pin("9", "https://github.com/x", 1, "0", Ffmpeg.sha256(d.resolve("ffmpeg")), Ffmpeg.sha256(d.resolve("ffprobe"))) else null
        return FfmpegTools(home, pin, if (own) "" else TestFfmpeg.exe!!.parent.toString(), rec, "")
    }
    private fun queue(own: Boolean = true, local: (DeskVideo) -> Path? = { null }) =
        RenderQueue(tools(own), log, { client }, { area }, { phone.features }, { if (noStore) null else store }, local, { clock }).also { queue = it }

    private fun video(): DeskVideo = DeskLibrary.parse(library.replace("\"private\"", "\"public\""))!!.videos.single()
    private fun ask(name: String = "QQname", keep: Boolean = false): RenderQueue.Ask {
        val v = video()
        val e = Edit("e", name, listOf(EditPart(v.ref, 3_000, 5_000), EditPart(v.ref, 1_000, 2_000)), layers = TimelineLayers("QQtitle", listOf(TimedCaption(0, 900, "QQwords"))))
        return RenderQueue.Ask.edit(DeskEdit(e, listOf(v, v), false), JobOptions(1080, ExportPlan.STANDARD), keepSealed = keep)
    }
    private fun files(d: Path): List<String> = Files.walk(d).use { s -> s.filter(Files::isRegularFile).map { d.relativize(it).toString() }.sorted().toList() }
    /** The command lines that made (or began to make) a video. */
    private fun renders() = rec.argv.filter { "-map" in it }
    private fun row(rows: List<RenderQueue.Row>) = rows.single()

    @Test fun `a public edit becomes an ordinary video with its name, written down`() {
        phone.files[mid] = phone.privateFiles.getValue(mid)
        val q = queue(own = false)
        q.start(ask("My: trip?"))
        waitFor("made ${q.rows.value}") { row(q.rows.value).state !in setOf(RenderQueue.State.WAITING, RenderQueue.State.WORKING) }
        val r = row(q.rows.value)
        assertEquals(r.toString(), RenderQueue.State.DONE, r.state)
        assertEquals(videos, r.file!!.parent)
        assertEquals(listOf(r.file!!.fileName.toString()), files(videos))
        assertEquals("Saved on this PC", JobsText.said(r))
        assertTrue("\"duration\": \"3.0" in TestFfmpeg.look(r.file!!))
        assertEquals(listOf(RenderLog.Entry(r.file!!, listOf(mid), client.phone.fp, log.all().single().at, Files.size(r.file!!), Ffmpeg.sha256(r.file!!))), log.all())
        // The same name again gets another.
        q.start(ask("My: trip?"))
        waitFor("again") { files(videos).size == 2 && q.rows.value.all { it.state == RenderQueue.State.DONE } }
        val s = renders().flatten().joinToString(" ")
        for (w in listOf("QQhidden", "QQname", "QQtitle", "QQwords", "trip", mid)) assertFalse(w, w in s)
        assertTrue(phone.calls.filter { it.path.startsWith("/v1/media/") }.all { it.header("X-VB-Bg") == "1" })
        // Onto the phone: under an id of its own, which goes when the phone has it.
        assertNull(q.toPhone(q.rows.value[0].id))
        val hex = J.parse(phone.calls.last { it.path == "/v1/jobs/import" }.text)!!.str("fileId")
        assertEquals("render/$hex.mp4", q.locate(hex))
        assertTrue(Files.exists(store.resolve("render/$hex.mp4")))
        q.deleted(hex)
        assertNull(q.locate(hex))
        assertEquals(emptyList<String>(), files(store))
        assertEquals(2, files(videos).size)
    }

    @Test fun `NothingOnDisk, a private render with captions leaves only a sealed file, and says nothing anywhere`() {
        val before = files(Path.of(System.getProperty("java.io.tmpdir"))).toSet()
        val q = queue()
        assertFalse("closed: nothing starts", q.startPrivate(ask()))
        open()
        val seen = CopyOnWriteArrayList<String>()
        act = { a -> if ("-map" in a) seen += files(store); null }
        assertTrue(onMain { q.startPrivate(ask()) })
        val rows = onMain { q.privateRenders()!!.rows }
        waitFor("made") { row(rows.value).state !in setOf(RenderQueue.State.WAITING, RenderQueue.State.WORKING) }
        assertEquals(row(rows.value).toString(), RenderQueue.State.DONE, row(rows.value).state)
        assertEquals(emptyList<RenderQueue.Row>(), q.rows.value)
        assertEquals("Ready for the phone's private area", JobsText.said(row(rows.value)))
        val hex = ids.single()
        assertEquals(listOf("render/$hex.vbv"), files(store))
        // It opens with the phone's vault key, and is the video.
        val out = ByteArrayOutputStream()
        val opened = Files.newInputStream(store.resolve("render/$hex.vbv")).use { VaultCrypto.open(vault, it, out) }
        val meta = J.parse(String(opened.meta))!!
        assertEquals("QQname.mp4", meta.str("name"))
        assertEquals("3000", meta["durationMs"].toString())
        assertEquals(out.size().toString(), meta["size"].toString())
        // Nothing of it anywhere else: not on the disk, not on a command line.
        assertEquals(emptyList<String>(), files(videos))
        assertEquals(emptyList<RenderLog.Entry>(), log.all())
        for (d in listOf(home, store, videos)) for (f in files(d)) {
            if ("tools" in f) continue
            val t = String(Files.readAllBytes(d.resolve(f)), Charsets.ISO_8859_1)
            for (w in listOf("QQhidden", "QQname", "QQtitle", "QQwords", mid, "ftyp", "moov", "trim=")) assertFalse("$f holds $w", w in t)
        }
        val now = files(Path.of(System.getProperty("java.io.tmpdir"))).toSet() - before
        assertTrue("$now", now.all { it.startsWith(tmp.root.name) || "junit" in it })
        val argv = rec.argv.flatten().joinToString(" ")
        for (w in listOf("QQhidden", "QQname", "QQtitle", "QQwords", mid, hex, "3.000", "store", "videos")) assertFalse(w, w in argv)
        // Its reads and its key were background work: it doesn't keep the area open.
        val calls = phone.calls.filter { it.path.startsWith("/v1/media/") || it.path == "/v1/filekey" }
        assertTrue(calls.isNotEmpty() && calls.all { it.header("X-VB-Bg") == "1" })
        // To the phone's private area, whose fetch finds it; then it goes.
        assertNull(onMain { q.privateRenders()!!.rows.value.single().id }.let { q.toPhone(it) })
        assertEquals("""{"fileId":"$hex","store":"render","area":"private"}""", phone.calls.last { it.path == "/v1/jobs/import" }.text)
        assertEquals("render/$hex.vbv", q.locate(hex))
        q.deleted(hex)
        assertEquals(RenderQueue.State.SENT, row(rows.value).state)
        assertEquals(emptyList<String>(), files(store))
    }

    @Test fun `locking kills a private render, its key, its file and its row at once`() {
        val q = queue()
        open()
        val hung = CopyOnWriteArrayList<FakeProcess>()
        act = { a -> if ("-map" in a) FakeProcess(Hang(ByteArray(3_000_000)), ByteArrayInputStream(ByteArray(0)), 0, 60_000).also { hung += it } else null }
        onMain { q.startPrivate(ask()); q.startPrivate(ask()) }
        val rows = onMain { q.privateRenders()!!.rows }
        val part = { runCatching { files(store) }.getOrNull()?.singleOrNull()?.takeIf { it.endsWith(".part") && Files.size(store.resolve(it)) > 1_000_000 } }
        waitFor("half made") { part() != null }
        onMain { area.lock("test") }
        assertTrue(hung.single().killed)
        assertEquals(emptyList<RenderQueue.Row>(), rows.value)
        assertEquals(emptyList<String>(), files(store))
        assertNull(onMain { q.privateRenders() })
        Thread.sleep(300)
        assertEquals("the one that waited never began", 1, ids.size)
        assertEquals(emptyList<String>(), files(store))
    }

    @Test fun `locking deletes a finished one nobody fetched, unless the owner keeps it sealed`() {
        val q = queue()
        open()
        onMain { q.startPrivate(ask()); q.startPrivate(ask(keep = true)) }
        val rows = onMain { q.privateRenders()!!.rows }
        waitFor("made") { rows.value.all { it.state == RenderQueue.State.DONE } }
        assertEquals(2, files(store).size)
        noStore = true
        onMain { area.lock("test") }
        assertEquals(listOf("render/kept/${ids[1]}.vbv"), files(store))
        assertNull(q.locate(ids[1]))
    }

    @Test fun `a card that fails is followed by the processor, with a new key`() {
        val q = queue()
        open()
        act = { a -> if ("h264_nvenc" !in a) null else if ("-map" in a) FakeProcess("half a video", code = 1) else FakeProcess() }
        onMain { q.startPrivate(ask()) }
        val rows = onMain { q.privateRenders()!!.rows }
        waitFor("made") { row(rows.value).state == RenderQueue.State.DONE }
        assertEquals(listOf(true, false), renders().map { "h264_nvenc" in it })
        assertEquals(2, ids.size)
        assertNotEquals(ids[0], ids[1])
        assertEquals("the first try's file is gone", listOf("render/${ids[1]}.vbv"), files(store))
        // Links are never used twice either.
        val links = renders().map { a -> a.filter { it.startsWith("http://") }.toSet() }
        assertTrue((links[0] intersect links[1]).isEmpty())
    }

    @Test fun `a phone that goes away fails the save, whatever ffmpeg says`() {
        phone.files[mid] = phone.privateFiles.getValue(mid)
        val q = queue(own = false)
        // ffmpeg reads its input over the link and calls a cut one good.
        act = { a ->
            if ("-map" !in a) null else {
                phone.files.remove(mid); phone.privateFiles.remove(mid)
                val i = a[a.indexOf("-i") + 1]
                runCatching { java.net.URI(i).toURL().openConnection(java.net.Proxy.NO_PROXY).getInputStream().use { it.readBytes() } }
                FakeProcess()
            }
        }
        q.start(ask())
        waitFor("failed") { row(q.rows.value).state == RenderQueue.State.FAILED }
        assertEquals(RenderQueue.LOST, row(q.rows.value).message)
        assertEquals(emptyList<String>(), files(videos))
        assertEquals(1, renders().size)
    }

    @Test fun `cancel stops ffmpeg and leaves nothing, and quitting too`() {
        phone.files[mid] = phone.privateFiles.getValue(mid)
        val q = queue(own = false)
        val hung = CopyOnWriteArrayList<FakeProcess>()
        act = { a -> if ("-map" in a) FakeProcess(holdMs = 60_000).also { hung += it } else null }
        q.start(ask())
        waitFor("going") { hung.size == 1 }
        q.cancel(row(q.rows.value).id)
        waitFor("tidied") { runCatching { files(videos) }.getOrNull()?.isEmpty() == true }
        assertTrue(hung[0].killed)
        assertEquals(RenderQueue.CANCELLED, row(q.rows.value).message)
        q.start(ask())
        waitFor("going again") { hung.size == 2 }
        q.close()
        assertTrue(hung[1].killed)
        assertEquals(emptyList<String>(), files(videos))
    }

    @Test fun `what stops one before it starts is said plainly`() {
        val none = RenderQueue(FfmpegTools(home, null, "", rec, ""), log, { client }, { area }, { phone.features }, { store }).also { queue = it }
        none.start(ask())
        waitFor("none") { row(none.rows.value).message == RenderQueue.NO_FFMPEG }
        none.close()
        // An ffmpeg of the owner's is never given private videos.
        open()
        val q = queue(own = false)
        onMain { q.startPrivate(ask()) }
        val rows = onMain { q.privateRenders()!!.rows }
        waitFor("not trusted") { row(rows.value).message == RenderQueue.NO_FFMPEG_PRIVATE }
        assertTrue(rec.argv.none { a -> a.any { it.startsWith("http://") } })
        assertTrue(ids.isEmpty())
    }

    @Test fun `without a vault key on the phone nothing is sealed`() {
        val q = queue()
        open()
        phone.extra.add(0) { c -> if (c.path == "/v1/filekey") StubPhone.Reply.error(409, "no_vault_key") else null }
        onMain { q.startPrivate(ask()) }
        val rows = onMain { q.privateRenders()!!.rows }
        waitFor("said") { row(rows.value).message == "Make a PC-vault key on the phone first" }
        assertEquals(emptyList<String>(), files(store))
        assertTrue(onMain { area.isOpen })
    }

    @Test fun `what a crash left half made in the owner's folder goes at the next start, and nothing else`() {
        phone.files[mid] = phone.privateFiles.getValue(mid)
        val q = queue(own = false)
        act = { a -> if ("-map" in a) FakeProcess(holdMs = 60_000) else null }
        q.start(ask())
        waitFor("half made") { files(videos).size == 1 }
        val part = videos.resolve(files(videos).single())
        // What the disk held at that moment, in another VB Desk's home.
        val later = tmp.newFolder("later").toPath()
        Files.copy(home.resolve("renders.json"), later.resolve("renders.json"))
        q.close()
        assertEquals(emptyList<String>(), files(videos))
        Files.write(part, byteArrayOf(1))
        val other = Files.write(videos.resolve(".vbdeskNotOurs.part"), byteArrayOf(1))
        RenderLog(later) { Sealer.Plain }.tidy()
        assertEquals(listOf(other), Files.list(videos).use { it.toList() })
    }

    @Test fun `a copy for the phone that can't be made says so and leaves nothing`() {
        phone.files[mid] = phone.privateFiles.getValue(mid)
        val q = queue(own = false)
        q.start(ask())
        waitFor("made") { row(q.rows.value).state == RenderQueue.State.DONE }
        // A file where the folder should be: nothing can be written there.
        Files.write(store.resolve("render"), byteArrayOf(1))
        assertTrue(q.toPhone(row(q.rows.value).id)!!.startsWith("VB Desk couldn't"))
        assertTrue(phone.calls.none { it.path == "/v1/jobs/import" })
        assertEquals(RenderQueue.State.DONE, row(q.rows.value).state)
        Files.delete(store.resolve("render"))
        noStore = true
        assertTrue("folder" in q.toPhone(row(q.rows.value).id)!!)
        noStore = false
        assertNull(q.toPhone(row(q.rows.value).id))
    }

    @Test fun `a crash's leftovers go at the next start, kept ones stay`() {
        val d = store.resolve("render/kept").also(Files::createDirectories).parent
        val x = "ab".repeat(16)
        for (n in listOf("$x.vbv", "$x.vbv.part", "$x.mp4", "kept/$x.vbv", "note.txt")) Files.write(d.resolve(n), byteArrayOf(1))
        val q = queue(own = false)
        // The phone, and with it its folder, is known only later.
        assertEquals(5, files(store).size)
        q.start()
        waitFor("swept") { runCatching { files(store) }.getOrNull() == listOf("render/kept/$x.vbv", "render/note.txt") }
    }

    @Test fun `a public video kept on this PC is read from there`() {
        val q = queue(own = false, local = { tmp.root.toPath().resolve("in.mp4") })
        q.start(ask())
        waitFor("made") { row(q.rows.value).state == RenderQueue.State.DONE }
        assertTrue(phone.calls.none { it.path.startsWith("/v1/media/") })
        assertFalse(rec.argv.flatten().any { "in.mp4" in it })
    }

    /* ---------- 📒 what was saved ---------- */

    @Test fun `saved videos of what became private are found through the open area, and deleted on a yes`() {
        val a = videos.resolve("a.mp4").also { Files.write(it, byteArrayOf(1)) }; val b = videos.resolve("b.mp4").also { Files.write(it, byteArrayOf(1)) }
        val fp = client.phone.fp
        log.add(RenderLog.Entry(a, listOf("x1", "x2"), fp, 1)); log.add(RenderLog.Entry(b, listOf("x3"), fp, 2)); log.add(RenderLog.Entry(b, listOf("x2"), "another", 3))
        log.add(RenderLog.Entry(videos.resolve("never.mp4"), listOf("x2"), fp, 3))
        gone = "\"x2\""
        open()
        val pc = onMain { area.privateClient()!! }
        val again = RenderLog(home) { Sealer.Plain }
        assertEquals(setOf("x2"), again.nowPrivate(pc, listOf("x1", "x2", "x3", "x1")))
        assertEquals("""{"mids":["x1","x2","x3"]}""", phone.calls.last { it.path == "/v1/renders/check" }.text)
        assertEquals(videos, again.folder)
        again.tidy()
        assertEquals(2, RenderLog(home) { Sealer.Plain }.all().size)
    }

    @Test fun `a save of what became private leaves the public screen and the phone's reach, and only VB Desk's own file is deleted`() {
        val q = queue(own = false)
        val first = saved(q, "Trip")
        val second = saved(q, "Trip")
        assertNull(q.toPhone(first.id))
        val hex = imports().single()
        assertTrue(Files.exists(store.resolve("render/$hex.mp4")))
        // The owner puts something of theirs in the first one's place.
        Files.move(first.file!!, videos.resolve("mine.mp4"))
        Files.write(first.file!!, byteArrayOf(7))
        // A third one is being made.
        act = { a -> if ("-map" in a) FakeProcess(holdMs = 60_000) else null }
        q.start(ask("Trip"))
        waitFor("going") { q.rows.value.first().state == RenderQueue.State.WORKING && files(videos).any { it.endsWith(".part") } }
        open()
        val pc = onMain { area.privateClient()!! }
        val none = q.nowPrivate(pc, client.phone.fp)
        assertTrue(none.isEmpty)
        assertEquals(3, q.rows.value.size)
        gone = "\"$mid\""
        val stale = q.nowPrivate(pc, client.phone.fp)
        assertEquals(listOf(second.file), stale.ours.map { it.file })
        assertEquals(listOf(first.file), stale.other.map { it.file })
        assertEquals("nothing of it on the public screen", emptyList<RenderQueue.Row>(), q.rows.value)
        assertNull(q.locate(hex))
        assertEquals("the copy for the phone is gone", emptyList<String>(), files(store))
        waitFor("stopped") { files(videos).none { it.endsWith(".part") } }
        for (e in stale.ours + stale.other) q.delete(e)
        assertEquals(listOf(first.file!!.fileName.toString(), "mine.mp4").sorted(), files(videos))
        assertEquals(listOf<Byte>(7), Files.readAllBytes(first.file!!).toList())
    }

    @Test fun `deleting a saved video takes back its copy for the phone`() {
        val q = queue(own = false)
        val r = saved(q)
        assertNull(q.toPhone(r.id))
        val hex = imports().single()
        assertEquals(RenderLog.Now.GONE, q.delete(log.all().single()))
        assertNull(q.locate(hex))
        assertEquals(emptyList<String>(), files(store) + files(videos))
    }

    /** A public save whose log runs [hook] just after the video's name is written down, before it gets it. */
    private fun savedWith(hook: (Path) -> Unit): Pair<RenderQueue, RenderLog> {
        phone.files[mid] = phone.privateFiles.getValue(mid)
        val wanted = videos.resolve("Trip.mp4")
        var done = false
        val sealer = object : Sealer by Sealer.Plain {
            override fun seal(plain: ByteArray): ByteArray { if (!done && "Trip.mp4" in String(plain)) { done = true; hook(wanted) }; return Sealer.Plain.seal(plain) }
        }
        val l = RenderLog(tmp.newFolder("hooked").toPath()) { sealer }.also { it.folder = videos }
        val q = RenderQueue(tools(false), l, { client }, { area }, { phone.features }, { store }).also { queue = it }
        q.start(ask("Trip"))
        waitFor("over") { row(q.rows.value).state !in setOf(RenderQueue.State.WAITING, RenderQueue.State.WORKING) }
        return q to l
    }

    @Test fun `a name taken at the last moment is left alone and another one is used`() {
        val (q, l) = savedWith { Files.write(it, byteArrayOf(7)) }
        val r = row(q.rows.value)
        assertEquals(RenderQueue.State.DONE, r.state)
        assertEquals(videos.resolve("Trip (2).mp4"), r.file)
        assertEquals(listOf<Byte>(7), Files.readAllBytes(videos.resolve("Trip.mp4")).toList())
        assertEquals("nothing says the other file is VB Desk's", listOf(r.file), l.all().map { it.file })
    }

    @Test fun `a save that never got its name isn't written down as one`() {
        val (q, l) = savedWith { Files.list(videos).use { f -> f.toList() }.forEach(Files::delete) }
        assertEquals(RenderQueue.State.FAILED, row(q.rows.value).state)
        assertEquals(emptyList<RenderLog.Entry>(), l.all())
        Files.write(videos.resolve("Trip.mp4"), byteArrayOf(7))
        assertEquals("not later either", emptyList<RenderLog.Entry>(), l.all())
    }

    @Test fun `what the phone never fetched is sent again as the same file, not twice, and not too soon`() {
        val q = queue(own = false)
        val r = saved(q)
        assertNull(q.toPhone(r.id))
        assertEquals(RenderQueue.State.SENDING, q.rows.value.single().state)
        assertTrue("asked just now" in q.toPhone(r.id)!!)
        clock += 50_000
        val hex = imports().single()
        assertEquals("render/$hex.mp4", q.locate(hex)) // still fetching
        clock += 50_000
        assertTrue("asked just now" in q.toPhone(r.id)!!)
        clock += RenderQueue.RESEND_MS
        assertNull(q.toPhone(r.id))
        assertEquals("the same id", listOf(hex, hex), imports())
        // The phone says no to the second: it may have the first. No new id, ever.
        clock += RenderQueue.RESEND_MS
        phone.extra.add(0) { c -> if (c.path == "/v1/jobs/import") StubPhone.Reply.error(404, "not_found") else null }
        assertTrue("already" in q.toPhone(r.id)!!)
        assertEquals("render/$hex.mp4", q.locate(hex))
        q.deleted(hex)
        assertEquals(RenderQueue.State.SENT, q.rows.value.single().state)
        assertEquals(listOf(hex, hex, hex), imports())
    }

    /** What the phone says when asked how an import goes; null: an older VB Player, which doesn't know the question. */
    @Volatile private var goes: String? = null
    private fun asked() = phone.calls.filter { it.path == "/v1/jobs/import/status" }
    private fun answering() = phone.extra.add(0) { c -> if (c.path == "/v1/jobs/import/status") goes?.let { StubPhone.Reply.json(200, it) } ?: StubPhone.Reply.error(404, "not_found") else null }

    @Test fun `what the phone couldn't take in is said, and sent again without being made again`() {
        answering()
        val q = queue(own = false)
        val r = saved(q, "Trip")
        assertNull(q.toPhone(r.id))
        val hex = imports().single()
        assertEquals("a public one is named", "Trip.mp4", J.parse(phone.calls.last { it.path == "/v1/jobs/import" }.text)!!.str("name"))
        q.askPhone()
        assertEquals("not while it was heard of just now", 0, asked().size)
        clock += RenderQueue.ASK_MS
        q.askPhone() // an older VB Player
        goes = """{"state":"fetching"}"""; q.askPhone()
        assertEquals(RenderQueue.State.SENDING, q.rows.value.single().state)
        val made = rec.argv.size
        for ((said, shown) in listOf(
            """{"state":"failed","reason":"room"}""" to "free space", """{"state":"failed","reason":"gone"}""" to "VB Desk", """{"state":"failed","reason":"unreachable"}""" to "connection",
            """{"state":"failed","reason":"bad"}""" to "read", """{"state":"failed","reason":"QQnew"}""" to "couldn't save", """{"state":"unknown"}""" to "closed",
        )) {
            goes = said
            q.askPhone()
            val x = q.rows.value.single()
            assertEquals(RenderQueue.State.FAILED, x.state)
            assertTrue(x.message, shown in x.message && "QQ" !in x.message)
            assertEquals("the saved video is still shown", r.file, x.file)
            q.again(x.id)
            waitFor("sent again") { q.rows.value.single().state == RenderQueue.State.SENDING }
            assertEquals("", q.rows.value.single().message)
            clock += RenderQueue.ASK_MS
        }
        assertEquals("the same id each time", List(7) { hex }, imports())
        assertEquals("nothing is made again", made, rec.argv.size)
        // The phone refuses: the row says so and can still be tried.
        goes = """{"state":"failed","reason":"room"}"""; q.askPhone()
        val no: (StubPhone.Call) -> StubPhone.Reply? = { c -> if (c.path == "/v1/jobs/import") StubPhone.Reply.error(503, "busy") else null }
        phone.extra.add(0, no)
        q.again(r.id)
        waitFor("said") { "take it again" in q.rows.value.single().message }
        assertEquals(RenderQueue.State.FAILED, q.rows.value.single().state)
        phone.extra.remove(no)
        q.again(r.id)
        waitFor("sent") { q.rows.value.single().state == RenderQueue.State.SENDING }
        // It has it, and its word that the copy may go got lost.
        clock += RenderQueue.ASK_MS
        goes = """{"state":"done"}"""; q.askPhone()
        assertEquals(RenderQueue.State.SENT, q.rows.value.single().state)
        assertNull(q.locate(hex))
        assertTrue(Files.exists(r.file!!))
    }

    @Test fun `a private one is asked about inside only, in the background, with no name`() {
        answering()
        val q = queue()
        open()
        onMain { q.startPrivate(ask("QQname")) }
        val rows = onMain { q.privateRenders()!!.rows }
        waitFor("made ${rows.value}") { row(rows.value).state == RenderQueue.State.DONE }
        assertNull(onMain { row(rows.value).id }.let { q.toPhone(it) })
        clock += RenderQueue.ASK_MS
        goes = """{"state":"failed","reason":"bad"}"""; q.askPhone()
        assertEquals(RenderQueue.State.FAILED, row(rows.value).state)
        assertEquals("1", asked().single().req.header("X-VB-Bg"))
        for (c in phone.calls.filter { it.path.startsWith("/v1/jobs/import") }) { assertEquals(setOf("fileId", "store", "area"), J.parse(c.text)!!.keys); assertEquals("private", J.parse(c.text)!!.str("area")) }
        val n = ids.size
        q.again(row(rows.value).id)
        waitFor("again") { row(rows.value).state == RenderQueue.State.SENDING }
        assertEquals("no new key", n, ids.size)
        onMain { area.dropClient(client, "lock") }
        clock += RenderQueue.ASK_MS
        q.askPhone()
        assertEquals("locked: nothing is asked", 1, asked().size)
    }

    @Test fun `sealed copies kept here are listed in an area that holds a video, and never under the decoy PIN`() {
        val x = "ab".repeat(16)
        Files.write(store.resolve("render/kept").also(Files::createDirectories).resolve("$x.vbv"), ByteArray(2_000_000))
        Files.write(store.resolve("render/kept/notes.txt"), byteArrayOf(1))
        val q = queue()
        q.readKept()
        open()
        onMain { q.readKept() }
        val kept = onMain { q.privateRenders()!!.kept }
        assertEquals(listOf(x), kept.value.map { it.id })
        onMain { area.lock("test") }
        assertEquals("gone with the lock", emptyList<RenderQueue.Kept>(), kept.value)
        assertFalse(q.deleteKept(x))
        // The decoy PIN, and then the real one with nothing in the area: the same, nothing.
        phone.realPin = "111111"; phone.decoyPin = "123456"
        onMain { area.openPad(); "123456".forEach { area.pad.press(it) }; area.submit() }
        waitFor("decoy") { onMain { area.isOpen && area.mirror?.rev == phone.emptyRev } }
        onMain { q.readKept() }
        assertEquals(emptyList<RenderQueue.Kept>(), onMain { q.privateRenders()!!.kept.value })
        assertFalse(onMain { q.deleteKept(x) })
        onMain { area.lock("test") }
        phone.realPin = "123456"; phone.decoyPin = "999999"
        phone.privateLibrary = phone.emptyPrivate; phone.privateRev = phone.emptyRev
        onMain { area.openPad(); "123456".forEach { area.pad.press(it) }; area.submit() }
        waitFor("empty") { onMain { area.isOpen && area.mirror?.rev == phone.emptyRev } }
        onMain { q.readKept() }
        assertEquals(emptyList<RenderQueue.Kept>(), onMain { q.privateRenders()!!.kept.value })
        onMain { area.lock("test") }
        phone.privateLibrary = library; phone.privateRev = "p1"
        open()
        onMain { q.readKept() }
        assertTrue(onMain { q.deleteKept(x) })
        assertEquals(listOf("render/kept/notes.txt"), files(store))
        assertEquals(emptyList<RenderQueue.Kept>(), onMain { q.privateRenders()!!.kept.value })
    }

    @Test fun `names Windows can't have are never used`() {
        assertEquals("_CON.mp4", RenderQueue.fileName("con").replace("_con", "_CON"))
        assertEquals("_nul.x.mp4", RenderQueue.fileName("nul.x"))
        assertEquals("concert.mp4", RenderQueue.fileName("concert"))
        for (n in listOf("..", "a/b\\c:d*?\"<>|", "x. . ", "", "é".repeat(400), "../../evil")) {
            val f = RenderQueue.fileName(n)
            assertTrue(f, f.endsWith(".mp4") && f.length > 4 && f.none { it in "/\\:*?\"<>|" || it < ' ' } && !f.removeSuffix(".mp4").endsWith('.') && f.length <= 160)
        }
    }

    @Test fun `the phone's own jobs, asked for and listed by area`() {
        phone.extra += { c ->
            when {
                c.path == "/v1/jobs" && c.method == "POST" -> StubPhone.Reply.json(200, """{"jobId":"j1","state":"needs_phone"}""")
                c.path == "/v1/jobs" -> StubPhone.Reply.json(200, """{"jobs":[{"jobId":"j1","kind":"edit","name":"N","area":"public","state":"running","progress":40},{"jobId":"j2","name":"S","area":"private","state":"done","progress":100},{"jobId":"../x","area":"public"}]}""")
                c.path == "/v1/jobs/j1/cancel" -> StubPhone.Reply.json(200, "{}")
                else -> null
            }
        }
        val j = PhoneJobs { client }
        assertNull(j.start(PhoneJobs.What.OfEdit("e1"), JobOptions(720, ExportPlan.SMALL)))
        assertEquals("""{"v":1,"area":"public","kind":"edit","editId":"e1","options":{"size":720,"quality":"small","gif":false}}""", phone.calls.last().text)
        assertEquals(listOf("j1"), j.list().map { it.id })
        assertEquals("Saving on the phone, 40%", j.list().single().said)
        j.cancel("j1")
        assertEquals("/v1/jobs/j1/cancel", phone.calls.last().path)
        val n = phone.calls.size
        j.cancel("../../v1/lock")
        assertEquals(n, phone.calls.size)
    }

    /** Gives [first], then hangs until closed. */
    private class Hang(first: ByteArray) : InputStream() {
        private val s = ByteArrayInputStream(first)
        @Volatile private var over = false
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = s.read(b, off, len)
            if (n > 0) return n
            while (!over) Thread.sleep(5)
            return -1
        }
        override fun close() { over = true }
    }
}
