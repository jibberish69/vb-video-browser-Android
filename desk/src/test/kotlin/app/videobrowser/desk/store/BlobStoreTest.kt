package app.videobrowser.desk.store

import app.videobrowser.player.transfer.core.TransferMath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** 🗄 BlobStore: write, rename, read back; resume; challenges; space; one VB Desk per folder. */
class BlobStoreTest {
    private val dir = Files.createTempDirectory("vbdesk-blob")
    private val open = ArrayList<BlobStore>()

    @After fun tearDown() { open.forEach { it.close() }; dir.toFile().deleteRecursively() }

    private fun store(free: Long = Long.MAX_VALUE, flip: (Path) -> Unit = {}) =
        BlobStore.open(dir.resolve("store"), freeSpace = { free }, beforeReadBack = flip).also { open += it }

    private fun data(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    /** The whole-file hash the phone computes: SHA-256 over each 1 MiB slice's SHA-256. */
    private fun phoneHash(b: ByteArray): String {
        val slices = (0 until TransferMath.slices(b.size.toLong())).map { i ->
            val r = TransferMath.slice(i, b.size.toLong())
            MessageDigest.getInstance("SHA-256").digest(b.copyOfRange(r.first.toInt(), r.last.toInt() + 1))
        }
        return TransferMath.listHashHex(slices)
    }

    @Test fun `a folder opened only for reading can't be written to`() {
        val root = java.nio.file.Files.createTempDirectory("vbdesk-ro")
        BlobStore.open(root).use { s -> s.writer("a/x", 3).use { it.write(byteArrayOf(1, 2, 3)); it.commit() } }
        val r = BlobStore.reader(root)
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { r.delete("a/x") }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { r.writer("a/y", 3) }
        org.junit.Assert.assertEquals(3L, r.size("a/x")); org.junit.Assert.assertEquals(1, r.open("a/x", 0, 0).use { it.read() })
        org.junit.Assert.assertFalse(java.nio.file.Files.exists(root.resolve("a/y.part")))
        root.toFile().deleteRecursively()
    }

    @Test fun `a file is written, renamed and read back with the phone's whole-file hash`() {
        val s = store()
        val b = data(3 * 1024 * 1024 + 123)
        val w = s.writer("backup/seg/aa.seg", b.size.toLong())
        assertEquals(b.size.toLong(), w.copy(ByteArrayInputStream(b)))
        assertFalse(s.exists("backup/seg/aa.seg"))
        val st = w.commit()
        assertTrue(s.exists("backup/seg/aa.seg"))
        assertEquals(b.size.toLong(), st.size)
        assertEquals(phoneHash(b), st.sha256)
        assertArrayEquals(b, Files.readAllBytes(s.path("backup/seg/aa.seg")))
        assertFalse(Files.exists(s.path("backup/seg/aa.seg").resolveSibling("aa.seg.part")))
    }

    @Test fun `an empty file is a file too`() {
        val s = store()
        val st = s.writer("backup/sealed/e.vbv", 0).commit()
        assertEquals(0L, st.size)
        assertEquals(TransferMath.listHashHex(emptyList()), st.sha256)
    }

    @Test fun `a crash between write and rename leaves no visible file, and the pull resumes from its last whole MiB`() {
        val s = store()
        val b = data(5 * 1024 * 1024)
        val w = s.writer("offload/v.vbv", b.size.toLong())
        w.write(b, 0, 2 * 1024 * 1024 + 5000)
        w.close() // the process stops here
        assertFalse(s.exists("offload/v.vbv"))
        assertEquals(2L * 1024 * 1024, s.partSize("offload/v.vbv"))
        // The resume cuts the half slice and starts there.
        val r = s.writer("offload/v.vbv", b.size.toLong(), from = s.partSize("offload/v.vbv"))
        r.write(b, 2 * 1024 * 1024, b.size - 2 * 1024 * 1024)
        assertEquals(phoneHash(b), r.commit().sha256)
        assertArrayEquals(b, Files.readAllBytes(s.path("offload/v.vbv")))
        try { s.writer("offload/w.vbv", 10, from = 1); fail() } catch (_: IllegalArgumentException) {}
        try { s.writer("offload/w.vbv", 4L shl 20, from = 1L shl 20); fail() } catch (_: IOException) {}
    }

    @Test fun `the read-back catches a flipped byte`() {
        val s = store(flip = { p ->
            Files.newByteChannel(p, StandardOpenOption.WRITE, StandardOpenOption.READ).use { ch ->
                val one = java.nio.ByteBuffer.allocate(1); ch.position(1000); ch.read(one)
                one.put(0, (one.get(0).toInt() xor 1).toByte()); one.rewind(); ch.position(1000); ch.write(one)
            }
        })
        val b = data(2 * 1024 * 1024)
        val w = s.writer("backup/seg/f.seg", b.size.toLong())
        w.write(b)
        try { w.commit(); fail() } catch (_: BlobStore.Corrupt) {}
        assertFalse(s.exists("backup/seg/f.seg"))
    }

    @Test fun `a short file never commits`() {
        val s = store()
        val w = s.writer("x/y", 10)
        w.write(ByteArray(5))
        try { w.commit(); fail() } catch (_: IOException) {}
        try { w.write(ByteArray(6)); fail() } catch (_: IOException) {}
        assertFalse(s.exists("x/y"))
    }

    @Test fun `a full disk refuses`() {
        val s = store(free = BlobStore.MIN_FREE + 999)
        try { s.writer("backup/seg/big.seg", 1000); fail() } catch (_: BlobStore.Full) {}
        s.writer("backup/seg/ok.seg", 999).close()
    }

    @Test fun `challenge ranges are hashed with the nonce from disk`() {
        val s = store()
        val b = data(3 * 1024 * 1024)
        s.writer("r/f", b.size.toLong()).apply { write(b) }.commit()
        val nonce = byteArrayOf(9, 8, 7)
        val ranges = listOf(0L..1048575L, 2097152L..3145727L, 10L..20L)
        val got = s.rangeHashes("r/f", nonce, ranges)
        assertEquals(ranges.map { TransferMath.challengeHash(nonce, b.copyOfRange(it.first.toInt(), it.last.toInt() + 1)) }, got)
        try { s.rangeHashes("r/f", nonce, listOf(0L..3145728L)); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun `reads give exactly the asked bytes, cut at the end`() {
        val s = store()
        val b = data(5000)
        s.writer("a", 5000).apply { write(b) }.commit()
        assertArrayEquals(b.copyOfRange(100, 201), s.open("a", 100, 200).readBytes())
        assertArrayEquals(b.copyOfRange(4000, 5000), s.open("a", 4000, 9999).readBytes())
    }

    @Test fun `two VB Desks can't share one store folder`() {
        val s = store()
        try { BlobStore.open(dir.resolve("store")); fail() } catch (_: BlobStore.Locked) {}
        s.close()
        open.remove(s)
        store().close()
    }

    @Test fun `only plain relative names are store paths`() {
        val s = store()
        for (bad in listOf("../x", "a/../b", "/abs", "a\\b", "", "a//b", ".hidden", "x.part", "C:x", "a/b/c/d/e/f/g")) {
            assertFalse(bad, BlobStore.validRel(bad))
            try { s.path(bad); fail(bad) } catch (_: IllegalArgumentException) {}
        }
        assertTrue(BlobStore.validRel("backup/seg/0123456789abcdef0123456789abcdef.seg"))
        assertTrue(BlobStore.validRel("backup/records/latest.json"))
    }

    @Test fun `delete takes the file and its part`() {
        val s = store()
        s.writer("d", 3).apply { write(byteArrayOf(1, 2, 3)) }.commit()
        s.writer("e", 2L shl 20).apply { write(ByteArray(1 shl 20)) }.close()
        s.delete("d"); s.delete("e")
        assertFalse(s.exists("d"))
        assertEquals(0L, s.partSize("e"))
    }
}
