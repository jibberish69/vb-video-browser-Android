package app.videobrowser.player

import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.SealedSource
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Random

/**
 * 🔐 `GET /v1/sealed/{id}` and `POST /v1/stored` (docs/ROADMAP-5.md §1.5), over real TLS: a
 * segment made on the fly, resumable only from a 1 MiB boundary, served only to the device it was
 * offered to, and stopped before a chunk that changed in place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SealedRouteTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: DeskRig
    private val events = DeskEvents().apply { waitMs = 1000 }
    private val sealed = DeskSealed(events)
    private val key = ByteArray(32) { (it + 40).toByte() }
    private val mib = TransferMath.SLICE.toInt()
    private val segBytes = 4L * mib
    private lateinit var hashes: ChunkHashes
    private lateinit var hashDir: java.io.File

    @After fun tearDown() { if (::rig.isInitialized) rig.stop() }

    private fun start() {
        rig = DeskRig(tmp.newFolder(), listOf(events) + sealed.routes)
        events.attach(rig.scopes)
        hashDir = tmp.newFolder()
        hashes = ChunkHashes(hashDir, ByteArray(32) { 3 })
        rig.conn(); rig.conn(rig.tv)
    }

    private class Video(val id: ByteArray, var plain: ByteArray) {
        val meta = """{"name":"Secret.mp4"}""".toByteArray()
        fun file() = SealedSource.SealedFile(id, meta, plain.size.toLong()) { from -> ByteArrayInputStream(plain, from.toInt(), plain.size - from.toInt()) }
    }

    private fun video(seed: Int, n: Int) = Video(ByteArray(16) { (it * 13 + seed).toByte() }, ByteArray(n).also { Random(seed.toLong()).nextBytes(it) })

    /** A segment of [vs], offered to the PC under `backup`; with the bytes it must be. */
    private fun offer(vs: List<Video>, segId: ByteArray = ByteArray(16) { (it + 1).toByte() }): Pair<DeskSealed.Offer, ByteArray> {
        val files = vs.map { it.file() }.associateBy { it.idHex }
        val p = PackMath.pack(vs.map { PackMath.Item(TransferMath.hex(it.id), it.file().size) }, { TransferMath.hex(segId) }, segBytes)
        val src = SealedSource.segment(segId, p.pieces, files, { key.copyOf() }, hashes, segment = segBytes)
        val want = ByteArrayOutputStream().also { o -> vs.forEach { VaultCrypto.seal(key, it.meta, ByteArrayInputStream(it.plain), o, it.id.copyOf()) } }.toByteArray()
        val all = want + PackMath.padding(PackMath.padKey(key, segId), want.size.toLong(), (segBytes - want.size).toInt())
        PackMath.mask(PackMath.maskKey(key, segId), 0, all)
        val o = DeskSealed.Offer(src.idHex, "backup", segBytes, source = src)
        sealed.offer(rig.device(), o)
        return o to all
    }

    @Test fun theRoutesAreOneFeatureTheStoreWindowServes() {
        assertEquals(listOf("sealed", "sealed", "sealed"), sealed.routes.map { it.feature })
        assertEquals(listOf(0L, 4096L, 4096L), sealed.routes.map { it.bodyCap })
        assertTrue(sealed.routes.all { it.storeOnly })
    }

    @Test fun aSegmentIsServedWholeAndFromAnySliceAndItsVideosOpen() {
        start()
        val vs = listOf(video(1, mib + 77), video(2, 5000))
        val (o, want) = offer(vs)
        val c = rig.conn()
        val whole = c.request("GET", "/v1/sealed/${o.id}?store=backup")
        assertEquals(200, whole.code)
        assertEquals("application/octet-stream", whole.headers["content-type"])
        assertEquals("no-store", whole.headers["cache-control"])
        assertArrayEquals(want, whole.body)
        val part = c.request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=${2 * mib}-"))
        assertEquals(206, part.code)
        assertEquals("bytes ${2 * mib}-${segBytes - 1}/$segBytes", part.headers["content-range"])
        assertArrayEquals(want.copyOfRange(2 * mib, want.size), part.body)
        val head = c.request("HEAD", "/v1/sealed/${o.id}?store=backup")
        assertEquals("$segBytes", head.headers["content-length"])
        // The first video taken out of the segment opens with K.
        val out = ByteArrayOutputStream()
        val seg = whole.body.copyOf().also { PackMath.mask(PackMath.maskKey(key, TransferMath.unhex(o.id)!!), 0, it) }
        VaultCrypto.open(key, ByteArrayInputStream(seg, 0, vs[0].file().size.toInt()), out)
        assertArrayEquals(vs[0].plain, out.toByteArray())
        assertFalse(c.closedByServer())
    }

    @Test fun onlyFromA1MiBBoundaryElse416() {
        start()
        val (o, _) = offer(listOf(video(3, 3000)))
        val c = rig.conn()
        assertEquals(200, c.request("GET", "/v1/sealed/${o.id}?store=backup").code)
        for (bad in listOf("bytes=1000-", "bytes=${mib + 1}-", "bytes=${segBytes}-", "bytes=x")) {
            val r = c.request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to bad))
            assertEquals(bad, 416, r.code)
            assertEquals("bytes */$segBytes", r.headers["content-range"])
        }
        assertEquals(206, c.request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=${3 * mib}-")).code)
    }

    @Test fun anIdNotHandedToThisDeviceIsNotFound() {
        start()
        val (o, _) = offer(listOf(video(4, 3000)))
        val unknown = rig.conn().request("GET", "/v1/nothing")
        // Another device, another store, an id never offered, a withdrawn one: all the same 404.
        val tv = rig.conn(rig.tv).request("GET", "/v1/sealed/${o.id}?store=backup")
        assertEquals(unknown.bytes, tv.bytes)
        assertEquals(unknown.bytes, rig.conn().request("GET", "/v1/sealed/${o.id}?store=offload").bytes)
        assertEquals(unknown.bytes, rig.conn().request("GET", "/v1/sealed/${"9".repeat(32)}?store=backup").bytes)
        assertEquals(unknown.bytes, rig.conn().request("GET", "/v1/sealed/NOT-HEX?store=backup").bytes)
        assertEquals(400, rig.conn().request("GET", "/v1/sealed/${o.id}?store=elsewhere").code)
        assertEquals(400, rig.conn().request("GET", "/v1/sealed/${o.id}").code)
        sealed.withdraw(rig.device().id, "backup", o.id)
        assertEquals(unknown.bytes, rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup").bytes)
        assertNull(sealed.state(rig.device().id, "backup", o.id))
    }

    @Test fun aResumedPullIsTheSameBytesAndStoredChecksTheWholeHash() {
        start()
        val (o, want) = offer(listOf(video(5, 2 * mib + 999)))
        val pc = TransferPc(rig)
        // Nothing has gone yet: stored can't match, whatever the PC says.
        assertEquals(409, pc.stored("backup", o.id, segBytes, TransferPc.listHash(want)).code)
        // A pull cut short after 2.5 MiB.
        val c = rig.conn()
        c.head("GET", "/v1/sealed/${o.id}?store=backup")
        val got = readSome(c.socket.inputStream, (2.5 * mib).toInt())
        c.close()
        val rest = rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=${2 * mib}-")).body
        val joined = got.copyOf(2 * mib) + rest
        assertArrayEquals(want, joined)
        assertEquals(TransferPc.listHash(want), o.source!!.sentSha())
        // A wrong size or hash: 409, counted; the right ones: 200.
        val wrong = TransferPc.listHash(want.copyOf().also { it[5] = 1 })
        assertEquals(409, pc.stored("backup", o.id, segBytes, wrong).code)
        assertEquals(409, pc.stored("backup", o.id, segBytes - 1, TransferPc.listHash(want)).code)
        assertEquals(2, sealed.state(rig.device().id, "backup", o.id)!!.tries)
        val ok = pc.stored("backup", o.id, segBytes, TransferPc.listHash(want).uppercase())
        assertEquals(200, ok.code)
        assertEquals("""{"ok":true}""", String(ok.body))
        assertTrue(sealed.state(rig.device().id, "backup", o.id)!!.stored)
        assertFalse(sealed.state(rig.device().id, "backup", o.id)!!.verified)
    }

    /** Reads the response's head, then [n] bytes of its body. */
    private fun readSome(input: InputStream, n: Int): ByteArray {
        var crlf = 0
        while (crlf < 4) { val b = input.read(); check(b >= 0); crlf = if ((b == '\r'.code && crlf % 2 == 0) || (b == '\n'.code && crlf % 2 == 1)) crlf + 1 else 0 }
        val out = ByteArray(n); var got = 0
        while (got < n) { val r = input.read(out, got, n - got); check(r >= 0); got += r }
        return out
    }

    @Test fun storedFailsAfterThreeTriesAndSaysWhenThePcIsFull() {
        start()
        val (o, want) = offer(listOf(video(6, 1000)))
        rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup")
        val pc = TransferPc(rig)
        repeat(3) { assertEquals(409, pc.stored("backup", o.id, segBytes, "0".repeat(64)).code) }
        assertEquals("failed", sealed.state(rig.device().id, "backup", o.id)!!.failure)
        assertEquals(200, pc.stored("backup", o.id, segBytes, TransferPc.listHash(want)).code)
        val full = rig.conn().request("POST", "/v1/stored", body = JSONObject().put("store", "backup").put("fileId", o.id).put("error", "pc_full").toString().toByteArray())
        assertEquals(204, full.code)
        assertEquals("pc_full", sealed.state(rig.device().id, "backup", o.id)!!.failure)
        // Unknown, another device's, malformed.
        assertEquals(404, pc.stored("backup", "8".repeat(32), 1, "0".repeat(64)).code)
        assertEquals(404, TransferPc(rig, rig.tv).stored("backup", o.id, segBytes, TransferPc.listHash(want)).code)
        assertEquals(400, rig.conn().request("POST", "/v1/stored", body = "{".toByteArray()).code)
        assertEquals(400, pc.stored("backup", o.id, segBytes, "short").code)
        assertEquals(400, pc.stored("elsewhere", o.id, segBytes, TransferPc.listHash(want)).code)
        assertEquals(413, rig.conn().request("POST", "/v1/stored", body = ByteArray(5000)).code)
    }

    @Test fun aFileChangedInPlaceStopsTheStreamBeforeTheChangedChunk() {
        start()
        // Two files in the segment; only the second changes.
        val first = video(8, mib / 2)
        val v = video(7, 3 * mib)
        val (o, want) = offer(listOf(first, v))
        // All of it went once: every chunk recorded.
        assertArrayEquals(want, rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup").body)
        // Changed in chunk 2 (same size, same time); the PC resumes from 2 MiB.
        v.plain = v.plain.copyOf().also { it[2 * mib + 3] = (it[2 * mib + 3].toInt() xor 1).toByte() }
        val c = rig.conn()
        val r = c.request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=${2 * mib}-"))
        assertEquals(206, r.code)
        val chunk2 = first.file().size + TransferMath.sealedRange(v.plain.size.toLong(), v.meta.size + 16).start(2)
        assertTrue("${r.body.size} bytes came", 2L * mib + r.body.size <= chunk2)
        assertArrayEquals(want.copyOfRange(2 * mib, 2 * mib + r.body.size), r.body)
        assertTrue(c.closedByServer())
        val st = sealed.state(rig.device().id, "backup", o.id)!!
        assertEquals("changed", st.failure)
        // The segment says which of its files changed, so that one alone gets a new fileId.
        assertEquals(TransferMath.hex(v.id), st.changed)
    }

    @Test fun aResumePastTheSlicesRecordedIs416NotACutStream() {
        start()
        val (o, want) = offer(listOf(video(9, 2 * mib + 500)))
        // It all went, then the power was cut: slice entries are synced now and then, so the
        // phone's record kept only slice 0 while the PC's .part kept more.
        assertArrayEquals(want, rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup").body)
        java.io.RandomAccessFile(hashes.file(o.source!!.id), "rw").use { it.setLength(ChunkHashes.ENTRY.toLong()) }
        hashes = ChunkHashes(hashDir, ByteArray(32) { 3 })
        assertEquals(1L, hashes.log(o.source!!.id).sliceCount)
        assertNull(o.source!!.sentSha())
        // The PC's .part says 2 MiB: that resume can't be checked, so it isn't started.
        val past = rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=${2 * mib}-"))
        assertEquals(416, past.code)
        assertEquals("bytes */$segBytes", past.headers["content-range"])
        // From the last slice recorded, it is; and then the whole hash is known.
        val from1 = rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=$mib-"))
        assertEquals(206, from1.code)
        assertArrayEquals(want.copyOfRange(mib, want.size), from1.body)
        assertEquals(TransferPc.listHash(want), o.source!!.sentSha())
        assertEquals(206, rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=${3 * mib}-")).code)
    }

    @Test fun aSegmentWhoseOwnRecordIsDamagedIsNeverServedAndAsksForANewId() {
        start()
        val segId = ByteArray(16) { (it + 60).toByte() }
        val vs = listOf(video(10, mib + 10))
        val (o, _) = offer(vs, segId)
        assertEquals(200, rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup").code)
        // The phone restarts and the segment's record doesn't open.
        val f = hashes.file(segId)
        val b = f.readBytes(); b[20] = (b[20].toInt() xor 1).toByte(); f.writeBytes(b)
        hashes = ChunkHashes(hashDir, ByteArray(32) { 3 })
        val (again, _) = offer(vs, segId)
        val unknown = rig.conn().request("GET", "/v1/nothing")
        for (range in listOf(null, "bytes=$mib-")) {
            val r = rig.conn().request("GET", "/v1/sealed/${again.id}?store=backup", range?.let { mapOf("Range" to it) } ?: emptyMap())
            assertEquals("$range", unknown.bytes, r.bytes)
        }
        val st = sealed.state(rig.device().id, "backup", again.id)!!
        assertEquals("changed", st.failure)
        assertEquals("the segment gets a new segId", TransferMath.hex(segId), st.changed)
    }

    @Test fun aMatchingStoredAfterAChangeInPlaceKeepsTheChangedFile() {
        start()
        val v = video(11, 3 * mib)
        val (o, want) = offer(listOf(v))
        // All of it went once (an earlier night): the whole hash is known.
        assertArrayEquals(want, rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup").body)
        v.plain = v.plain.copyOf().also { it[2 * mib + 3] = (it[2 * mib + 3].toInt() xor 1).toByte() }
        rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup", mapOf("Range" to "bytes=${2 * mib}-"))
        assertEquals("changed", sealed.state(rig.device().id, "backup", o.id)!!.failure)
        // The PC's copy is what went then, so it reports a match.
        assertEquals(200, TransferPc(rig).stored("backup", o.id, segBytes, TransferPc.listHash(want)).code)
        val st = sealed.state(rig.device().id, "backup", o.id)!!
        assertTrue(st.stored)
        assertEquals("changed", st.failure)
        assertEquals(TransferMath.hex(v.id), st.changed)
        // Nor does a later failure hide it; a fresh offer starts clean.
        rig.conn().request("POST", "/v1/stored", body = JSONObject().put("store", "backup").put("fileId", o.id).put("error", "pc_full").toString().toByteArray())
        assertEquals(TransferMath.hex(v.id), sealed.state(rig.device().id, "backup", o.id)!!.changed)
        assertEquals("changed", sealed.state(rig.device().id, "backup", o.id)!!.failure)
        sealed.offer(rig.device(), DeskSealed.Offer(o.id, "backup", segBytes, source = o.source))
        assertNull(sealed.state(rig.device().id, "backup", o.id)!!.failure)
    }
}
