package app.videobrowser.player

import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskOps
import app.videobrowser.player.desk.DeskPerDevice
import app.videobrowser.player.desk.DeskRoute
import app.videobrowser.player.desk.DeskRoutes
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress

/**
 * 🖥 The desk server's wave 1 hooks: while it runs, a made `/v1/ops` batch is answered with the
 * area's rev from the server's own build (DeskOps.revs, null again once it stops); the `internal`
 * error has its fixed message; and a forgotten device's queued events, sealed offers and open
 * challenges go with it, also when it was forgotten while no server ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskServerHooksTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rigs = ArrayList<DeskRig>()

    @After fun tearDown() { rigs.forEach { runCatching { it.stop() } }; DeskOps.revs = null }

    private fun rig(routes: List<DeskRoute>) = DeskRig(tmp.newFolder(), routes).also { rigs += it }
    private val public = Store.Viewer(private = false, decoy = false)

    private val hash = "ab".repeat(32)
    /** A file of 10 bytes the phone can read again, so a challenge can be asked about it. */
    private val tenBytes = object : app.videobrowser.player.transfer.Verifier.Source {
        override val size = 10L
        override val aligned = false
        override fun bytes(range: LongRange) = ByteArray((range.last - range.first + 1).toInt())
    }
    private fun offer(id: String) = DeskSealed.Offer(id, "backup", 10, sha256 = hash, check = tenBytes)

    @Test fun `while it runs a made batch's rev is the one the library answers with`() {
        val r = rig(emptyList())
        val c = r.conn()
        val d = r.device()
        val lib = c.request("GET", "/v1/library?area=public")
        assertEquals(200, lib.code)
        val rev = DeskOps.Phone.rev(d, public)
        assertNotNull("set by start()", rev)
        assertEquals("\"$rev\"", lib.headers["etag"])
        c.close()
        r.stop()
        assertNull("stop() takes it back", DeskOps.Phone.rev(d, public))
    }

    @Test fun `a private rev only for the viewer of an open scope`() {
        val r = rig(emptyList())
        r.conn().close()
        val d = r.device()
        assertNull("no scope: no private rev", DeskOps.Phone.rev(d, Store.Viewer(private = true, decoy = false)))
        val p = r.scopes.begin(d.fp, d.id, PinKind.REAL)!!
        assertNull("pending: none", DeskOps.Phone.rev(d, Store.Viewer(private = true, decoy = false)))
        assertTrue(r.scopes.confirm(p.token))
        assertNotNull(DeskOps.Phone.rev(d, Store.Viewer(private = true, decoy = false)))
        assertNull("not the scope's viewer", DeskOps.Phone.rev(d, Store.Viewer(private = true, decoy = true)))
    }

    @Test fun `stopping an older server keeps a newer one's revs`() {
        val a = rig(emptyList())
        val b = rig(emptyList())
        b.conn().close()
        val d = b.device()
        a.stop()
        assertNotNull("b still runs", DeskOps.Phone.rev(d, public))
        b.stop()
        assertNull(DeskOps.Phone.rev(d, public))
    }

    @Test fun `internal has its fixed message`() {
        assertEquals("Not all made", DeskServer.message("internal"))
    }

    @Test fun `a forgotten device's events, offers and challenges go, another's stay`() {
        val events = DeskEvents()
        val sealed = DeskSealed(events)
        val r = rig(listOf(events) + sealed.routes)
        events.attach(r.scopes)
        r.conn().close(); r.conn(r.tv).close()
        val pc = r.device()
        val tv = r.device(r.tv)
        val id = "0123456789abcdef0123456789abcdef"
        for (d in listOf(pc, tv)) {
            assertTrue(events.post(d, "backup", JSONObject().put("n", 1), DeskEvents.Kind.PUBLIC) > 0)
            sealed.offer(d, offer(id))
            assertTrue(sealed.challenge(d, "backup", id))
        }
        assertEquals(setOf(pc.id, tv.id), sealed.deviceIds())
        assertEquals(2, events.queued(pc.id))
        r.pairing.forget(pc.id)
        assertEquals(0, events.queued(pc.id))
        assertNull(sealed.state(pc.id, "backup", id))
        assertEquals("its challenge went too", setOf(tv.id), sealed.deviceIds())
        assertEquals(setOf(tv.id), events.deviceIds())
        assertEquals(2, events.queued(tv.id))
        assertNotNull(sealed.state(tv.id, "backup", id))
    }

    @Test fun `a device forgotten while no server ran is dropped at the next start`() {
        val events = DeskEvents()
        val sealed = DeskSealed(events)
        val r = rig(listOf(events) + sealed.routes)
        r.conn().close(); r.conn(r.tv).close()
        val tv = r.device(r.tv)
        val pc = r.device()
        events.post(tv, "backup", JSONObject(), DeskEvents.Kind.PUBLIC)
        sealed.offer(tv, offer("0123456789abcdef0123456789abcdef"))
        events.post(pc, "backup", JSONObject(), DeskEvents.Kind.PUBLIC)
        r.stop()
        r.pairing.forget(tv.id)
        assertEquals("nobody listened", 1, events.queued(tv.id))
        r.server.start(InetAddress.getByName("127.0.0.1"), 0)
        assertEquals(0, events.queued(tv.id))
        assertEquals(emptySet<String>(), sealed.deviceIds())
        assertEquals("a paired one keeps its queue", 1, events.queued(pc.id))
    }

    @Test fun `a PC paired again under the same key loses what its old pairing had`() {
        val events = DeskEvents()
        val r = rig(listOf(events))
        r.conn().close()
        val old = r.device()
        events.post(old, "backup", JSONObject(), DeskEvents.Kind.PUBLIC)
        // The same PC pairs again: a new device id, the old one's queue goes.
        val code = r.pairing.newCode()
        val c = r.Conn(r.desktop)
        val body = JSONObject().put("v", 1).put("name", "VB Desk on DESKTOP-1")
            .put("proof", app.videobrowser.player.desk.DeskMath.b64u(app.videobrowser.player.desk.DeskMath.desktopProof(code, c.seenPhoneFp!!, r.desktop.fingerprint)))
            .toString().toByteArray()
        assertEquals(200, c.request("POST", "/v1/pair", mapOf("Content-Type" to "application/json"), body).code)
        c.close()
        assertTrue(r.device().id != old.id)
        assertEquals(0, events.queued(old.id))
    }

    @Test fun `the registry's per-device routes are the shared mailbox and sealed offers`() {
        val held: List<Any> = DeskRoutes.all.filterIsInstance<DeskPerDevice>()
        assertTrue(DeskEvents.shared in held)
        assertTrue(DeskSealed.shared.routes.all { it in held })
    }
}
