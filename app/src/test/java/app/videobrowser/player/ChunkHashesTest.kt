package app.videobrowser.player

import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.core.TransferMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/** 💾 The record that keeps one `fileId` to one plaintext (docs/ROADMAP-5.md §1.5.1). */
class ChunkHashesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dk = ByteArray(32) { (it * 11 + 1).toByte() }
    private val id = ByteArray(16) { (it + 100).toByte() }
    private fun h(i: Int) = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(i.toByte()))
    private fun store(dir: File = tmp.root, key: ByteArray = dk) = ChunkHashes(dir, key)

    @Test fun aFirstSealIsRecordedAndEveryLaterOneCompared() {
        val log = store().log(id)
        log.checkMeta(h(99))
        for (i in 0 until 5) log.checkPlain(i.toLong(), h(i))
        // The same again (a resume): fine.
        for (i in 0 until 5) log.checkPlain(i.toLong(), h(i))
        // A changed chunk: stopped.
        val e = runCatching { log.checkPlain(2, h(42)) }.exceptionOrNull()
        assertTrue(e is ChunkHashes.Changed)
        assertEquals(2L, (e as ChunkHashes.Changed).chunk)
        // Past the next one: nothing to compare with, so it may not be sealed.
        assertTrue(runCatching { log.checkPlain(7, h(7)) }.exceptionOrNull() is ChunkHashes.Changed)
        assertTrue(runCatching { log.checkMeta(h(98)) }.exceptionOrNull() is ChunkHashes.Changed)
        // Read back by a new instance (the phone restarted).
        val again = store().log(id)
        assertFalse(again.damaged)
        assertEquals(5L, again.plainCount)
        assertArrayEquals(h(3), again.plain(3))
        assertTrue(runCatching { again.checkPlain(4, h(40)) }.exceptionOrNull() is ChunkHashes.Changed)
        again.checkMeta(h(99))
        again.checkPlain(5, h(5))
        assertEquals(6L, store().log(id).plainCount)
    }

    @Test fun everyPlainAndMetaEntryIsOnTheDiskBeforeItReturns() {
        val s = store()
        val log = s.log(id)
        val before = s.syncs
        log.checkMeta(h(99))
        for (i in 0 until 5) log.checkPlain(i.toLong(), h(i))
        assertEquals("one sync for each, before the chunk it records can go", 6L, s.syncs - before)
        // Compared again: nothing written, nothing synced.
        for (i in 0 until 5) log.checkPlain(i.toLong(), h(i))
        log.checkMeta(h(99))
        assertEquals(6L, s.syncs - before)
        // Slices stay batched: a lost one only makes the PC pull again from 0.
        val mid = s.syncs
        for (i in 0 until 10) assertTrue(log.recordSlice(i.toLong(), h(i)))
        assertTrue("${s.syncs - mid} syncs", s.syncs - mid <= 1)
        // A batch made before anything is sealed: synced once, at the end.
        val other = ByteArray(16) { 3 }
        val b = s.log(other)
        val start = s.syncs
        for (i in 0 until 5) b.checkPlain(i.toLong(), h(i), sync = false)
        assertEquals(start, s.syncs)
        b.sync()
        assertEquals(start + 1, s.syncs)
        assertEquals(5L, store().log(other).plainCount)
    }

    @Test fun slicesGiveTheWholeHashOnceAllAreThere() {
        val log = store().log(id)
        assertTrue(log.recordSlice(0, h(0)))
        assertTrue(log.recordSlice(1, h(1)))
        assertFalse("out of order", log.recordSlice(3, h(3)))
        assertTrue("the same again", log.recordSlice(1, h(1)))
        assertFalse("a different one", log.recordSlice(1, h(9)))
        assertNull(log.sentSha(3))
        assertTrue(log.recordSlice(2, h(2)))
        assertEquals(TransferMath.listHashHex(listOf(h(0), h(1), h(2))), log.sentSha(3))
        assertEquals(log.sentSha(3), store().log(id).sentSha(3))
    }

    @Test fun aTornLastEntryIsDroppedAndTheNextOneLinesUp() {
        val s = store()
        s.log(id).apply { checkPlain(0, h(0)); checkPlain(1, h(1)) }
        val f = s.file(id)
        assertEquals(2L * ChunkHashes.ENTRY, f.length())
        f.appendBytes(ByteArray(20) { 7 })
        val log = store().log(id)
        assertFalse(log.damaged)
        assertEquals(2L, log.plainCount)
        assertEquals(2L * ChunkHashes.ENTRY, f.length())
        log.checkPlain(2, h(2))
        assertEquals(3L, store().log(id).plainCount)
    }

    @Test fun aDamagedRecordIsNeverTrusted() {
        val s = store()
        s.log(id).apply { for (i in 0 until 4) checkPlain(i.toLong(), h(i)); recordSlice(0, h(0)) }
        val f = s.file(id)
        val b = f.readBytes(); b[ChunkHashes.ENTRY + 20] = (b[ChunkHashes.ENTRY + 20].toInt() xor 1).toByte(); f.writeBytes(b)
        val log = store().log(id)
        assertTrue(log.damaged)
        assertTrue(runCatching { log.checkPlain(0, h(0)) }.exceptionOrNull() is ChunkHashes.Changed)
        assertFalse(log.recordSlice(1, h(1)))
        assertNull(log.sentSha(1))
        // Another Dk can't read it either.
        val other = ByteArray(32) { 5 }
        File(tmp.root, "x").mkdirs()
        s.file(id).copyTo(ChunkHashes(tmp.root, other).file(id), overwrite = true)
        assertTrue(ChunkHashes(tmp.root, other).log(id).damaged)
    }

    @Test fun itsNameSaysNothingAndItsBytesHoldNoHash() {
        val s = store()
        s.log(id).checkPlain(0, h(0))
        val f = s.file(id)
        assertFalse(f.name.contains(TransferMath.hex(id)))
        assertEquals(64 + 4, f.name.length)
        val bytes = f.readBytes()
        assertFalse(TransferMath.hex(bytes).contains(TransferMath.hex(h(0))))
        assertTrue(s.has(id))
        s.delete(id)
        assertFalse(s.has(id))
        assertEquals(0L, store().log(id).plainCount)
        assertEquals(File(File("/nb"), "transfer/chunks"), ChunkHashes.dirIn(File("/nb")))
    }
}
