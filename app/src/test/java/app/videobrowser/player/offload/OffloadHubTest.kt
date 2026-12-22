package app.videobrowser.player.offload

import android.os.Looper
import app.videobrowser.player.TransferPc
import app.videobrowser.player.data.Store
import app.videobrowser.player.offload.GalleryFake.Companion.there
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.offload.OffloadPc.Companion.until
import app.videobrowser.player.offload.OffloadRig.Companion.BIG
import app.videobrowser.player.offload.OffloadRig.Companion.bytes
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 📦 Copying to the store PC, what it says of its copies, and what may be asked of it (offload-rules D, I, S). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OffloadHubTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var r: OffloadRig
    private lateinit var pc: OffloadPc
    private val a = bytes(BIG, 1); private val b = bytes(BIG / 2, 2)
    private val go = { false }

    @Before fun setUp() {
        OffloadRig.fresh(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        r = OffloadRig(tmp.newFolder()); pc = OffloadPc(r)
    }
    @After fun tearDown() { pc.stop(); r.stop() }

    private fun one(name: String = "Lake.mp4") = GalleryFake.add(1, name, a).also { Store.touch(it) }
    private fun copied(ref: app.videobrowser.player.data.VideoRef = one()): OffloadIndex.Entry {
        assertEquals(1, r.hub.choose(listOf(ref)))
        assertEquals(OffloadHub.End.DONE, r.hub.copy(go))
        return r.entry(ref)!!
    }
    private fun file(id: String, state: String, sha: String? = null) = JSONObject().put("fileId", id).put("state", state).apply { if (sha != null) put("sha256", sha).put("size", a.size) }
    private fun list(epoch: String, seq: Long, vararg f: JSONObject, deleted: List<String> = emptyList(), forgotten: List<String> = emptyList()) = JSONObject()
        .put("epoch", epoch).put("seq", seq).put("folder", true).put("files", JSONArray(f.toList())).put("deleted", JSONArray(deleted)).put("forgotten", JSONArray(forgotten))
    /** Moved, as the index has it (what [OffloadDeleteTest] gets to the long way). */
    private fun moved(ref: app.videobrowser.player.data.VideoRef = one()): OffloadIndex.Entry {
        val e = copied(ref)
        r.hub.index.edit { put(e.copy(state = State.MOVED)) }
        Store.relocate(ref, ref.asStored(e.id), false)
        GalleryFake.delete(ref.mediaId)
        return r.entry(ref)!!
    }

    @Test fun aVideoIsCopiedCheckedAndStaysOnThePhone() {
        pc.start()
        val v = one(); val e = copied(v)
        assertEquals(State.CHECKED, e.state)
        assertEquals(TransferPc.listHash(a), e.sha); assertArrayEquals(a, pc.disk[e.id])
        assertTrue("read whole again after the PC had it", e.proof.isNotEmpty())
        assertTrue(r.hub.fresh(e.id)); assertTrue(there(v))
        val i = pc.plans.first { it.getJSONArray("items").length() == 1 }.getJSONArray("items").getJSONObject(0)
        assertEquals(setOf("fileId", "kind", "area", "mid", "size", "sha256"), i.keys().asSequence().toSet())
        assertEquals("plain public", i.getString("kind") + " " + i.getString("area"))
        assertEquals("done with", 0, r.hub.plan(r.d).getJSONArray("items").length())
        assertEquals("[\"${e.id}\"]", r.hub.plan(r.d).getJSONArray("expect").toString())
        assertTrue(pc.problems.toString(), pc.problems.isEmpty())
    }

    @Test fun nothingIsReadOrSentBeforeTheOwnerChose() {
        one(); pc.start()
        assertFalse(OffloadTask.due(r.c, r.wall)); assertFalse(r.hub.due())
        assertEquals(OffloadHub.End.DONE, r.hub.copy(go))
        assertTrue(pc.disk.isEmpty()); assertEquals(0, r.hub.plan(r.d).getJSONArray("items").length())
    }

    @Test fun onlyPlannedFilesAreServedAndOnlyToTheStorePc() {
        val v = one(); r.hub.choose(listOf(v)); pc.takes = false; pc.start()
        val t = Thread { r.hub.copy(go) }.apply { start() }
        until { r.state(v) == State.OFFERED }
        val id = r.entry(v)!!.id
        assertEquals(200, pc.get("/v1/offload/file/$id").code)
        val part = pc.get("/v1/offload/file/$id", mapOf("Range" to "bytes=1048576-"))
        assertEquals(206, part.code); assertArrayEquals(a.copyOfRange(1 shl 20, a.size), part.body)
        assertEquals(404, pc.get("/v1/offload/file/" + "ab".repeat(16)).code)
        val other = r.rig.conn(r.rig.tv)
        for (p in listOf("/v1/offload/plan", "/v1/offload/file/$id")) assertEquals(409, r.rig.conn(r.rig.tv).request("GET", p).code)
        assertEquals(409, other.request("POST", "/v1/offload/inventory", mapOf("Content-Type" to "application/json"), "{}".toByteArray()).code)
        Store.setPrivate(listOf(v), true)
        assertEquals("private now", 404, pc.get("/v1/offload/file/$id").code)
        t.join(20_000); assertFalse(t.isAlive)
        assertEquals(404, pc.get("/v1/offload/file/$id").code)
    }

    @Test fun aHiddenVideoLeavesThePlanItsCopyGoesAndItsFileStays() {
        pc.start(); val v = one(); val e = copied(v)
        Store.setPrivate(listOf(v), true)
        assertEquals(0, r.hub.plan(r.d).getJSONArray("items").length())
        assertTrue(r.hub.shown().isEmpty())
        r.hub.copy(go)
        until { e.id !in pc.disk }
        val x = pc.seen.first { it.getString("type") == "store.delete" }
        assertEquals("the hash it means, and no name (D2, S5)", setOf("store", "fileId", "sha256"), x.getJSONObject("body").keys().asSequence().toSet())
        assertEquals(e.sha, x.getJSONObject("body").getString("sha256"))
        until { r.hub.index.drops().isEmpty() }
        assertNull(r.entry(v)); assertTrue(there(v)); assertTrue(Store.isPrivate(v.key))
    }

    @Test fun aHiddenVideoWhosePhoneFileIsGoneIsNeverDeletedOnThePc() {
        // D1: turning private is never a reason by itself.
        pc.start(); val v = one(); val e = copied(v)
        GalleryFake.delete(1)
        Store.setPrivate(listOf(v), true)
        r.hub.copy(go)
        assertTrue(e.id in pc.disk); assertFalse("store.delete" in pc.types()); assertNotNull(r.hub.index.get(e.id))
        assertTrue("not shown outside the private area", r.hub.shown().isEmpty())
    }

    @Test fun aMovedVideoThatIsPrivateIsNeverDeletedOnThePc() {
        pc.start(); val v = one(); val e = moved(v)
        Store.setPrivate(listOf(v), true)
        r.hub.copy(go)
        assertTrue(e.id in pc.disk); assertFalse("store.delete" in pc.types()); assertEquals(State.MOVED, r.hub.index.get(e.id)!!.state)
        assertTrue(r.hub.shown().isEmpty())
    }

    @Test fun aChangedPhoneFileOfTheSameSizeNeverCostsThePcItsCopy() {
        pc.start(); val v = one(); val e = copied(v)
        GalleryFake.change(1, bytes(BIG, 9))
        r.hub.copy(go)
        assertEquals("changed", r.entry(v)!!.problem)
        assertTrue(r.hub.keepOnPhone(e.id))
        r.hub.copy(go)
        assertTrue("the older version is the only one of it", e.id in pc.disk); assertFalse("store.delete" in pc.types())
    }

    @Test fun aDeletionIsAskedAgainUntilTheListSaysSoAndThenAcknowledged() {
        pc.deletes = false; pc.start(); val v = one(); val e = copied(v)
        assertTrue(r.hub.keepOnPhone(e.id))
        assertNull("its id is retired (D5)", r.entry(v)); assertNotNull(r.hub.index.drop(e.id))
        r.hub.copy(go)
        assertEquals(1, pc.types().count { it == "store.delete" }); assertNotNull(r.hub.index.drop(e.id))
        // Not listed any more, but not said to be deleted either: that means nothing (I2).
        assertEquals(204, pc.inventory(list("e1", ++pc.seq)))
        assertNotNull(r.hub.index.drop(e.id))
        assertFalse(e.id in r.hub.plan(r.d).getJSONArray("ackDeleted").toString())
        pc.deletes = true
        r.hub.copy(go)
        assertEquals(2, pc.types().count { it == "store.delete" })
        assertNull(r.hub.index.drop(e.id))
        until { r.hub.ask(r.d, go); pc.deleted.isEmpty() }
        assertTrue(pc.plans.any { e.id in it.getJSONArray("ackDeleted").toString() })
        assertNotEquals("moved again under another id", e.id, copied(v).id)
    }

    @Test fun aDeletionIsNotAskedForWhileThePcIsAwayNorOnceThePhoneFileIsGone() {
        pc.start(); val v = one(); val e = copied(v)
        pc.stop(); r.skip += 31_000; until { !r.events.online(r.d.id) }
        assertTrue(r.hub.keepOnPhone(e.id))
        assertTrue(r.hub.askDrops(r.d).isEmpty()); assertEquals(0, r.events.queued(r.d.id))
        GalleryFake.delete(1)
        pc = OffloadPc(r).also { it.disk += pc.disk; it.seq = 100; it.start() }
        r.hub.copy(go)
        assertTrue(e.id in pc.disk); assertFalse("store.delete" in pc.types())
    }

    @Test fun nobodyButTheStorePcEverHearsOfADeletion() {
        val tv = OffloadPc(r, r.rig.tv); r.rig.conn(r.rig.tv).close()
        val spare = app.videobrowser.player.desk.DeskIdentity.software("VB Desk SPARE")
        r.rig.conn(spare).close(); val other = OffloadPc(r, spare)
        pc.start(); tv.start(); other.start()
        try {
            val v = one(); val e = copied(v); r.hub.keepOnPhone(e.id)
            val w = GalleryFake.add(2, "River.mp4", b); Store.touch(w); val m = moved(w)
            pc.disk.remove(m.id); pc.says[m.id] = "missing"; r.hub.ask(r.d, go); assertTrue(r.hub.giveUp(m.id))
            r.hub.copy(go)
            until { "store.delete" in pc.types() && "store.forget" in pc.types() }
            Thread.sleep(400)
            assertTrue(tv.types().toString(), tv.types().none { it.startsWith("store.") || it.startsWith("offload") })
            assertTrue(other.types().toString(), other.types().none { it.startsWith("store.") || it.startsWith("offload") })
            assertTrue(pc.seen.none { "Lake" in it.toString() || "River" in it.toString() || "content:" in it.toString() })
        } finally { tv.stop(); other.stop() }
    }

    /* ---------- what the PC says (I1, I2) ---------- */

    @Test fun anOlderListIsIgnoredAndSoIsAnEpochThatIsOver() {
        pc.start(); val e = moved(); pc.stop()
        assertEquals(204, pc.inventory(list("n", 5, file(e.id, "ok", e.sha))))
        for (seq in listOf(4L, 5L)) { assertEquals(204, pc.inventory(list("n", seq, file(e.id, "missing")))); assertEquals("ok", r.hub.index.get(e.id)!!.said) }
        assertEquals(204, pc.inventory(list("m", 1, file(e.id, "away"))))
        assertEquals("a new run of VB Desk counts from the start", "away", r.hub.index.get(e.id)!!.said)
        assertEquals(204, pc.inventory(list("n", 99, file(e.id, "missing"), deleted = listOf(e.id))))
        assertEquals("away", r.hub.index.get(e.id)!!.said)
        val h = r.restart()
        assertEquals(204, pc.inventory(list("n", 100, file(e.id, "missing"))))
        assertEquals("also after the phone was restarted", "away", h.index.get(e.id)!!.said)
    }

    @Test fun nothingAListSaysEverDropsAMovedVideo() {
        pc.start(); val v = one(); val e = moved(v); pc.stop()
        var n = 1_000L
        for (l in listOf(list("x", ++n), list("x", ++n, file(e.id, "missing")), list("x", ++n, file(e.id, "away")), list("x", ++n, file(e.id, "elsewhere")), list("x", ++n, file(e.id, "unknown")),
            list("x", ++n, file(e.id, "somethingNew")), list("x", ++n, deleted = listOf(e.id)), list("x", ++n, forgotten = listOf(e.id)), list("x", ++n, file(e.id, "damaged", e.sha)))) {
            assertEquals(204, pc.inventory(l)); r.hub.tidy()
            assertEquals(l.toString(), State.MOVED, r.hub.index.get(e.id)?.state)
            assertEquals(v.asStored(e.id).uri, Store.get(v.key)!!.ref.uri)
            assertFalse(e.id in r.hub.plan(r.d).getJSONArray("ackDeleted").toString() + r.hub.plan(r.d).getJSONArray("ackForgotten").toString())
        }
        assertEquals("damaged", r.hub.index.get(e.id)!!.said)
        assertEquals(204, pc.inventory(list("x", ++n))); assertEquals("not listed says nothing", "damaged", r.hub.index.get(e.id)!!.said)
        assertEquals(204, pc.inventory(list("x", ++n, file(e.id, "ok", "0".repeat(64)))))
        assertEquals("other bytes than went", "damaged", r.hub.index.get(e.id)!!.said)
    }

    @Test fun badListsAreRefusedAndChangeNothing() {
        pc.start(); val e = moved(); pc.stop()
        val said = r.hub.index.get(e.id)
        for (bad in listOf("{}", "[]", "x", list("", 900).toString(), list("e1", 900, file("nope", "ok")).toString())) assertEquals(bad, 400,
            r.rig.conn().request("POST", "/v1/offload/inventory", mapOf("Content-Type" to "application/json"), bad.toByteArray()).code)
        assertEquals(413, r.rig.conn().apply { head("POST", "/v1/offload/inventory", mapOf("Content-Length" to "${3 shl 20}")) }.response("POST").code)
        assertEquals(said, r.hub.index.get(e.id))
    }

    /* ---------- giving up (D3, S2, S3) ---------- */

    @Test fun aLostVideoIsGivenUpOnlyByTheOwnerAndGoesOnceThePcHeard() {
        pc.start(); val v = one(); val e = moved(v)
        assertFalse(r.hub.giveUp(e.id) && r.hub.index.get(e.id)!!.givenUp)
        pc.disk.remove(e.id); pc.says[e.id] = "missing"
        assertTrue(r.hub.ask(r.d, go)); assertEquals("missing", r.hub.index.get(e.id)!!.said)
        assertNotNull(Store.get(v.key))
        assertTrue(r.hub.giveUp(e.id))
        assertEquals("not relied on any more", 0, r.hub.plan(r.d).getJSONArray("expect").length())
        assertNotNull("not before the PC let go too", Store.get(v.key))
        pc.says.remove(e.id)
        r.hub.copy(go)
        assertNull(r.hub.index.get(e.id)); assertNull(Store.get(v.key))
        until { r.hub.ask(r.d, go); pc.forgotten.isEmpty() }
        assertFalse("never a deletion", "store.delete" in pc.types())
    }

    @Test fun aVideoThatTurnsUpIsNotGivenUpAnyMore() {
        for (state in listOf("ok", "unchecked", "damaged")) {
            pc.start(); val v = one("$state.mp4"); val e = moved(v); pc.stop()
            assertEquals(204, pc.inventory(list("t$state", 1, file(e.id, "missing")))); assertTrue(r.hub.giveUp(e.id)); assertTrue(r.hub.index.get(e.id)!!.givenUp)
            r.events.post(r.d, "store.forget", JSONObject().put("store", "offload").put("fileId", e.id).put("sha256", e.sha), app.videobrowser.player.desk.DeskEvents.Kind.PUBLIC, 60_000, key = "forget:offload:${e.id}")
            assertEquals(204, pc.inventory(list("t$state", 2, file(e.id, state, e.sha))))
            assertFalse(r.hub.index.get(e.id)!!.givenUp); assertEquals("the queued request is taken back", 0, r.events.queued(r.d.id))
            assertEquals(204, pc.inventory(list("t$state", 3, file(e.id, state, e.sha), forgotten = listOf(e.id))))
            assertNotNull(Store.get(v.key)); assertTrue(e.id in r.hub.plan(r.d).getJSONArray("expect").toString())
            GalleryFake.reset(r.c); pc = OffloadPc(r).also { it.epoch = "after$state" }
        }
    }

    /* ---------- how a deletion ends (S9, S10) ---------- */

    @Test fun aDeletionOfSomethingThatIsMissingEndsAsForgotten() {
        pc.start(); val v = one(); val e = copied(v)
        pc.disk.remove(e.id); assertTrue(r.hub.keepOnPhone(e.id))
        r.hub.copy(go)
        assertTrue("store.delete" in pc.types()); assertNull(r.hub.index.drop(e.id)); assertFalse(r.hub.adrift())
        until { r.hub.ask(r.d, go); pc.forgotten.isEmpty() }
        assertTrue(pc.plans.any { e.id in it.getJSONArray("ackForgotten").toString() })
        assertTrue(there(v))
    }

    @Test fun whileTheDriveIsAwayItIsAskedQuietlyUntilTheOwnerStopsWaiting() {
        pc.start(); val v = one(); val e = moved(v); pc.says[e.id] = "away"
        assertTrue(r.hub.deleteForGood(e.id))
        repeat(2) { r.hub.copy(go) }
        assertEquals(2, pc.types().count { it == "store.delete" })
        assertEquals("away", r.hub.shownDrops().single().said); assertFalse("store.forget" in pc.types())
        assertTrue(r.hub.stopWaiting(e.id)); r.restart(); r.hub.copy(go)
        assertEquals(1, pc.types().count { it == "store.forget" }); assertEquals("not a deletion any more", 2, pc.types().count { it == "store.delete" })
        assertTrue(r.hub.index.drops().isEmpty()); assertTrue("a copy may still be on that drive", r.hub.adrift())
        assertTrue("nothing was deleted there", e.id in pc.disk)
        r.hub.seenAdrift(); assertFalse(r.hub.adrift())
        until { r.hub.ask(r.d, go); pc.forgotten.isEmpty() }
    }

    /* ---------- the reason must hold at every ask (S12 to S16) ---------- */

    private fun asks(type: String = "store.delete") = pc.types().count { it == type }

    @Test fun aFileThatGoesMeanwhileTakesTheDeletionBackAndThePcCopyCountsAgain() {
        pc.deletes = false; pc.start(); val v = one(); val e = copied(v)
        assertTrue(r.hub.keepOnPhone(e.id)); r.hub.copy(go); assertEquals(1, asks())
        GalleryFake.trash(1); r.restart(); r.hub.copy(go)
        assertEquals("not asked again", 1, asks()); assertEquals(0, r.events.queued(r.d.id))
        assertNull(r.hub.index.drop(e.id)); assertEquals(State.BACK, r.state(v)); assertTrue(e.id in pc.disk)
        assertTrue("the PC hears that it is relied on", e.id in r.hub.plan(r.d).getJSONArray("expect").toString())
        // Kept there because the owner says so, and playable.
        assertTrue(r.hub.delete.keepOnPc(e.id)); r.hub.copy(go); assertEquals(v.asStored(e.id).uri, Store.get(v.key)!!.ref.uri)
        // Back, it may be asked again.
        GalleryFake.untrash(1); r.hub.tidy(); assertEquals(State.BACK, r.state(v))
        pc.deletes = true; assertTrue(r.hub.back.deletePcCopy(e.id)); r.hub.copy(go)
        until { e.id !in pc.disk }; assertTrue(there(v))
    }

    @Test fun anIdItWasAskedToDeleteIsNeverProofAgain() {
        pc.deletes = false; pc.start(); val v = one(); val e = copied(v)
        assertTrue(r.hub.keepOnPhone(e.id)); r.hub.copy(go); assertTrue(r.hub.index.retired(e.id))
        GalleryFake.trash(1); r.hub.copy(go); GalleryFake.untrash(1); r.restart()
        assertTrue("also after a restart", r.hub.index.retired(e.id)); assertEquals(State.BACK, r.state(v))
        // Even with the list saying it is good and everything else in order.
        r.hub.index.edit { update(e.id) { it.copy(state = State.CHECKED, problem = null) } }
        assertTrue(r.hub.delete.problem(r.entry(v)!!)!!, "Copy it again" in r.hub.delete.problem(r.entry(v)!!)!!)
        assertEquals(0, r.hub.confirm(setOf(e.id), go).second)
        r.hub.index.edit { update(e.id) { it.copy(state = State.BACK) } }
        pc.deletes = true
        assertEquals(1, r.hub.choose(listOf(v))); assertNotEquals(e.id, r.entry(v)!!.id)
    }

    @Test fun oneNeverAskedForKeepsItsId() {
        pc.start(); val v = one(); val e = copied(v)
        r.hub.index.edit { update(e.id) { it.copy(state = State.BACK) } }
        assertEquals(1, r.hub.choose(listOf(v))); assertEquals(e.id, r.entry(v)!!.id)
    }

    @Test fun anotherIdOfTheSameVideoThatThePcProvedIsReasonEnough() {
        pc.deletes = false; pc.start(); val v = one(); val old = copied(v)
        assertTrue(r.hub.keepOnPhone(old.id)); assertEquals(1, r.hub.choose(listOf(v))); r.hub.copy(go)
        r.skip += OffloadGuard.HELD_MS; val e = r.entry(v)!!; assertEquals(State.CHECKED, e.state)
        r.hub.index.edit { put(e.copy(state = State.MOVED)) }; Store.relocate(v, v.asStored(e.id), false); GalleryFake.delete(1)
        val n = asks(); r.hub.ask(r.d, go); r.hub.askDrops(r.d); until { asks() > n }
        // Not while the PC says anything but good of it.
        r.events.cancel(r.d.id) { _, _ -> true }; val m = asks(); pc.says[e.id] = "unchecked"; r.hub.ask(r.d, go)
        assertTrue(r.hub.askDrops(r.d).isEmpty()); Thread.sleep(200); assertEquals(m, asks()); assertNotNull(r.hub.index.drop(old.id))
    }

    @Test fun whileThePcMayBeDeletingVbPlayerLeavesThePhoneFileAlone() {
        pc.deletes = false; pc.start(); val v = one(); val old = copied(v); val other = GalleryFake.add(7, "other.mp4", b)
        assertTrue(r.hub.keepOnPhone(old.id)); assertEquals(1, r.hub.choose(listOf(v))); r.hub.copy(go)
        val e = r.entry(v)!!; r.hub.confirm(setOf(e.id), go)
        fun stays() { assertEquals(setOf(v), OffloadGuard.take(r.c, listOf(v, other))); assertEquals(OffloadGuard.WORDS, r.hub.delete.trash(listOf(e.id)).left.single().second); assertTrue(there(v)); assertEquals(State.CHECKED, r.state(v)) }
        stays()
        r.skip += OffloadGuard.HELD_MS - 60_000; r.restart(); stays()
        r.skip += 60_000; assertTrue(OffloadGuard.take(r.c, listOf(v)).isEmpty())
    }

    @Test fun aFileOnItsWayOutIsNoReasonToDeleteThePcCopy() {
        pc.start(); val v = one(); val e = copied(v)
        assertTrue(r.hub.keepOnPhone(e.id)); assertTrue(OffloadGuard.take(r.c, listOf(v)).isEmpty())
        // Android's question is open; the app is closed and opened again.
        r.restart(); r.hub.copy(go); assertEquals(0, asks()); assertTrue(e.id in pc.disk); assertNotNull(r.hub.index.drop(e.id))
        OffloadGuard.stayed(r.c, listOf(v)); r.hub.copy(go); until { e.id !in pc.disk }
    }

    @Test fun aRestartedPhoneCountsFromItsStart() {
        val v = one(); OffloadGuard.clock = { 9_000_000 }; assertTrue(OffloadGuard.hold(r.c, v.uri))
        OffloadGuard.clock = { 1_000 }; assertTrue(OffloadGuard.held(r.c, v.uri))
        OffloadGuard.clock = { OffloadGuard.HELD_MS }; assertFalse(OffloadGuard.held(r.c, v.uri))
    }

    @Test fun aQuestionThePcHasNotHeardIsTakenBackWhenTheFileChanges() {
        pc.start(); val v = one(); val e = copied(v); pc.stop()
        assertTrue(r.hub.keepOnPhone(e.id)); assertEquals(setOf(e.id), r.hub.askDrops(r.d)); val n = r.events.queued(r.d.id); assertTrue(n > 0)
        r.hub.look(r.d); assertEquals(n, r.events.queued(r.d.id))
        GalleryFake.trash(1); r.hub.look(r.d); assertEquals(n - 1, r.events.queued(r.d.id))
    }

    @Test fun aMoveStoppedBeforeThePcFetchedAnythingEndsAsForgotten() {
        pc.takes = false; pc.start(); val v = one(); assertEquals(1, r.hub.choose(listOf(v))); r.hub.copy(go)
        val e = r.entry(v)!!; assertEquals(State.OFFERED, e.state); assertFalse(e.id in pc.disk)
        assertTrue(r.hub.keepOnPhone(e.id)); r.restart(); r.hub.copy(go)
        until { r.hub.index.drops().isEmpty() }; assertTrue(e.id !in pc.deleted); assertTrue(there(v)); assertFalse(r.hub.adrift())
    }

    @Test fun aBigFileThePcIsStillReadingIsAskedForAgainInTheSameVisit() {
        pc.deletes = false; pc.start(); val v = one(); val e = copied(v); r.reads = 15 * 60_000
        assertTrue(r.hub.keepOnPhone(e.id))
        val t = Thread { runCatching { until { asks() == 1 }; pc.inventory(); r.skip += 121_000; until { asks() == 2 }; pc.deletes = true; r.skip += 121_000 } }.apply { start() }
        val end = System.nanoTime() + 60_000_000_000; r.hub.copy { System.nanoTime() > end }; t.join()
        assertEquals(3, asks()); assertFalse(e.id in pc.disk); assertTrue(r.hub.index.drops().isEmpty()); assertTrue(there(v))
    }

    @Test fun anIdThePcWillNotTakeAnyMoreIsLeftForANewOne() {
        // S18: what it has under that name was given up once.
        pc.takes = false; pc.start(); val v = one(); assertEquals(1, r.hub.choose(listOf(v)))
        val t = Thread { until { r.entry(v)?.state == State.OFFERED && pc.plans.any { it.getJSONArray("items").length() == 1 } }; val id = r.entry(v)!!.id
            pc.post("/v1/stored", JSONObject().put("store", "offload").put("fileId", id).put("error", "failed")); until { r.entry(v)!!.id != id }; pc.takes = true }.apply { start() }
        assertEquals(OffloadHub.End.DONE, r.hub.copy(go)); t.join()
        val first = pc.plans.first { it.getJSONArray("items").length() == 1 }.getJSONArray("items").getJSONObject(0).getString("fileId")
        assertNotEquals(first, r.entry(v)!!.id); assertEquals(State.CHECKED, r.state(v)); assertTrue(r.entry(v)!!.id in pc.disk)
    }

    @Test fun otherBytesUnderTheIdEndTheAskingAndAreSaid() {
        pc.start(); val v = one(); val e = moved(v); pc.deletes = false
        assertTrue(r.hub.deleteForGood(e.id)); r.hub.copy(go)
        pc.disk[e.id] = b; pc.inventory()
        val x = r.hub.index.drop(e.id)!!
        assertTrue(x.foreign); assertFalse("nothing to come for", r.hub.due())
        val before = pc.types().count { it == "store.delete" }
        r.hub.copy(go); assertEquals(before, pc.types().count { it == "store.delete" }); assertFalse(r.hub.stopWaiting(e.id))
        assertFalse(e.id in r.hub.plan(r.d).getJSONArray("ackDeleted").toString())
        assertEquals(x.id, r.hub.shownDrops().single().id); assertTrue(r.hub.dropForeign(e.id)); assertTrue(r.hub.index.drops().isEmpty())
    }

    @Test fun aGivenUpVideoWithOtherBytesOnThePcKeepsItsRecord() {
        pc.start(); val v = one(); val e = moved(v); pc.stop()
        assertEquals(204, pc.inventory(list("f", 1, file(e.id, "missing")))); assertTrue(r.hub.giveUp(e.id))
        assertFalse("only one with other bytes is dropped that way", r.hub.dropForeign(e.id))
        for ((n, state) in listOf("away", "ok").withIndex()) {
            assertEquals(204, pc.inventory(list("f", 2L + n, file(e.id, state, "0".repeat(64)))))
            val x = r.hub.index.get(e.id)!!
            assertTrue(state, x.foreign); assertFalse(state, x.givenUp); assertNotNull(Store.get(v.key))
            assertEquals(listOf(e.id), OffloadNotice.wrong(r.hub.index).map { it.id })
        }
        r.restart(); assertTrue(r.hub.index.get(e.id)!!.foreign)
        assertTrue(r.hub.dropForeign(e.id)); assertNull(Store.get(v.key)); assertNull(r.hub.index.get(e.id))
    }

    @Test fun aListedIdMayBeForgottenToo() {
        pc.start(); val v = one(); val e = moved(v); pc.stop()
        assertTrue(r.hub.deleteForGood(e.id))
        assertEquals(204, pc.inventory(list("g", 1, file(e.id, "ok", e.sha), forgotten = listOf(e.id))))
        assertNull(r.hub.index.drop(e.id)); assertTrue(e.id in r.hub.plan(r.d).getJSONArray("ackForgotten").toString())
        assertEquals(204, pc.inventory(list("g", 2, file(e.id, "ok", e.sha))))
        assertEquals("a file on the PC the phone knows nothing of, and nothing more", 1, r.hub.index.strangers())
    }

    @Test fun aWaitingDeletionNeverTellsOfAPrivateVideo() {
        pc.start(); val v = one(); copied(v); pc.stop(); r.skip += 40_000
        Store.setPrivate(listOf(v), true); r.hub.tidy()
        assertTrue(r.hub.index.drops().single().quiet); assertTrue(r.hub.shownDrops().isEmpty())
        // Let go of while it was public, and hidden after.
        r.hub.index.edit { put(r.hub.index.drops().single().copy(quiet = false)) }
        assertTrue(r.hub.shownDrops().isEmpty())
        Store.setPrivate(listOf(v), false); assertEquals(1, r.hub.shownDrops().size)
        // Nor does its name stay in the list.
        r.hub.index.edit { put(r.hub.index.drops().single().copy(ref = v)) }
        Store.setPrivate(listOf(v), true); r.hub.tidy(); assertNull(r.hub.index.drops().single().ref); assertTrue(r.hub.index.drops().single().quiet)
    }

    @Test fun deletingForGoodIsTheOwnersWordAndNeedsNoPhoneFile() {
        pc.start(); val v = one(); val e = moved(v)
        assertTrue(r.hub.deleteForGood(e.id))
        assertNull(Store.get(v.key)); assertTrue(r.hub.index.drop(e.id)!!.chosen)
        r.hub.copy(go)
        assertFalse(e.id in pc.disk); assertTrue(r.hub.index.drops().isEmpty())
    }

    /* ---------- what goes wrong ---------- */

    @Test fun aPcThatIsFullOrGoneOrWrongLeavesEverythingOnThePhone() {
        val v = one(); r.hub.choose(listOf(v))
        assertEquals("nobody there", OffloadHub.End.UNREACHABLE, r.hub.copy(go))
        pc.full = true; pc.start()
        assertEquals(OffloadHub.End.PC_FULL, r.hub.copy(go))
        assertEquals("pc_full", r.entry(v)!!.problem); assertTrue(there(v))
        pc.full = false
        // It says that it has it, and has something else: the challenge finds out, each time.
        pc.later = { id -> pc.disk[id] = pc.disk.getValue(id).copyOf().also { it[100]++ ; it[BIG - 1]++; for (i in it.indices step 4096) it[i]++ } }
        val ids = HashSet<String>(); val watch = { r.entry(v)?.let { ids += it.id }; false }
        r.hub.copy(watch)
        val e = r.entry(v)!!
        assertEquals("failed", e.problem); assertFalse(r.hub.fresh(e.id)); assertTrue(there(v)); assertTrue("a new id each time: $ids", ids.size >= 3)
        pc.later = {}
        assertTrue(r.hub.again(e.id, false)); assertEquals(OffloadHub.End.DONE, r.hub.copy(go)); assertEquals(State.CHECKED, r.state(v))
    }

    @Test fun aVideoOfferedAndNeverPickedUpIsLeftForLater() {
        pc.takes = false; pc.start()
        val v = one(); r.hub.choose(listOf(v))
        assertEquals(OffloadHub.End.STALLED, r.hub.copy(go))
        assertEquals(State.OFFERED, r.state(v)); assertTrue(r.hub.due())
        val was = r.entry(v)!!
        val h = r.restart()
        pc.takes = true
        assertEquals(OffloadHub.End.DONE, h.copy(go))
        assertEquals("goes on after a restart under the same id", was.id, h.index.of(v)!!.id); assertEquals(State.CHECKED, h.index.of(v)!!.state)
    }

    @Test fun anotherStorePcGetsWhatWasNotMovedAndTheOldOneKeepsWhatWas() {
        pc.start(); val v = one(); val w = GalleryFake.add(2, "River.mp4", b); Store.touch(w)
        val m = moved(v); val c = copied(w)
        val spare = app.videobrowser.player.desk.DeskIdentity.software("VB Desk SPARE")
        r.rig.conn(spare).close(); r.store = spare
        val two = OffloadPc(r, spare).start()
        try {
            assertEquals(OffloadHub.End.DONE, r.hub.copy(go))
            assertEquals(r.rig.device(spare).fp, r.entry(w)!!.fp); assertNotEquals(c.id, r.entry(w)!!.id); assertTrue(r.entry(w)!!.id in two.disk)
            assertEquals(r.rig.device().fp, r.hub.index.get(m.id)!!.fp); assertFalse(m.id in r.hub.plan(r.rig.device(spare)).toString())
            assertEquals("the first PC isn't the store PC", 409, pc.get("/v1/offload/plan").code)
        } finally { two.stop() }
    }

    @Test fun aLostListIsFilledAgainFromTheSavedVideosAndThePc() {
        pc.start(); val v = one(); val e = moved(v)
        pc.disk["ab".repeat(16)] = b
        pc.stop(); r.hub.awaitForTest(); OffloadIndex.file(r.c).writeBytes(byteArrayOf(1, 2, 3))
        val h = r.restart()
        assertTrue(h.index.all().isEmpty() && OffloadIndex.file(r.c).parentFile!!.list()!!.any { ".damaged-" in it })
        pc = OffloadPc(r).also { it.disk += pc.disk; it.seq = pc.seq; it.start() }; assertTrue(h.ask(r.d, go))
        assertEquals(State.MOVED, h.index.get(e.id)!!.state); assertEquals(e.sha, h.index.get(e.id)!!.sha)
        assertEquals("one that nothing here names is told of, and never deleted", 1, h.index.strangers())
        h.copy(go); assertEquals(2, pc.disk.size)
    }

    @Test fun theIndexIsWrappedAndNamesNothingInTheClear() {
        val v = one(); r.hub.choose(listOf(v))
        assertFalse("Lake" in String(OffloadIndex.file(r.c).readBytes(), Charsets.ISO_8859_1))
        r.hub.index.edit { put(OffloadIndex.Drop("ab".repeat(16), "f", "s", 1, 1)) }
        assertFalse("a retired id is never used again", r.hub.index.edit { put(r.entry(v)!!.copy(id = "ab".repeat(16))) })
    }

    @Test fun theNightTaskCopiesAndNeverDeletesFromThePhone() {
        pc.start(); val v = one(); r.hub.choose(listOf(v))
        assertTrue(OffloadTask.due(r.c, r.wall))
        assertFalse(OffloadTask.run(r.c, go))
        assertEquals(State.CHECKED, r.state(v)); assertTrue(there(v)); assertEquals(v.uri, Store.get(v.key)!!.ref.uri)
        assertFalse(OffloadTask.due(r.c, System.currentTimeMillis()))
    }

    @Test fun anotherAppsNameOrARenameKeepsItsPlace() {
        pc.start(); val v = one(); val e = copied(v)
        val to = v.copy(name = "Lake 2.mp4"); GalleryFake.items.getValue(1).name = "Lake 2.mp4"
        Store.relocate(v, to, false); org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle(); r.hub.awaitForTest()
        assertEquals("Lake 2.mp4", r.hub.index.get(e.id)!!.ref.name)
    }
}
