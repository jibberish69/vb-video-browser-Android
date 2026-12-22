package app.videobrowser.desk.background

import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PairedPhone
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.StubPhone
import app.videobrowser.desk.store.BlobStore
import app.videobrowser.desk.store.OffloadStore
import app.videobrowser.desk.store.StoreSettings
import app.videobrowser.desk.store.SyncFolders
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.transfer.core.TransferMath
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 📦 OffloadWorker against a [StubPhone] that plays the phone's side of ROADMAP-5 §13.3. */
class OffloadWorkerTest {
    private val me = DesktopIdentity.create()
    private val dir = Files.createTempDirectory("vbdesk-ow")
    private val home = dir.resolve("home")
    private val base = dir.resolve("Store")
    private var clock = 1_700_000_000_000L
    @Volatile private var free = Long.MAX_VALUE
    private val env = ConcurrentHashMap<String, String>()
    private val sync = SyncFolders({ env[it] }, dir.resolve("user"), { emptyList() })
    private val closing = ArrayList<AutoCloseable>()
    private var n = 0

    @After fun tearDown() { closing.asReversed().forEach { it.close() }; dir.toFile().deleteRecursively() }

    private class Video(val id: String, val mid: String, val bytes: ByteArray, val sha: String)

    private inner class Phone(val stub: StubPhone = StubPhone()) {
        val plan = CopyOnWriteArrayList<String>()
        val public = CopyOnWriteArrayList<Video>()
        val stored = CopyOnWriteArrayList<JsonObject>()
        val inventories = CopyOnWriteArrayList<JsonObject>()
        val puts = ConcurrentHashMap<String, StubPhone.Call>()
        val seen = CopyOnWriteArrayList<StubPhone.Call>()
        @Volatile var storedStatus = 200
        /** Only the store window is open: no library, no media (docs/DESK.md §8.7). */
        @Volatile var window = false
        private val files = ConcurrentHashMap<String, Video>()
        /** Answers for the file in place of the usual, once. */
        @Volatile var media: ((StubPhone.Call, ByteArray) -> StubPhone.Reply)? = null
        @Volatile var onStored: () -> Unit = {}
        val client: PhoneClient

        init {
            stub.paired += me.fingerprintHex
            stub.features = stub.features + listOf("events", "put", "sealed", "backup", "offload")
            stub.extra += ::serve
            client = PhoneClient(me, stub.phone(), { true })
            closing += stub; closing += client
        }

        private fun serve(c: StubPhone.Call): StubPhone.Reply? {
            seen += c
            return when {
                c.path == "/v1/offload/plan" -> StubPhone.Reply.json(200, """{"items":[${plan.joinToString(",")}]}""")
                window && (c.path == "/v1/library" || c.path.startsWith("/v1/media/")) -> StubPhone.Reply.error(404, "not_found")
                c.path == "/v1/library" -> StubPhone.Reply.json(200, """{"area":"public","rev":"r","videos":[${public.joinToString(",") { """{"mid":"${it.mid}","name":"x","size":${it.bytes.size}}""" }}]}""")
                c.path == "/v1/stored" -> { onStored(); stored += J.parse(c.text)!!; if (storedStatus == 200) StubPhone.Reply.json(200, """{"ok":true}""") else StubPhone.Reply.error(storedStatus, "conflict") }
                c.path == "/v1/offload/inventory" -> { inventories += J.parse(c.text)!!; StubPhone.Reply(204) }
                c.path.startsWith("/v1/put/") -> { puts[c.path.removePrefix("/v1/put/")] = c; StubPhone.Reply(204) }
                c.path.startsWith("/v1/verify/") -> { puts[c.path.removePrefix("/v1/verify/")] = c; StubPhone.Reply(204) }
                c.path.startsWith("/v1/offload/file/") -> {
                    val b = files.getValue(c.path.removePrefix("/v1/offload/file/")).let { stub.files.getValue(it.mid) }
                    val from = c.header("Range")?.let { Regex("bytes=(\\d+)-").matchEntire(it)!!.groupValues[1].toInt() }
                    media?.let { m -> media = null; m(c, b) } ?: if (from == null) StubPhone.Reply(200, b) else StubPhone.Reply(206, b.copyOfRange(from, b.size))
                }
                else -> null
            }
        }

        fun offer(size: Int = 2_500_000, listed: Boolean = true, planned: Boolean = true): Video {
            val i = ++n
            val b = ByteArray(size) { (it * 13 + i + (it shr 10)).toByte() }
            val v = Video(TransferMath.hex(ByteArray(16) { (i * 7 + it).toByte() }), DeskMath.b64u(ByteArray(16) { (i * 5 + it).toByte() }), b,
                TransferMath.listHashHex(b.toList().chunked(1 shl 20).map { TransferMath.sliceHash(it.toByteArray()) }))
            stub.files[v.mid] = b
            files[v.id] = v
            if (listed) public += v
            if (planned) plan += json(v)
            return v
        }

        fun json(v: Video, kind: String = "plain", area: String? = "public") =
            """{"fileId":"${v.id}","kind":"$kind",${area?.let { "\"area\":\"$it\"," }.orEmpty()}"mid":"${v.mid}","size":${v.bytes.size},"sha256":"${v.sha}"}"""

        fun states(): Map<String, String> = inventories.last().arr("files").map { it as JsonObject }.associate { it.str("fileId") to it.str("state") }
        fun media() = seen.filter { it.path.startsWith("/v1/offload/file/") || it.path.startsWith("/v1/media/") }
    }

    private inner class Desk(val p: Phone, val client: PhoneClient = p.client) {
        var phone: PairedPhone? = p.stub.phone()
        val b = BackupWorker(
            home, { client }, { phone }, { Sealer.Plain }, sync, StoreSettings(home, base), { clock }, { clock += it },
            { BlobStore.open(it, freeSpace = { free }) }, 64L * 1024, 2, rename = { a, c -> Files.move(a, c, StandardCopyOption.ATOMIC_MOVE) }, quietly = { it() },
        ).also { closing += it }
        val w = OffloadWorker(home, { client }, { phone }, b, sync, { clock }, { clock += it }, quietly = { it() }).also { closing += it }
        val off: Path get() = base.resolve(p.stub.phone().fp.take(16)).resolve("offload")
        fun file(v: Video) = off.resolve("${v.id}.mp4")
        fun close() { w.close(); b.close() }
    }

    private fun fetch(d: Desk, v: Video, start: Long, end: Long, req: Int): StubPhone.Call {
        val id = DeskMath.b64u(ByteArray(16) { req.toByte() })
        d.b.fetch(Mailbox.Event(1, "fetch", 0, J.parse("""{"reqId":"$id","fileId":"${v.id}","start":$start,"end":$end,"store":"offload"}""")!!))
        return d.p.puts.getValue(id)
    }

    @Test fun `the plan's videos come, and each is said to be stored only when it is safe here`() {
        val p = Phone(); val d = Desk(p); val a = p.offer(); val b = p.offer(700)
        var whole = 0
        p.onStored = { if (Files.exists(d.off.resolve("index/${listOf(a, b)[whole].id}.json")) && Files.readAllBytes(d.file(listOf(a, b)[whole])).contentEquals(listOf(a, b)[whole].bytes)) whole++ }
        d.w.window()
        assertEquals(2, whole)
        assertEquals(listOf(a.id to a.sha, b.id to b.sha), p.stored.map { it.str("fileId") to it.str("sha256") })
        assertEquals("offload", p.stored.first().str("store"))
        assertTrue("never keeps a scope open", p.seen.filter { it.path != "/v1/hello" }.all { it.header("X-VB-Bg") == "1" })
        assertEquals(2, d.w.view.value.videos.size)
        assertEquals(0, d.w.view.value.coming)
        p.onStored = {}
        // The next window tells the list first; what is still in the plan is read again, not fetched again.
        d.w.window()
        assertEquals(mapOf(a.id to "ok", b.id to "ok"), p.states())
        assertEquals(2, p.media().size)
        assertEquals(4, p.stored.size)
    }

    @Test fun `what isn't declared public is refused, also inside an open private area`() {
        val p = Phone(); val d = Desk(p)
        val seg = p.offer(planned = false).also { p.plan += p.json(it, kind = "segment") }
        val silent = p.offer(planned = false).also { p.plan += p.json(it, area = null) }
        // Said to be public, and served, but not in the public library.
        val hidden = p.offer(listed = false)
        p.stub.scopes[me.fingerprintHex] = StubPhone.Scope.REAL
        d.w.window()
        assertEquals(emptyList<StubPhone.Call>(), p.media())
        assertEquals(setOf(seg.id, silent.id, hidden.id), p.stored.map { it.str("fileId") }.toSet())
        assertTrue(p.stored.all { it.str("error") == "failed" })
        assertFalse(Files.exists(d.off))
        assertEquals(OffloadWorker.View().copy(folder = d.off.toString(), paired = true), d.w.view.value)
    }

    @Test fun `it works in the phone's store window too, which has no library`() {
        val p = Phone(); p.window = true; val d = Desk(p); val v = p.offer(3000)
        val bad = p.offer(planned = false).also { p.plan += p.json(it, area = "private") }
        d.w.window()
        assertArrayEquals(v.bytes, Files.readAllBytes(d.file(v)))
        assertFalse(Files.exists(d.file(bad)))
        assertEquals(1, p.media().size)
    }

    @Test fun `a phone that doesn't know of it is asked for nothing`() {
        val p = Phone(); p.stub.features = p.stub.features - "offload"; p.offer()
        Desk(p).w.window()
        assertTrue(p.seen.none { "offload" in it.path || it.path.startsWith("/v1/media") })
    }

    @Test fun `a connection that drops goes on where it was`() {
        val p = Phone(); val d = Desk(p); val v = p.offer()
        p.media = { _, b -> StubPhone.Reply(200, b.copyOf(1_300_000), listOf("Content-Length" to "${b.size}"), close = true) }
        d.w.window()
        assertEquals(listOf(null, "bytes=1048576-"), p.media().map { it.header("Range") })
        assertArrayEquals(v.bytes, Files.readAllBytes(d.file(v)))
        assertEquals(v.sha, p.stored.single().str("sha256"))
    }

    @Test fun `bytes that aren't what the phone said are never stored`() {
        val p = Phone(); val d = Desk(p); val v = p.offer()
        p.stub.files[v.mid] = v.bytes.copyOf().also { it[2_000_000] = 1 }
        d.w.window()
        assertEquals(3, p.media().size)
        assertEquals("failed", p.stored.single().str("error"))
        assertFalse(Files.exists(d.file(v)))
    }

    @Test fun `whatever the phone answers to stored, the video stays`() {
        for (status in listOf(409, 404, 500)) {
            val p = Phone(); val d = Desk(p); val v = p.offer()
            p.storedStatus = status
            d.w.window(); d.w.window()
            assertArrayEquals(v.bytes, Files.readAllBytes(d.file(v)))
            assertEquals(1, p.media().size)
        }
    }

    @Test fun `a full disk is said to the phone and on the screen`() {
        val p = Phone(); val d = Desk(p); p.offer()
        free = 1000
        d.w.window()
        assertEquals("pc_full", p.stored.single().str("error"))
        assertEquals(OffloadWorker.Trouble.FULL, d.w.view.value.trouble)
        free = Long.MAX_VALUE
        d.w.window()
        assertEquals(OffloadWorker.Trouble.NONE, d.w.view.value.trouble)
    }

    @Test fun `a synced folder takes no more, and still gives back what it has`() {
        val p = Phone(); val d = Desk(p); val v = p.offer(3000); d.w.window()
        env["OneDrive"] = dir.toString()
        p.offer(); d.w.window()
        assertEquals(1, p.media().size)
        assertEquals(OffloadWorker.Trouble.SYNCED, d.w.view.value.trouble)
        assertArrayEquals(v.bytes, fetch(d, v, 0, 8_000_000, 1).body)
    }

    @Test fun `ranges and whole files go to their own phone only`() {
        val p = Phone(); val d = Desk(p); val v = p.offer(); d.w.window()
        val r = fetch(d, v, 1_234_567, 1_234_999, 1)
        assertArrayEquals(v.bytes.copyOfRange(1_234_567, 1_235_000), r.body)
        assertEquals("${v.bytes.size}", r.header("X-VB-Total"))
        assertArrayEquals(v.bytes, fetch(d, v, 0, (8L shl 20) - 1, 2).body)
        // Its challenge, read again from the disk.
        val req = DeskMath.b64u(ByteArray(16) { 9 }); val nonce = ByteArray(16) { 4 }
        d.b.verify(Mailbox.Event(2, "verify", 0, J.parse("""{"reqId":"$req","fileId":"${v.id}","store":"offload","nonce":"${DeskMath.b64u(nonce)}","ranges":[[5,99]]}""")!!))
        val o = J.parse(p.puts.getValue(req).text)!!
        assertEquals(v.sha, o.str("sha256"))
        assertEquals("\"${TransferMath.challengeHash(nonce, v.bytes, 5, 95)}\"", o.arr("ranges").single().toString())
        d.close()
        val other = Phone(); val e = Desk(other)
        assertNull(e.w.locate(v.id))
        val no = fetch(e, v, 0, 100, 3)
        assertEquals("missing", no.header("X-VB-Error")); assertEquals(0, no.body.size)
        e.w.deleted(v.id); e.w.window()
        assertEquals(emptyMap<String, String>(), other.states())
        assertEquals(1, e.w.view.value.others)
        assertArrayEquals(v.bytes, Files.readAllBytes(d.file(v)))
    }

    @Test fun `it goes when the phone asks for just that, and the phone sees that it went`() {
        val p = Phone(); val d = Desk(p); val a = p.offer(3000); val b = p.offer(3000); d.w.window()
        d.w.deleted(a.id)
        assertFalse(Files.exists(d.file(a)))
        assertEquals(mapOf(b.id to "ok"), p.states())
        d.w.deleted(""); d.w.deleted("offload")
        assertEquals(mapOf(b.id to "ok"), p.states())
    }

    @Test fun `damage and loss are found by the rounds, and told at once`() {
        val p = Phone(); val d = Desk(p); val a = p.offer(3000); val b = p.offer(3000); d.w.window(); p.plan.clear()
        assertFalse(d.w.tick())
        val before = p.inventories.size
        d.w.tick()
        assertEquals("no news, nothing sent", before, p.inventories.size)
        Files.write(d.file(a), a.bytes.copyOf().also { it[9] = 0; it[10] = 0 })
        Files.delete(d.file(b))
        clock += OffloadStore.CHECK_MS + 1000
        while (d.w.tick()) Unit
        assertEquals(mapOf(a.id to "damaged", b.id to "missing"), p.states())
        assertEquals(setOf("damaged", "missing"), d.w.view.value.videos.map { it.state }.toSet())
    }

    @Test fun `with the drive unplugged the videos are away, nothing new comes, and all is well when it's back`() {
        val p = Phone(); val d = Desk(p); val a = p.offer(3000); d.w.window(); d.close(); p.plan.clear()
        val drive = dir.resolve("drive"); Files.move(base, drive)
        val e = Desk(p); p.offer(3000); e.w.window()
        assertEquals(mapOf(a.id to "away"), p.states())
        assertEquals("false", p.inventories.last()["folder"].toString())
        assertEquals(1, p.media().size)
        assertFalse("no second folder is begun", Files.exists(base))
        e.w.deleted(a.id)
        assertEquals("not taken for deleted", mapOf(a.id to "away"), p.states())
        Files.move(drive, base)
        e.w.lookAgain()
        assertEquals("ok", e.w.view.value.videos.single { it.id == a.id }.state)
        assertEquals(2, p.media().size)
    }

    @Test fun `a drive that is gone for good is given up only by the owner, and may still come back`() {
        val p = Phone(); val d = Desk(p); val a = p.offer(3000); d.w.window(); d.close(); p.plan.clear()
        val drive = dir.resolve("drive"); Files.move(base, drive)
        val e = Desk(p); e.w.window(); e.w.giveUp()
        assertEquals(mapOf(a.id to "missing"), p.states())
        val b = p.offer(3000); e.w.window()
        assertArrayEquals(b.bytes, Files.readAllBytes(e.file(b)))
        Files.move(drive.resolve(e.off.parent.fileName).resolve("offload/${a.id}.mp4"), e.file(a))
        e.w.lookAgain(); e.w.tick()
        assertEquals("ok", e.w.view.value.videos.single { it.id == a.id }.state)
        // Or the phone lets go of a lost one.
        Files.delete(e.file(a)); e.w.deleted(a.id)
        assertEquals(mapOf(b.id to "ok"), p.states())
    }

    @Test fun `while another VB Desk has the folder nothing is said to be gone`() {
        val p = Phone(); val d = Desk(p); p.offer(3000); d.w.window()
        val sent = p.inventories.size
        val second = Desk(p); second.w.window()
        assertEquals(sent, p.inventories.size)
        assertTrue(second.w.view.value.folderTrouble.isNotEmpty())
        assertEquals("ok", second.w.view.value.videos.single().state)
    }

    @Test fun `the owner can move the folder while a video comes, and it goes on over there`() {
        val p = Phone(); val d = Desk(p); val a = p.offer(3000); d.w.window(); val v = p.offer()
        val to = dir.resolve("other")
        p.media = { _, b -> kotlin.concurrent.thread { d.b.pickFolder(to) }; Thread.sleep(300); StubPhone.Reply(200, b) }
        d.w.window()
        val until = System.nanoTime() + 10_000_000_000
        while (!Files.exists(to.resolve(BackupWorker.FOLDER)) && System.nanoTime() < until) Thread.sleep(20)
        d.w.window()
        val moved = to.resolve(BackupWorker.FOLDER).resolve(d.off.parent.fileName).resolve("offload")
        assertArrayEquals(a.bytes, Files.readAllBytes(moved.resolve("${a.id}.mp4")))
        assertArrayEquals(v.bytes, Files.readAllBytes(moved.resolve("${v.id}.mp4")))
        d.w.window()
        assertEquals(setOf("ok"), p.states().values.toSet())
    }

    @Test fun `work on a big file stops at once when the owner wants the folder moved`() {
        val p = Phone(); val d = Desk(p); p.offer(3000); d.w.window()
        val on = java.util.concurrent.CountDownLatch(1)
        val t = kotlin.concurrent.thread { d.b.using { _, go -> on.countDown(); while (go()) Thread.sleep(5) } }
        on.await()
        d.b.pickFolder(dir.resolve("other"))
        t.join(5_000); assertFalse(t.isAlive)
        assertNull(d.b.view.value.notice)
        assertTrue(Files.isDirectory(dir.resolve("other").resolve(BackupWorker.FOLDER).resolve(d.off.parent.fileName).resolve("offload")))
        assertEquals("ok", d.w.also { it.refresh(); it.lookAgain() }.view.value.videos.single().state)
    }

    @Test fun `the mailbox drives it`() {
        val p = Phone(); val d = Desk(p); val v = p.offer(3000)
        val ev = p.stub.serveEvents(StubPhone.StubEvents(waitMs = 300))
        ev.queue(me.fingerprintHex, "offload.due", "{}")
        val finder = Finder({ _, _ -> true }, object : NetworkId.Platform { override fun current() = NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24) }, HomeNetwork(home, Sealer.Plain))
        val bg = Background(finder, autoPoll = false)
        d.w.register(bg); bg.attach(p.client, p.stub.phone()); bg.reached(p.stub.phone()); bg.tick()
        assertTrue(bg.mailbox!!.step()); assertTrue(bg.mailbox!!.progress.settle())
        assertTrue(Files.exists(d.file(v)))
        bg.stop()
    }
}
