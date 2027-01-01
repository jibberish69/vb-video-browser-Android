package app.videobrowser.player

import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.TimelineLayers
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.player.ExportPlan
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/** 🎬 `/v1/jobs` and `/v1/renders/check` (docs/ROADMAP-5.md §9.2, §9.3): saves on the phone that a PC asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JobsRouteTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var rig: JobsRig

    private val a = VideoRef("content://media/external/video/media/1", "a.mp4", 1000, 10_000, 1920, 1080, "Camera")
    private val b = VideoRef("content://media/external/video/media/2", "b.mp4", 2000, 8_000, 1920, 1080, "Camera")
    private val hid = VideoRef("content://media/external/video/media/3", "Secret.mp4", 3000, 9_000, 1920, 1080, "Camera")
    private val hid2 = VideoRef("content://media/external/video/media/4", "Secret two.mp4", 4000, 9_000, 1920, 1080, "Camera")
    private val far = VideoRef("vbstore:00112233445566778899aabbccddeeff", "far.mp4", 5000, 9_000)

    @Before fun setUp() {
        rig = JobsRig(tmp.root, mutableListOf(a, b, hid, hid2))
        rig.videos.forEach { Store.touch(it) }
        Store.setPrivate(listOf(hid, hid2), true)
        Store.saveEdit(Edit("pubedit1", "Best bits", listOf(EditPart(a, 1000, 5000), EditPart(b, 0, 2000))))
        Store.saveEdit(Edit("prvedit1", "Hidden bits", listOf(EditPart(a, 1000, 5000), EditPart(hid, 0, 2000))))
    }
    @After fun tearDown() { assertNull("nothing is said on the phone's screen", ShadowToast.getLatestToast()); rig.stop() }

    private fun ask(area: String = "public", options: JSONObject? = null, vararg what: Pair<String, Any?>) = JSONObject().put("v", 1).put("area", area)
        .apply { what.forEach { (k, v) -> put(k, v) }; options?.let { put("options", it) } }
    private fun edit(id: String, area: String = "public", options: JSONObject? = null) = ask(area, options, "kind" to "edit", "editId" to id)
    private fun start(o: JSONObject) = rig.post("/v1/jobs", o)
    private fun started(o: JSONObject): String = start(o).let { assertEquals(it.text, 201, it.code); it.json.getString("jobId") }
    private fun list(): List<JSONObject> = rig.send("GET", "/v1/jobs").let { r -> assertEquals(200, r.code); r.json.getJSONArray("jobs").let { l -> (0 until l.length()).map(l::getJSONObject) } }
    private fun state(id: String) = list().firstOrNull { it.getString("jobId") == id }?.getString("state")

    /** What [app.videobrowser.player.edits.ExportService] does, without making anything. */
    private fun begin(): Exports.Job = Exports.next()!!.also { Exports.current = it; Exports.changed() }
    private fun end(video: VideoRef?, error: String? = null) {
        val j = Exports.current!!
        Exports.current = null
        if (video != null && j.private) Store.setPrivate(listOf(video), true)
        Exports.last = Exports.Done(j.editId, j.name, j.private, video, error)
        Exports.changed()
    }

    @Test fun theOptionsMeanWhatThePhonesOwnScreenMeans() {
        fun o(vararg f: Pair<String, Any>) = JSONObject().apply { f.forEach { (k, v) -> put(k, v) } }
        val want = listOf(
            null to ExportPlan.Options(),
            o("size" to 720, "quality" to "small", "gif" to true) to ExportPlan.Options(720, ExportPlan.SMALL, true),
            o("size" to 1440, "quality" to "high") to ExportPlan.Options(1440, ExportPlan.HIGH),
            o("size" to 2160, "quality" to "standard") to ExportPlan.Options(0, ExportPlan.STANDARD),
            o("quality" to "source") to ExportPlan.Options(1080, ExportPlan.SOURCE),
        )
        for ((sent, options) in want) {
            val id = started(edit("pubedit1", options = sent))
            assertEquals(options, Exports.job("pubedit1")!!.options)
            assertEquals(204, rig.send("POST", "/v1/jobs/$id/cancel").code)
            assertEquals("cancelled", state(id))
        }
        for (bad in listOf(o("quality" to "best"), o("size" to 500), o("size" to "1080"), o("gif" to "yes")))
            assertEquals(bad.toString(), 400, start(edit("pubedit1", options = bad)).code)
        assertEquals(0, Exports.active())
    }

    @Test fun aSizeOf1440Or2160IsKeptAndThePhonesOwnSizesAreAsTheyWere() {
        fun size(s: Int) = ExportPlan.outputSize(3840, 2160, ExportPlan.Options(s, ExportPlan.HIGH))
        assertEquals(2560 to 1440, size(1440))
        assertEquals(3840 to 2160, size(2160))
        assertEquals(listOf(3840 to 2160, 1920 to 1080, 1280 to 720, 852 to 480), ExportPlan.sizes.map { size(it.first) }.sortedByDescending { it.first })
        assertEquals(1920 to 1080, size(999))
    }

    @Test fun anEditAClipAndAGridGoOnThePhonesOwnList() {
        val c = Store.addClip(a, 2000, 4000, 1, 0, null)
        started(edit("pubedit1"))
        started(ask(what = arrayOf("kind" to "clip", "mid" to rig.mid(a), "clipId" to c.id)))
        started(ask(what = arrayOf("kind" to "grid", "mids" to JSONArray(listOf(rig.mid(a), rig.mid(b))), "sound" to 1)))
        val (e, clip, grid) = Exports.waitingJobs()
        assertEquals("Best bits", e.name)
        assertEquals(listOf(2000L to 4000L), Exports.partsOf(clip).map { it.start to it.end })
        assertEquals("as long as the shortest", listOf(0L to 8_000L, 0L to 8_000L), grid.grid!!.map { it.start to it.end })
        assertEquals(1, grid.sound)
        assertEquals(listOf("grid", "clip", "edit"), list().map { it.getString("kind") })
        assertTrue(list().all { it.getString("state") == "waiting" && it.getString("area") == "public" })
        // Asked for again, as when the first answer was lost: the same job.
        assertEquals(list().last().getString("jobId"), started(edit("pubedit1")))
        assertEquals(409, start(edit("pubedit1", options = JSONObject().put("size", 720))).code)
        assertEquals(3, Exports.active())
    }

    @Test fun whatThePcMayNotKnowOfIsAnUnknownRoute() {
        val c = Store.addClip(hid, 0, 2000, 1, 0, null)
        val asks = listOf(edit("nothere1"), edit("prvedit1"),
            ask(what = arrayOf("kind" to "clip", "mid" to rig.run { send("GET", "/v1/jobs"); mid(hid) }, "clipId" to c.id)),
            ask(what = arrayOf("kind" to "grid", "mids" to JSONArray(listOf(rig.mid(a), rig.mid(hid))))),
            edit("prvedit1", "private"), edit("pubedit1", "private"))
        for (o in asks) assertEquals(o.toString(), rig.unknown(), start(o).seen)
        rig.open(PinKind.DECOY)
        for (o in asks) assertEquals("decoy: $o", rig.unknown(), start(o).seen)
        assertEquals(0, Exports.active())
        // Really inside: the private ones start, a public one named there doesn't.
        rig.lock(); rig.open(PinKind.REAL)
        assertEquals(rig.unknown(), start(asks[5]).seen)
        assertEquals(rig.unknown(), start(asks[1]).seen)
        assertEquals(201, start(asks[4]).code)
        assertTrue(Exports.waitingJobs().single().private)
    }

    @Test fun badBodiesAreRefused() {
        for (o in listOf(edit("pubedit1").put("v", 2), edit("pubedit1").put("area", "both"), ask(what = arrayOf("kind" to "photo")),
            ask(what = arrayOf("kind" to "grid", "mids" to JSONArray(listOf("x"))))))
            assertEquals(o.toString(), 400, start(o).code)
        assertEquals(400, rig.send("POST", "/v1/jobs", "{".toByteArray()).code)
        assertEquals(413, rig.send("POST", "/v1/jobs", ByteArray(16 * 1024 + 1)).code)
    }

    @Test fun aVideoOnlyOnThePcIsRefusedAsOnThePhone() {
        Store.touch(far); rig.videos += far
        Store.saveEdit(Edit("faredit1", "Far", listOf(EditPart(far, 0, 2000))))
        val r = start(edit("faredit1"))
        assertEquals(422, r.code)
        assertEquals("op_failed", r.json.getJSONObject("error").getString("code"))
        assertFalse(r.text.contains("far"))
        assertEquals(0, Exports.active())
    }

    @Test fun thePcHearsHowItGoesAtMostOnceASecond() {
        val id = started(edit("pubedit1"))
        rig.clock = 10_000
        begin()
        fun told() = rig.events(type = "job.update").map { it.getJSONObject("body") }
        assertEquals("running", told().single().getString("state"))
        val j = Exports.current!!
        for (p in 1..5) { rig.clock += 100; j.progress = p; Exports.changed() }
        assertEquals("not yet", -1, told().single().getInt("progress"))
        rig.clock += 1_000
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertEquals("the newest", 5, told().single().getInt("progress"))
        assertEquals(id, told().single().getString("jobId"))
        assertEquals(5, list().single().getInt("progress"))
        rig.clock += 1_000
        end(null, "the phone is full of /sdcard/a.mp4")
        assertEquals("failed", told().single().getString("state"))
        assertFalse("why is for the phone's screen", rig.events().toString().contains("sdcard"))
    }

    @Test fun cancelStopsThatOneAndPauseShows() {
        val id = started(edit("pubedit1"))
        Exports.pause()
        assertEquals("paused", state(id))
        Exports.resume(rig.ctx)
        begin()
        assertEquals(204, rig.send("POST", "/v1/jobs/$id/cancel").code)
        val i = generateSequence { org.robolectric.Shadows.shadowOf(rig.ctx).nextStartedService }.last()
        assertEquals("app.videobrowser.player.export.CANCEL", i.action)
        end(null, Exports.CANCELLED)
        assertEquals("cancelled", state(id))
        assertEquals(rig.unknown(), rig.send("POST", "/v1/jobs/AAAAAAAAAAAAAAAA/cancel").seen)
        // Another PC knows nothing of it.
        assertEquals(404, rig.send("POST", "/v1/jobs/$id/cancel", id = rig.second).code)
        assertEquals(0, rig.send("GET", "/v1/jobs", id = rig.second).json.getJSONArray("jobs").length())
    }

    @Test fun whenAndroidRefusesItWaitsForVbPlayerToBeOpened() {
        var refuse = true; var starts = 0
        Exports.starter = { if (refuse) throw IllegalStateException("not allowed from the background") else starts++ }
        val id = started(edit("pubedit1"))
        assertEquals("needs_phone", state(id))
        assertEquals("needs_phone", rig.events(type = "job.update").last().getJSONObject("body").getString("state"))
        refuse = false
        Robolectric.buildActivity(android.app.Activity::class.java).setup()
        assertEquals(1, starts)
        assertEquals("waiting", state(id))
        begin()
        assertEquals("running", state(id))
    }

    @Test fun aPrivateJobGoesWithItsScopeAndThePhonesOwnLockHasNoPartInIt() {
        rig.open(PinKind.REAL)
        val id = started(edit("prvedit1", "private"))
        assertFalse(Privacy.unlocked)
        val j = begin()
        assertNull("allowed while it's open there", Exports.authorizationError(j, rig.ctx))
        assertEquals("private", list().single().getString("area"))
        val waiting = started(ask("private", null, "kind" to "grid", "mids" to JSONArray(listOf(rig.mid(hid), rig.mid(hid2)))))
        assertNotEquals(id, waiting)
        // Only the decoy shows on the phone: nothing private is made meanwhile.
        Privacy.unlock(decoy = true)
        assertNotNull(Exports.authorizationError(j, rig.ctx))
        Privacy.lock()
        rig.lock()
        assertNotNull(Exports.authorizationError(j, rig.ctx))
        assertEquals("the waiting one is gone", 0, Exports.waitingJobs().size)
        assertEquals("app.videobrowser.player.export.CANCEL", generateSequence { org.robolectric.Shadows.shadowOf(rig.ctx).nextStartedService }.last().action)
        assertTrue(list().isEmpty())
        assertTrue(rig.events().none { it.getString("type") == "job.update" })
        rig.open(PinKind.REAL)
        assertTrue("nor in a new scope", list().isEmpty())
        assertEquals(404, rig.send("GET", "/v1/jobs/$id/result").code)
    }

    private fun made(name: String, size: Int): Pair<VideoRef, ByteArray> {
        val bytes = ByteArray(size) { (it * 31 + it / 251).toByte() }
        val f = File(tmp.root, name).apply { writeBytes(bytes) }
        val ref = VideoRef("file://" + f.path, name, size.toLong(), 6_000, 1920, 1080)
        rig.files[ref.uri] = f
        return ref to bytes
    }

    @Test fun aPublicResultIsGivenWithRangesUntilItIsHidden() {
        val id = started(edit("pubedit1"))
        val path = "/v1/jobs/$id/result"
        assertEquals("not made yet", 404, rig.send("GET", path).code)
        begin()
        val (ref, bytes) = made("Best bits.mp4", 700_000)
        end(ref)
        assertEquals("done", state(id))
        val whole = rig.send("GET", path)
        assertEquals(200, whole.code); assertEquals("video/mp4", whole.headers["content-type"])
        assertArrayEquals(bytes, whole.body)
        val some = rig.send("GET", path, headers = mapOf("Range" to "bytes=500000-600009"))
        assertEquals(206, some.code); assertEquals("bytes 500000-600009/700000", some.headers["content-range"])
        assertArrayEquals(bytes.copyOfRange(500_000, 600_010), some.body)
        assertEquals("700000", rig.send("HEAD", path).headers["content-length"])
        Store.setPrivate(listOf(a), true)
        assertEquals("a video in it was hidden", 404, rig.send("GET", path).code)
        assertTrue(list().isEmpty())
    }

    @Test fun aPrivateResultLeavesOnlySealedAndOnlyWhileOpen() {
        rig.open(PinKind.REAL)
        val id = started(edit("prvedit1", "private"))
        begin()
        val (ref, bytes) = made("Hidden bits.mp4", 2 * VaultCrypto.CHUNK + 12_345)
        end(ref)
        val path = "/v1/jobs/$id/result"
        assertEquals(409, rig.send("GET", path).code)
        val k = ByteArray(32) { (it + 1).toByte() }
        assertTrue(VaultKey.set(rig.ctx, k))
        val r = rig.send("GET", path); val again = rig.send("GET", path)
        assertEquals(200, r.code); assertEquals("application/octet-stream", r.headers["content-type"])
        val out = ByteArrayOutputStream()
        val opened = VaultCrypto.open(k, r.body.inputStream(), out)
        assertArrayEquals(bytes, out.toByteArray())
        assertEquals("Hidden bits.mp4", JSONObject(String(opened.meta)).getString("name"))
        assertFalse("a new file each time", opened.fileId.contentEquals(again.body.copyOfRange(4, 20)))
        assertEquals("only from its start", 416, rig.send("GET", path, headers = mapOf("Range" to "bytes=100-")).code)
        assertEquals("${r.body.size}", rig.send("HEAD", path).headers["content-length"])
        rig.lock()
        assertEquals(404, rig.send("GET", path).code)
    }

    @Test fun rendersOfVideosHiddenSinceAreToldOnlyInside() {
        val old = rig.run { send("GET", "/v1/jobs"); JSONObject().put("mids", JSONArray(listOf(mid(a), mid(hid), "AAAAAAAAAAAAAAAAAAAAAA".take(mid(a).length)))) }
        fun check(o: JSONObject = old) = rig.post("/v1/renders/check", o)
        assertEquals(rig.unknown(), check().seen)
        rig.pending(); assertEquals(rig.unknown(), check().seen)
        rig.scopes.endAll(app.videobrowser.player.desk.EndReason.DENIED)
        rig.open(PinKind.DECOY)
        val decoy = check()
        rig.lock(); rig.open(PinKind.REAL)
        assertEquals(listOf(rig.mid(hid)), check().json.getJSONArray("private").let { l -> (0 until l.length()).map(l::getString) })
        assertEquals("the decoy's is an area with nothing in it", check(JSONObject().put("mids", JSONArray(listOf(rig.mid(a))))).seen, decoy.seen)
        // Another PC's name for the same video means nothing here.
        rig.send("GET", "/v1/jobs", id = rig.second)
        assertEquals(0, check(JSONObject().put("mids", JSONArray(listOf(rig.mid(hid, rig.second))))).json.getJSONArray("private").length())
        assertEquals(400, check(JSONObject().put("mids", JSONArray(listOf("../x")))).code)
        val many = JSONObject().put("mids", JSONArray(List(2000) { rig.mid(a) }))
        assertEquals("a full batch of VB Desk's fits", 200, check(many).code)
    }

    @Test fun thePcIsToldThatThereIsMusicAndNothingOfIt() {
        Store.saveEdit(Edit("musicedt", "With music", listOf(EditPart(a, 0, 2000)), layers = TimelineLayers(music = "content://media/external/audio/media/77")))
        val o = rig.send("GET", "/v1/library?area=public").let { assertEquals(it.text, 200, it.code); it.text }
        assertFalse(o.contains("audio/media"))
        val edits = JSONObject(o).getJSONArray("edits").let { l -> (0 until l.length()).map(l::getJSONObject) }.associate { it.getString("id") to it.getJSONObject("layers") }
        assertTrue(edits.getValue("musicedt").getBoolean("hasMusic"))
        assertEquals("", edits.getValue("musicedt").getString("music"))
        assertFalse(edits.getValue("pubedit1").getBoolean("hasMusic"))
    }

    @Test fun anEditChangedSinceIsNotTheOneBeingSaved() {
        val id = started(edit("pubedit1"))
        // The same content saved again, or a video's length learned: still that one.
        Store.edit("pubedit1")!!.let { Store.saveEdit(it.copy(updated = it.updated + 5)) }
        assertEquals(id, started(edit("pubedit1")))
        val was = Store.edit("pubedit1")!!
        val changes = listOf<(Edit) -> Edit>(
            { it.copy(parts = listOf(it.parts[0].copy(end = 4000), it.parts[1])) },
            { it.copy(parts = it.parts.reversed()) },
            { it.copy(name = "Better bits") },
            { it.copy(layers = TimelineLayers(music = "content://media/external/audio/media/77")) },
        )
        for (c in changes) {
            Store.saveEdit(c(was))
            assertEquals(409, start(edit("pubedit1")).code)
            Store.saveEdit(was)
            assertEquals(id, started(edit("pubedit1")))
        }
        // How a video in it is shown is part of the picture.
        Store.setLook(a, app.videobrowser.player.data.Look(turn = 90))
        assertEquals(409, start(edit("pubedit1")).code)
        assertEquals(1, Exports.active())
    }

    @Test fun aRenderIsFoundThoughItsVideoWasRenamedBeforeItWasHidden() {
        rig.send("GET", "/v1/jobs")
        val old = rig.mid(a)
        val mid = a.copy(name = "a renamed.mp4"); val now = a.copy(name = "a renamed twice.mp4")
        fun move(from: VideoRef, to: VideoRef) { Store.relocate(from, to, private = false); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); rig.past.idle() }
        move(a, mid); move(mid, now)
        fun check(): String { rig.open(PinKind.REAL); return rig.post("/v1/renders/check", JSONObject().put("mids", JSONArray(listOf(old, rig.mid(b))))).json.getJSONArray("private").toString().also { rig.lock() } }
        assertEquals("not hidden", "[]", check())
        Store.setPrivate(listOf(now), true)
        assertEquals("[\"$old\"]", check())
        rig.reopenPast()
        assertEquals("after VB Player was closed too", "[\"$old\"]", check())
        val kept = String(rig.pastFile.readBytes(), Charsets.ISO_8859_1).let { it + it.reversed() }
        assertFalse("no earlier name is kept", "a.mp4" in kept)
        assertFalse("nor a later one that isn't its name now", "a renamed.mp4" in kept)
        // Another PC never knew it by that name.
        rig.open(PinKind.REAL, rig.second)
        assertEquals(0, rig.post("/v1/renders/check", JSONObject().put("mids", JSONArray(listOf(old))), rig.second).json.getJSONArray("private").length())
        // Forgotten: its line goes.
        Store.forget(listOf(now))
        rig.until { rig.past.idle(); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)); now.name !in String(rig.pastFile.readBytes()).reversed() }
        assertEquals("[]", check())
    }
}
