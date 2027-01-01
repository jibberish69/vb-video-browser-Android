package app.videobrowser.player

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskOps
import app.videobrowser.player.desk.DeskPerDevice
import app.videobrowser.player.desk.DeskRoute
import app.videobrowser.player.desk.DeskRoutes
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.EndReason
import org.json.JSONArray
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.Callable
import java.util.concurrent.Executors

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

    private var storeUsed = false
    private val pool = Executors.newCachedThreadPool()

    @After fun tearDown() {
        rigs.forEach { runCatching { it.stop() } }; DeskOps.revs = null
        pool.shutdownNow()
        if (storeUsed) { Store.resetForTest(); Privacy.resetForTest() }
    }

    private fun rig(routes: List<DeskRoute>) = DeskRig(tmp.newFolder(), routes).also { rigs += it }
    private val public = Store.Viewer(private = false, decoy = false)
    private val real = Store.Viewer(private = true, decoy = false)
    private val decoy = Store.Viewer(private = true, decoy = true)

    private fun open(r: DeskRig, kind: PinKind) {
        val d = r.device()
        val p = r.scopes.begin(d.fp, d.id, kind)!!
        assertTrue(r.scopes.confirm(p.token))
    }
    private fun lock(r: DeskRig) = r.scopes.end(r.device().fp, EndReason.CLIENT)
    private fun privateTag(c: DeskRig.Conn): String {
        val lib = c.request("GET", "/v1/library?area=private")
        assertEquals(200, lib.code)
        return lib.headers["etag"]!!
    }

    /** Runs [block] on another thread while this one (Robolectric's main thread) runs what's posted to it. */
    private fun <T> pumped(block: () -> T): T {
        val f = pool.submit(Callable { block() })
        val until = System.currentTimeMillis() + 30_000
        while (!f.isDone) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
            check(System.currentTimeMillis() < until) { "no answer" }
        }
        return f.get()
    }

    private fun opId() = app.videobrowser.player.desk.DeskMath.b64u(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) })
    private fun privateBatch(c: DeskRig.Conn, op: JSONObject): DeskRig.Response {
        val body = JSONObject().put("v", 1).put("area", "private").put("ops", JSONArray(listOf(op.put("id", opId())))).toString().toByteArray()
        return pumped { c.request("POST", "/v1/ops", mapOf("Content-Type" to "application/json"), body) }
    }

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

    @Test fun `under REAL the private rev is the private library's ETag`() {
        val r = rig(emptyList())
        val c = r.conn()
        val d = r.device()
        open(r, PinKind.REAL)
        assertEquals("\"${DeskOps.Phone.rev(d, real)}\"", privateTag(c))
        c.close()
    }

    @Test fun `under DECOY the private rev is the library's ETag, and an empty REAL area's`() {
        val r = rig(emptyList())
        val c = r.conn()
        val d = r.device()
        open(r, PinKind.DECOY)
        val asDecoy = privateTag(c)
        assertEquals("\"${DeskOps.Phone.rev(d, decoy)}\"", asDecoy)
        assertNull("not the scope's viewer", DeskOps.Phone.rev(d, real))
        lock(r)
        // This rig's private area is empty: under REAL it's what the decoy shows.
        open(r, PinKind.REAL)
        val asEmptyReal = privateTag(c)
        assertEquals(asEmptyReal, asDecoy)
        assertEquals("\"${DeskOps.Phone.rev(d, real)}\"", asEmptyReal)
        c.close()
    }

    @Test fun `a made private batch's rev is the library's ETag, and DECOY makes none to differ`() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        storeUsed = true
        Prefs.init(ctx); Privacy.resetForTest(); Store.resetForTest(); Store.init(ctx)
        val hid = app.videobrowser.player.data.VideoRef("content://media/external/video/media/3", "hid.mp4", 3000, 30_000)
        Store.touch(hid)
        Store.setPrivate(listOf(hid), true)
        // An op that names no media id: this rig's library has none to look up.
        fun delete(): JSONObject {
            val pl = Store.newPlaylist("Mine", listOf(hid), private = true)
            return JSONObject().put("op", "playlist.delete").put("playlistId", pl.id).put("expect", JSONObject().put("updated", pl.updated))
        }
        val r = rig(listOf(DeskOps(DeskOps.Phone)))
        val c = r.conn()
        open(r, PinKind.REAL)
        val made = privateBatch(c, delete())
        assertEquals(String(made.body), 200, made.code)
        assertEquals("\"${made.json.getString("rev")}\"", privateTag(c))
        lock(r)
        // Under DECOY nothing of the real area can be made: no rev is sent that could differ.
        open(r, PinKind.DECOY)
        val asDecoy = privateBatch(c, delete())
        assertEquals(String(asDecoy.body), 422, asDecoy.code)
        assertTrue(!asDecoy.json.has("rev"))
        assertEquals("\"${DeskOps.Phone.rev(r.device(), decoy)}\"", privateTag(c))
        c.close()
    }

    @Test fun `a device pairing while a forgotten one's ids are worked out keeps its queue`() {
        val events = DeskEvents()
        val r = rig(listOf(events))
        r.conn().close()
        val pc = r.device()
        events.post(pc, "backup", JSONObject(), DeskEvents.Kind.PUBLIC)
        // Between the two reads: VB TV pairs (on a connection thread) and gets its first event.
        r.server.forgetBetween = {
            r.server.forgetBetween = null
            r.conn(r.tv).close()
            assertTrue(events.post(r.device(r.tv), "backup", JSONObject().put("n", 1), DeskEvents.Kind.PUBLIC) > 0)
        }
        r.pairing.forget(pc.id)
        assertNull("the hook ran", r.server.forgetBetween)
        assertEquals(0, events.queued(pc.id))
        assertEquals("the new device's queue stays", 1, events.queued(r.device(r.tv).id))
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
