package app.videobrowser.desk.background

import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PairedPhone
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.StubPhone
import app.videobrowser.desk.store.BackupStore
import app.videobrowser.desk.store.BlobStore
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
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 💾 BackupWorker against a [StubPhone] that plays the phone's side of ROADMAP-5 §3.3. */
class BackupWorkerTest {
    private val me = DesktopIdentity.create()
    private val dir = Files.createTempDirectory("vbdesk-bw")
    private val home = dir.resolve("home")
    private val base = dir.resolve("Store")
    private val seg = 64 * 1024
    private val filler = 3
    private var clock = 1_700_000_000_000L
    @Volatile private var free = Long.MAX_VALUE
    private val env = ConcurrentHashMap<String, String>()
    private val sync = SyncFolders({ env[it] }, dir.resolve("user"), { emptyList() })
    private val closing = ArrayList<AutoCloseable>()

    @After fun tearDown() { closing.asReversed().forEach { it.close() }; dir.toFile().deleteRecursively() }

    /** The phone: what it offers, what it counts as verified, what it committed. */
    private inner class Phone(val stub: StubPhone = StubPhone()) {
        val files = ConcurrentHashMap<String, ByteArray>()
        var plan: String? = null
        val verified: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val stored = CopyOnWriteArrayList<JsonObject>()
        val inventories = CopyOnWriteArrayList<JsonObject>()
        val commits = CopyOnWriteArrayList<JsonObject>()
        var notStore = false
        /** Answers to a commit before the usual one ("lost" drops the connection after committing). */
        val commitScript = ArrayDeque<Any>()
        val refuse: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val puts = ConcurrentHashMap<String, StubPhone.Call>()
        lateinit var client: PhoneClient
        private var parts: Map<String, List<String>> = emptyMap()

        init {
            stub.paired += me.fingerprintHex
            stub.features = stub.features + listOf("events", "put", "sealed", "backup")
            stub.extra += ::serve
            client = PhoneClient(me, stub.phone(), { _: InetAddress -> true })
            closing += stub; closing += client
        }

        private fun serve(c: StubPhone.Call): StubPhone.Reply? = when {
            c.path == "/v1/backup/plan" -> plan?.takeIf { it.contains("\"${c.query("setId")}\"") }?.let { StubPhone.Reply.json(200, it) } ?: StubPhone.Reply.error(404, "not_found")
            c.path == "/v1/backup/records" -> StubPhone.Reply(200, files.getValue("records"))
            c.path.startsWith("/v1/sealed/") -> files[c.path.removePrefix("/v1/sealed/")]?.let { StubPhone.Reply(200, it) } ?: StubPhone.Reply.error(404, "not_found")
            c.path == "/v1/stored" -> {
                val o = J.parse(c.text)!!
                stored += o
                val id = o.str("fileId")
                val want = files[id] ?: files.getValue("records")
                if (o.str("error").isNotEmpty()) StubPhone.Reply(204)
                else if (o.str("sha256") != listHash(want)) StubPhone.Reply.error(409, "conflict")
                else { if (id !in refuse) verified += id; StubPhone.Reply.json(200, """{"ok":true}""") }
            }
            c.path == "/v1/backup/commit" -> {
                val o = J.parse(c.text)!!
                commits += o
                when (val x = commitScript.removeFirstOrNull()) {
                    is Int -> StubPhone.Reply.error(x, if (x == 409) "conflict" else "x")
                    "lost" -> StubPhone.Reply(200, "{".toByteArray(), listOf("Content-Length" to "50"), close = true)
                    else -> {
                        val ids = parts[if (o.str("part") == "private") o.str("chainId") else o.str("setId")]
                        if (ids == null) StubPhone.Reply.error(404, "not_found")
                        else if (verified.containsAll(ids)) StubPhone.Reply.json(200, """{"ok":true,"keep":3}""")
                        else StubPhone.Reply.error(409, "conflict")
                    }
                }
            }
            c.path == "/v1/backup/inventory" -> if (notStore) StubPhone.Reply.error(409, "not_store") else { inventories += J.parse(c.text)!!; StubPhone.Reply(204) }
            c.path.startsWith("/v1/put/") -> { puts[c.path.removePrefix("/v1/put/")] = c; StubPhone.Reply(204) }
            c.path.startsWith("/v1/verify/") -> StubPhone.Reply.error(409, "conflict")
            else -> null
        }

        /** A plan with these segments (true: said to be here already). */
        fun offer(setId: String, chainId: String? = null, segs: List<Pair<String, Boolean>> = emptyList(), text: String = """{"set":"$setId"}"""): String {
            val rec = id(); val sealed = id()
            files["records"] = text.toByteArray()
            files[sealed] = ByteArray(5000) { (it * 7).toByte() }
            for ((s, _) in segs) files.getOrPut(s) { ByteArray(seg) { (it + s.hashCode()).toByte() } }
            val chain = chainId?.let { ""","chain":{"chainId":"$it","segments":[${segs.joinToString(",") { (s, r) -> """{"segId":"$s","reuse":$r}""" }}]}""" }.orEmpty()
            plan = """{"setId":"$setId","created":${clock},"keep":3,"records":{"fileId":"$rec","size":${files["records"]!!.size},"sha256":"${listHash(files["records"]!!)}"},"sealedRecords":{"fileId":"$sealed","size":5000}$chain}"""
            parts = parts + (setId to listOf(rec, sealed)) + (chainId?.let { mapOf(it to segs.map { s -> s.first }) } ?: emptyMap())
            return rec
        }
    }

    private var ids = 0
    private fun id() = TransferMath.hex(MessageDigest.getInstance("SHA-256").digest(byteArrayOf((++ids).toByte())).copyOf(16))
    private fun listHash(b: ByteArray): String = TransferMath.listHashHex(listOf(MessageDigest.getInstance("SHA-256").digest(b)))

    private inner class Desk(val p: Phone, sealer: Sealer = Sealer.Plain) {
        var phone: PairedPhone? = p.stub.phone()
        val views = CopyOnWriteArrayList<BackupWorker.View>()
        val w = BackupWorker(
            home, { p.client }, { phone }, { sealer }, sync, StoreSettings(home, base), { clock }, { clock += it },
            { BlobStore.open(it, freeSpace = { free }) }, seg.toLong(), filler, commitWaitMs = 60_000, quietly = { it() },
        ).also { closing += it }
        val root: Path get() = base.resolve(p.stub.phone().fp.take(16))
        fun segs(): Set<String> = root.resolve("backup/seg").toFile().list().orEmpty().toSet()
    }

    @Test fun `a night's backup is fetched, committed and listed, and the folder is filled`() {
        val p = Phone(); val d = Desk(p)
        val a = id()
        val rec = p.offer("setnumber1", "chain-one", listOf(a to false))
        d.w.run("setnumber1")
        assertEquals(listOf("public", "private"), p.commits.map { it.str("part") })
        assertEquals("chain-one", p.commits.last().str("chainId"))
        assertEquals("""{"set":"setnumber1"}""", Files.readString(d.root.resolve("backup/records/latest.json")))
        assertEquals(filler, d.segs().size)
        assertTrue("$a.seg" in d.segs())
        assertEquals(listOf(BackupWorker.Line("setnumber1", clock)), d.w.view.value.sets.map { it.copy(created = clock) })
        // The inventory after each commit, with the hash as the phone gave it.
        assertEquals(2, p.inventories.size)
        val s = p.inventories.last().arr("sets").single() as JsonObject
        assertEquals(rec, s.obj("records")!!.str("fileId"))
        assertEquals(listHash(p.files["records"]!!), s.obj("records")!!.str("sha256"))
        assertTrue(p.inventories.last().long("freeBytes") > 0)
        // Every request was marked as nobody watching.
        assertTrue(p.stub.calls.all { it.header("X-VB-Bg") == "1" })
    }

    @Test fun `a segment said to be here isn't fetched, and one that isn't is`() {
        val p = Phone(); val d = Desk(p)
        val (a, b) = listOf(id(), id())
        p.offer("setnumber1", "chain-one", listOf(a to false))
        d.w.run("setnumber1")
        val before = p.stub.calls.size
        p.offer("setnumber2", "chain-two", listOf(a to true, b to true))
        d.w.run("setnumber2")
        val asked = p.stub.calls.drop(before).map { it.path }
        assertFalse("/v1/sealed/$a" in asked)
        assertTrue("/v1/sealed/$b" in asked)
        assertEquals(filler, d.segs().size)
    }

    @Test fun `the public part commits while the private chain can't, and the screen shows the same as without one`() {
        fun night(chain: Boolean): Triple<List<BackupWorker.View>, Int, Boolean> {
            dir.resolve("Store").toFile().deleteRecursively()
            val p = Phone(); val d = Desk(p)
            if (chain) { p.offer("setnumber1", "chain-one", List(5) { id() to false }); for (k in p.files.keys.filter { it != "records" && p.files[it]!!.size == seg }) p.files.remove(k) }
            else p.offer("setnumber1")
            val seen = CopyOnWriteArrayList<BackupWorker.View>()
            d.w.run("setnumber1")
            seen += d.w.view.value
            val out = Triple(seen.toList(), d.segs().size, p.commits.any { it.str("part") == "private" })
            d.w.close()
            return out
        }
        clock = 1_700_000_000_000L
        val without = night(false)
        clock = 1_700_000_000_000L
        val with = night(true)
        assertEquals(without.first, with.first)
        assertEquals(without.second, with.second)
        assertFalse(with.third)
        assertEquals(1, with.first.single().sets.size)
    }

    @Test fun `a commit waits for the phone's checks`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1")
        p.commitScript.addAll(listOf(409, 409, 503))
        d.w.run("setnumber1")
        assertEquals(4, p.commits.size)
        assertEquals(1, d.w.view.value.sets.size)
    }

    @Test fun `a file whose check the phone refused is fetched again, and an older backup's stays`() {
        val p = Phone(); val d = Desk(p)
        val old = id()
        p.offer("setnumber0", "chain-old", listOf(old to false))
        d.w.run("setnumber0")
        val a = id()
        p.offer("setnumber1", "chain-one", listOf(a to false))
        p.refuse += a
        // The phone's challenge fails while the commit waits.
        var asked = 0
        p.stub.extra.add(0) { c ->
            if (c.path == "/v1/backup/commit" && c.text.contains("chain-one") && asked++ == 0) {
                for (f in listOf(a, old)) d.w.verify(Mailbox.Event(1, "verify", 0, J.parse("""{"reqId":"${DeskMath.b64u(ByteArray(16))}","fileId":"$f","store":"backup","nonce":"AQID","ranges":[[0,10]]}""")!!))
                p.refuse.clear()
            }
            null
        }
        d.w.run("setnumber1")
        assertEquals(2, p.stub.calls.count { it.path == "/v1/sealed/$a" })
        assertEquals(1, p.stub.calls.count { it.path == "/v1/sealed/$old" })
        assertTrue("$old.seg" in d.segs() && "$a.seg" in d.segs())
        assertEquals("private", p.commits.last().str("part"))
        assertEquals(filler, d.segs().size)
    }

    @Test fun `a commit never answered is asked again in the next window`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1")
        repeat(3) { p.commitScript.addLast("lost") }
        d.w.run("setnumber1")
        assertEquals(0, d.w.view.value.sets.size)
        p.offer("setnumber2")
        d.w.run("setnumber2")
        assertEquals(listOf("setnumber2", "setnumber1"), d.w.view.value.sets.map { it.setId })
    }

    @Test fun `a full PC says so for the public part`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1")
        free = 0
        d.w.run("setnumber1")
        assertEquals("pc_full", p.stored.single().str("error"))
        assertTrue(p.commits.isEmpty())
        assertEquals(BackupWorker.Trouble.FULL, d.w.view.value.trouble)
        free = Long.MAX_VALUE
        p.offer("setnumber2")
        d.w.run("setnumber2")
        assertEquals(BackupWorker.Trouble.NONE, d.w.view.value.trouble)
    }

    @Test fun `with the disk full, filler makes room for the phone's segments one for one`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1")
        d.w.run("setnumber1")
        assertEquals(filler, d.segs().size)
        val (a, b) = listOf(id(), id())
        p.offer("setnumber2", "chain-one", listOf(a to false, b to false))
        // Room for the small files, and for a segment only when filler went.
        d.w.close()
        val full = BackupWorker(
            home, { p.client }, { d.phone }, { Sealer.Plain }, sync, StoreSettings(home, base), { clock }, { clock += it },
            { r -> BlobStore.open(r, freeSpace = { BlobStore.MIN_FREE + 10_000 + (filler - d.segs().count { it.endsWith(".seg") }) * seg.toLong() }) },
            seg.toLong(), filler, 60_000, { it() },
        ).also { closing += it }
        full.run("setnumber2")
        assertTrue("$a.seg" in d.segs() && "$b.seg" in d.segs())
        assertEquals(filler, d.segs().size)
        assertEquals(BackupWorker.Trouble.NONE, full.view.value.trouble)
        assertTrue("the phone never hears of a full PC", p.stored.none { it.str("error").isNotEmpty() })
    }

    @Test fun `a folder that has become synced pauses backups, and nothing is asked of the phone`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1")
        d.w.run("setnumber1")
        env["OneDrive"] = base.toString()
        val before = p.stub.calls.size
        p.offer("setnumber2")
        d.w.run("setnumber2")
        assertEquals(before, p.stub.calls.size)
        assertEquals(BackupWorker.Trouble.SYNCED, d.w.view.value.trouble)
        d.w.start()
        assertEquals(BackupWorker.Trouble.SYNCED, d.w.view.value.trouble)
        env.clear()
        d.w.start()
        assertEquals(BackupWorker.Trouble.NONE, d.w.view.value.trouble)
    }

    @Test fun `a synced folder is refused when picked, and a plain one takes everything along`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1")
        d.w.run("setnumber1")
        env["OneDriveCommercial"] = dir.resolve("cloud").toString()
        d.w.pickFolder(dir.resolve("cloud/backups"))
        assertEquals(SyncFolders.REFUSED, d.w.view.value.notice)
        assertEquals(base.toString(), d.w.view.value.folder)
        val marked = Files.createDirectories(dir.resolve("box")); Files.createFile(marked.resolve(".dropbox"))
        d.w.pickFolder(marked)
        assertEquals(SyncFolders.REFUSED, d.w.view.value.notice)
        val other = dir.resolve("other")
        d.w.pickFolder(other)
        assertNull(d.w.view.value.notice)
        val now = other.resolve(BackupWorker.FOLDER)
        assertEquals(now.toString(), d.w.view.value.folder)
        assertEquals(listOf("setnumber1"), d.w.view.value.sets.map { it.setId })
        assertFalse(Files.exists(d.root))
        // Remembered for the next start.
        assertEquals(now, StoreSettings(home, base).base)
    }

    @Test fun `a phone that picked another PC gets nothing from this one`() {
        val p = Phone(); val d = Desk(p)
        d.w.run("setnumber1") // 404: no such plan
        assertFalse(Files.exists(d.root))
        assertTrue(p.commits.isEmpty())
        // An older phone isn't sent an inventory it doesn't know.
        p.stub.features = listOf("library")
        d.w.connected()
        assertTrue(p.inventories.isEmpty())
        p.stub.features = listOf("library", "backup")
        d.w.connected()
        assertEquals(0, p.inventories.single().arr("sets").size)
        assertFalse(Files.exists(d.root))
    }

    @Test fun `the owner deletes the newest backup and the phone hears of it`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1"); d.w.run("setnumber1")
        p.offer("setnumber2"); d.w.run("setnumber2")
        d.w.delete("setnumber2")
        val s = p.inventories.last().arr("sets").single() as JsonObject
        assertEquals("setnumber1", s.str("setId"))
        assertNull("no plain records are left to offer", s.obj("records"))
    }

    @Test fun `another phone reads a lost phone's backups once the owner allowed it here`() {
        val a = Phone(); val da = Desk(a)
        val sgm = id()
        val rec = a.offer("setnumber1", "chain-one", listOf(sgm to false))
        da.w.run("setnumber1")
        da.w.close()

        val b = Phone(); val db = Desk(b)
        fun ask(id: String): StubPhone.Call {
            val req = DeskMath.b64u(ByteArray(16) { (++ids).toByte() })
            db.w.fetch(Mailbox.Event(1, "fetch", 0, J.parse("""{"reqId":"$req","fileId":"$id","start":0,"end":${seg - 1},"store":"backup"}""")!!))
            return b.puts.getValue(req)
        }
        assertEquals("missing", ask(rec).header("X-VB-Error"))
        val o = db.w.others().single()
        assertEquals("VB-TEST", o.label)
        b.notStore = true
        db.w.adopt(o)
        assertTrue(db.w.view.value.notice!!.contains("pick this PC"))
        b.notStore = false
        db.w.list()
        val inv = b.inventories.last()
        assertEquals("VB-TEST", inv.obj("adopted")!!.str("label"))
        assertEquals("setnumber1", (inv.arr("sets").single() as JsonObject).str("setId"))
        assertEquals("VB-TEST", db.w.view.value.adopted)
        assertArrayEquals(a.files.getValue("records"), ask(rec).body)
        assertArrayEquals(a.files.getValue(sgm), ask(sgm).body)
        db.w.moveAdopted()
        assertEquals(listOf("setnumber1"), db.w.view.value.sets.map { it.setId })
        assertNull(db.w.view.value.adopted)
        assertArrayEquals(a.files.getValue(sgm), ask(sgm).body)
        assertFalse(Files.exists(da.root))
        assertNull(b.inventories.last().obj("adopted"))
    }

    @Test fun `another item's files in the same folder are served from its own place`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1"); d.w.run("setnumber1")
        val f = id()
        Files.createDirectories(d.root.resolve("offload")); Files.write(d.root.resolve("offload/$f.mp4"), byteArrayOf(1, 2, 3))
        d.w.serve("offload") { "offload/$it.mp4" }
        val req = DeskMath.b64u(ByteArray(16) { 3 })
        d.w.fetch(Mailbox.Event(1, "fetch", 0, J.parse("""{"reqId":"$req","fileId":"$f","start":0,"end":100,"store":"offload"}""")!!))
        assertArrayEquals(byteArrayOf(1, 2, 3), p.puts.getValue(req).body)
    }

    @Test fun `the mailbox drives it`() {
        val p = Phone(); val d = Desk(p)
        val ev = p.stub.serveEvents(StubPhone.StubEvents(waitMs = 300))
        p.offer("setnumber1")
        ev.queue(me.fingerprintHex, "backup.due", """{"setId":"setnumber1","keep":7}""")
        val finder = Finder({ _, _ -> true }, object : NetworkId.Platform { override fun current() = NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24) }, HomeNetwork(home, Sealer.Plain))
        val bg = Background(finder, autoPoll = false)
        d.w.register(bg)
        bg.attach(p.client, p.stub.phone())
        bg.reached(p.stub.phone())
        bg.tick()
        assertTrue(bg.mailbox!!.step())
        assertTrue(bg.mailbox!!.progress.settle())
        assertEquals(listOf("setnumber1"), d.w.view.value.sets.map { it.setId })
        bg.stop()
    }

    @Test fun `forgetting the phone lets its folder go and keeps the backups`() {
        val p = Phone(); val d = Desk(p)
        p.offer("setnumber1"); d.w.run("setnumber1")
        d.phone = null
        d.w.start()
        assertEquals(BackupWorker.View(), d.w.view.value)
        BlobStore.open(d.root).close() // its lock is free
        assertTrue(Files.exists(d.root.resolve("backup/records/latest.json")))
    }

    @Test fun `the filler is the store's own fixed amount`() {
        assertEquals(80, BackupStore.FILLER_SEGMENTS)
    }
}
