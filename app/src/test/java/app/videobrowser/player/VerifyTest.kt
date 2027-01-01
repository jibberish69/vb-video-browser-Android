package app.videobrowser.player

import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskUpload
import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.SealedSource
import app.videobrowser.player.transfer.Verifier
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 🔎 The check before anything counts as stored (docs/ROADMAP-5.md §1.5): `stored`, then a
 * challenge answered from the PC's disk. A PC that stored a truncated file, one that lies about the
 * whole hash, and one that answers from a cache all fail; an honest one passes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VerifyTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: DeskRig
    private val now = AtomicLong(7_000_000)
    private val events = DeskEvents(clock = { now.get() }).apply { waitMs = 1000 }
    private val upload = DeskUpload(events)
    private val sealed = DeskSealed(events, clock = { now.get() })
    private val key = ByteArray(32) { (it * 5 + 2).toByte() }
    private val mib = TransferMath.SLICE.toInt()
    private val segBytes = 3L * mib
    private lateinit var hashes: ChunkHashes

    @After fun tearDown() { if (::rig.isInitialized) rig.stop() }

    private fun start() {
        rig = DeskRig(tmp.newFolder(), listOf(events, upload) + sealed.routes)
        events.attach(rig.scopes)
        hashes = ChunkHashes(tmp.newFolder(), ByteArray(32) { 4 })
        rig.conn(); rig.conn(rig.tv)
    }

    /** A segment of one private video, offered to the PC; the PC pulls it whole. With what it pulled. */
    private fun pulled(): Pair<DeskSealed.Offer, ByteArray> {
        val id = ByteArray(16) { (it + 9).toByte() }
        val plain = ByteArray(2 * mib + 4321).also { Random(1).nextBytes(it) }
        val f = SealedSource.SealedFile(id, """{"name":"x"}""".toByteArray(), plain.size.toLong()) { from -> ByteArrayInputStream(plain, from.toInt(), plain.size - from.toInt()) }
        val segId = ByteArray(16) { (it + 77).toByte() }
        val p = PackMath.pack(listOf(PackMath.Item(f.idHex, f.size)), { TransferMath.hex(segId) }, segBytes)
        val src = SealedSource.segment(segId, p.pieces, mapOf(f.idHex to f), { key.copyOf() }, hashes, segment = segBytes)
        val o = DeskSealed.Offer(src.idHex, "backup", segBytes, source = src)
        sealed.offer(rig.device(), o)
        val got = rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup").body
        assertEquals(segBytes, got.size.toLong())
        return o to got
    }

    private fun state(o: DeskSealed.Offer) = sealed.state(rig.device().id, o.store, o.id)!!

    @Test fun anHonestPcPassesAndItsChallengeIsASealedEvent() {
        start()
        val (o, held) = pulled()
        val pc = TransferPc(rig)
        assertEquals(200, pc.stored("backup", o.id, held.size.toLong(), TransferPc.listHash(held)).code)
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val ev = pc.next("verify")
        assertEquals(setOf("reqId", "fileId", "store", "nonce", "ranges"), ev.keySet())
        assertEquals(o.id, ev.getString("fileId"))
        // Small: every slice, on the grid.
        val ranges = ev.getJSONArray("ranges")
        assertEquals(3, ranges.length())
        assertEquals("[0,1048575]", ranges.getJSONArray(0).toString())
        val a = pc.verify(ev.getString("reqId"), pc.answer(ev, held))
        assertEquals(204, a.code)
        assertTrue(state(o).stored); assertTrue(state(o).verified)
        // Once only; and nobody else's.
        assertEquals(404, pc.verify(ev.getString("reqId"), pc.answer(ev, held)).code)
    }

    @Test fun aPcThatStoredATruncatedFileFails() {
        start()
        val (o, held) = pulled()
        val cut = held.copyOf(held.size - 1000)
        val pc = TransferPc(rig)
        assertEquals(409, pc.stored("backup", o.id, cut.size.toLong(), TransferPc.listHash(cut)).code)
        assertFalse(state(o).stored)
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val ev = pc.next("verify")
        assertEquals(409, pc.verify(ev.getString("reqId"), pc.answer(ev, cut)).code)
        assertFalse(state(o).verified)
        assertEquals("challenge", state(o).failure)
    }

    @Test fun aPcThatLiesAboutTheWholeHashFails() {
        start()
        val (o, held) = pulled()
        val bad = held.copyOf().also { it[mib + 500] = (it[mib + 500].toInt() xor 0x80).toByte() }
        val pc = TransferPc(rig)
        // It remembers what the right hash was and says it, though its disk holds something else.
        val remembered = TransferPc.listHash(held)
        assertEquals(200, pc.stored("backup", o.id, held.size.toLong(), remembered).code)
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val ev = pc.next("verify")
        val lie = pc.answer(ev, bad).put("sha256", remembered)
        assertEquals(409, pc.verify(ev.getString("reqId"), lie).code)
        assertFalse(state(o).verified)
    }

    @Test fun aPcThatAnswersFromACacheFails() {
        start()
        val (o, held) = pulled()
        val pc = TransferPc(rig)
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val first = pc.next("verify")
        val cached = pc.answer(first, held)
        assertEquals(204, pc.verify(first.getString("reqId"), cached).code)
        // The next night: it deleted the file and answers with what it worked out last time.
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val second = pc.next("verify")
        assertEquals(409, pc.verify(second.getString("reqId"), cached).code)
        assertFalse(state(o).verified)
        // A wrong count of answers, or not hex, fails too.
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val third = pc.next("verify")
        val short = pc.answer(third, held).put("ranges", JSONArray().put("00"))
        assertEquals(409, pc.verify(third.getString("reqId"), short).code)
    }

    @Test fun aVerifyIdIsCheckedBeforeItsBody() {
        start()
        val (o, held) = pulled()
        val pc = TransferPc(rig)
        val unknown = rig.conn()
        unknown.head("POST", "/v1/verify/nothing", mapOf("Content-Length" to "4000"))
        val a = unknown.response()
        assertEquals(404, a.code)
        assertTrue(unknown.closedByServer())
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val ev = pc.next("verify")
        // Another device can't answer it.
        assertEquals(404, TransferPc(rig, rig.tv).verify(ev.getString("reqId"), pc.answer(ev, held)).code)
        assertEquals(400, rig.conn().request("POST", "/v1/verify/${ev.getString("reqId")}", body = "{}".toByteArray()).code)
        // Used by the bad answer: gone.
        assertEquals(404, pc.verify(ev.getString("reqId"), pc.answer(ev, held)).code)
        // Over 4 KiB with a good id: 413, and it counts as failed.
        assertTrue(sealed.challenge(rig.device(), "backup", o.id))
        val ev2 = pc.next("verify")
        assertEquals(413, rig.conn().request("POST", "/v1/verify/${ev2.getString("reqId")}", body = ByteArray(5000)).code)
        assertEquals("challenge", state(o).failure)
    }

    @Test fun aChallengeOfAFileChangedInPlaceIsNeverAsked() {
        start()
        // A segment of two files; only the second changes.
        fun file(seed: Int, n: Int, plain: () -> ByteArray) = SealedSource.SealedFile(ByteArray(16) { (it + seed).toByte() }, "{}".toByteArray(), n.toLong()) { from ->
            val p = plain(); ByteArrayInputStream(p, from.toInt(), p.size - from.toInt())
        }
        val one = ByteArray(300_000).also { Random(5).nextBytes(it) }
        var two = ByteArray(2 * mib - 100_000).also { Random(2).nextBytes(it) }
        val f1 = file(30, one.size) { one }
        val f2 = file(3, two.size) { two }
        val segId = ByteArray(16) { (it + 88).toByte() }
        val p = PackMath.pack(listOf(PackMath.Item(f1.idHex, f1.size), PackMath.Item(f2.idHex, f2.size)), { TransferMath.hex(segId) }, segBytes)
        val src = SealedSource.segment(segId, p.pieces, mapOf(f1.idHex to f1, f2.idHex to f2), { key.copyOf() }, hashes, segment = segBytes)
        val o = DeskSealed.Offer(src.idHex, "backup", src.size, source = src)
        sealed.offer(rig.device(), o)
        rig.conn().request("GET", "/v1/sealed/${o.id}?store=backup")
        two = two.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertFalse(sealed.challenge(rig.device(), "backup", o.id))
        assertEquals("changed", state(o).failure)
        assertEquals("the file that changed, not the segment", f2.idHex, state(o).changed)
        assertTrue("nothing was asked", TransferPc(rig).events().isEmpty())
    }

    @Test fun aBigPublicFilesVerifyIdLivesLongEnoughToReadItAllAgain() {
        start()
        // 10 GB on the PC: read again at 50 MB/s that is over 3 minutes, far past 60 s.
        val size = 10_000_000_000L
        fun at(pos: Long) = ((pos * 2654435761L) ushr 13).toByte()
        val read = { pos: Long, len: Int -> ByteArray(len) { at(pos + it) } }
        val sha = "ab".repeat(32)
        val id = "f".repeat(32)
        sealed.offer(rig.device(), DeskSealed.Offer(id, "offload", size, sha256 = sha, check = Verifier.plain(size, read)))
        val ttl = DeskSealed.verifyMs(size)
        assertEquals(DeskUpload.VALID_MS + size / 50_000, ttl)
        assertEquals("a small file keeps 60 s", DeskUpload.VALID_MS, DeskSealed.verifyMs(4096))
        val pc = TransferPc(rig)
        fun answer(ev: JSONObject): JSONObject {
            val nonce = java.util.Base64.getUrlDecoder().decode(ev.getString("nonce"))
            val r = ev.getJSONArray("ranges")
            val hashes = JSONArray()
            for (i in 0 until r.length()) { val a = r.getJSONArray(i).getLong(0); val b = r.getJSONArray(i).getLong(1); hashes.put(TransferMath.challengeHash(nonce, read(a, (b - a + 1).toInt()))) }
            return JSONObject().put("sha256", sha).put("ranges", hashes)
        }
        assertTrue(sealed.challenge(rig.device(), "offload", id))
        // The PC took minutes to read it all: the event and its reqId are both still there.
        now.addAndGet(ttl - 5_000)
        val ev = pc.next("verify")
        assertEquals(204, pc.verify(ev.getString("reqId"), answer(ev)).code)
        assertTrue(sealed.state(rig.device().id, "offload", id)!!.verified)
        // It does run out.
        assertTrue(sealed.challenge(rig.device(), "offload", id))
        val ev2 = pc.next("verify")
        now.addAndGet(ttl)
        assertEquals(404, pc.verify(ev2.getString("reqId"), answer(ev2)).code)
    }

    @Test fun aPlainFileIsCheckedAtAnyOffsetAndItsEventIsPublic() {
        start()
        val plain = ByteArray(20 * mib + 3).also { Random(3).nextBytes(it) }
        val sha = TransferPc.listHash(plain)
        val id = "c".repeat(32)
        val o = DeskSealed.Offer(id, "offload", plain.size.toLong(), sha256 = sha,
            check = Verifier.plain(plain.size.toLong()) { pos, len -> plain.copyOfRange(pos.toInt(), pos.toInt() + len) })
        assertEquals(DeskEvents.Kind.PUBLIC, o.kind)
        sealed.offer(rig.device(), o)
        val pc = TransferPc(rig)
        assertEquals(200, pc.stored("offload", id, plain.size.toLong(), sha).code)
        assertTrue(sealed.challenge(rig.device(), "offload", id))
        val ev = pc.next("verify")
        val ranges = ev.getJSONArray("ranges")
        assertEquals(8, ranges.length())
        for (i in 0 until 8) assertEquals(mib.toLong(), ranges.getJSONArray(i).getLong(1) - ranges.getJSONArray(i).getLong(0) + 1)
        assertEquals(204, pc.verify(ev.getString("reqId"), pc.answer(ev, plain)).code)
        assertTrue(state(o).verified)
        // /sealed serves no plain file.
        assertEquals(404, rig.conn().request("GET", "/v1/sealed/$id?store=offload").code)
    }

    @Test fun aFileOnlyThePcHasIsCheckedAgainstTheSlicesRecordedWhenItWent() {
        start()
        val held = ByteArray(5 * mib + 10).also { Random(4).nextBytes(it) }
        val slices = (0 until TransferMath.slices(held.size.toLong())).map { i ->
            TransferMath.slice(i, held.size.toLong()).let { r -> TransferMath.sliceHash(held, r.first.toInt(), (r.last - r.first + 1).toInt()) }
        }
        val id = "d".repeat(32)
        val dev = rig.device()
        val pcHolds = held.copyOf()
        val o = DeskSealed.Offer(id, "offload", held.size.toLong(), sha256 = TransferMath.listHashHex(slices), kind = DeskEvents.Kind.SEALED,
            check = Verifier.recorded(held.size.toLong(), slices) { r -> upload.pull(dev, id, r.first, r.last, "offload", DeskEvents.Kind.SEALED, 10_000) })
        sealed.offer(dev, o)
        val pc = TransferPc(rig)
        // The PC serves fetches as the phone works out the challenge, then answers it.
        val stop = AtomicBoolean()
        val answered = AtomicBoolean()
        val serving = Thread {
            while (!stop.get()) {
                for (e in runCatching { pc.events() }.getOrDefault(emptyList())) {
                    val b = e.getJSONObject("body")
                    when (e.getString("type")) {
                        "fetch" -> pc.put(b.getString("reqId"), pcHolds.copyOfRange(b.getLong("start").toInt(), minOf(b.getLong("end").toInt() + 1, pcHolds.size)), pcHolds.size.toLong())
                        "verify" -> { pc.verify(b.getString("reqId"), pc.answer(b, pcHolds)); answered.set(true) }
                    }
                }
            }
        }.apply { start() }
        try {
            assertTrue(sealed.challenge(dev, "offload", id))
            val until = System.nanoTime() + 20_000_000_000
            while (!answered.get() && System.nanoTime() < until) Thread.sleep(20)
            Thread.sleep(200)
            assertTrue(state(o).verified)
            // A slice changed on the PC's disk: the fetched slice doesn't hash as recorded.
            pcHolds[3 * mib + 7] = (pcHolds[3 * mib + 7].toInt() xor 1).toByte()
            answered.set(false)
            assertFalse(sealed.challenge(dev, "offload", id))
            assertEquals("mismatch", state(o).failure)
        } finally { stop.set(true); serving.join(30_000) }
    }

    @Test fun aPcThatNeverAnswersTheFetchIsUnreachableNotAMismatch() {
        start()
        val held = ByteArray(3 * mib + 10).also { Random(5).nextBytes(it) }
        val slices = (0 until TransferMath.slices(held.size.toLong())).map { i ->
            TransferMath.slice(i, held.size.toLong()).let { r -> TransferMath.sliceHash(held, r.first.toInt(), (r.last - r.first + 1).toInt()) }
        }
        val id = "c".repeat(32)
        val dev = rig.device()
        // The PC is away: nobody takes the fetch event, so the pull runs out.
        val o = DeskSealed.Offer(id, "offload", held.size.toLong(), sha256 = TransferMath.listHashHex(slices), kind = DeskEvents.Kind.SEALED,
            check = Verifier.recorded(held.size.toLong(), slices) { r -> upload.pull(dev, id, r.first, r.last, "offload", DeskEvents.Kind.SEALED, 300) })
        sealed.offer(dev, o)
        assertFalse(sealed.challenge(dev, "offload", id))
        assertEquals("a good, sole copy isn't called bad", "unreachable", state(o).failure)
        // The same for a pull that throws, and one that gives nothing; a slice that came and hashes wrong is a mismatch.
        fun prepared(pull: (LongRange) -> ByteArray?) =
            (Verifier.prepare(Verifier.recorded(held.size.toLong(), slices, pull), "0".repeat(64), ByteArray(16), Random(1)) as? Verifier.Prepared.Failed)?.why
        assertEquals("unreachable", prepared { throw java.io.IOException("offline") })
        assertEquals("unreachable", prepared { null })
        assertEquals("mismatch", prepared { r -> held.copyOfRange(r.first.toInt(), r.last.toInt() + 1).also { it[0] = (it[0].toInt() xor 1).toByte() } })
        assertEquals(null, prepared { r -> held.copyOfRange(r.first.toInt(), r.last.toInt() + 1) })
    }

    @Test fun aSealedSourceNotSentYetCantBeChallenged() {
        start()
        val id = ByteArray(16) { (it + 50).toByte() }
        val f = SealedSource.SealedFile(id, "{}".toByteArray(), 10) { ByteArrayInputStream(ByteArray(10)) }
        val src = SealedSource.single(f, { key.copyOf() }, hashes)
        sealed.offer(rig.device(), DeskSealed.Offer(src.idHex, "backup", src.size, source = src))
        assertFalse(sealed.challenge(rig.device(), "backup", src.idHex))
        assertEquals("unsent", sealed.state(rig.device().id, "backup", src.idHex)!!.failure)
        assertFalse(sealed.challenge(rig.device(), "backup", "e".repeat(32)))
        assertTrue(Verifier.check(Verifier.Challenge(ByteArray(16), emptyList(), emptyList(), "ab"), "AB", emptyList()))
        assertFalse(Verifier.check(Verifier.Challenge(ByteArray(16), emptyList(), emptyList(), "ab"), "ab", null))
        JSONObject()
    }
}
