package app.videobrowser.player.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.DeskRig
import app.videobrowser.player.TransferPc
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DeskServer
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 💾 The `backup` routes and the windows they serve (docs/ROADMAP-5.md §3.3, §3.6, §3.8 `BackupRoutesTest`), over real TLS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupRoutesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var r: BackupRig
    private var pc: BackupPc? = null
    private val never = { false }

    @Before fun setUp() { BackupRig.fresh(ctx); r = BackupRig(ctx, tmp.newFolder()); BackupRig.video(ctx, "beach.mp4", 10, private = false) }
    @After fun tearDown() { pc?.stop(); r.stop(); BackupRig.clean(ctx) }
    private fun honest() = BackupPc(r).also { pc = it }.start()
    private fun night(public: Boolean = true, chain: Boolean = true) = r.hub.backUp(public, chain, urgent = false, stop = never).also { pc?.settle() }

    private fun all(c: DeskRig.Conn): List<DeskRig.Response> {
        val j = mapOf("Content-Type" to "application/json")
        return listOf(
            c.request("GET", "/v1/backup/plan?setId=x"), c.request("GET", "/v1/backup/records?setId=x"),
            r.rig.conn(c.id).request("POST", "/v1/backup/commit", j, """{"setId":"x","part":"public"}""".toByteArray()),
            r.rig.conn(c.id).request("POST", "/v1/backup/inventory", j, """{"sets":[]}""".toByteArray()),
        )
    }

    @Test fun onlyTheStorePcGetsThem() {
        assertEquals(listOf(404, 404, 404, 204), all(r.rig.conn()).map { it.code })
        for (a in all(r.rig.conn(r.rig.tv))) { assertEquals(409, a.code); assertEquals("not_store", a.json.getJSONObject("error").getString("code")) }
        // None picked: nobody is it. Not paired: as every route.
        r.store = null
        assertEquals(listOf(409, 409, 409, 409), all(r.rig.conn()).map { it.code })
        assertEquals(listOf(401, 401, 401, 401), all(r.rig.conn(r.rig.stranger)).map { it.code })
    }

    @Test fun theStoreWindowServesThem() {
        assertTrue(BackupRoutes(r.hub).all.all { it.storeOnly && it.feature == "backup" })
        r.rig.conn(r.rig.tv).close()
        r.rig.server.switchTo(DeskServer.Mode.STORE_ONLY)
        assertEquals("only the store PC, whatever the route", 401, r.rig.conn(r.rig.tv).request("GET", "/v1/backup/plan?setId=x").code)
    }

    @Test fun badBodiesAreRefused() {
        fun post(path: String, body: String) = r.rig.conn().request("POST", path, mapOf("Content-Type" to "application/json"), body.toByteArray()).code
        for (b in listOf("", "{", "{}", """{"setId":"x"}""", """{"setId":"x","part":"other"}""", """{"setId":"x","part":"private"}""")) assertEquals(b, 400, post("/v1/backup/commit", b))
        assertEquals(413, post("/v1/backup/commit", " ".repeat(5000)))
        assertEquals(413, post("/v1/backup/inventory", " ".repeat(65 * 1024)))
        assertEquals(400, post("/v1/backup/inventory", """{"sets":[{"setId":"x"}]}"""))
        // 30 sets fit.
        val s = JSONObject().put("setId", "A".repeat(16)).put("created", 5).put("records", JSONObject().put("fileId", "0".repeat(32)).put("size", 9).put("sha256", "0".repeat(64))).put("sealedRecords", "1".repeat(32))
        assertEquals(204, post("/v1/backup/inventory", JSONObject().put("sets", JSONArray(List(30) { s })).put("freeBytes", 1).toString()))
        assertEquals(30, BackupStatus.dates(ctx).size)
    }

    @Test fun aPartCommitsOnlyOnceEveryFileOfItIsChecked() {
        // By hand: the plan is fetched, but nothing is stored yet.
        val pc = TransferPc(r.rig)
        val t = Thread { night(chain = false) }.apply { start() }
        val setId = pc.next("backup.due").getString("setId")
        fun commit() = r.rig.conn().request("POST", "/v1/backup/commit", mapOf(), JSONObject().put("setId", setId).put("part", "public").toString().toByteArray()).code
        assertEquals(409, commit())
        val p = r.rig.conn().request("GET", "/v1/backup/plan?setId=$setId").json
        val rec = p.getJSONObject("records"); val sealed = p.getJSONObject("sealedRecords")
        val a = r.rig.conn().request("GET", "/v1/backup/records?setId=$setId").body
        val part = r.rig.conn().request("GET", "/v1/backup/records?setId=$setId", mapOf("Range" to "bytes=5-"))
        assertEquals(206, part.code); assertEquals(a.size - 5, part.body.size)
        assertEquals(200, pc.stored("backup", rec.getString("fileId"), a.size.toLong(), TransferPc.listHash(a)).code)
        assertEquals(204, pc.next("verify").let { pc.verify(it.getString("reqId"), pc.answer(it, a)) }.code)
        assertEquals("the sealed records aren't there", 409, commit())
        val b = r.rig.conn().request("GET", "/v1/sealed/${sealed.getString("fileId")}?store=backup").body
        assertEquals(sealed.getLong("size"), b.size.toLong())
        assertEquals(200, pc.stored("backup", sealed.getString("fileId"), b.size.toLong(), TransferPc.listHash(b)).code)
        assertEquals("stored, not yet proved", 409, commit())
        assertEquals(204, pc.next("verify").let { pc.verify(it.getString("reqId"), pc.answer(it, b)) }.code)
        assertEquals(200, commit())
        t.join(5_000)
        // Asked again after a lost answer: the same; the plan itself is gone.
        assertEquals(200, commit())
        assertEquals(404, r.rig.conn().request("GET", "/v1/backup/plan?setId=$setId").code)
        assertEquals(404, r.rig.conn().request("GET", "/v1/sealed/${sealed.getString("fileId")}?store=backup").code)
    }

    @Test fun thePublicPartIsDoneWhileTheChainIsStillOpenAndItGoesOnTheNextNight() {
        repeat(2) { BackupRig.video(ctx, "v$it.mp4", 6 * 1024 * 1024) }
        BackupRig.include(ctx)
        val pc = honest()
        // The window closes when the second segment is asked for.
        var over = false
        pc.before = { n, _ -> if (n == 2) { while (r.index.sentBytes() == 0L) Thread.sleep(5); over = true; false } else true }
        assertEquals(BackupHub.End.STOPPED, r.hub.backUp(true, true, urgent = false) { over }.also { pc.settle() })
        assertEquals(1, pc.sets.size); assertTrue(pc.chains.isEmpty())
        assertEquals("Last backup", r.wall, BackupStatus.lastGood(ctx))
        assertTrue(PrivateState.read(ctx) { it.pending && it.sent in 1 until it.total })
        val first = r.index.open!!.id
        val had = pc.pulled.last { it in r.index.segs }
        // An hour later the chain alone goes on: the same one, nothing sent twice, no extra set.
        pc.before = { _, _ -> true }
        assertEquals(BackupHub.End.DONE, night(public = false))
        assertEquals(first, pc.chains.first().first)
        assertEquals(1, pc.pulled.count { it == had })
        assertEquals(1, pc.sets.size)
        assertEquals("the chain's plan names the set the PC has", pc.sets[0].setId, pc.plans.last().getString("setId"))
        assertEquals(2, r.index.committed!!.files.size)
        assertFalse(PrivateState.read(ctx) { it.pending })
    }

    @Test fun aSegmentThePcLostIsFetchedAgain() {
        BackupRig.video(ctx, "a.mp4", 1000); BackupRig.include(ctx)
        val pc = honest()
        night()
        val lost = pc.chains[0].second.single()
        pc.disk.remove(lost)
        BackupRig.video(ctx, "b.mp4", 5 * 1024 * 1024)
        r.wall += BackupStatus.NIGHT_MS
        assertEquals(BackupHub.End.DONE, night())
        assertTrue(r.index.committed!!.chain.segs.all { it in pc.disk })
        assertEquals(2, r.index.committed!!.files.size)
    }

    @Test fun aSegmentThatRottedOnThePcIsFoundAndSentAgain() {
        BackupRig.video(ctx, "a.mp4", 1000); BackupRig.include(ctx)
        val pc = honest()
        night()
        val s = pc.chains[0].second.single()
        pc.disk[s] = pc.disk.getValue(s).copyOf().also { b -> for (i in b.indices step 1000) b[i] = 0 }
        r.wall += BackupStatus.NIGHT_MS
        assertEquals("more to do", BackupHub.End.STOPPED, night())
        assertEquals(BackupHub.End.DONE, night(public = false))
        assertTrue(s !in r.index.committed!!.chain.segs)
        assertEquals("beside the new one until that is committed, then without it", listOf(true, true, false), pc.chains.map { s in it.second })
    }

    @Test fun aSegmentThePcLostThatCantBeMadeAgainDoesntHoldUpTheRest() {
        val a = BackupRig.video(ctx, "a.mp4", 1000); val b = BackupRig.video(ctx, "b.mp4", 2000); BackupRig.include(ctx)
        val pc = honest()
        night()
        // a is deleted, b's card is out, and the PC loses the segment with both.
        BackupRig.file(a).delete(); app.videobrowser.player.data.Store.forget(listOf(a))
        val f = BackupRig.file(b); val away = java.io.File(f.parentFile, "away"); assertTrue(f.renameTo(away))
        pc.disk.remove(pc.chains[0].second.single())
        val c = BackupRig.video(ctx, "c.mp4", 3000)
        r.wall += BackupStatus.NIGHT_MS
        assertEquals(BackupHub.End.DONE, night())
        assertEquals(setOf(app.videobrowser.player.data.DerivedKey.name(ctx, c.key)), r.index.committed!!.files.keys)
        assertTrue(away.renameTo(f))
        r.wall += BackupStatus.NIGHT_MS
        assertEquals(BackupHub.End.DONE, night())
        assertEquals(2, r.index.committed!!.files.size)
    }

    @Test fun aPcThatStoresBadBytesNeverPasses() {
        val pc = honest()
        pc.rot = { _, b -> b.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } }
        assertEquals(BackupHub.End.FAILED, night())
        assertEquals(BackupStatus.Failure.FAILED, BackupStatus.failure(ctx)); assertEquals(0L, BackupStatus.lastGood(ctx))
        assertTrue(pc.sets.isEmpty())
    }

    @Test fun aFullPcIsSaidOnlyForThePartItIsAbout() {
        BackupRig.video(ctx, "a.mp4", 1000); BackupRig.include(ctx)
        val pc = honest()
        pc.before = { _, _ -> pc.full = true; true }
        assertEquals(BackupHub.End.PC_FULL, night())
        assertEquals(null, BackupStatus.failure(ctx))
        assertEquals("pc_full", PrivateState.read(ctx) { it.failure })
        r.wall += BackupStatus.NIGHT_MS
        night()
        assertEquals(BackupStatus.Failure.PC_FULL, BackupStatus.failure(ctx))
    }

    @Test fun aPcThatIsntThereIsUnreachable() {
        r.stop(); r = BackupRig(ctx, tmp.newFolder(), comeMs = 500)
        assertEquals(BackupHub.End.UNREACHABLE, night())
        assertEquals(BackupStatus.Failure.UNREACHABLE, BackupStatus.failure(ctx))
    }

    @Test fun nothingNeedsAScopeAndNoneIsOpened() {
        BackupRig.video(ctx, "a.mp4", 1000); BackupRig.include(ctx)
        honest()
        assertEquals(BackupHub.End.DONE, night())
        TransferPc.openScope(r.rig, PinKind.DECOY)
        r.wall += BackupStatus.NIGHT_MS
        assertEquals(BackupHub.End.DONE, night())
    }

    @Test fun aVideoThatBecamePrivateMakesTheNextWindowRewriteThePlainRecords() {
        val v = BackupRig.video(ctx, "party.mp4", 100, private = false)
        val pc = honest()
        assertEquals(BackupHub.End.DONE, night())
        assertFalse(BackupStatus.publicDue(ctx, r.wall + 3_600_000))
        app.videobrowser.player.data.Store.setPrivate(listOf(v), true)
        BackupPrivacyStep.becamePrivate(ctx, setOf(v.key))
        assertTrue(PrivateState.read(ctx) { it.stale })
        r.wall += 3_600_000
        assertFalse(BackupTask.run(ctx, never)); pc.settle()
        assertFalse(String(pc.disk.getValue(pc.sets[0].records.getString("fileId"))).contains("party"))
        // Run again for the same ones (as at every start): nothing to do.
        BackupPrivacyStep.becamePrivate(ctx, setOf(v.key))
        assertFalse(PrivateState.read(ctx) { it.stale })
    }

    /** Every segment id the phone offered in some plan. */
    private fun offered(pc: BackupPc) = pc.plans.mapNotNull { it.optJSONObject("chain") }.map { c -> c.getJSONArray("segments").let { s -> List(s.length()) { s.getJSONObject(it).getString("segId") } } }

    @Test fun turnedOffDuringTheFirstBatchNoMoreOfThePrivateAreaGoes() {
        repeat(4) { BackupRig.video(ctx, "v$it.mp4", 7 * 1024 * 1024) }
        BackupRig.include(ctx)
        val pc = honest()
        assertEquals(BackupHub.End.DONE, night(chain = false))
        // One batch is on the PC, and the second under way when the owner turns it off.
        pc.before = { _, _ -> if (pc.chains.size == 1) BackupStatus.setIncluded(ctx, false); true }
        assertEquals(BackupHub.End.DONE, night(public = false))
        val chains = offered(pc)
        assertEquals("two batches, then the empty chain", 3, chains.size)
        assertTrue(chains.last().isEmpty())
        assertTrue(pc.chains.last().second.isEmpty())
        assertTrue(r.index.files.isEmpty())
        assertFalse("carried out", PrivateState.read(ctx) { it.pending })
    }

    @Test fun anotherStorePcPickedMeanwhileEndsTheSessionAndWritesNothingOfTheOldOne() {
        repeat(2) { BackupRig.video(ctx, "v$it.mp4", 6 * 1024 * 1024) }
        BackupRig.include(ctx)
        val pc = honest()
        assertEquals(BackupHub.End.DONE, night(chain = false))
        pc.before = { n, _ -> if (n == 2) { r.store = null; BackupIndex.forget(ctx); PrivateState.forget(ctx) }; true }
        assertEquals(BackupHub.End.STOPPED, night(public = false))
        assertTrue(pc.chains.isEmpty())
        assertEquals(0L, PrivateState.read(ctx) { it.total })
        // Whatever it had recorded is only there to be deleted.
        BackupIndex.resetForTest()
        val i = BackupIndex.get(ctx, "other")
        assertTrue(i.files.isEmpty() && i.segs.isEmpty() && i.sets.isEmpty() && i.trash.isNotEmpty())
        assertTrue(BackupIndex.keyDependents.generations(ctx).isEmpty())
    }

    @Test fun aKeyReplacedMeanwhileIsTheOneTheRestIsSealedAndRecordedWith() {
        BackupRig.video(ctx, "a.mp4", 1000)
        BackupRig.include(ctx)
        val pc = honest()
        val other = ByteArray(32) { 77 }
        // The app's guard keeps the first key, as the segment being sent needs it; past it (as when that
        // key can't be read any more), the rest goes with the new one.
        var refused = false
        val guard = app.videobrowser.player.pcvault.KeyDependents
        pc.before = { n, _ ->
            if (n == 1) {
                refused = !VaultKey.set(ctx, other)
                guard.unregister(BackupIndex.keyDependents)
                try { check(VaultKey.set(ctx, other)); VaultKey.recordVerified(ctx) } finally { guard.register(BackupIndex.keyDependents) }
            }
            true
        }
        assertEquals(BackupHub.End.DONE, night())
        assertTrue("the guard the app sets up is on", refused)
        // Seen in the instant before its backup was checked, a new key pauses the private part: the next one goes on.
        assertEquals(BackupHub.End.DONE, night(public = false))
        val name = VaultKey.generationOf(other)
        assertTrue(r.index.files.values.all { it.gen == name })
        val f = r.index.committed!!.files.values.single()
        val out = java.io.ByteArrayOutputStream()
        app.videobrowser.player.pcvault.VaultCrypto.open(other, java.io.ByteArrayInputStream(pc.file(f, other)), out)
        assertEquals(1000, out.size())
    }

    @Test fun aPcThatCantOpenItsFolderHasntLostItsBackups() {
        BackupRig.video(ctx, "a.mp4", 1000); BackupRig.include(ctx)
        val pc = honest()
        assertEquals(BackupHub.End.DONE, night())
        r.wall += BackupStatus.NIGHT_MS
        assertEquals(BackupHub.End.DONE, night())
        // Off again: only the newest kept set still needs the key.
        BackupStatus.setIncluded(ctx, false)
        assertEquals(BackupHub.End.DONE, night(public = false))
        val needs = BackupIndex.keyDependents.generations(ctx); val dates = BackupStatus.dates(ctx)
        assertEquals(1, needs.size); assertEquals(2, dates.size)
        fun tell(o: JSONObject) = assertEquals(204, pc.post("/v1/backup/inventory", o).code)
        tell(JSONObject().put("sets", JSONArray()))
        assertEquals(needs, BackupIndex.keyDependents.generations(ctx))
        assertEquals(dates, BackupStatus.dates(ctx))
        // Nor is a new public backup made for it.
        PrivateState.edit(ctx) { it.pending = true }
        assertEquals(BackupHub.End.DONE, night(public = false))
        assertEquals(2, pc.sets.size)
        // Looked, and there are none: that is another thing.
        tell(JSONObject().put("sets", JSONArray()).put("freeBytes", 5))
        assertTrue(BackupIndex.keyDependents.generations(ctx).isEmpty())
        assertTrue(BackupStatus.dates(ctx).isEmpty())
    }

    @Test fun anIndexThatCantBeUnlockedNowFailsTheSessionAndIsStillThereTheNextTime() {
        BackupRig.video(ctx, "a.mp4", 1000); BackupRig.include(ctx)
        val pc = honest()
        assertEquals(BackupHub.End.DONE, night())
        val segs = r.index.segs.keys.toSet(); val was = BackupKeys.wrap
        BackupIndex.resetForTest()
        BackupKeys.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = was.wrap(plain)
            override fun unwrap(wrapped: ByteArray): ByteArray = throw java.security.ProviderException("busy")
        }
        assertEquals(BackupHub.End.FAILED, r.hub.backUp(true, true, urgent = false, stop = never))
        assertEquals(204, pc.post("/v1/backup/inventory", pc.list()).code)
        assertTrue("the key stays", runCatching { BackupIndex.keyDependents.generations(ctx) }.isFailure)
        BackupKeys.wrap = was
        r.wall += BackupStatus.NIGHT_MS
        assertEquals(BackupHub.End.DONE, night())
        assertEquals("nothing was sent again", segs, r.index.segs.keys)
        assertEquals(1, pc.chains.size)
    }

    @Test fun anIndexLostForGoodStartsOverAndTheKeyStaysUntilTheOldBackupsAreGone() {
        BackupRig.video(ctx, "a.mp4", 1000); BackupRig.include(ctx)
        val pc = honest()
        BackupStatus.setKeep(ctx, 3)
        assertEquals(BackupHub.End.DONE, night())
        BackupIndex.resetForTest()
        BackupIndex.file(ctx).writeBytes("nonsense".toByteArray())
        // Turned off as well: the PC is told that nothing private is kept.
        BackupStatus.setIncluded(ctx, false)
        repeat(3) { n ->
            if (n > 0) assertTrue("$n", runCatching { BackupIndex.keyDependents.generations(ctx) }.isFailure)
            r.wall += BackupStatus.NIGHT_MS
            assertEquals(BackupHub.End.DONE, night())
            if (n == 2) { pc.sets.removeAt(3); pc.inventory() }
        }
        assertTrue(pc.chains.last().second.isEmpty())
        assertTrue(BackupIndex.keyDependents.generations(ctx).isEmpty())
    }
}
