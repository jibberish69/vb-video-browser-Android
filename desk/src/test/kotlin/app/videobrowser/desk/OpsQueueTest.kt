package app.videobrowser.desk

import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.str
import app.videobrowser.player.data.Clip
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files

/** 📤 OpsQueue: batching, the 409 rebase, safe resends, the private queue's wipe, the sealed public queue. */
class OpsQueueTest {
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val anyAddress: (InetAddress) -> Boolean = { true }
    private val model = phone.serveOps()
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val video = model.video(model.pub, mid, durationMs = 60_000).also { model.publish(phone) }
    private var clock = 10_000L
    private val dir = Files.createTempDirectory("vbdesk-ops")

    @After fun tearDown() { phone.close(); dir.toFile().deleteRecursively() }

    private fun client(): PhoneClient {
        phone.paired += me.fingerprintHex
        return PhoneClient(me, phone.phone(), anyAddress)
    }

    private fun queue(c: PhoneClient, area: String = DeskLibrary.PUBLIC, disk: PendingOps? = null,
                      send: ((ByteArray, Long) -> PhoneClient.Answer)? = null): OpsQueue {
        val base = OpsQueue.forPhone(c, area)
        return OpsQueue(
            area, send ?: { b, t -> c.call("POST", "/v1/ops", b, timeoutMs = t) },
            fetch = { if (area == DeskLibrary.PUBLIC) (c.library(null) as PhoneClient.LibraryAnswer.Changed).library else (c.privateLibrary(null) as? PhoneClient.PrivateAnswer.Changed)?.library },
            disk = disk, now = { clock },
        ).also { assertEquals(area, base.area) }
    }

    private fun lib(c: PhoneClient) = (c.library(null) as PhoneClient.LibraryAnswer.Changed).library
    private fun ids(body: String): List<String> = J.parse(body)!!.arr("ops").map { (it as JsonObject).str("id") }

    @Test fun `ops wait 250 ms after the last key, or go at 20`() = client().use { c ->
        val q = queue(c)
        q.add(Ops.markAdd(mid, 1000))
        assertFalse(q.due())
        clock += 249
        assertFalse(q.due())
        assertEquals(1, q.waitMs())
        clock += 1
        assertTrue(q.due())
        assertEquals(OpsQueue.Sent.ACKED, q.pump())
        assertEquals(0, q.waiting)
        repeat(19) { q.add(Ops.markAdd(mid, 2000L + it)) }
        assertFalse(q.due())
        q.add(Ops.markAdd(mid, 5000))
        assertTrue(q.due())
        assertEquals(OpsQueue.Sent.ACKED, q.pump())
        assertEquals(21, video.marks.size)
        assertEquals(2, model.applied)
    }

    @Test fun `a clip added and changed before the phone answers gets the phone's id`() = client().use { c ->
        val q = queue(c)
        val add = Ops.clipAdd(mid, Clip("", 1000, 5000, created = 0))
        val pending = Ops.pending(add.str("id"))
        q.add(add)
        q.add(Ops.clipSet(mid, pending, Clip("", 1000, 5000, created = 0), Clip("", 1000, 6000, rating = 4, created = 0))!!)
        assertNull(q.clipIdFor(pending))
        // The add goes alone (the set can't name the clip yet), then the set with the phone's id.
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertEquals(1, ids(model.bodies.last()).size)
        val real = q.clipIdFor(pending)!!
        assertEquals(video.clips.single().id, real)
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertEquals(6000L, video.clips.single().end)
        assertEquals(4, video.clips.single().rating)
        assertTrue(model.bodies.last().contains("\"clipId\":\"$real\""))
    }

    @Test fun `a 409 rebases only the changed target and keeps the other ids`() = client().use { c ->
        val clip = model.clip(video, 20_000, 26_000).also { model.publish(phone) }
        val seen = lib(c).byMid.getValue(mid).clip(clip.id)!!
        // The phone (or another device) moves the clip's start meanwhile.
        model.phoneEdit(model.pub) { clip.start = 19_000 }
        model.publish(phone)
        val q = queue(c)
        val mark = Ops.markAdd(mid, 3000)
        val set = Ops.clipSet(mid, clip.id, seen, seen.copy(end = 26_400))!!
        q.addAll(listOf(mark, set))
        assertEquals(OpsQueue.Sent.CONFLICT_REBASED, q.pump(force = true))
        assertEquals(0, model.applied)
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        val resent = ids(model.bodies.last())
        assertEquals(mark.str("id"), resent[0])
        assertNotEquals(set.str("id"), resent[1])
        assertEquals(19_000L, clip.start)
        assertEquals(26_400L, clip.end)
        assertTrue(3000L in video.marks)
    }

    @Test fun `two changes to one clip in one batch are made again in order after a 409`() = client().use { c ->
        val clip = model.clip(video, 20_000, 26_000).also { model.publish(phone) }
        val seen = lib(c).byMid.getValue(mid).clip(clip.id)!!
        // Two keys inside the quiet window: each change starts from what the one before it left.
        val first = seen.copy(end = 26_400)
        val q = queue(c)
        q.addAll(listOf(Ops.clipSet(mid, clip.id, seen, first)!!, Ops.clipSet(mid, clip.id, first, first.copy(end = 26_800))!!))
        model.phoneEdit(model.pub) { clip.start = 19_000 }
        model.publish(phone)
        assertEquals(OpsQueue.Sent.CONFLICT_REBASED, q.pump(force = true))
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertEquals(19_000L, clip.start)
        assertEquals(26_800L, clip.end)
        assertEquals(0, q.waiting)
        assertEquals(2, model.bodies.size)
    }

    @Test fun `a change then a delete of one clip are made again in order after a 409`() = client().use { c ->
        val clip = model.clip(video, 20_000, 26_000).also { model.publish(phone) }
        val seen = lib(c).byMid.getValue(mid).clip(clip.id)!!
        val q = queue(c)
        q.addAll(listOf(Ops.clipSet(mid, clip.id, seen, seen.copy(rating = 3))!!, Ops.clipDelete(mid, clip.id, seen.copy(rating = 3))))
        model.phoneEdit(model.pub) { clip.end = 27_000 }
        model.publish(phone)
        assertEquals(OpsQueue.Sent.CONFLICT_REBASED, q.pump(force = true))
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertTrue(video.clips.isEmpty())
        assertEquals(0, q.waiting)
    }

    @Test fun `a change the phone keeps refusing is dropped, and repeated 409s wait`() = client().use { c ->
        val clip = model.clip(video, 20_000, 26_000).also { model.publish(phone) }
        val seen = lib(c).byMid.getValue(mid).clip(clip.id)!!
        var sends = 0
        val q = queue(c, send = { b, _ ->
            sends++
            val ids = ids(String(b, Charsets.UTF_8)).joinToString(",") { "\"$it\"" }
            PhoneClient.Answer(409, emptyMap(), """{"error":{"code":"conflict","message":"x"},"conflicts":[$ids]}""".toByteArray())
        })
        val notices = ArrayList<String>()
        q.onNotice = { notices += it }
        q.add(Ops.clipSet(mid, clip.id, seen, seen.copy(rating = 2))!!)
        clock += 1_000
        assertTrue(q.due())
        assertEquals(OpsQueue.Sent.CONFLICT_REBASED, q.pump())
        // The first 409 goes again at once; the next one waits.
        assertTrue(q.due())
        assertEquals(OpsQueue.Sent.CONFLICT_REBASED, q.pump())
        assertFalse(q.due())
        assertTrue(q.waitMs(60_000) > 0)
        var rounds = 2
        while (q.waiting > 0 && rounds < 10) { clock += 60_000; q.pump(); rounds++ }
        assertEquals(0, q.waiting)
        assertEquals(1 + OpsQueue.MAX_REBASES, sends)
        assertEquals(listOf("1 change couldn't be made: it kept changing on the phone"), notices)
        assertEquals(0, model.applied)
    }

    @Test fun `an op on a clip deleted on the phone is dropped, and says so`() = client().use { c ->
        val clip = model.clip(video, 1000, 2000).also { model.publish(phone) }
        val seen = lib(c).byMid.getValue(mid).clip(clip.id)!!
        model.phoneEdit(model.pub) { video.clips.clear() }
        model.publish(phone)
        val q = queue(c)
        val notices = ArrayList<String>()
        q.onNotice = { notices += it }
        q.add(Ops.clipSet(mid, clip.id, seen, seen.copy(rating = 5))!!)
        q.pump(force = true)
        // The phone says 409: its target isn't there any more, so there's nothing to make again.
        assertEquals(0, q.waiting)
        assertEquals(listOf("1 change couldn't be made: the clip was deleted on the phone"), notices)
        assertEquals(0, model.applied)
    }

    @Test fun `a conflict on a clip that is then deleted drops the op with the clip message`() = client().use { c ->
        val clip = model.clip(video, 1000, 2000).also { model.publish(phone) }
        val seen = lib(c).byMid.getValue(mid).clip(clip.id)!!
        model.phoneEdit(model.pub) { clip.end = 2500 }
        model.publish(phone)
        val notices = ArrayList<String>()
        // The library read for the rebase comes after the clip went.
        val q = OpsQueue(DeskLibrary.PUBLIC, { b, t -> c.call("POST", "/v1/ops", b, timeoutMs = t) }, fetch = {
            model.phoneEdit(model.pub) { video.clips.clear() }; model.publish(phone); lib(c)
        }, now = { clock })
        q.onNotice = { notices += it }
        q.add(Ops.clipSet(mid, clip.id, seen, seen.copy(rating = 5))!!)
        assertEquals(OpsQueue.Sent.CONFLICT_REBASED, q.pump(force = true))
        assertEquals(listOf("1 change couldn't be made: the clip was deleted on the phone"), notices)
        assertEquals(0, q.waiting)
    }

    @Test fun `the phone playing a video or another device editing another clip doesn't block a batch`() = client().use { c ->
        val a = model.clip(video, 1000, 2000)
        val b = model.clip(video, 3000, 4000).also { model.publish(phone) }
        val seen = lib(c).byMid.getValue(mid).clip(a.id)!!
        model.phoneEdit(model.pub) { b.rating = 3 }
        model.publish(phone)
        val q = queue(c)
        q.add(Ops.clipSet(mid, a.id, seen, seen.copy(end = 2200))!!)
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertEquals(2200L, a.end)
    }

    @Test fun `an I-O error resends the very same batch, and the phone's replay answers it`() = client().use { c ->
        var lose = true
        val q = queue(c, send = { body, t ->
            val a = c.call("POST", "/v1/ops", body, timeoutMs = t)
            if (lose) { lose = false; throw IOException("answer lost") }
            a
        })
        q.add(Ops.clipAdd(mid, Clip("", 1000, 2000, created = 0)))
        assertEquals(OpsQueue.Sent.RETRY_LATER, q.pump(force = true))
        assertEquals(1, model.applied)
        assertFalse(q.due())
        clock += OpsQueue.RETRY_MS
        assertEquals(OpsQueue.Sent.ACKED, q.pump())
        assertEquals(ids(model.bodies[0]), ids(model.bodies[1]))
        // Applied once only.
        assertEquals(1, model.applied)
        assertEquals(1, video.clips.size)
    }

    @Test fun `a busy phone gets the same batch again later`() = client().use { c ->
        model.busy = true
        val q = queue(c)
        q.add(Ops.markAdd(mid, 1))
        assertEquals(OpsQueue.Sent.RETRY_LATER, q.pump(force = true))
        q.add(Ops.markAdd(mid, 2))
        model.busy = false
        clock += OpsQueue.MAX_RETRY_MS
        assertEquals(OpsQueue.Sent.ACKED, q.pump())
        // The later op didn't join the batch already sent.
        assertEquals(ids(model.bodies[0]), ids(model.bodies[1]))
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertEquals(setOf(1L, 2L), video.marks.toSet())
    }

    @Test fun `a change that can't be made goes alone, and the library is read again`() = client().use { c ->
        val q = queue(c)
        var stale = 0
        q.onStale = { stale++ }
        q.addAll(listOf(Ops.markAdd(mid, 1000), Ops.clipAdd(mid, Clip("", 5000, 4000, created = 0)), Ops.markAdd(mid, 2000)))
        assertEquals(OpsQueue.Sent.DROPPED, q.pump(force = true))
        assertEquals(1, stale)
        // Nothing of it was applied: atomic on the phone. The other two go again.
        assertTrue(video.marks.isEmpty())
        assertEquals(2, q.waiting)
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertEquals(setOf(1000L, 2000L), video.marks.toSet())
        assertEquals(0, q.waiting)
    }

    @Test fun `changes to a video that's gone go together, silently when it's only its place`() = client().use { c ->
        phone.features = phone.features + "ops2"
        val q = queue(c)
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        q.onNotice = { said += it }
        val gone = "G".padEnd(22, 'x')
        q.addAll(listOf(Ops.videoSet(gone, pos = 5_000), Ops.markAdd(mid, 1000)))
        assertEquals(OpsQueue.Sent.DROPPED, q.pump(force = true))
        assertTrue("nobody asked for that: nothing is said", said.isEmpty())
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        q.addAll(listOf(Ops.videoSet(gone, fav = true), Ops.videoSet(mid, look = app.videobrowser.player.data.Look("4:3", 90, true), pos = 7_000), Ops.markAdd(gone, 5), Ops.videoSet(gone, pos = 1)))
        assertEquals(OpsQueue.Sent.DROPPED, q.pump(force = true))
        assertEquals(listOf("2 changes couldn't be made on the phone"), said)
        assertEquals(1, q.waiting)
        q.sendAll()
        assertEquals(0, q.waiting)
        assertEquals(7_000L, video.pos)
        assertEquals("""{"shape":"4:3","turn":90,"mirror":true}""", video.look.toString())
    }

    @Test fun `ops after a dropped clip add are dropped with it`() = client().use { c ->
        val q = queue(c)
        val add = Ops.clipAdd(mid, Clip("", 5000, 4000, created = 0))
        q.add(add)
        q.add(Ops.clipDelete(mid, Ops.pending(add.str("id")), Clip("", 5000, 4000, created = 0)))
        q.add(Ops.markAdd(mid, 7))
        assertEquals(OpsQueue.Sent.DROPPED, q.pump(force = true))
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        assertEquals(setOf(7L), video.marks.toSet())
        assertEquals(0, q.waiting)
    }

    @Test fun `a private batch after the scope ended wipes the private queue`() = client().use { c ->
        model.video(model.priv, "pT0wq2vX8sY1nC4dE5fG6h").also { model.publish(phone) }
        val q = queue(c, DeskLibrary.PRIVATE)
        q.add(Ops.markAdd("pT0wq2vX8sY1nC4dE5fG6h", 10))
        // No scope: the phone answers as for an unknown route.
        assertEquals(OpsQueue.Sent.WIPED, q.pump(force = true))
        assertEquals(0, q.waiting)
        assertEquals(0, model.applied)
    }

    @Test fun `a lock the owner starts sends the private queue first, within 2 s`() = client().use { c ->
        val pmid = "pT0wq2vX8sY1nC4dE5fG6h"
        val pv = model.video(model.priv, pmid).also { model.publish(phone) }
        phone.scopes[me.fingerprintHex] = StubPhone.Scope.REAL
        val q = queue(c, DeskLibrary.PRIVATE)
        q.add(Ops.markAdd(pmid, 10))
        val t0 = System.nanoTime()
        q.drainThenWipe()
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000)
        assertEquals(setOf(10L), pv.marks.toSet())
        assertEquals(0, q.waiting)
    }

    @Test fun `a lock the owner starts keeps to 2 s while a batch is already out`() = client().use { c ->
        val sends = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val release = java.util.concurrent.CountDownLatch(1)
        val out = java.util.concurrent.CountDownLatch(1)
        val q = queue(c, DeskLibrary.PRIVATE, send = { _, _ ->
            sends += System.nanoTime()
            out.countDown()
            // The first batch hangs (a phone that stopped answering mid-send, up to its 15 s timeout).
            release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            throw IOException("timed out")
        })
        q.add(Ops.markAdd("pT0wq2vX8sY1nC4dE5fG6h", 10))
        val pumping = Thread { q.pump(force = true) }.apply { start() }
        assertTrue(out.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        q.drainThenWipe(2_000)
        val took = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $took ms", took < 2_600)
        assertEquals(0, q.waiting)
        release.countDown()
        pumping.join(5_000)
        // Nothing else went out: only the batch that was already on its way.
        assertEquals(1, sends.size)
        assertEquals(OpsQueue.Sent.NOTHING, q.pump(force = true))
    }

    @Test fun `a lock it didn't start drops the private queue silently`() = client().use { c ->
        val q = queue(c, DeskLibrary.PRIVATE)
        val notices = ArrayList<String>()
        q.onNotice = { notices += it }
        q.add(Ops.markAdd("pT0wq2vX8sY1nC4dE5fG6h", 10))
        q.wipe()
        assertEquals(0, q.waiting)
        assertEquals(OpsQueue.Sent.NOTHING, q.pump(force = true))
        assertTrue(notices.isEmpty())
        assertTrue(model.bodies.isEmpty())
    }

    @Test fun `an answer to a batch sent before a wipe is ignored`() = client().use { c ->
        lateinit var q: OpsQueue
        q = queue(c, send = { b, t -> q.wipe(); c.call("POST", "/v1/ops", b, timeoutMs = t) })
        q.add(Ops.markAdd(mid, 1))
        assertEquals(OpsQueue.Sent.WIPED, q.pump(force = true))
        assertEquals(0, q.waiting)
    }

    @Test fun `a private 404 to a batch sent before a wipe keeps what was queued since`() = client().use { c ->
        lateinit var q: OpsQueue
        val later = Ops.markAdd("pT0wq2vX8sY1nC4dE5fG6h", 20)
        q = queue(c, DeskLibrary.PRIVATE, send = { _, _ ->
            // The scope ends while the batch is out, and the area is opened again with a new edit.
            q.wipe(); q.add(later)
            PhoneClient.Answer(404, emptyMap(), """{"error":{"code":"not_found","message":"x"}}""".toByteArray())
        })
        q.add(Ops.markAdd("pT0wq2vX8sY1nC4dE5fG6h", 10))
        assertEquals(OpsQueue.Sent.WIPED, q.pump(force = true))
        assertEquals(1, q.waiting)
    }

    @Test fun `the private queue never touches the disk`() {
        try { OpsQueue(DeskLibrary.PRIVATE, { _, _ -> throw IOException() }, { null }, PendingOps(dir, "fp", Sealer.Plain)); org.junit.Assert.fail() } catch (_: IllegalArgumentException) {}
    }

    /** A stand-in for DPAPI that changes every byte, so a plain file would show. */
    private object Xor : Sealer {
        override val suffix = ".dpapi"
        override fun seal(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0x5a).toByte() }
        override fun open(sealed: ByteArray) = seal(sealed)
    }

    @Test fun `the public queue is sealed on disk, survives a crash, and is gone when empty`() = client().use { c ->
        val disk = PendingOps(dir, phone.phone().fp, Xor)
        model.busy = true
        val q1 = queue(c, disk = disk)
        q1.add(Ops.markAdd(mid, 4242))
        q1.pump(force = true)
        assertTrue(Files.exists(dir.resolve("pending-ops.json.dpapi")))
        val raw = String(Files.readAllBytes(disk.file), Charsets.ISO_8859_1)
        assertFalse(raw.contains("mark.add"))
        assertFalse(raw.contains(mid))
        // "Crash": a new queue reads it back, with the batch already sent kept as it was.
        model.busy = false
        val q2 = queue(c, disk = PendingOps(dir, phone.phone().fp, Xor))
        assertEquals(1, q2.waiting)
        assertEquals(OpsQueue.Sent.ACKED, q2.pump(force = true))
        assertEquals(ids(model.bodies[0]), ids(model.bodies[1]))
        assertFalse(Files.exists(disk.file))
        // Another phone's queue is never read.
        val q3 = queue(c, disk = disk)
        q3.add(Ops.markAdd(mid, 1)); model.busy = true; q3.pump(force = true)
        assertEquals(0, OpsQueue(DeskLibrary.PUBLIC, { _, _ -> throw IOException() }, { null }, PendingOps(dir, "other", Xor)).waiting)
    }

    @Test fun `a sealer that doesn't work keeps nothing on disk`() = client().use { c ->
        model.busy = true
        val q = queue(c, disk = PendingOps(dir, "fp", Sealer.Unavailable("test")))
        q.add(Ops.markAdd(mid, 1))
        q.pump(force = true)
        assertEquals(0, Files.list(dir).count())
    }

    @Test fun `ops carry only what the phone reads`() {
        val before = Clip("a", 1000, 5000, rating = 1, name = "x", created = 0)
        val set = Ops.clipSet(mid, "a", before, before.copy(end = 6000, name = "y"))!!
        assertEquals("""{"start":1000,"end":5000,"name":"x"}""", set["expect"].toString())
        assertEquals(setOf("id", "op", "mid", "clipId", "expect", "end", "name"), set.keys)
        assertNull(Ops.clipSet(mid, "a", before, before.copy()))
        assertEquals(22, Ops.newId().length)
        val p = DeskPlaylist("p", "S", listOf(mid), 1, 77)
        assertEquals("""{"updated":77}""", Ops.playlistDelete(p)["expect"].toString())
        assertNull(Ops.playlistSet(p, name = "S"))
        try { Ops.playlistAdd("x", emptyList()); org.junit.Assert.fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun `playlists round trip, and a deleted one is reported`() = client().use { c ->
        val q = queue(c)
        q.add(Ops.playlistAdd("Summer", listOf(mid)))
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        val p = lib(c).playlists.single()
        model.phoneEdit(model.pub) { model.pub.playlists.clear() }
        model.publish(phone)
        val notices = ArrayList<String>()
        q.onNotice = { notices += it }
        q.add(Ops.playlistSet(p, name = "Winter")!!)
        q.pump(force = true)
        assertEquals(1, notices.size)
        assertEquals(0, q.waiting)
    }
}
