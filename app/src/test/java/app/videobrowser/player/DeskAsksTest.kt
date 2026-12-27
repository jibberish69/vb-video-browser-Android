package app.videobrowser.player

import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskAsks
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.desk.DeskSnapshot
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.net.HttpCore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** What a PC on the [DeskRig] sees of the real Store: [all] of them, private ones in the private area only. */
internal class StoreLibrary(private val all: () -> List<VideoRef>) : DeskServer.Library {
    override fun snapshot() = DeskSnapshot.collect(all(), emptySet()) { false }
    override fun isPublic(ref: VideoRef) = DeskSnapshot.isPublic(ref, Store.privateIndex(), emptySet()) { false }
    override fun privateSnapshot(viewer: Store.Viewer) = DeskSnapshot.collectPrivate(viewer, all()) { true }
    override fun isPrivateNow(ref: VideoRef) = Store.isPrivateNow(ref) && !Store.inBin(ref.key)
    override fun open(ref: VideoRef): HttpCore.Source? = null
    override fun thumb(ref: VideoRef, atMs: Long, w: Int): ByteArray? = null
    override fun addListener(l: () -> Unit) = Store.addListener(l)
    override fun removeListener(l: () -> Unit) = Store.removeListener(l)
}

/**
 * 🙋 `/v1/ask` over real TLS (docs/DESK.md §8.24): every request but a rename the phone may make by
 * itself waits for the owner, a private one lives and dies with its scope, and under DECOY the
 * answers are an empty REAL area's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskAsksTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val a = VideoRef("content://media/external/video/media/1", "a.mp4", 1000, 60_000)
    private val b = VideoRef("content://media/external/video/media/2", "b.mp4", 2000, 90_000)
    private val hid = VideoRef("content://media/external/video/media/3", "hid.mp4", 3000, 30_000)
    /** Kept only on the PC by now. */
    private val pc = VideoRef("content://media/external/video/media/5", "pc.mp4", 5000, 30_000).asStored("ab".repeat(16))
    private var all = listOf(a, b, hid)

    private inner class Env : DeskAsks.Env {
        @Volatile var clock = 1_000L
        @Volatile var notes = true
        /** Android wants to ask before these are renamed; these can't be at all. */
        val guarded = HashSet<String>()
        val broken = HashSet<String>()
        val shown = CopyOnWriteArrayList<DeskAsks.Ask>()
        val hiddenAgain = CopyOnWriteArrayList<DeskAsks.Ask>()
        val renamed = CopyOnWriteArrayList<Pair<String, String>>()
        @Volatile var onRename: () -> Unit = {}
        private val main = Handler(Looper.getMainLooper())
        override fun loaded() = true
        override fun now() = clock
        override fun onMain(task: Runnable) { main.post(task) }
        override fun canAsk() = notes
        override fun show(ask: DeskAsks.Ask) { shown += ask }
        override fun hide(ask: DeskAsks.Ask) { hiddenAgain += ask }
        override fun fits(kind: DeskAsks.Kind, ref: VideoRef) = true
        override fun rename(ref: VideoRef, name: String): Runnable {
            onRename()
            if (ref.key in guarded) throw SecurityException("ask first")
            if (ref.key in broken) throw java.io.IOException("no")
            return Runnable { renamed += ref.name to name; Store.relocate(ref, ref.copy(name = name), private = Store.isPrivate(ref.key)) }
        }
    }
    private val env = Env()
    private lateinit var route: DeskAsks
    private lateinit var rig: DeskRig
    private lateinit var k: DeskRig.Conn
    private val pool = Executors.newCachedThreadPool()

    @Before fun setUp() {
        Prefs.init(ctx)
        Privacy.resetForTest(); Store.resetForTest(); Store.init(ctx)
        all.forEach { Store.touch(it) }
        Store.setPrivate(listOf(hid), true)
        route = DeskAsks(env)
        rig = DeskRig(tmp.newFolder(), listOf(route), StoreLibrary { all })
        k = rig.conn()
    }

    @After fun tearDown() {
        k.close(); rig.stop(); pool.shutdownNow()
        assertFalse("the phone's own lock never touched", Privacy.unlocked || Privacy.decoy)
        Store.resetForTest(); Privacy.resetForTest()
    }

    private fun <T> pumped(block: () -> T): T {
        val f = pool.submit(Callable { block() })
        val until = System.currentTimeMillis() + 20_000
        while (!f.isDone) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(1); check(System.currentTimeMillis() < until) { "no answer" } }
        return f.get()
    }

    /** The phone's videos are now these, and the PC has read them. */
    private fun library(vararg v: VideoRef) {
        all = v.toList(); all.forEach { Store.touch(it) }; Store.setTags(b, listOf("t${++n}"))
        until("read") { val s = String(pumped { k.request("GET", "/v1/library?area=public") }.body); all.all { it.key == hid.key || it.name in s } }
    }

    private var n = 0
    private fun id() = "ask%019d".format(++n)
    private fun mid(r: VideoRef, who: DeskIdentity = rig.desktop) = DeskMath.mid(rig.device(who).midKey, r.key)
    private fun body(kind: String, items: List<Pair<String, String?>>, area: String = "public", id: String = id()) = JSONObject()
        .put("v", 1).put("area", area).put("id", id).put("kind", kind)
        .put("items", JSONArray(items.map { (m, name) -> JSONObject().put("mid", m).apply { name?.let { put("name", it) } } })).toString()
    private fun post(s: String, c: DeskRig.Conn = k) = pumped { c.request("POST", "/v1/ask", mapOf("Content-Type" to "application/json"), s.toByteArray()) }
    private fun ask(kind: String, vararg r: VideoRef, area: String = "public", id: String = id()) = post(body(kind, r.map { mid(it) to null }, area, id))
    private fun get(id: String, c: DeskRig.Conn = k) = pumped { c.request("GET", "/v1/ask/$id") }
    private fun cancel(id: String) = pumped { k.request("POST", "/v1/ask/$id/cancel", mapOf("Content-Type" to "application/json"), ByteArray(0)) }
    private fun state(id: String) = get(id).json.getString("state")
    private fun open(kind: PinKind) { val d = rig.device(); assertTrue(rig.scopes.confirm(rig.scopes.begin(d.fp, d.id, kind)!!.token)) }
    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok()) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2); check(System.currentTimeMillis() < end) { what } }
    }

    @Test fun aDeleteWaitsForTheOwnerAndSaysHowItEnded() {
        val i = id()
        val r = ask("delete", a, b, id = i)
        assertEquals(200, r.code)
        assertEquals("""{"id":"$i","kind":"delete","state":"waiting","total":2,"done":0,"failed":0,"canAsk":true}""", String(r.body))
        val x = env.shown.single()
        assertEquals(listOf(a.key, b.key), x.items.map { it.ref.key })
        assertTrue("nothing done yet", Store.get(a.key) != null)
        // Sent again (its answer was lost): the same request, not a second one.
        assertEquals(String(r.body), String(ask("delete", a, b, id = i).body))
        assertEquals(1, env.shown.size)
        env.notes = false
        assertFalse("the PC says to turn notifications on", get(i).json.getBoolean("canAsk"))
        // The owner's yes, on the phone's screen.
        assertTrue(route.allow(x)); assertFalse("once", route.allow(x))
        assertEquals("working", state(i))
        assertEquals("busy: 503", 503, ask("delete", b).code)
        route.report(x, 1, 0, false)
        assertEquals(1, get(i).json.getInt("done"))
        route.report(x, 1, 1, true)
        assertEquals("""{"id":"$i","kind":"delete","state":"done","total":2,"done":1,"failed":1}""", String(get(i).body))
        assertNull("over", route.live(i))
        assertEquals(200, ask("delete", b).code)
    }

    @Test fun noFromThePhoneCancelFromThePcAndTimeEndIt() {
        val one = id(); ask("hide", a, id = one)
        route.deny(one)
        assertEquals("denied", state(one))
        val two = id(); ask("unhide", a, id = two)
        assertEquals("ended", cancel(two).json.getString("state"))
        assertFalse(route.allow(env.shown.last()))
        // A new one takes the place of one still waiting.
        val three = id(); ask("delete", a, id = three)
        val four = id(); ask("delete", b, id = four)
        assertEquals(listOf("ended", "waiting"), listOf(state(three), state(four)))
        assertNull(route.live(three)); assertNotNull(route.live(four))
        env.clock += DeskAsks.WAIT_MS
        assertFalse("too late", route.allow(env.shown.last()))
        assertEquals("ended", state(four))
        assertEquals("every notification taken back", env.shown.map { it.id }, env.hiddenAgain.map { it.id })
        // Desktop access off.
        val five = id(); ask("delete", a, id = five); route.stopped()
        assertEquals("ended", state(five))
    }

    @Test fun aRenameIsMadeAtOnceWhereAndroidAllowsAndTheRestWaits() {
        val i = id()
        val r = post(body("rename", listOf(mid(a) to "Goal"), id = i))
        assertEquals(200, r.code)
        until("renamed") { state(i) == "done" }
        assertEquals(listOf("a.mp4" to "Goal.mp4"), env.renamed.toList())
        assertTrue("nobody asked", env.shown.isEmpty())
        assertEquals("""{"id":"$i","kind":"rename","state":"done","total":1,"done":1,"failed":0}""", String(get(i).body))
        // Its own type is kept, and characters no file name can have go.
        val c = VideoRef("content://media/external/video/media/4", "c.mov", 4000, 5_000)
        library(a.copy(name = "Goal.mp4"), b, hid, c)
        env.guarded += b.key
        env.broken += c.key
        val j = id()
        post(body("rename", listOf(mid(all[0]) to "One/Two", mid(b) to "B side", mid(c) to "C"), id = j))
        until("asked") { state(j) == "waiting" }
        assertEquals("One Two.mp4", env.renamed.last().second)
        val x = env.shown.single()
        assertEquals(listOf("b.mp4" to "B side.mp4"), x.items.map { it.ref.name to it.name })
        assertEquals(listOf(3, 1, 1), get(j).json.let { listOf(it.getInt("total"), it.getInt("done"), it.getInt("failed")) })
        // A name with nothing in it.
        val bad = post(body("rename", listOf(mid(b) to " / ")))
        assertEquals("""{"error":{"code":"op_failed","message":"Not applied"},"failed":0,"opCode":"invalid"}""", String(bad.body))
    }

    @Test fun badRequestsAndUnknownVideosAreRefusedWithNothingAsked() {
        for (s in listOf("", "[]", "{}", body("paint", listOf(mid(a) to null)), body("delete", emptyList()), body("delete", listOf(mid(a) to null, mid(a) to null)),
            body("rename", listOf(mid(a) to null)), body("delete", listOf(mid(a) to null), area = "both"), body("delete", listOf(mid(a) to null), id = "short"),
            body("delete", listOf(mid(a) to null)).replace("\"v\":1", "\"v\":2"), body("delete", List(501) { "m$it" to null }))) {
            assertEquals(s.take(80), 400, post(s).code)
            k.close(); k = rig.conn()
        }
        val r = ask("delete", a, hid)
        assertEquals("a private one is unknown from outside", """{"error":{"code":"op_failed","message":"Not applied"},"failed":1,"opCode":"not_found"}""", String(r.body))
        library(a, b, hid, pc)
        assertEquals("a video that isn't on the phone", "invalid", ask("delete", pc).json.getString("opCode"))
        assertTrue(env.shown.isEmpty())
        val unknown = pumped { k.request("GET", "/v1/nothing") }
        assertEquals("no such request", unknown.bytes, get(id()).bytes)
        assertEquals(unknown.bytes, pumped { k.request("GET", "/v1/ask") }.bytes)
    }

    @Test fun anotherPcsRequestIsAnUnknownRoute() {
        val i = id(); ask("delete", a, id = i)
        val t = rig.conn(rig.tv)
        assertEquals(pumped { t.request("GET", "/v1/nothing") }.bytes, get(i, t).bytes)
        t.close()
        assertEquals("waiting", state(i))
        // Forgotten on the phone: its request goes with it.
        route.forgotten(rig.device().id)
        assertNull(route.live(i)); assertTrue(route.deviceIds().isEmpty())
    }

    @Test fun aPrivateRequestNeedsTheAreaOpenAndEndsWithIt() {
        val i = id()
        val shut = ask("delete", hid, area = "private", id = i)
        assertEquals("an unknown route while it's shut", pumped { k.request("GET", "/v1/nothing") }.bytes, shut.bytes)
        open(PinKind.REAL)
        assertEquals(200, ask("delete", hid, area = "private", id = i).code)
        assertTrue(env.shown.single().private)
        assertEquals("a public one never goes with it", "not_found", ask("delete", a, area = "private").json.getString("opCode"))
        assertEquals("waiting", state(i))
        rig.scopes.end(rig.device().fp, EndReason.PHONE_LOCK)
        assertNull("locked: nobody can say yes to it", route.live(i))
        assertEquals(1, env.hiddenAgain.size)
        assertEquals(404, get(i).code)
        open(PinKind.REAL)
        assertEquals("nor does a new scope see it", 404, get(i).code)
    }

    @Test fun underTheDecoyEveryAnswerIsAnEmptyAreas() {
        fun answers(): List<String> = listOf(
            ask("delete", hid, area = "private"), ask("unhide", hid, area = "private"), ask("hide", a, area = "private"),
            post(body("rename", listOf(mid(hid) to "x"), "private")), post(body("delete", listOf("nothing" to null), "private")), get(id()),
        ).map { it.bytes }
        open(PinKind.DECOY)
        val decoy = answers()
        rig.scopes.end(rig.device().fp, EndReason.CLIENT)
        Store.setPrivate(listOf(hid), false); all = listOf(a, b)
        open(PinKind.REAL)
        assertEquals(answers(), decoy)
        assertTrue(env.shown.isEmpty())
    }

    @Test fun lockedWhileRenamingTheRestIsLeftAlone() {
        val two = VideoRef("content://media/external/video/media/8", "two.mp4", 8000, 30_000)
        Store.touch(two); Store.setPrivate(listOf(two), true); all = all + two
        open(PinKind.REAL)
        env.onRename = { rig.scopes.end(rig.device().fp, EndReason.PHONE_LOCK) }
        val i = id()
        post(body("rename", listOf(mid(hid) to "x", mid(two) to "y"), "private", i))
        until("the first one is made") { env.renamed.size == 1 }
        until("over") { route.live(i) == null }
        assertEquals("two.mp4", Store.get(two.key)!!.ref.name)
        assertEquals(1, env.renamed.size)
        assertTrue(env.shown.isEmpty())
    }
}
