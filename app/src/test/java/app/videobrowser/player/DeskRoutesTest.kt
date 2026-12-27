package app.videobrowser.player

import app.videobrowser.player.desk.DeskCall
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskOps
import app.videobrowser.player.desk.DeskRoute
import app.videobrowser.player.desk.DeskRoutes
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskUpload
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 🖥 The route registry of docs/ROADMAP-5.md §1.1: `hello.features` follows it, its body rules
 * hold before a route sees a request, the server's own routes never go to it, and with nothing
 * registered everything answers as it always did.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeskRoutesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rigs = ArrayList<DeskRig>()
    private fun rig(routes: List<DeskRoute>?) = DeskRig(tmp.newFolder(), routes).also { rigs += it }

    @After fun tearDown() = rigs.forEach { it.stop() }

    /** A route for tests: answers 200 with what it read of the body ([reads] bytes of it at most). */
    private class Probe(
        override val feature: String,
        val path: String = "/v1/$feature",
        override val bodyCap: Long = 0,
        override val storeOnly: Boolean = false,
        val method: String = "POST",
        val reads: Long = Long.MAX_VALUE,
        val notFoundWhenTooLarge: Boolean = false,
    ) : DeskRoute {
        val calls = AtomicInteger()
        val tooLargeCalls = AtomicInteger()
        val readAtTooLarge = AtomicLong(-1)
        val seen = CopyOnWriteArrayList<String>()
        override fun matches(method: String, path: String) = method == this.method && path == this.path
        override fun handle(call: DeskCall): Boolean {
            calls.incrementAndGet()
            seen += "${call.method} ${call.path} ${call.device.name} ${call.contentLength}"
            val got = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (got.size() < reads) {
                val r = call.body.read(buf, 0, minOf(buf.size.toLong(), reads - got.size()).toInt())
                if (r < 0) break
                got.write(buf, 0, r)
            }
            return call.send(200, got.toByteArray(), "application/octet-stream")
        }
        override fun tooLarge(call: DeskCall): Boolean {
            tooLargeCalls.incrementAndGet()
            readAtTooLarge.set(call.bodyRead)
            return if (notFoundWhenTooLarge) call.notFound() else super.tooLarge(call)
        }
    }

    @Test fun theRegistryHoldsEveryBuiltRouteAndHelloSaysTheirFeatures() {
        // Wave 1 (docs/ROADMAP-5.md §14.4): 1A's ops, 1B's events, put and the three sealed routes.
        assertEquals(listOf(DeskOps.route, DeskEvents.shared, DeskUpload.shared,
            DeskSealed.shared.sealed, DeskSealed.shared.stored, DeskSealed.shared.verify), DeskRoutes.all.take(6))
        // Wave 2 (§14.5): 2E's remote state and 2A's four backup routes.
        assertEquals(listOf("remote", "backup", "backup", "backup", "backup"), DeskRoutes.all.drop(6).take(5).map { it.feature })
        // Wave 3 (§14.6): 3G's jobs, imports, file keys and the renders check.
        // And 4.27.0's questions to the owner.
        assertEquals(listOf("jobs", "filekey", "ask"), DeskRoutes.all.drop(11).map { it.feature }.distinct())
        assertEquals(listOf("library", "media", "thumb", "changes", "private", "ops", "events", "put", "sealed", "remote", "backup", "jobs", "filekey", "ask", "ops2"),
            DeskRoutes.features(DeskRoutes.all))
        val r = rig(null)
        val c = r.conn()
        val hello = c.request("GET", "/v1/hello").json
        assertEquals(listOf("library", "media", "thumb", "changes", "private", "ops", "events", "put", "sealed", "remote", "backup", "jobs", "filekey", "ask", "ops2"),
            hello.getJSONArray("features").let { a -> List(a.length()) { a.getString(it) } })
        c.close()
        // A server with no routes still says what M3 always said.
        val bare = rig(emptyList()).conn()
        assertEquals(listOf("library", "media", "thumb", "changes", "private"),
            bare.request("GET", "/v1/hello").json.getJSONArray("features").let { a -> List(a.length()) { a.getString(it) } })
        bare.close()
    }

    @Test fun theRegisteredRoutesMatchTheirOwnPathsOnly() {
        fun owner(m: String, p: String) = DeskRoutes.all.filter { it.matches(m, p) }
        assertEquals(listOf(DeskOps.route), owner("POST", "/v1/ops"))
        assertEquals(listOf<DeskRoute>(DeskEvents.shared), owner("GET", "/v1/events"))
        assertEquals(listOf<DeskRoute>(DeskUpload.shared), owner("POST", "/v1/put/AAAAAAAAAAAAAAAAAAAAAA"))
        assertEquals(listOf(DeskSealed.shared.stored), owner("POST", "/v1/stored"))
        assertEquals(listOf(DeskSealed.shared.verify), owner("POST", "/v1/verify/AAAAAAAAAAAAAAAAAAAAAA"))
        assertEquals(listOf(DeskSealed.shared.sealed), owner("GET", "/v1/sealed/AAAAAAAAAAAAAAAAAAAAAA"))
        val backup = listOf("GET" to "/v1/backup/plan", "GET" to "/v1/backup/records", "POST" to "/v1/backup/commit", "POST" to "/v1/backup/inventory")
        for ((m, p) in backup) {
            assertEquals("$m $p", listOf("backup"), owner(m, p).map { it.feature })
            assertTrue("the store window serves $p", owner(m, p).single().storeOnly)
        }
        assertEquals(listOf("remote"), owner("POST", "/v1/remote/state").map { it.feature })
        assertFalse(owner("POST", "/v1/remote/state").single().storeOnly)
        val jobs = listOf("POST" to "/v1/jobs", "GET" to "/v1/jobs", "POST" to "/v1/jobs/AAAAAAAAAAAAAAAA/cancel", "GET" to "/v1/jobs/AAAAAAAAAAAAAAAA/result",
            "POST" to "/v1/jobs/import", "POST" to "/v1/jobs/import/status", "POST" to "/v1/renders/check")
        for ((m, p) in jobs) {
            assertEquals("$m $p", listOf("jobs"), owner(m, p).map { it.feature })
            assertFalse("the store window never serves $p", owner(m, p).single().storeOnly)
        }
        assertEquals(listOf("filekey"), owner("POST", "/v1/filekey").map { it.feature })
        // No two routes claim one request, and none claims the server's own paths.
        for (p in listOf("/v1/hello", "/v1/pair", "/v1/unlock", "/v1/lock", "/v1/library", "/v1/changes", "/v1/media/x", "/v1/thumb/x"))
            for (m in listOf("GET", "POST", "HEAD")) assertTrue("$m $p", owner(m, p).isEmpty())
        // The store window serves the mailbox and the sealed transfers, never ops.
        assertFalse(DeskOps.route.storeOnly)
        assertTrue(DeskEvents.shared.storeOnly)
    }

    @Test fun featuresFollowTheRegistryOnceEachInItsOrder() {
        val routes = listOf(Probe("events"), Probe("put", "/v1/put/x"), Probe("library", "/v1/lib2"), Probe("events", "/v1/events2"), Probe("sealed"))
        assertEquals(listOf("library", "media", "thumb", "changes", "private", "events", "put", "sealed"), DeskRoutes.features(routes))
        val r = rig(routes)
        // The same for every paired device, PC or TV, whatever its PIN state; nothing for a stranger.
        for (id in listOf(r.desktop, r.tv)) {
            val c = r.conn(id)
            val f = c.request("GET", "/v1/hello").json.getJSONArray("features")
            assertEquals(listOf("library", "media", "thumb", "changes", "private", "events", "put", "sealed"), List(f.length()) { f.getString(it) })
            c.close()
        }
        val s = r.conn(r.stranger)
        assertEquals(0, s.request("GET", "/v1/hello").json.getJSONArray("features").length())
        // A stranger never reaches a route: the same 401 as any other path.
        assertEquals(401, s.request("POST", "/v1/events", body = ByteArray(0)).code)
        assertEquals(0, (routes[0]).calls.get())
        s.close()
    }

    @Test fun aRouteGetsThePairedDeviceAndItsBody() {
        val p = Probe("echo", bodyCap = 10_000)
        val r = rig(listOf(p, Probe("empty", bodyCap = 0)))
        val c = r.conn()
        val body = ByteArray(9_000) { (it * 31).toByte() }
        val got = c.request("POST", "/v1/echo", body = body)
        assertEquals(200, got.code)
        assertArrayEquals(body, got.body)
        assertEquals("POST /v1/echo VB Desk on DESKTOP-1 9000", p.seen.single())
        assertEquals("no-store", got.headers["cache-control"])
        assertEquals("nosniff", got.headers["x-content-type-options"])
        // Read whole: the connection goes on. A cap of 0 takes an empty body.
        assertEquals(200, c.request("POST", "/v1/empty", body = ByteArray(0)).code)
        assertFalse(c.closedByServer())
        c.close()
    }

    @Test fun theBodyRulesHoldBeforeARouteSeesTheRequest() {
        val p = Probe("echo", bodyCap = 100)
        val g = Probe("look", method = "GET")
        val r = rig(listOf(p, g))
        fun fresh() = r.conn()
        fun errorOf(resp: DeskRig.Response) = resp.json.getJSONObject("error").getString("code")

        // Transfer-Encoding: 400, closed.
        fresh().let { c ->
            c.head("POST", "/v1/echo", mapOf("Transfer-Encoding" to "chunked"))
            val a = c.response()
            assertEquals(400, a.code); assertEquals("bad_request", errorOf(a))
            assertTrue(c.closedByServer())
        }
        // No Content-Length on a POST: 411, closed.
        fresh().let { c ->
            c.head("POST", "/v1/echo")
            val a = c.response()
            assertEquals(411, a.code); assertEquals("length_required", errorOf(a))
            assertTrue(c.closedByServer())
        }
        // Not a number: 400.
        fresh().let { c ->
            c.head("POST", "/v1/echo", mapOf("Content-Length" to "ten"))
            assertEquals(400, c.response().code)
            assertTrue(c.closedByServer())
        }
        // A GET with a body: 400, closed, the route never asked.
        fresh().let { c ->
            assertEquals(400, c.request("GET", "/v1/look", body = ByteArray(5)).code)
            assertTrue(c.closedByServer())
        }
        // Over the cap: 413, answered from the headers alone (no body byte sent), closed.
        fresh().let { c ->
            c.head("POST", "/v1/echo", mapOf("Content-Length" to "101"))
            val a = c.response()
            assertEquals(413, a.code); assertEquals("too_large", errorOf(a))
            assertTrue(c.closedByServer())
        }
        assertEquals(1, p.tooLargeCalls.get())
        assertEquals("nothing of the body read", 0L, p.readAtTooLarge.get())
        assertEquals("handle never called for a broken rule", 0, p.calls.get() + g.calls.get())
        // A GET without a body is fine.
        fresh().let { c -> assertEquals(200, c.request("GET", "/v1/look").code); assertFalse(c.closedByServer()) }
    }

    @Test fun aBodyLeftUnreadClosesTheConnection() {
        val p = Probe("half", bodyCap = 10_000, reads = 100)
        val r = rig(listOf(p))
        val c = r.conn()
        // Read on as a request, the rest of this body would be answered out of step.
        val rest = "GET /v1/hello HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray()
        val body = ByteArray(200) + rest
        val a = c.request("POST", "/v1/half", body = body)
        assertEquals(200, a.code); assertEquals(100, a.body.size)
        assertTrue(c.closedByServer())
    }

    @Test fun aRouteMayAnswerAnOverlongBodyAsAnUnknownRoute() {
        // As /filekey: a body where none may be is the same 404 as a route that doesn't exist.
        val p = Probe("filekey", bodyCap = 0, notFoundWhenTooLarge = true)
        val r = rig(listOf(p))
        val c = r.conn()
        val unknown = c.request("GET", "/v1/nothing").bytes
        val d = r.conn()
        d.head("POST", "/v1/filekey", mapOf("Content-Length" to "32"))
        val a = d.response()
        assertEquals(unknown, a.bytes)
        assertEquals(0L, p.readAtTooLarge.get())
        assertTrue("the unread body closes it", d.closedByServer())
        assertEquals(200, c.request("POST", "/v1/filekey", mapOf("Content-Length" to "0")).code)
        c.close()
    }

    @Test fun theServersOwnRoutesNeverGoToTheRegistry() {
        // A route that would take every path.
        val all = object : DeskRoute {
            override val feature = "all"; override val bodyCap = 4096L; override val storeOnly = false
            val calls = AtomicInteger()
            override fun matches(method: String, path: String) = true
            override fun handle(call: DeskCall): Boolean { calls.incrementAndGet(); return call.send(200, "mine".toByteArray()) }
        }
        val r = rig(listOf(all))
        val c = r.conn()
        assertEquals(200, c.request("GET", "/v1/hello").code)
        assertTrue(c.request("GET", "/v1/library?area=public").json.has("videos"))
        assertEquals(400, c.request("GET", "/v1/changes").code)
        assertEquals(404, c.request("GET", "/v1/media/AAAAAAAAAAAAAAAAAAAAAA").code)
        assertEquals(404, c.request("GET", "/v1/thumb/AAAAAAAAAAAAAAAAAAAAAA").code)
        assertEquals(204, c.request("POST", "/v1/lock", body = ByteArray(0)).code)
        assertEquals(0, all.calls.get())
        // Anything else is the route's.
        assertEquals("mine", String(c.request("GET", "/v1/nothing").body))
        assertEquals(1, all.calls.get())
        c.close()
    }

    @Test fun whatNoRouteMatchesIsAnsweredByteForByteAsBefore() {
        val before = rig(emptyList())
        val after = rig(listOf(Probe("events"), Probe("put", "/v1/put/x", bodyCap = 1000)))
        val requests = listOf(
            Triple("GET", "/v1/nothing", null), Triple("GET", "/v1/events", null), Triple("HEAD", "/v1/nothing", null),
            Triple("POST", "/v1/nothing", ByteArray(0)), Triple("PUT", "/v1/put/x", ByteArray(0)), Triple("GET", "/v1/put/y", null),
            Triple("DELETE", "/v1/events", null), Triple("GET", "/v1//events", null),
        )
        for ((m, path, body) in requests) {
            val a = before.conn().request(m, path, body = body)
            val b = after.conn().request(m, path, body = body)
            assertEquals("$m $path", a.bytes, b.bytes)
        }
        // And the unknown route is the fixed 404 it always was.
        val nf = after.conn().request("GET", "/v1/nothing")
        assertEquals(404, nf.code)
        assertEquals(JSONObject().put("error", JSONObject().put("code", "not_found").put("message", "Not found")).toString(), String(nf.body))
    }

    @Test fun aRouteSaysItsCapAndWhetherTheStoreWindowServesIt() {
        val p = Probe("backup", bodyCap = 8L shl 20, storeOnly = true)
        assertEquals(8L shl 20, p.bodyCap)
        assertTrue(p.storeOnly)
        assertFalse(Probe("jobs").storeOnly)
    }
}
