package app.videobrowser.player.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.pcvault.KeyDependents
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.core.PackMath
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** 💾 What a backup holds and what a plan says (docs/ROADMAP-5.md §3.2, §3.3, §3.8 `BackupPlanTest`), against an honest PC. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupPlanTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var r: BackupRig
    private lateinit var pc: BackupPc
    private val never = { false }

    @Before fun setUp() { BackupRig.fresh(ctx); r = BackupRig(ctx, tmp.newFolder()); pc = BackupPc(r).start() }
    @After fun tearDown() { pc.stop(); r.stop(); BackupRig.clean(ctx); KeyDependents.unregister(BackupIndex.keyDependents) }

    private fun night(): BackupHub.End { val e = r.hub.backUp(true, chain = true, urgent = false, stop = never); pc.settle(); assertEquals("${pc.problems} ${pc.retried}", BackupHub.End.DONE, e); return e }
    private fun opened(s: BackupPc.Set, key: ByteArray): SealedRecords.Contents {
        val out = ByteArrayOutputStream()
        val o = VaultCrypto.open(key, ByteArrayInputStream(pc.disk.getValue(s.sealedId)), out)
        return SealedRecords.parse(o.meta, out.toByteArray())
    }
    /** What the committed chain gives back for the video [name], opened with K. */
    private fun fromPc(name: String): Pair<ByteArray, JSONObject> {
        val h = app.videobrowser.player.data.DerivedKey.name(ctx, Store.all(Store.Viewer(true, false)).first { it.ref.name == name }.ref.key)!!
        val out = ByteArrayOutputStream()
        val o = VaultCrypto.open(BackupRig.K, ByteArrayInputStream(pc.file(r.index.committed!!.files.getValue(h))), out)
        return out.toByteArray() to JSONObject(String(o.meta))
    }

    @Test fun publicOnly() {
        Store.addClip(BackupRig.video(ctx, "beach.mp4", 10, private = false), Clip("c1", 0, 1000))
        assertEquals(BackupHub.End.DONE, night())
        val p = pc.plans.single()
        assertFalse(p.has("chain"))
        assertEquals(7, p.getInt("keep"))
        assertEquals(Store.backupText(withPrivate = false), String(pc.disk.getValue(p.getJSONObject("records").getString("fileId"))))
        // Always a sealed records file, of a bucket size, opened with the phone's own key without a vault key.
        val s = pc.sets.single()
        assertEquals(PackMath.BUCKET, pc.disk.getValue(s.sealedId).size.toLong())
        val c = opened(s, BackupKeys.bk(ctx)!!)
        assertEquals(Store.backupText(withPrivate = false), c.public)
        assertNull(c.private)
        assertEquals(r.wall, BackupStatus.lastGood(ctx))
    }

    @Test fun thePrivateAreaGoesIntoSegmentsAndTheNextSetListsIt() {
        BackupRig.video(ctx, "beach.mp4", 10, private = false)
        val a = BackupRig.video(ctx, "Secret one.mp4", 3 * 1024 * 1024 + 77)
        BackupRig.video(ctx, "Secret two.mp4", 5_000)
        Store.addClip(a, Clip("c1", 0, 1000, name = "hush"))
        BackupRig.include(ctx)
        assertEquals(BackupHub.End.DONE, night())
        assertEquals(1, pc.chains.size)
        assertTrue(pc.chains[0].second.all { pc.disk.getValue(it).size.toLong() == r.segment })
        assertArrayEquals(BackupRig.file(a).readBytes(), fromPc("Secret one.mp4").first)
        assertEquals("Secret one.mp4", fromPc("Secret one.mp4").second.getString("name"))
        // Neither the plans, nor the plain records, nor any event names anything private.
        val said = pc.plans.joinToString { it.toString() } + pc.seen.joinToString { it.toString() } +
            pc.sets.joinToString { String(pc.disk.getValue(it.records.getString("fileId"))) }
        assertFalse(said, said.contains("secret", ignoreCase = true) || said.contains("hush") || said.contains("${a.size}"))
        // The next night's set lists where they are, and its sealed file is still a bucket.
        r.wall += BackupStatus.NIGHT_MS
        assertEquals(BackupHub.End.DONE, night())
        val c = opened(pc.sets[0], BackupRig.K)
        assertEquals(setOf(a.key, "secret two.mp4|5000"), c.videos.map { it.key }.toSet())
        assertEquals(VaultKey.generation(ctx), c.generation)
        assertTrue(c.private!!.contains("hush"))
        assertEquals(PackMath.bucket(pc.disk.getValue(pc.sets[0].sealedId).size.toLong()), pc.disk.getValue(pc.sets[0].sealedId).size.toLong())
        assertEquals(r.wall, PrivateState.read(ctx) { it.last })
        assertTrue(PrivateState.read(ctx) { it.sent == it.total && it.total > 0 })
    }

    @Test fun anUnchangedVideoIsReusedAndAChangedOneGetsANewId() {
        val a = BackupRig.video(ctx, "a.mp4", 3 * 1024 * 1024)
        BackupRig.include(ctx); night()
        val n = pc.pulled.count { it in pc.chains[0].second }
        val first = r.index.files.values.single().id
        // Clips and tags change the video's own meta: still the same file.
        Store.addClip(a, Clip("c9", 0, 500)); Store.setTags(a, listOf("x"))
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals("sent once", n, pc.pulled.count { it in pc.chains[0].second })
        assertEquals(first, r.index.files.values.single().id)
        // Moved (another time, the same bytes): still the same.
        BackupRig.file(a).setLastModified(1_700_000_099_000L)
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals(first, r.index.files.values.single().id)
        assertEquals(1, pc.chains.size)
        // Changed in place, the same size: another id, and the PC gets the new bytes.
        BackupRig.file(a).writeBytes(ByteArray(3 * 1024 * 1024) { 7 }); BackupRig.file(a).setLastModified(1_700_000_199_000L)
        r.wall += BackupStatus.NIGHT_MS; night()
        assertNotEquals(first, r.index.files.values.single().id)
        assertEquals("one with the new copy beside the old, one without the old", 3, pc.chains.size)
        assertTrue(pc.chains[1].second.containsAll(pc.chains[0].second) && pc.chains[2].second.none { it in pc.chains[0].second })
        assertArrayEquals(BackupRig.file(a).readBytes(), fromPc("a.mp4").first)
    }

    @Test fun aVideoChangedInPlaceWithTheSameTimeIsCaughtBeforeItIsSealedAgain() {
        val a = BackupRig.video(ctx, "a.mp4", 3 * 1024 * 1024)
        BackupRig.include(ctx)
        // It changes after the plan was made and before the PC fetches it, keeping its size and time.
        pc.before = { n, _ -> if (n == 1) { val t = BackupRig.file(a).lastModified(); BackupRig.file(a).writeBytes(ByteArray(3 * 1024 * 1024) { 9 }); BackupRig.file(a).setLastModified(t) }; true }
        assertEquals(BackupHub.End.DONE, night())
        assertArrayEquals(BackupRig.file(a).readBytes(), fromPc("a.mp4").first)
        assertEquals("the chain with the old bytes was never committed", 1, pc.chains.size)
    }

    @Test fun privateBackupTextHasOnlyThePrivateAreaAndNoPin() {
        Privacy.setPin("2468"); Privacy.setDecoyPin("1357")
        val pub = BackupRig.video(ctx, "beach.mp4", 10, private = false)
        val a = BackupRig.video(ctx, "secret.mp4", 20)
        Privacy.open("2468"); Store.fileInVaultFolder(listOf(a), "Trips"); Privacy.resetForTest()
        Store.saveEdit(Edit("e1", "Private cut", listOf(EditPart(a, 0, 1000))))
        Store.saveEdit(Edit("e2", "Public cut", listOf(EditPart(pub, 0, 1000))))
        Store.newPlaylist("Hidden list", listOf(pub), private = true)
        Store.newPlaylist("Open list", listOf(pub), private = false)
        val t = Store.privateBackupText()
        val o = JSONObject(t)
        assertEquals(setOf("version", "videos", "private", "edits", "playlists", "days", "vaultFolders"), o.keys().asSequence().toSet())
        assertEquals(listOf(a.key), o.getJSONObject("videos").keys().asSequence().toList())
        assertTrue(t.contains("Private cut") && t.contains("Hidden list") && t.contains("Trips"))
        assertFalse(t.contains("Public cut") || t.contains("Open list"))
        for (secret in ctx.getSharedPreferences("prefs", 0).all.values.filterIsInstance<String>().filter { it.length > 8 }) assertFalse(t.contains(secret))
        assertFalse(t, Regex("pinHash|pinSalt|decoy|wrongPin", RegexOption.IGNORE_CASE).containsMatchIn(t))
        // The decoy PIN changes nothing in it, and nor does a locked phone.
        Privacy.open("1357"); assertEquals(t, Store.privateBackupText()); Privacy.resetForTest()
        // And it goes back in as it was.
        val was = Store.edits(Store.Viewer(true, false)).map { it.name }
        Store.resetForTest(); Store.init(ctx); assertTrue(Store.restore(t) != null)
        assertTrue(Store.isPrivate(a.key))
        assertEquals(was, Store.edits(Store.Viewer(true, false)).map { it.name })
        Privacy.removeDecoyForTest()
    }

    private fun Privacy.removeDecoyForTest() { ctx.getSharedPreferences("prefs", 0).edit().clear().commit() }

    @Test fun everySealedRecordsFileIsExactlyABucket() {
        for (n in listOf(0, 1, 262_000, 262_044, 262_045, 1_048_400, 1_048_576, 3_000_000, 4_194_100, 4_194_304, 9_000_000)) {
            val p = SealedRecords.plainFor(n.toLong())
            assertTrue("$n", p >= n)
            val s = VaultCrypto.sealedSize(p.toLong(), SealedRecords.META.size)
            assertEquals("$n", PackMath.bucket(s), s)
            assertTrue("$n: no bigger than it must be", s == PackMath.BUCKET || SealedRecords.plainFor(0) < n && VaultCrypto.sealedSize(n.toLong(), SealedRecords.META.size) > s / 2)
        }
    }

    @Test fun turnedOffTheNextChainIsEmptyAndTheKeyIsFreeOnceTheOldBackupsAreGone() {
        KeyDependents.register(BackupIndex.keyDependents)
        BackupStatus.setKeep(ctx, 3)
        BackupRig.video(ctx, "a.mp4", 1000)
        BackupRig.include(ctx); night()
        val other = ByteArray(32) { 3 }
        assertFalse("a kept private chain needs the key", VaultKey.set(ctx, other))
        BackupStatus.setIncluded(ctx, false)
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals(emptyList<String>(), pc.chains.last().second)
        repeat(3) { r.wall += BackupStatus.NIGHT_MS; night() }
        while (pc.sets.size > 3) pc.sets.removeAt(pc.sets.size - 1)
        pc.inventory()
        assertNull(opened(pc.sets[0], BackupRig.K).private)
        assertTrue(VaultKey.set(ctx, other))
    }

    @Test fun givenUpThePrivateBackupsNeedNoKeyAndThePcIsToldWithAnEmptyChain() {
        KeyDependents.register(BackupIndex.keyDependents)
        BackupRig.video(ctx, "a.mp4", 1000)
        BackupRig.include(ctx); night()
        assertTrue(BackupStatus.privateOnPc(ctx))
        BackupStatus.giveUpPrivate(ctx)
        assertFalse(BackupStatus.privateOnPc(ctx))
        assertTrue("at once, whatever the PC still keeps", VaultKey.set(ctx, ByteArray(32) { 3 }))
        // Read back from the disk it's the same.
        BackupIndex.resetForTest(); assertFalse(BackupStatus.privateOnPc(ctx))
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals(emptyList<String>(), pc.chains.last().second)
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals("said once", 2, pc.chains.size)
    }

    @Test fun aKeyThatIsntReadyLeavesThePcsCopyAlone() {
        BackupRig.video(ctx, "a.mp4", 1000)
        BackupRig.include(ctx); night()
        // The same key put back from its words: its backup counts as unchecked until it's checked again.
        assertTrue(VaultKey.set(ctx, BackupRig.K))
        assertEquals(BackupStatus.Include.PAUSED, BackupStatus.include(ctx))
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals(1, pc.chains.size)
        VaultKey.recordVerified(ctx)
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals("nothing to send again", 1, pc.chains.size)
    }

    @Test fun manyVideosGoInBatchesEachCommittedOnItsOwn() {
        repeat(5) { BackupRig.video(ctx, "v$it.mp4", 3 * 1024 * 1024) }
        BackupRig.include(ctx)
        assertEquals(BackupHub.End.DONE, night())
        assertTrue("${pc.chains.size}", pc.chains.size >= 2)
        assertEquals("one set a night, whatever the chains", 1, pc.sets.size)
        assertEquals(5, r.index.committed!!.files.size)
        for (i in 0 until 5) assertEquals(3 * 1024 * 1024, fromPc("v$i.mp4").first.size)
    }

    @Test fun aDeletedVideoLeavesTheNextChain() {
        val a = BackupRig.video(ctx, "a.mp4", 1_000_000); BackupRig.video(ctx, "b.mp4", 1_000_000)
        BackupRig.include(ctx); night()
        BackupRig.file(a).delete(); Store.forget(listOf(a))
        r.wall += BackupStatus.NIGHT_MS; night()
        assertEquals(1, r.index.committed!!.files.size)
        assertTrue(pc.chains.last().second.none { it in pc.chains.first().second })
        assertEquals(1_000_000, fromPc("b.mp4").first.size)
        assertTrue(pc.problems.joinToString(), pc.problems.isEmpty())
    }
}
