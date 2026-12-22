package app.videobrowser.desk.store

import app.videobrowser.desk.J
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.Sealer
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

/** A sealer whose output doesn't show what went in (as DPAPI's), and that can stop working. */
internal class FakeSealer(var broken: Boolean = false) : Sealer {
    override val suffix = ".sealed"
    override fun seal(plain: ByteArray): ByteArray { if (broken) throw Sealer.Broken("test"); return byteArrayOf(42) + ByteArray(plain.size) { (plain[it].toInt() xor 0x5a).toByte() } }
    override fun open(sealed: ByteArray): ByteArray {
        if (broken) throw Sealer.Broken("test")
        require(sealed.firstOrNull() == 42.toByte()) { "not sealed here" }
        return ByteArray(sealed.size - 1) { (sealed[it + 1].toInt() xor 0x5a).toByte() }
    }
}

/** 💾 BackupStore (ROADMAP-5 §3.4, §3.5): commits, retention, filler, crashes and a lost index. */
class BackupStoreTest {
    private val base = Files.createTempDirectory("vbdesk-backup")
    private val root = base.resolve("0123456789abcdef")
    private val sealer = FakeSealer()
    private var clock = 1_700_000_000_000L
    private var free = Long.MAX_VALUE
    private val seg = 64L * 1024
    private val filler = 4
    private var ids = 0
    private val open = ArrayList<BackupStore>()

    @After fun tearDown() { open.forEach { it.close() }; base.toFile().deleteRecursively() }

    private fun open(at: Path = root) = BackupStore(BlobStore.open(at, freeSpace = { free }), sealer, { clock }, seg, filler).also { open += it }
    private fun id() = TransferMath.hex(ByteArray(16).also { it[0] = (++ids).toByte(); it[1] = (ids shr 8).toByte(); it[15] = 1 })

    private fun plan(setId: String, chain: BackupPlan.Chain? = null, keep: Int = 3, masks: Boolean = true) =
        BackupPlan(setId, clock, keep, id(), 0, "", id(), 0, chain, masks)

    private fun chain(name: String, vararg segs: String) = BackupPlan.Chain(name, segs.map { BackupPlan.Segment(it, false, masked = true) })

    private fun put(s: BackupStore, rel: String, bytes: ByteArray) = s.blob.writer(rel, bytes.size.toLong()).use { it.write(bytes); it.commit() }

    private fun segment(s: BackupStore, id: String) { put(s, BackupStore.seg(id), ByteArray(seg.toInt()) { 9 }); s.landed(id) }

    /** One night's public part. */
    private fun night(s: BackupStore, setId: String, chain: BackupPlan.Chain? = null, keep: Int = 3, records: String = """{"n":"$setId"}""", masks: Boolean = true): BackupPlan {
        clock += 24 * 3_600_000L
        val p = plan(setId, chain, keep, masks)
        s.begin(p)
        put(s, BackupStore.sealed(p.sealedId), ByteArray(300) { 1 })
        put(s, BackupStore.next(p.recordsId), records.toByteArray())
        s.commitPublic(setId, keep)
        return p
    }

    private fun fill(s: BackupStore) { while (s.makeFiller()) Unit }
    private fun files(sub: String): Set<String> = root.resolve("backup").resolve(sub).toFile().list().orEmpty().toSet()
    private fun latest() = Files.readString(root.resolve("backup/records/latest.json"))

    @Test fun `the filler is 20 GiB`() {
        assertEquals(20L shl 30, BackupStore.FILLER_SEGMENTS * PackMath.SEGMENT)
    }

    @Test fun `the newest sets are kept, and latest json is replaced, never kept in versions`() {
        val s = open()
        val plans = (1..5).map { night(s, "setnumber$it") }
        assertEquals(listOf("setnumber5", "setnumber4", "setnumber3"), s.sets().map { it.setId })
        assertEquals("""{"n":"setnumber5"}""", latest())
        assertEquals(setOf("latest.json"), files("records"))
        assertEquals(plans.takeLast(3).map { "${it.sealedId}.vbv" }.toSet(), files("sealed"))
        // Only the newest records can be asked for; the older sets' sealed files can too.
        assertEquals(BackupStore.LATEST, s.locate(plans[4].recordsId))
        assertNull(s.locate(plans[3].recordsId))
        assertNotNull(s.locate(plans[3].sealedId))
        assertNull(s.locate(plans[0].sealedId))
    }

    @Test fun `a segment a kept set's chain lists stays, and one nothing lists goes`() {
        val s = open()
        val (a, b, c) = listOf(id(), id(), id())
        s.begin(plan("setnumber0", chain("chain-one", a, b)))
        segment(s, a); segment(s, b)
        s.commitPrivate("chain-one")
        night(s, "setnumber1") // its sealed records list chain-one's pieces
        s.begin(plan("setnumber2", chain("chain-two", b, c)))
        segment(s, c)
        s.commitPrivate("chain-two")
        assertTrue("setnumber1 still needs a", s.hasSegment(a))
        night(s, "setnumber3"); night(s, "setnumber4")
        assertTrue(s.hasSegment(a))
        night(s, "setnumber5") // keep 3: setnumber1 goes, chain-one with it
        assertFalse(s.hasSegment(a))
        assertTrue(s.hasSegment(b) && s.hasSegment(c))
    }

    @Test fun `the last chain stays though no set refers to it yet`() {
        val s = open()
        val a = id()
        night(s, "setnumber1", chain("chain-one", a))
        segment(s, a)
        s.commitPrivate("chain-one")
        s.gc()
        assertTrue(s.hasSegment(a))
    }

    @Test fun `what was never committed goes after 48 hours, not before`() {
        val s = open()
        val a = id()
        val p = plan("setnumber1", chain("chain-one", a))
        s.begin(p)
        put(s, BackupStore.sealed(p.sealedId), ByteArray(10))
        put(s, BackupStore.next(p.recordsId), "{}".toByteArray())
        segment(s, a)
        clock += BackupStore.REAP_MS - 1
        s.gc()
        assertTrue(s.hasSegment(a) && s.locate(p.sealedId) != null && s.locate(p.recordsId) != null)
        clock += 1
        s.gc()
        assertFalse(s.hasSegment(a))
        assertEquals(emptySet<String>(), files("sealed") + files("records"))
    }

    @Test fun `a chain that takes many windows lives as long as plans name it`() {
        val s = open()
        val a = id()
        repeat(5) { i ->
            night(s, "setnumber$i", chain("chain-one", a))
            if (i == 0) segment(s, a)
        }
        assertTrue(s.hasSegment(a))
    }

    @Test fun `a chain whose commit was never answered counts as committed`() {
        val s = open()
        val a = id()
        s.begin(plan("setnumber0", chain("chain-one", a)))
        segment(s, a)
        s.askedPrivate("chain-one", true)
        // The phone may have committed it: its next sealed records may list it.
        repeat(4) { night(s, "setnumber1$it") }
        clock += BackupStore.REAP_MS * 2
        s.gc()
        assertTrue(s.hasSegment(a))
        // Refused after all: it ages like any other.
        s.askedPrivate("chain-one", false)
        s.gc()
        assertTrue("the kept sets' plans were made while it might have been committed", s.hasSegment(a))
        repeat(3) { night(s, "setnumber2$it") }
        assertFalse(s.hasSegment(a))
    }

    @Test fun `videos moved off the phone are never touched`() {
        val s = open()
        val f = root.resolve("offload/keep.vbv")
        Files.createDirectories(f.parent); Files.write(f, byteArrayOf(1))
        repeat(6) { night(s, "setnumber$it", keep = 1) }
        clock += BackupStore.REAP_MS * 3
        s.gc(1)
        assertTrue(Files.exists(f))
    }

    @Test fun `a new plan drops the unfinished set and its plain records`() {
        val s = open()
        val p = plan("setnumber1")
        s.begin(p)
        put(s, BackupStore.next(p.recordsId), "{}".toByteArray())
        s.begin(plan("setnumber2"))
        assertEquals(emptySet<String>(), files("records"))
    }

    /* ---------- filler ---------- */

    @Test fun `the folder holds the fixed number of segments, with and without private video, until it passes them`() {
        val s = open()
        assertEquals("nothing before backups are set up", 0, s.fillerMissing())
        assertFalse(s.makeFiller())
        night(s, "setnumber1")
        fill(s)
        assertEquals(filler, files("seg").size)
        val real = List(6) { id() }
        s.begin(plan("setnumber2", chain("chain-one", *real.toTypedArray())))
        for ((i, r) in real.withIndex()) {
            segment(s, r)
            assertEquals(maxOf(filler, i + 1), files("seg").size)
        }
        s.commitPrivate("chain-one")
        // Private video goes again: what was over goes, and filler comes back up to the fixed amount.
        s.begin(plan("setnumber3", chain("chain-two", real[0])))
        s.commitPrivate("chain-two")
        repeat(4) { night(s, "setnumber4$it") }
        fill(s)
        assertEquals(filler, files("seg").size)
        assertTrue(s.hasSegment(real[0]) && !s.hasSegment(real[5]))
    }

    @Test fun `a segment of filler can't be told from the phone's by name, size, times or any plain file`() {
        val s = open()
        val a = id()
        night(s, "setnumber1", chain("chain-one", a))
        fill(s)
        clock += 9_000_000
        segment(s, a)
        s.commitPrivate("chain-one")
        night(s, "setnumber2")
        val dir = root.resolve("backup/seg")
        val seen = Files.list(dir).use { l -> l.map { f -> Triple(f.fileName.toString().length, Files.size(f), Files.getLastModifiedTime(f).toMillis()) }.toList() }
        assertEquals(filler, seen.size)
        assertEquals(1, seen.toSet().size)
        // Filler isn't zeros or a repeat: each has its own bytes.
        val heads = Files.list(dir).use { l -> l.map { TransferMath.hex(Files.readAllBytes(it).copyOf(16)) }.toList() }
        assertEquals(filler, heads.toSet().size)
        // No plain file says there is a chain, or which segments are the phone's.
        for (f in root.toFile().walk().filter { it.isFile && it.parentFile.name != "seg" }) {
            val t = String(f.readBytes(), Charsets.ISO_8859_1)
            assertFalse(f.name, t.contains(a) || t.contains("chain-one") || f.name.contains("chain"))
        }
    }

    /** What anyone at the PC can look for in a segment without a key: where `.vbv` files begin, and how far apart. */
    private fun heads(b: ByteArray): List<Int> = (0..b.size - 28).filter { at -> VaultCrypto.MAGIC.indices.all { b[at + it] == VaultCrypto.MAGIC[it] } && ByteBuffer.wrap(b).getInt(at + 20) == VaultCrypto.CHUNK }

    @Test fun `filler shows no clear header`() {
        val s = BackupStore(BlobStore.open(root), sealer, { clock }, seg, 20).also { open += it }
        night(s, "setnumber1")
        fill(s)
        val made = Files.list(root.resolve("backup/seg")).use { l -> l.map { Files.readAllBytes(it) }.toList() }
        assertEquals(20, made.size)
        assertEquals(0, made.sumOf { heads(it).size })
    }

    /* ---------- filler beside segments with clear headers (VB Player 4.22.0) ---------- */

    private val many = 20
    private fun big() = BackupStore(BlobStore.open(root), sealer, { clock }, seg, many).also { open += it }

    /** A segment from the phone that shows a header, or one of its random bytes. */
    private fun real(s: BackupStore, id: String, clear: Boolean) {
        val b = ByteArray(seg.toInt()).also { java.security.SecureRandom().nextBytes(it) }
        if (clear) VaultCrypto.header(ByteArray(16) { 3 }, 200).copyInto(b)
        put(s, BackupStore.seg(id), b); s.landed(id)
    }

    /** What someone with the disk sees: how many segments show headers, and how many don't. Never read by way of the index. */
    private fun look(): Pair<Int, Int> {
        val all = Files.list(root.resolve("backup/seg")).use { l -> l.map { Files.readAllBytes(it) }.toList() }
        // One fifth of made-up ones or so may begin with a file from another segment and show none.
        return all.count { heads(it).isNotEmpty() }.let { it to all.size - it }
    }

    /** A night of a phone from before the mask ([masks] false) or after it, then the filler. [segs] is its chain so far: id to clear. */
    private fun window(s: BackupStore, n: Int, masks: Boolean, name: String? = null, segs: List<Pair<String, Boolean>> = emptyList(), then: List<Pair<String, Boolean>>? = null) {
        val c = name?.let { BackupPlan.Chain(it, segs.map { (id, clear) -> BackupPlan.Segment(id, false, masked = masks && !clear) }) }
        night(s, "setnumber$n", c, masks = masks)
        if (c != null) { for ((id, clear) in segs) if (!s.hasSegment(id)) real(s, id, clear); s.commitPrivate(name) }
        // The new copies are committed beside the old ones, and then without them.
        if (then != null) { s.begin(plan("setnumber$n", BackupPlan.Chain("chain-then", then.map { BackupPlan.Segment(it.first, true, masked = !it.second) }))); s.commitPrivate("chain-then") }
        fill(s)
        assertEquals(maxOf(many, segs.size), files("seg").size)
    }

    /** The index as VB Desk 1.2.0 left it, which knew of no segment without headers. */
    private fun as120() {
        open.forEach { it.close() }
        val f = root.resolve("backup/index.bin.sealed")
        val o = String(sealer.open(Files.readAllBytes(f)))
        assertTrue(o, "\"fv\":2" in o)
        Files.write(f, sealer.seal(o.replace("\"fv\":2,", "").toByteArray()))
    }

    @Test fun `a new VB Desk with a phone on 4_22_0 keeps making filler that looks like its segments`() {
        val a = List(3) { id() }.map { it to true }
        var s = big()
        window(s, 1, masks = false)
        window(s, 2, masks = false, "chain-one", a)
        as120(); s = big()
        assertEquals("nothing is replaced as it starts", 0, s.fillerMissing())
        repeat(10) { window(s, 3 + it, masks = false, "chain-one", a) }
        val (with, _) = look()
        assertTrue("$with with headers can't be only the phone's 3", with > 8)
        // A segment of its own that comes, and one of filler made for it, look alike too.
        assertEquals(many, files("seg").size)
    }

    /** How many segments show headers, and how many are here, each night: [chains] is what the phone's chain is from the night after it was updated (null: no private area). */
    private fun nights(first: List<Pair<String, Boolean>>?, chains: (Int) -> List<Pair<String, Boolean>>?): List<Pair<Int, Int>> {
        open.forEach { it.close() }; root.toFile().deleteRecursively()
        var s = big()
        repeat(4) { window(s, it, masks = false, first?.let { "chain-one" }, first.orEmpty()) }
        as120(); s = big()
        return (4..16).map { n ->
            val c = chains(n - 4)
            window(s, n, masks = true, c?.let { "chain-night$n" }, c.orEmpty())
            if (n % 3 == 0) { s.close(); s = big() }
            val all = files("seg").map { it.removeSuffix(".seg") }.toSet()
            s.headsForTest(all) to all.size
        }
    }

    @Test fun `what shows after the phone's update is the same with and without private video, for good`() {
        val empty = nights(null) { null }
        assertTrue("$empty", empty.all { it.first in 1 until many })
        val old = List(8) { id() }.map { it to true }; val new = List(10) { id() }.map { it to false }
        // Its videos can't be read, or are only on the PC: they stay unmasked.
        assertEquals(empty, nights(old) { old })
        // Masked bit by bit, the old ones beside the new until the backups that need them are gone.
        assertEquals(empty, nights(old) { n -> old.drop(n) + new.take(n) })
        // All at once, and new videos after.
        assertEquals(empty, nights(old.take(3)) { n -> if (n == 0) old.take(3) + new.take(3) else new.take(minOf(n + 3, 10)) })
        // Nothing before, all since.
        assertEquals(empty, nights(emptyList()) { n -> new.take(n) })
    }

    @Test fun `a folder whose filler had headers once has some with them still, and one whose phone always masked has none`() {
        var s = big()
        window(s, 1, masks = false)
        repeat(8) { window(s, 2 + it, masks = true) }
        val (with, without) = look()
        assertTrue("$with, $without", with > 0 && without > 0)
        assertEquals(0, s.fillerMissing())
        s.close(); root.toFile().deleteRecursively(); s = big()
        repeat(5) { window(s, 1 + it, masks = true) }
        assertEquals(0 to many, look())
    }

    @Test fun `masked segments take the place of filler that looks like them, so neither kind changes in number`() {
        repeat(5) {
            root.toFile().deleteRecursively()
            var s = big()
            val old = List(2) { id() }.map { it to true }
            window(s, 1, masks = false, "chain-one", old)
            as120(); s = big()
            window(s, 2, masks = true, "chain-one", old)
            fun kinds() = Files.list(root.resolve("backup/seg")).use { l -> l.map { it.fileName.toString().removeSuffix(".seg") }.toList() }.let { all -> s.headsForTest(all.toSet()) }
            val was = kinds()
            window(s, 3, masks = true, "chain-two", old + listOf(id() to false, id() to false))
            assertEquals(was, kinds())
        }
    }

    @Test fun `with a phone that masks from the start no filler has headers`() {
        val s = big()
        window(s, 1, masks = true)
        window(s, 2, masks = true, "chain-one", List(3) { id() }.map { it to false })
        assertEquals(0 to many, look())
        assertEquals(0, s.fillerMissing())
    }

    @Test fun `a plan says what is masked, and 4_22_0's says nothing`() {
        val a = id(); val f = id()
        fun parse(top: String, seg: String) = BackupPlan.parse(J.parse("""{"setId":"setnumber1","created":1,"keep":3$top,"records":{"fileId":"$f","size":5,"sha256":""},"sealedRecords":{"fileId":"$f","size":5},"chain":{"chainId":"chain-one","segments":[{"segId":"$a","reuse":true$seg}]}}""")!!)!!
        parse("", "").let { assertFalse(it.masks || it.chain!!.segments.single().masked) }
        parse(""","masks":true""", ""","masked":true""").let { assertTrue(it.masks && it.chain!!.segments.single().masked) }
        parse(""","masks":true""", ""","masked":false""").let { assertTrue(it.masks && !it.chain!!.segments.single().masked) }
    }

    @Test fun `a segment that came just before a crash keeps no time of its own`() {
        val s = open()
        val a = id()
        night(s, "setnumber1", chain("chain-one", a))
        fill(s)
        put(s, BackupStore.seg(a), ByteArray(seg.toInt()) { 9 })   // and never landed()
        s.close()
        open()
        val times = Files.list(root.resolve("backup/seg")).use { l -> l.map { Files.getLastModifiedTime(it).toMillis() }.toList() }
        assertEquals(1, times.toSet().size)
    }

    @Test fun `the index's size says nothing about how much there is`() {
        val s = open()
        night(s, "setnumber1")
        val index = root.resolve("backup/index.bin.sealed")
        val empty = Files.size(index)
        s.begin(plan("setnumber2", chain("chain-one", *Array(500) { id() })))
        assertEquals(empty, Files.size(index))
    }

    @Test fun `a full disk stops the filler, and filler makes room for the phone's segment`() {
        val s = open()
        night(s, "setnumber1")
        s.makeFiller()
        free = BlobStore.MIN_FREE
        assertThrows(BlobStore.Full::class.java) { s.makeFiller() }
        assertEquals(filler - 1, s.fillerMissing())
        assertTrue(s.giveUpFiller())
        assertFalse(s.giveUpFiller())
        free = Long.MAX_VALUE
        fill(s)
        assertEquals(filler, files("seg").size)
    }

    @Test fun `filler left half made is made again`() {
        val s = open()
        night(s, "setnumber1")
        assertFalse(s.makeFiller { false })
        assertEquals(emptySet<String>(), files("seg"))
        s.close()
        val again = open()
        fill(again)
        assertEquals(filler, files("seg").size)
    }

    /* ---------- crashes ---------- */

    @Test fun `a crash between the set's descriptor and its plain records is finished at the next start`() {
        val s = open()
        val old = night(s, "setnumber1")
        val p = plan("setnumber2")
        s.begin(p)
        put(s, BackupStore.sealed(p.sealedId), ByteArray(10))
        put(s, BackupStore.next(p.recordsId), "new".toByteArray())
        val waiting = Files.readAllBytes(s.blob.path(BackupStore.next(p.recordsId)))
        val before = Files.readAllBytes(root.resolve("backup/index.bin.sealed"))
        s.commitPublic("setnumber2", 3)
        s.close()
        // As the crash left it: the descriptor there, latest.json the old one, the new one waiting.
        Files.write(root.resolve("backup/records/latest.json"), "old".toByteArray())
        Files.write(root.resolve(BackupStore.next(p.recordsId)), waiting)
        Files.write(root.resolve("backup/index.bin.sealed"), before)
        val t = open()
        assertEquals("new", latest())
        assertEquals(BackupStore.LATEST, t.locate(p.recordsId))
        assertNull(t.locate(old.recordsId))
    }

    @Test fun `a lost index deletes nothing until the backups from before are gone and a chain came since`() {
        val s = open()
        val (a, b) = listOf(id(), id())
        s.begin(plan("setnumber0", chain("chain-one", a)))
        segment(s, a)
        s.commitPrivate("chain-one")
        night(s, "setnumber1")
        s.close()
        Files.write(root.resolve("backup/index.bin.sealed"), byteArrayOf(1, 2, 3))
        val t = open()
        t.gc()
        clock += BackupStore.REAP_MS * 2
        t.gc()
        assertTrue(t.hasSegment(a))
        // Backups go on, with no new chain: the phone's last chain is still that one.
        repeat(4) { night(t, "setnumber2$it") }
        assertTrue(t.hasSegment(a))
        t.begin(plan("setnumber30", chain("chain-two", b)))
        segment(t, b)
        t.commitPrivate("chain-two")
        t.gc()
        assertFalse(t.hasSegment(a))
        assertTrue(t.hasSegment(b))
    }

    @Test fun `a key store that doesn't work now isn't a lost index`() {
        val s = open()
        night(s, "setnumber1")
        s.close()
        sealer.broken = true
        assertThrows(IOException::class.java) { open() }
        sealer.broken = false
        // (The failed open left the folder's lock with its BlobStore: the worker closes that.)
    }

    @Test fun `a set that can't be read stops every deletion`() {
        val s = open()
        val first = night(s, "setnumber1")
        Files.write(root.resolve("backup/sets/set-setnumber1.json"), byteArrayOf(0))
        repeat(4) { night(s, "setnumber2$it") }
        assertNotNull(s.locate(first.sealedId))
    }

    @Test fun `deleting the newest set takes the plain records along`() {
        val s = open()
        val one = night(s, "setnumber1")
        val two = night(s, "setnumber2")
        s.delete("setnumber2")
        assertFalse(Files.exists(root.resolve("backup/records/latest.json")))
        assertNull(s.locate(two.sealedId))
        assertNull(s.locate(two.recordsId))
        assertNotNull(s.locate(one.sealedId))
        assertFalse(s.hasLatest())
    }

    @Test fun `a set's descriptor says what the page lists and nothing about private things`() {
        val s = open()
        val a = id()
        s.begin(plan("setnumber0", chain("chain-one", a))); segment(s, a); s.commitPrivate("chain-one")
        // An id that starts with a dash is a good b64u id.
        val p = night(s, "-setnumber1")
        val o = J.parse(Files.readString(root.resolve("backup/sets/set--setnumber1.json")))!!
        assertEquals(setOf("v", "setId", "created", "keep", "n", "stored", "records", "sealedRecords"), o.keys)
        assertEquals(p.created, o.long("created"))
        assertEquals(p.recordsId, o.obj("records")!!.str("fileId"))
    }

    @Test fun `a plan with a bad id, a segment twice or records too large is refused`() {
        val a = id()
        fun parse(setId: String = "T0pXsetid", size: Long = 10, segs: String = """{"segId":"$a","reuse":false}""") = BackupPlan.parse(
            J.parse("""{"setId":"$setId","created":5,"keep":7,"records":{"fileId":"${id()}","size":$size,"sha256":"x"},"sealedRecords":{"fileId":"${id()}","size":262144},"chain":{"chainId":"Lm2chainid","segments":[$segs]}}""")!!,
        )
        assertEquals(a, parse()!!.chain!!.segments.single().segId)
        assertNull(parse(setId = "../../../x"))
        assertNull(parse(size = BackupPlan.MAX_RECORDS + 1))
        assertNull(parse(segs = """{"segId":"$a"},{"segId":"$a"}"""))
        assertNull(parse(segs = """{"segId":"../x"}"""))
    }

    /* ---------- another phone's folder ---------- */

    private val settings by lazy { StoreSettings(base.resolve("home"), base) }
    private val adopter by lazy { AdoptFolder(base.resolve("home"), settings, sealer) { clock } }
    private val fpA = "0123456789abcdef" + "0".repeat(48)
    private val fpB = "fedcba9876543210" + "0".repeat(48)

    @Test fun `the other phone is listed by name and date only, and its folder moves over`() {
        val s = open()
        val a = id()
        s.begin(plan("setnumber0", chain("chain-one", a))); segment(s, a); s.commitPrivate("chain-one")
        val p = night(s, "setnumber1")
        adopter.seen(fpA, "Pixel 7")
        s.close()
        assertEquals(emptyList<AdoptFolder.Other>(), adopter.others(fpA))
        val o = adopter.others(fpB).single()
        assertEquals("Pixel 7" to p.created, o.label to o.last)
        assertFalse(root.toFile().walk().filter { it.isFile }.any { String(it.readBytes(), Charsets.ISO_8859_1).contains("Pixel") })
        assertNull(adopter.active(fpB))
        adopter.adopt(fpB, o)
        assertEquals("Pixel 7", adopter.active(fpB)!!.label)
        assertNull("only the phone it was allowed for", adopter.active(fpA))
        adopter.move(fpB, "Pixel 9") { open(it) }
        assertFalse(Files.exists(root))
        assertNull(adopter.active(fpB))
        val t = open(base.resolve("fedcba9876543210"))
        assertEquals(listOf("setnumber1"), t.sets().map { it.setId })
        assertTrue(t.hasSegment(a))
    }

    @Test fun `a phone with backups of its own takes the old ones in, once it backed up after restoring`() {
        val s = open()
        val a = id()
        s.begin(plan("setnumber0", chain("chain-one", a))); segment(s, a); s.commitPrivate("chain-one")
        val p1 = night(s, "setnumber1"); night(s, "setnumber2", records = "old phone")
        val f = root.resolve("offload/seg.bin"); Files.createDirectories(f.parent); Files.write(f, byteArrayOf(7))
        fill(s)
        s.close()
        val mineDir = base.resolve("fedcba9876543210")
        val t = open(mineDir)
        night(t, "minenumber1", records = "empty phone")
        fill(t)
        t.close()
        adopter.adopt(fpB, adopter.others(fpB).single())
        // The old phone's plain records may be the only ones that open: not before a new backup.
        assertThrows(AdoptFolder.NotYet::class.java) { adopter.move(fpB, "Pixel 9") { open(it) } }
        assertEquals("old phone", latest())
        open.forEach { it.close() }
        // Backed up again overnight, but nothing was restored: still not.
        open(mineDir).also { night(it, "minenight01", records = "empty phone") }.close()
        assertThrows(AdoptFolder.NotYet::class.java) { adopter.move(fpB, "Pixel 9") { open(it) } }
        open.forEach { it.close() }
        // Restored while a window was open: the set it stores after has records from before.
        val during = open(mineDir)
        val p = plan("minenight02")
        during.begin(p)
        clock += 1000
        adopter.restored(fpB)
        clock += 1000
        put(during, BackupStore.sealed(p.sealedId), ByteArray(300) { 1 }); put(during, BackupStore.next(p.recordsId), "empty phone".toByteArray())
        during.commitPublic("minenight02", 3)
        during.close()
        assertThrows(AdoptFolder.NotYet::class.java) { adopter.move(fpB, "Pixel 9") { open(it) } }
        assertEquals("old phone", latest())
        open.forEach { it.close() }
        val again = open(mineDir)
        val own = id()
        again.begin(plan("minenumber2", chain("chain-two", own))); segment(again, own); again.commitPrivate("chain-two")
        night(again, "minenumber3", records = "restored phone")
        again.close()
        adopter.move(fpB, "Pixel 9") { open(it) }
        assertFalse(Files.exists(root))
        open.forEach { it.close() }
        val u = open(mineDir)
        assertEquals(listOf("minenumber3", "minenight02", "minenight01", "setnumber2", "setnumber1"), u.sets().map { it.setId })
        assertEquals("restored phone", Files.readString(mineDir.resolve("backup/records/latest.json")))
        u.gc()
        assertTrue(u.hasSegment(a) && u.hasSegment(own))
        assertNotNull(u.locate(p1.sealedId))
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(mineDir.resolve("offload/seg.bin")))
        // The next backup's retention lets the oldest go, chain and all.
        night(u, "minenumber4")
        assertEquals(listOf("minenumber4", "minenumber3", "minenight02"), u.sets().map { it.setId })
        assertFalse(u.hasSegment(a))
        assertTrue(u.hasSegment(own))
        fill(u)
        assertEquals(filler, mineDir.resolve("backup/seg").toFile().list()!!.size)
    }

    @Test fun `the store is in local app data unless the owner picked another folder`() {
        val home = base.resolve("home2")
        assertEquals(Path.of("L", "VB Desk", "Store"), StoreSettings.defaultBase(home, { if (it == "LOCALAPPDATA") "L" else null }, true))
        val st = StoreSettings(home)
        st.moveTo(base.resolve("picked"))
        assertEquals(base.resolve("picked"), StoreSettings(home).base)
        assertThrows(IllegalArgumentException::class.java) { st.phoneDir("../../etc") }
    }
}
