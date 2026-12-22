package app.videobrowser.desk.clip

import app.videobrowser.desk.DeskLibrary
import app.videobrowser.desk.DeskVideo
import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import app.videobrowser.desk.OpsQueue
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.StubPhone
import app.videobrowser.player.data.VideoRef
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🎚 A player without libVLC. */
class FakePlayer : Transport {
    override var shownMs = 0L
    override val frameMs = 40.0
    override var going = false
    override var ended = false
    val log = ArrayList<String>()
    override fun resume() { going = true; ended = false; log += "resume" }
    override fun hold() { going = false; log += "hold" }
    override fun seek(ms: Long) { shownMs = ms; if (ended) { ended = false; going = false }; log += "seek $ms" }
    override fun step() { going = false; shownMs += 40; log += "step" }
    override fun back() { going = false; shownMs -= 40; log += "back" }
    override fun rate(r: Float) { log += "rate $r" }
}

/** ✂ Marking with the keys, against the phone's rules ([StubPhone] with `/v1/ops`), with a fake clock. */
class ClipSessionTest {
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val model = phone.serveOps()
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val video = model.video(model.pub, mid, durationMs = 60_000).also { model.publish(phone) }
    private var clock = 10_000L
    private val client = run { phone.paired += me.fingerprintHex; PhoneClient(me, phone.phone(), { true }) }
    private val q = OpsQueue(
        DeskLibrary.PUBLIC, { b, t -> client.call("POST", "/v1/ops", b, timeoutMs = t) },
        { (client.library(null) as PhoneClient.LibraryAnswer.Changed).library }, now = { clock },
    )
    private val p = FakePlayer()
    private fun lib() = (client.library(null) as PhoneClient.LibraryAnswer.Changed).library
    private val s = ClipSession(mid, p, lib().byMid[mid], { q }, { clock })

    @After fun tearDown() { client.close(); phone.close() }

    private fun read() = lib().let { s.sync(it.byMid[mid], it.rev) }
    private fun send() { assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true)); read() }
    private fun ab(from: Long, to: Long) { p.shownMs = from; s.act(ClipAction.SET_A); p.shownMs = to; s.act(ClipAction.SET_B) }
    private fun ops(): List<JsonObject> = J.parse(model.bodies.last())!!.arr("ops").map { it as JsonObject }

    @Test fun `I, O and S make a clip at the times of the frames on screen, on the phone after 250 ms`() {
        ab(1_234, 5_678)
        s.act(ClipAction.SAVE)
        assertEquals("shows here at once", listOf(1_234L to 5_678L), s.clips.map { it.start to it.end })
        assertNull(s.a)
        assertEquals("⏳ 1 change waiting for the phone", ClipSession.waitingText(q.waiting))
        clock += 249
        assertFalse(q.due())
        clock += 1
        assertEquals(OpsQueue.Sent.ACKED, q.pump())
        val op = ops().single()
        assertEquals("clip.add", op.str("op"))
        assertEquals(listOf(1_234L to 5_678L), video.clips.map { it.start to it.end })
        assertEquals("✓ Saved to phone", ClipSession.waitingText(q.waiting))
        read()
        assertEquals(video.clips.single().id, s.clips.single().id)
    }

    @Test fun `with a clip selected, S saves into it, expecting it as last seen`() {
        val c = model.clip(video, 20_000, 26_000); model.publish(phone); read()
        s.act(ClipAction.CLIP_NEXT)
        assertEquals(20_000L, s.a); assertEquals(26_000L, s.b)
        assertEquals("seek 20000", p.log.last())
        p.shownMs = 26_400; s.act(ClipAction.SET_B); s.act(ClipAction.SAVE)
        send()
        val op = ops().single()
        assertEquals("clip.set", op.str("op"))
        assertEquals(c.id, op.str("clipId"))
        assertEquals(26_000L, op.obj("expect")!!.long("end"))
        assertFalse("start" in op)
        assertEquals(26_400L, c.end)
        assertEquals("still selected", c.id, s.selected!!.id)
    }

    @Test fun `a time past the length the phone has is never refused`() {
        ab(59_000, 75_000)
        s.act(ClipAction.SAVE)
        p.shownMs = 80_000; s.act(ClipAction.MARK)
        send()
        assertEquals(75_000L, video.clips.single().end)
        assertTrue(80_000L in video.marks)
    }

    @Test fun `nothing is saved without both ends or shorter than a clip can be`() {
        s.act(ClipAction.SAVE)
        p.shownMs = 1_000; s.act(ClipAction.SET_A); s.act(ClipAction.SAVE)
        assertEquals("Set A and B first (I and O)", s.notice)
        ab(1_000, 1_100); s.act(ClipAction.SAVE)
        assertEquals("A clip is at least 0.2 s long", s.notice)
        // B before A starts a new pair.
        p.shownMs = 500; s.act(ClipAction.SET_B)
        assertNull(s.a); assertEquals(500L, s.b)
        p.shownMs = 900; s.act(ClipAction.SET_A)
        assertNull(s.b)
        assertEquals(0, q.waiting)
    }

    @Test fun `rate, delete, and undo and redo send the opposite ops`() {
        val c = model.clip(video, 1_000, 3_000); c.name = "goal"; c.tags = listOf("a"); model.publish(phone); read()
        s.act(ClipAction.CLIP_NEXT)
        s.act(ClipAction.RATE_4); send()
        assertEquals(4, c.rating)
        s.act(ClipAction.UNDO); send()
        assertEquals("clip.set", ops().single().str("op"))
        assertEquals(4, ops().single().obj("expect")!!.int("rating"))
        assertEquals(0, c.rating)
        s.act(ClipAction.REDO); send()
        assertEquals(4, c.rating)

        s.act(ClipAction.DELETE)
        assertTrue(s.clips.isEmpty())
        send()
        assertTrue(video.clips.isEmpty())
        s.act(ClipAction.UNDO); send()
        val back = video.clips.single()
        assertEquals(listOf("goal", 4, listOf("a"), 1_000L, 3_000L), listOf(back.name, back.rating, back.tags, back.start, back.end))
        // Older history still finds the clip that came back as a new one.
        s.act(ClipAction.UNDO); send()
        assertEquals(0, video.clips.single().rating)
        s.act(ClipAction.REDO); s.act(ClipAction.REDO); send()
        assertTrue(video.clips.isEmpty())
        s.act(ClipAction.REDO)
        assertEquals("Nothing to redo", s.notice)
    }

    @Test fun `a clip made, changed and undone before the phone has answered`() {
        ab(1_000, 2_000); s.act(ClipAction.SAVE)
        s.act(ClipAction.CLIP_BACK)
        s.act(ClipAction.RATE_5)
        assertEquals(5, s.clips.single().rating)
        while (q.waiting > 0) q.pump(force = true)
        read()
        assertEquals(5, video.clips.single().rating)
        assertEquals("the selection follows the phone's id", video.clips.single().id, s.selected?.id)
        s.act(ClipAction.UNDO); s.act(ClipAction.UNDO)
        assertTrue(s.clips.isEmpty())
        send()
        assertTrue(video.clips.isEmpty())
        s.act(ClipAction.REDO); s.act(ClipAction.REDO)
        while (q.waiting > 0) q.pump(force = true)
        assertEquals(5, video.clips.single().rating)
    }

    @Test fun `marks are added where the phone would, and the nearest one goes`() {
        p.shownMs = 10_000; s.act(ClipAction.MARK)
        p.shownMs = 10_400; s.act(ClipAction.MARK)
        assertEquals("There's a mark here already", s.notice)
        p.shownMs = 30_000; s.act(ClipAction.MARK)
        assertEquals(listOf(10_000L, 30_000L), s.marks)
        p.shownMs = 21_000; s.act(ClipAction.UNMARK)
        assertEquals(listOf(10_000L), s.marks)
        send()
        assertEquals(listOf(10_000L), video.marks.toList())
        s.act(ClipAction.UNDO); send()
        assertEquals(listOf(10_000L, 30_000L), video.marks.toList())
    }

    @Test fun `up and down go through marks and clip edges`() {
        model.clip(video, 5_000, 8_000); video.marks += 6_000L; model.publish(phone); read()
        val seen = ArrayList<Long>()
        repeat(3) { s.act(ClipAction.POINT_NEXT); seen += p.shownMs }
        s.act(ClipAction.POINT_NEXT)
        assertEquals("No mark or clip after this", s.notice)
        repeat(2) { s.act(ClipAction.POINT_BACK); seen += p.shownMs }
        assertEquals(listOf(5_000L, 6_000L, 8_000L, 6_000L, 5_000L), seen)
    }

    @Test fun `J, K and L shuttle`() {
        s.act(ClipAction.FASTER); assertEquals(1, s.speed); assertTrue(p.going)
        s.act(ClipAction.FASTER); assertEquals(2, s.speed)
        s.act(ClipAction.FASTER); assertEquals(4, s.speed)
        s.act(ClipAction.FASTER); assertEquals(4, s.speed)
        s.act(ClipAction.PAUSE); assertEquals(1, s.speed); assertFalse(p.going)
        assertEquals(listOf("resume", "rate 2.0", "rate 4.0", "rate 1.0", "hold"), p.log)
        p.shownMs = 40_000
        val at = ArrayList<Long>()
        repeat(4) { s.act(ClipAction.JUMP_BACK); at += p.shownMs }
        assertEquals("2, 4, 8, 8 s", listOf(38_000L, 34_000L, 26_000L, 18_000L), at)
        s.act(ClipAction.PAUSE)
        s.act(ClipAction.JUMP_BACK); assertEquals(16_000L, p.shownMs)
    }

    @Test fun `a file over 60 Mbps shuttles at 2x at most`() {
        val heavy = DeskVideo(mid, VideoRef(uri = "vbdesk:$mid", name = "4k.mp4", size = 100_000_000L / 8 * 60, durationMs = 60_000))
        val h = ClipSession(mid, p, heavy, { q })
        repeat(3) { h.act(ClipAction.FASTER) }
        assertEquals(2, h.speed)
        assertEquals("2× is the fastest for this file over Wi-Fi", h.notice)
    }

    @Test fun `Enter loops A to B, also when B is the end of the video`() {
        ab(1_000, 2_000)
        s.act(ClipAction.LOOP)
        assertTrue(s.looping && p.going); assertEquals(1_000L, p.shownMs)
        p.shownMs = 1_990; s.tick(); assertEquals(1_990L, p.shownMs)
        p.shownMs = 2_005; s.tick(); assertEquals(1_000L, p.shownMs)
        p.shownMs = 1_995; p.ended = true; p.going = false; s.tick()
        assertEquals(1_000L, p.shownMs); assertTrue(p.going)
        // Paused past B, it stays there.
        p.going = false; p.shownMs = 2_100; s.tick(); assertEquals(2_100L, p.shownMs)
        s.act(ClipAction.CLEAR)
        assertFalse(s.looping); assertNull(s.a); assertNull(s.b)
    }

    @Test fun `a change made on the phone meanwhile shows, and doesn't block another clip's`() {
        val one = model.clip(video, 1_000, 2_000); val two = model.clip(video, 5_000, 6_000); model.publish(phone); read()
        s.pick(s.clips[1])
        s.act(ClipAction.RATE_3)
        model.phoneEdit(model.pub) { one.name = "phone" }; model.publish(phone)
        read()
        assertEquals("the phone's change and the one waiting here", listOf("phone" to 0, "" to 3), s.clips.map { it.name to it.rating })
        send()
        assertEquals(3, two.rating)
        assertEquals("phone", one.name)
    }

    @Test fun `a clip deleted on the phone meanwhile is said, and what's shown follows the phone`() {
        val c = model.clip(video, 1_000, 2_000); model.publish(phone); read()
        val said = ArrayList<String>(); q.onNotice = { said += it }
        s.act(ClipAction.CLIP_NEXT); s.act(ClipAction.RATE_2)
        model.phoneEdit(model.pub) { video.clips.remove(c) }; model.publish(phone)
        assertEquals(OpsQueue.Sent.CONFLICT_REBASED, q.pump(force = true))
        assertEquals(listOf("1 change couldn't be made: the clip was deleted on the phone"), said)
        read()
        assertTrue(s.clips.isEmpty())
        s.act(ClipAction.UNDO)
        assertEquals("That clip was deleted on the phone", s.notice)
        assertEquals(0, q.waiting)
    }

    @Test fun `a change the phone refused stops showing after a moment`() {
        ab(1_000, 2_000); s.act(ClipAction.SAVE)
        val v = lib()
        q.wipe() // as a refused batch leaves it: nothing waiting, and never in the library
        s.sync(v.byMid[mid], v.rev)
        assertEquals("the library may still be on its way", 1, s.clips.size)
        clock += ClipSession.SETTLE_MS
        s.settle()
        assertTrue(s.clips.isEmpty())
    }

    @Test fun `a clip just saved stays on screen while the phone's library is still being read`() {
        ab(1_000, 2_000)
        s.act(ClipAction.SAVE)
        assertEquals(OpsQueue.Sent.ACKED, q.pump(force = true))
        repeat(5) { clock += ClipSession.SETTLE_MS; s.settle(reading = true) }
        assertEquals("the phone has it, its library isn't here yet", 1, s.clips.size)
        s.settle()
        assertEquals("a moment for it to be shown", 1, s.clips.size)
        read(); s.settle()
        assertEquals(1, s.clips.size)
    }

    @Test fun `with no queue, or the video gone, nothing is made and it says so`() {
        val alone = ClipSession(mid, p, lib().byMid[mid], { null })
        p.shownMs = 5_000; alone.act(ClipAction.MARK)
        assertEquals("Can't save to the phone right now", alone.notice)
        assertTrue(alone.marks.isEmpty())
        s.sync(null, "gone")
        s.act(ClipAction.MARK)
        assertEquals("This video is no longer on the phone", s.notice)
        assertEquals(0, q.waiting)
    }

    @Test fun `the wipe forgets everything, and no key does anything after it`() {
        ab(1_000, 2_000); s.act(ClipAction.SAVE); p.shownMs = 3_000; s.act(ClipAction.MARK); s.act(ClipAction.SET_A)
        val n = q.waiting
        s.wipe()
        for (a in ClipAction.entries) s.act(a)
        s.playPause()
        assertEquals(n, q.waiting)
        assertNull(s.a); assertNull(s.notice); assertNull(s.selected)
        assertTrue(s.clips.isEmpty() && s.marks.isEmpty())
    }
}
