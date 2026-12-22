package app.videobrowser.desk.store

import app.videobrowser.desk.J
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.store.OffloadStore.Asked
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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** 📦 OffloadStore: a video that may be the only copy there is never goes, whatever happens to the folder. */
class OffloadStoreTest {
    private val base = Files.createTempDirectory("vbdesk-off")
    private val home = base.resolve("home")
    private var root = base.resolve("Store/0123456789abcdef")
    private var clock = 1_700_000_000_000L
    private var free = Long.MAX_VALUE
    private var afterRename: () -> Unit = {}
    private var beforeReadBack: (Path) -> Unit = {}
    private var blob: BlobStore? = null
    private var n = 0

    @After fun tearDown() { blob?.close(); base.toFile().deleteRecursively() }

    /** VB Desk starts (again): what it had in memory is gone. */
    private fun open(): OffloadStore {
        blob?.close()
        blob = BlobStore.open(root, freeSpace = { free })
        return OffloadStore(blob!!, OffloadBook.of(home, "0123456789abcdef"), { clock }, { afterRename() }, { beforeReadBack(it) })
    }

    private fun video(size: Int = 3_000_000, seed: Int = ++n): ByteArray =
        ByteArray(size) { (it * 31 + seed * 7 + (it shr 9)).toByte() }.also { "\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1).copyInto(it) }

    private fun id(i: Int) = TransferMath.hex(ByteArray(16) { (i * 17 + it).toByte() })
    private fun sha(b: ByteArray) = TransferMath.listHashHex(b.toList().chunked(1 shl 20).map { TransferMath.sliceHash(it.toByteArray()) })
    private fun item(b: ByteArray, id: String = id(n)) = OffloadPlan.Item(id, "m".repeat(22), b.size.toLong(), sha(b))

    private fun OffloadStore.keep(b: ByteArray, i: OffloadPlan.Item = item(b)): OffloadPlan.Item {
        assertEquals(Asked.FETCH, ask(i))
        part(i).use { w -> w.write(b, w.written.toInt(), b.size - w.written.toInt()); assertEquals(true, w.finish()) }
        return i
    }

    private val off: Path get() = root.resolve("offload")
    private fun at(i: OffloadPlan.Item, ext: String = "mp4") = off.resolve("${i.fileId}.$ext")
    private fun OffloadStore.one(i: OffloadPlan.Item) = all().single { it.id == i.fileId }
    private fun OffloadStore.checks() { while (checkNext()) Unit }
    private fun flip(f: Path, at: Int = 1_500_000) { val b = Files.readAllBytes(f); b[at] = (b[at] + 1).toByte(); Files.write(f, b) }

    /* ---------- "stored" ---------- */

    @Test fun `a video is stored once it is read back right and written down twice`() {
        val s = open(); val b = video()
        val i = s.keep(b)
        assertArrayEquals(b, Files.readAllBytes(at(i)))
        assertEquals("ok", s.one(i).state)
        assertTrue(Files.exists(off.resolve("index/${i.fileId}.json")))
        assertTrue(Files.readString(home.resolve("offload-0123456789abcdef.json")).contains(i.sha256))
        assertTrue(Files.readString(off.resolve(OffloadStore.README)).contains("only copies"))
        assertEquals("offload/${i.fileId}.mp4", s.locate(i.fileId))
        assertEquals(Asked.HERE, open().ask(i))
    }

    @Test fun `it is read back from the drive, not from memory`() {
        val b = video(); val f = base.resolve("x"); Files.write(f, b)
        val how = ArrayList<Boolean>()
        assertEquals(BlobStore.Stored(b.size.toLong(), sha(b)), OffloadDisk.hash(f, uncached = { how += it }))
        // /tmp may be a file system without it: then the ordinary way was taken, and the hash is right all the same.
        assertEquals(1, how.size)
        for (size in listOf(1, 511, 512, 4096, (1 shl 20), (1 shl 20) + 1)) { val c = video(maxOf(size, 20)).copyOf(size); Files.write(f, c); assertEquals(sha(c), OffloadDisk.hash(f)!!.sha256) }
    }

    @Test fun `a byte the drive got wrong is found before anything is said, and nothing is left of it`() {
        val s = open(); val b = video(); val i = item(b)
        beforeReadBack = { flip(it) }
        s.part(i).use { it.write(b, 0, b.size); assertEquals(false, it.finish()) }
        assertNull(s.locate(i.fileId))
        assertEquals(emptyList<Kept>(), s.all())
        beforeReadBack = {}
        s.keep(b, i)
    }

    @Test fun `if the power goes right after the rename, the video is found, and is stored`() {
        val b = video(); val i = item(b)
        afterRename = { throw IOException("power") }
        open().part(i).use { it.write(b, 0, b.size); assertThrows(IOException::class.java) { it.finish() } }
        afterRename = {}
        val s = open()
        assertEquals("unchecked", s.one(i).state)
        assertEquals("not said to be right until it's read", "", s.one(i).sha256)
        assertEquals(Asked.HERE, s.ask(i))
        assertEquals("ok", s.one(i).state)
    }

    @Test fun `a record that can't be written means it isn't stored`() {
        val s = open(); val b = video(); val i = item(b)
        Files.createDirectories(off); Files.write(off.resolve("index"), byteArrayOf(1)) // in the way of the records' folder
        s.part(i).use { it.write(b, 0, b.size); assertThrows(IOException::class.java) { it.finish() } }
        Files.delete(off.resolve("index"))
        // And so does VB Desk's own list.
        val b2 = video(); val i2 = item(b2)
        home.toFile().deleteRecursively(); Files.write(home, byteArrayOf(1))
        s.part(i2).use { it.write(b2, 0, b2.size); assertThrows(IOException::class.java) { it.finish() } }
        Files.delete(home)
        assertArrayEquals(b2, Files.readAllBytes(at(i2)))
    }

    @Test fun `a pull goes on from its last whole MiB after a restart`() {
        val b = video(); val i = item(b)
        open().part(i).use { it.write(b, 0, 2_500_000) }
        val w = open().part(i)
        assertEquals(2L shl 20, w.written)
        w.use { it.write(b, 2 shl 20, b.size - (2 shl 20)); assertEquals(true, it.finish()) }
    }

    @Test fun `a full disk takes nothing and harms nothing`() {
        val s = open(); val kept = s.keep(video())
        free = BlobStore.MIN_FREE + 10
        val b = video()
        assertThrows(BlobStore.Full::class.java) { s.part(item(b)) }
        assertEquals("ok", s.one(kept).state)
        assertNotNull(s.locate(kept.fileId))
    }

    @Test fun `the name says what kind of file it is, for Windows`() {
        fun kind(vararg b: Int, pad: Int = 0): String { val f = base.resolve("k"); Files.write(f, ByteArray(b.size + pad) { b.getOrElse(it) { 0 }.toByte() }); return OffloadStore.kind(f) }
        fun kind(t: String): String { val f = base.resolve("k"); Files.write(f, t.toByteArray(Charsets.ISO_8859_1)); return OffloadStore.kind(f) }
        assertEquals(".mp4", kind("\u0000\u0000\u0000\u0018ftypisom"))
        assertEquals(".mov", kind("\u0000\u0000\u0000\u0014ftypqt  "))
        assertEquals(".3gp", kind("\u0000\u0000\u0000\u0014ftyp3gp4"))
        assertEquals(".mkv", kind("\u001A\u0045\u00DF\u00A3...matroska"))
        assertEquals(".webm", kind("\u001A\u0045\u00DF\u00A3...webm"))
        assertEquals(".avi", kind("RIFF....AVI "))
        assertEquals(".mp4", kind(1, 2))
    }

    /* ---------- nothing goes ---------- */

    @Test fun `another video under an id that is taken never replaces it`() {
        val s = open(); val b = video(); val i = s.keep(b)
        val other = video()
        assertEquals(Asked.TAKEN, s.ask(item(other, i.fileId)))
        assertArrayEquals(b, Files.readAllBytes(at(i)))
        assertEquals(i.sha256, s.one(i).sha256)
    }

    @Test fun `a damaged video is fetched again beside the bad one, which stays`() {
        val s = open(); val b = video(); val i = s.keep(b)
        flip(at(i))
        val bad = Files.readAllBytes(at(i))
        assertEquals(Asked.FETCH, s.ask(i))
        assertArrayEquals("nothing moves before the good one is whole", bad, Files.readAllBytes(at(i)))
        s.keep(b, i)
        assertArrayEquals(b, Files.readAllBytes(at(i)))
        assertArrayEquals(bad, Files.readAllBytes(off.resolve("${i.fileId}.damaged-1.mp4")))
        assertEquals(1, s.all().size)
    }

    @Test fun `months of backups and checks delete nothing`() {
        val s = open(); val i = s.keep(video())
        val strange = off.resolve("holiday.mp4"); Files.write(strange, byteArrayOf(1))
        Files.write(off.resolve("notes.txt"), byteArrayOf(2))
        val b = BackupStore(blob!!, Sealer.Plain, { clock }, 64 * 1024, 2)
        repeat(12) { clock += 40L * 86_400_000; b.gc(1); s.scan(); s.checks() }
        assertEquals("ok", s.one(i).state)
        assertTrue(Files.exists(strange) && Files.exists(off.resolve("notes.txt")))
    }

    @Test fun `only an unfinished video goes by itself, a week on`() {
        val s = open(); val b = video(); val i = item(b)
        s.part(i).use { it.write(b, 0, 100) }
        val p = off.resolve("${i.fileId}.part")
        Files.setLastModifiedTime(p, FileTime.fromMillis(clock)); s.scan()
        assertTrue(Files.exists(p))
        clock += 8L * 86_400_000; s.scan()
        assertFalse(Files.exists(p))
    }

    @Test fun `a second VB Desk can't open the folder`() {
        val s = open(); s.keep(video())
        assertThrows(BlobStore.Locked::class.java) { BlobStore.open(root) }
    }

    /* ---------- lost and damaged records ---------- */

    @Test fun `either record is made again from the other`() {
        val i = open().let { it.keep(video()) }
        val book = home.resolve("offload-0123456789abcdef.json"); val card = off.resolve("index/${i.fileId}.json")
        Files.write(book, ByteArray(500)) // a power cut can leave zeros
        assertEquals(i.sha256, open().one(i).sha256)
        Files.delete(card)
        assertEquals("ok", open().also { it.checks() }.one(i).state)
        assertTrue(Files.exists(card))
        // One changed digit in the record beside it isn't taken for a damaged video.
        Files.writeString(card, Files.readString(card).replace(i.sha256.take(6), "000000"))
        Files.delete(book)
        val s = open(); s.checks()
        assertEquals("ok", s.one(i).state)
        assertEquals(i.sha256, s.one(i).sha256)
    }

    @Test fun `with every record lost the videos are taken in again, with their real hashes`() {
        val first = open(); val i = first.keep(video()); val j = first.keep(video())
        home.toFile().deleteRecursively(); off.resolve("index").toFile().deleteRecursively()
        val s = open()
        assertEquals(2, s.all().size)
        assertNotNull("it plays before it is checked", s.locate(j.fileId))
        s.checks()
        assertEquals(setOf(i.sha256, j.sha256), s.all().map { it.sha256 }.toSet())
        assertTrue(Files.exists(off.resolve("index/${j.fileId}.json")))
    }

    /* ---------- checks ---------- */

    @Test fun `each video is read again after 30 days, and damage is found and stays found`() {
        val s = open(); val i = s.keep(video()); val j = s.keep(video())
        flip(at(i))
        assertFalse("not due", s.checkNext())
        assertEquals("ok", s.one(i).state)
        clock += OffloadStore.CHECK_MS
        s.checks()
        assertEquals("damaged", s.one(i).state)
        assertEquals("ok", s.one(j).state)
        assertEquals(clock, s.one(j).checked)
        assertEquals("damaged", open().one(i).state)
        assertNotNull("what is left of it can still be had", s.locate(i.fileId))
        // The fault was the cable's.
        flip(at(i)); flip(at(i)); Files.write(at(i), Files.readAllBytes(at(i)).also { it[1_500_000] = (it[1_500_000] - 3).toByte() })
        val t = open(); clock += OffloadStore.AGAIN_MS; t.checks()
        assertEquals("ok", t.one(i).state)
    }

    @Test fun `a cut off file is seen at once`() {
        val s = open(); val i = s.keep(video())
        Files.write(at(i), ByteArray(10)); s.scan()
        assertEquals("damaged", s.one(i).state)
        assertEquals("the size it should have", i.size, s.one(i).size)
    }

    @Test fun `a check that is stopped says nothing`() {
        val s = open(); val i = s.keep(video())
        flip(at(i)); s.checkAll()
        s.checkNext { false }
        assertEquals("ok", s.one(i).state)
        assertEquals(0L, s.one(i).checked)
    }

    /* ---------- missing, moved, unplugged ---------- */

    @Test fun `a missing file is missed, and one put back is read before it counts`() {
        val s = open(); val i = s.keep(video()); s.keep(video())
        val bin = base.resolve("bin"); Files.move(at(i), bin)
        s.scan()
        assertEquals("missing", s.one(i).state)
        assertNull(s.locate(i.fileId))
        assertFalse(s.away())
        flip(bin); Files.move(bin, at(i)); s.scan()
        assertEquals("unchecked", s.one(i).state)
        s.checks()
        assertEquals("damaged", s.one(i).state)
    }

    @Test fun `a file the owner renamed is found by what is in it`() {
        val s = open(); val b = video(); val i = s.keep(b)
        Files.move(at(i), off.resolve("Beach 2026.mp4"))
        Files.write(off.resolve("Another.mp4"), video(b.size))
        s.scan(); s.findRenamed()
        assertEquals("ok", s.one(i).state)
        assertArrayEquals(b, Files.readAllBytes(at(i)))
        assertTrue(Files.exists(off.resolve("Another.mp4")))
    }

    @Test fun `a folder that isn't there means away, never missing, and all is well when it's back`() {
        val s = open(); val i = s.keep(video())
        val drive = base.resolve("drive"); blob!!.close(); Files.move(root, drive)
        // A new, empty folder was made in its place.
        val t = open()
        assertEquals("away", t.one(i).state)
        assertTrue(t.away())
        assertFalse("can't be done now, so it stays listed", t.delete(i.fileId))
        assertEquals("away", open().one(i).state)
        blob!!.close(); root.toFile().deleteRecursively(); Files.move(drive, root)
        assertEquals("ok", open().one(i).state)
    }

    @Test fun `a folder moved elsewhere is known by what is in it`() {
        val s = open(); val i = s.keep(video()); val j = s.keep(video())
        Files.delete(at(j)); s.scan(); blob!!.close()
        val to = base.resolve("other/0123456789abcdef"); Files.createDirectories(to.parent); Files.move(root, to); root = to
        val t = open()
        assertEquals("ok", t.one(i).state)
        assertEquals("missing", t.one(j).state)
    }

    /* ---------- the phone's own request ---------- */

    @Test fun `delete takes exactly the one that was asked for, and all there is of it`() {
        val s = open(); val b = video(); val i = s.keep(b); val j = s.keep(video())
        flip(at(i)); s.keep(b, i)
        assertFalse(s.delete("not an id")); assertFalse(s.delete("../../x"))
        assertTrue(s.delete(id(99)))
        assertEquals(2, s.all().size)
        assertTrue(s.delete(i.fileId))
        assertEquals(emptyList<String>(), off.toFile().walk().map { it.name }.filter { i.fileId in it }.toList())
        assertFalse(Files.readString(home.resolve("offload-0123456789abcdef.json")).contains(i.fileId))
        assertEquals("ok", s.one(j).state)
        assertTrue(s.delete(j.fileId))
        // Nothing of ours is left that would keep the folder from being moved to another disk.
        assertEquals(0, off.toFile().walk().filter { it.isFile }.count())
    }

    @Test fun `one asked to go while it comes never lands`() {
        val s = open(); val b = video(); val i = item(b)
        s.part(i).use { it.write(b, 0, b.size); s.delete(i.fileId); Files.write(off.resolve("${i.fileId}.part"), b); assertNull(it.finish()) }
        assertNull(s.locate(i.fileId))
    }

    /* ---------- the plan ---------- */

    @Test fun `only what says it is public is taken from a plan`() {
        val b = item(video(100)); val good = J.obj("fileId" to b.fileId, "kind" to "plain", "area" to "public", "mid" to b.mid, "size" to b.size, "sha256" to b.sha256)
        fun parse(vararg o: Any?) = OffloadPlan.parse(J.obj("items" to o.toList()))
        assertEquals(listOf(b), parse(good).items)
        for (bad in listOf("kind" to "segment", "area" to "private", "area" to null, "area" to "", "mid" to "", "size" to 0, "sha256" to "x")) {
            val p = parse(kotlinx.serialization.json.JsonObject(good + J.obj(bad)))
            assertEquals("$bad", emptyList<OffloadPlan.Item>(), p.items)
            assertEquals("$bad", listOf(b.fileId), p.refused)
        }
        assertEquals("as the roadmap wrote it, without an area", 0, parse(kotlinx.serialization.json.JsonObject(good - "area")).items.size)
        assertEquals("one id, twice", 0, parse(good, good).items.size)
    }

    /* ---------- another phone's folder moves in ---------- */

    @Test fun `when two folders become one, two videos of one name both stay`() {
        val mine = base.resolve("a"); val theirs = base.resolve("b"); val name = id(5) + ".mp4"
        for ((d, v) in listOf(mine to 1, theirs to 2)) { Files.createDirectories(d.resolve("offload")); Files.write(d.resolve("offload/$name"), byteArrayOf(v.toByte())); Files.write(d.resolve("offload/same.mp4"), byteArrayOf(9)) }
        BackupStore(BlobStore.open(mine), Sealer.Plain, { clock }, 65536, 1).use { m -> BackupStore(BlobStore.open(theirs), Sealer.Plain, { clock }, 65536, 1).use { m.absorb(it) } }
        assertArrayEquals(byteArrayOf(1), Files.readAllBytes(mine.resolve("offload/$name")))
        assertArrayEquals(byteArrayOf(2), Files.readAllBytes(mine.resolve("offload/${id(5)}.other-1.mp4")))
        assertEquals(3, mine.resolve("offload").toFile().list()!!.size)
    }
}
