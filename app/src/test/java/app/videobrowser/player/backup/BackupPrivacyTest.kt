package app.videobrowser.player.backup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.jobs.UserTransferJob
import app.videobrowser.player.pcvault.DecoyKeyBox
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.ChunkHashes
import app.videobrowser.player.transfer.SealedSource
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import app.videobrowser.player.ui.PrivateBackupDialog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

/** 🕵 Someone at the PC, with no key, who counts private videos and measures them by the clear `.vbv` headers in the segments. */
internal object SegmentSpy {
    /** Where a `.vbv` file begins in [b]. */
    fun heads(b: ByteArray): List<Int> = (0..b.size - VaultCrypto.HEADER_BYTES).filter { at ->
        VaultCrypto.MAGIC.indices.all { b[at + it] == VaultCrypto.MAGIC[it] } && ByteBuffer.wrap(b).getInt(at + 20) == VaultCrypto.CHUNK
    }

    /** How many videos begin in [segs], and the sizes of those that end where another begins in the same one. */
    fun estimate(segs: Collection<ByteArray>): Pair<Int, List<Int>> {
        val all = segs.map(::heads)
        return all.sumOf { it.size } to all.flatMap { h -> h.zipWithNext { a, b -> b - a } }.sorted()
    }
}

/** 🔒 What the store PC can learn about the private area from what it is sent, and from how (docs/ROADMAP-5.md §3.5, §3.9). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupPrivacyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val never = { false }

    @Before fun setUp() { BackupRig.fresh(app); BackupNow.start = { UserTransferJob.Companion.Started.JOB } }
    @After fun tearDown() { Privacy.resetForTest(); BackupRig.clean(app); app.getSharedPreferences("prefs", 0).edit().clear().commit() }

    private fun <T> phone(comeMs: Long = 60_000, start: Boolean = true, f: (BackupRig, BackupPc) -> T): T {
        val r = BackupRig(app, tmp.newFolder(), comeMs = comeMs)
        val pc = BackupPc(r)
        if (start) pc.start()
        try { return f(r, pc) } finally { if (start) pc.stop(); r.stop() }
    }

    @Test fun nobodyAtThePcCanCountThePrivateVideosOrMeasureThem() = phone { r, pc ->
        repeat(5) { BackupRig.video(app, "v$it.mp4", 200_000 + 100_000 * it) }
        BackupRig.include(app)
        assertEquals(BackupHub.End.DONE, r.hub.backUp(true, chain = true, urgent = false, stop = never)); pc.settle()
        val segs = pc.chains.flatMap { it.second }.distinct().map(pc.disk::getValue)
        assertTrue(segs.isNotEmpty())
        assertEquals(0 to emptyList<Int>(), SegmentSpy.estimate(segs))
    }

    /** The same videos as 4.22.0 laid them out and as they go now, by what someone at the PC finds in them. */
    @Test fun theCountAndSizesThatShowedIn4220DontNow() {
        val sizes = listOf(3_000, 40_000, 9_000, 150_000, 1_000, 70_000)
        val files = sizes.mapIndexed { i, n ->
            val plain = ByteArray(n) { (it * 31 + i).toByte() }
            SealedSource.SealedFile(VaultCrypto.randomBytes(16), """{"name":"v$i.mp4"}""".toByteArray(), n.toLong()) { from -> plain.inputStream().apply { skip(from) } }
        }.associateBy { it.idHex }
        val p = PackMath.pack(files.values.map { PackMath.Item(it.idHex, it.size) }, BackupPlan::newId, 128L * 1024)
        fun sent(masked: Boolean) = p.segments.map { s ->
            val pieces = p.pieces.mapValues { (_, ps) -> ps.map { it.copy(masked = masked) } }
            SealedSource.segment(TransferMath.unhex(s.segId)!!, pieces, files, { BackupRig.K.copyOf() }, ChunkHashes(tmp.newFolder(), ByteArray(32) { 9 }).also { h -> files.values.forEach { it.recordAll(h) } }, segment = 128L * 1024)
                .open(0).use { it.readBytes() }
        }
        val (n, found) = SegmentSpy.estimate(sent(masked = false))
        assertEquals("the old format gives them away", sizes.size, n)
        assertTrue(found.isNotEmpty() && found.all { f -> files.values.any { it.size == f.toLong() } })
        assertEquals(0 to emptyList<Int>(), SegmentSpy.estimate(sent(masked = true)))
    }

    /* ---------- what VB Player 4.22.0 sent ---------- */

    /** Makes the phone and the PC as 4.22.0 left them: every segment so far unmasked, and nothing that says so. */
    private fun as4220(r: BackupRig, pc: BackupPc) {
        val ix = r.index; val hashes = BackupKeys.hashes(app)!!
        fun bare(ps: List<PackMath.Piece>) = ps.map { it.copy(masked = false) }
        for (id in ix.segs.keys) {
            val seg = TransferMath.unhex(id)!!
            val log = hashes.log(seg); val gone = log.sliceCount
            pc.disk[id]?.let { PackMath.mask(PackMath.maskKey(BackupRig.K, seg), 0, it) }
            hashes.delete(seg)
            pc.disk[id]?.let { b -> for (i in 0 until gone) TransferMath.slice(i, r.segment).let { s -> hashes.log(seg).recordSlice(i, TransferMath.sliceHash(b, s.first.toInt(), (s.last - s.first + 1).toInt())) } }
        }
        for (f in ix.files.values) f.pieces = bare(f.pieces)
        ix.committed = ix.committed?.let { c -> BackupIndex.Committed(c.chain, c.files.mapValues { (_, s) -> BackupIndex.Sent(s.id, s.size, s.sealed, s.sha, bare(s.pieces)) }) }
        ix.save(app); BackupIndex.resetForTest()
        for (s in pc.sets) {
            val out = java.io.ByteArrayOutputStream()
            val o = VaultCrypto.open(BackupRig.K, pc.disk.getValue(s.sealedId).inputStream(), out)
            val c = org.json.JSONObject(String(out.toByteArray()))
            c.optJSONArray("videos")?.let { vs -> for (i in 0 until vs.length()) vs.getJSONObject(i).getJSONArray("p").let { a -> for (j in 0 until a.length()) a.getJSONArray(j).remove(4) } }
            pc.disk[s.sealedId] = java.io.ByteArrayOutputStream().also { VaultCrypto.seal(BackupRig.K, o.meta, c.toString().toByteArray().inputStream(), it, o.fileId) }.toByteArray()
        }
    }

    private fun night(r: BackupRig, pc: BackupPc) { r.wall += BackupStatus.NIGHT_MS; assertEquals(BackupHub.End.DONE, r.hub.backUp(true, chain = true, urgent = false, stop = never)); pc.settle() }

    /** The private area of a new phone after restoring [set]: each video's name and bytes. */
    private fun restored(r: BackupRig, set: BackupPc.Set): Map<String, String> {
        Store.resetForTest(); java.io.File(app.filesDir, "videos.json").delete(); Store.init(app)
        VideoFiles.privateDir(app).deleteRecursively()
        BackupRestore.free = { Long.MAX_VALUE }
        BackupRestore.run(app, r.hub, BackupNow.Ask.Restore(set.setId, private = true), never)
        assertTrue(BackupRestore.private!!.text, BackupRestore.private!!.ok)
        return Store.all(Store.Viewer(private = true, decoy = false)).associate { it.ref.name to sha(BackupRig.file(it.ref).readBytes()) }
    }
    private fun sha(b: ByteArray) = TransferMath.hex(TransferMath.sliceHash(b))

    @Test fun segments4220SentAreReplacedByMaskedOnesAndRestoreAllAlong() = phone { r, pc ->
        val vs = (0 until 5).map { BackupRig.video(app, "v$it.mp4", 3_000_000 + it) }
        val was = vs.associate { it.name to sha(BackupRig.file(it).readBytes()) }
        BackupRig.include(app)
        night(r, pc); night(r, pc)
        as4220(r, pc)
        val old = r.index.committed!!.chain.segs
        assertTrue("the headers show again", SegmentSpy.estimate(old.map(pc.disk::getValue)).first == 5)
        val listing = pc.sets[0]
        val from = pc.chains.size
        night(r, pc)
        // In turn, a batch at a time, and every chain on the way lists every video.
        assertTrue(pc.chains.size - from > 1)
        assertEquals(5, r.index.committed!!.files.size)
        val now = r.index.committed!!.chain.segs
        assertTrue("under new ids", now.none { it in old })
        assertEquals(0 to emptyList<Int>(), SegmentSpy.estimate(now.map(pc.disk::getValue)))
        night(r, pc)
        val pulled = pc.pulled.size
        night(r, pc)
        assertEquals("sent once: only the public part goes now", pulled + 2, pc.pulled.size)
        assertEquals("a backup 4.22.0 made", was, restored(r, listing))
        assertEquals("one made since", was, restored(r, pc.sets[0]))
        assertTrue(pc.problems.joinToString(), pc.problems.isEmpty())
    }

    @Test fun aSegment4220BeganIsNeverFinishedUnderItsId() = phone { r, pc ->
        val v = BackupRig.video(app, "v.mp4", 6_000_000); val was = mapOf(v.name to sha(BackupRig.file(v).readBytes()))
        BackupRig.include(app)
        // One segment is there, the next was cut off.
        pc.before = { n, _ -> n < 2 }
        assertEquals(BackupHub.End.STOPPED, r.hub.backUp(true, chain = true, urgent = false) { pc.pulled.size > 2 && r.index.unverified().size < 2 }); pc.settle()
        val begun = r.index.segs.keys.toSet()
        assertEquals(2, begun.size); assertEquals(1, r.index.unverified().size)
        as4220(r, pc)
        pc.before = { _, _ -> true }
        val before = pc.pulled.size
        night(r, pc); night(r, pc)
        assertTrue("nothing more under those ids", pc.pulled.drop(before).none { it in begun })
        assertTrue(r.index.committed!!.chain.segs.none { it in begun })
        assertEquals(0, SegmentSpy.estimate(r.index.committed!!.chain.segs.map(pc.disk::getValue)).first)
        assertEquals(was, restored(r, pc.sets[0]))
    }

    /* ---------- a copy on the PC is never let go before another takes its place ---------- */

    /**
     * Two videos are backed up. [change] gives the phone a reason to send their bytes again; that
     * window ends after the new layout is saved and before any of it is sent. Then `a.mp4` can't be
     * read (its card is out) for so long that every backup from before is gone from the PC.
     */
    private fun cutOff(size: Int, change: (BackupRig, BackupPc, List<VideoRef>) -> Unit) = phone { r, pc ->
        BackupStatus.setKeep(app, 3); pc.keeps = 3
        val vs = listOf(BackupRig.video(app, "a.mp4", size), BackupRig.video(app, "b.mp4", size + 1))
        val was = sha(BackupRig.file(vs[0]).readBytes())
        BackupRig.include(app)
        night(r, pc); night(r, pc)
        change(r, pc, vs)
        pc.before = { _, _ -> false }
        r.wall += BackupStatus.NIGHT_MS
        val laid = pc.plans.size
        r.hub.backUp(true, chain = true, urgent = false) { pc.plans.size > laid + 1 && r.index.unverified().isNotEmpty() }; pc.settle()
        assertTrue("it was cut off with segments still to send", r.index.unverified().isNotEmpty())
        val f = BackupRig.file(vs[0]); val away = java.io.File(f.parentFile, "away"); assertTrue(f.renameTo(away))
        pc.before = { _, _ -> true }
        repeat(10) { night(r, pc); assertTrue("night $it", named(vs[0]) in r.index.committed!!.files) }
        assertEquals("from the PC's newest backup, when no older one is left", was, restored(r, pc.sets[0])["a.mp4"])
        assertTrue(pc.problems.joinToString(), pc.problems.isEmpty())
    }
    private fun named(v: VideoRef) = DerivedKey.name(app, v.key)

    @Test fun aCopyStaysWhenMaskingItIsCutOffAndTheVideoCantBeReadAfter() = cutOff(3_000_000) { r, pc, _ -> as4220(r, pc) }

    @Test fun aCopyStaysWhenMergingItsSegmentIsCutOff() = cutOff(200_000) { _, _, _ -> BackupRig.video(app, "c.mp4", 150_000) }

    @Test fun aCopyStaysWhenAVideoBesideItWasDeleted() = cutOff(200_000) { _, _, vs -> BackupRig.file(vs[1]).delete(); Store.forget(listOf(vs[1])) }

    @Test fun aCopyStaysWhenItMustBeSentUnderAnotherId() = cutOff(3_000_000) { r, _, _ ->
        // What it was sealed with is lost: it can't be sealed again under its id.
        r.index.files.values.forEach { BackupKeys.dropMeta(app, TransferMath.unhex(it.id)!!) }
    }

    @Test fun onANearlyFullPcNewVideosGoFirstAndMaskingGoesOnAsRoomAllows() = phone { r, pc ->
        BackupStatus.setKeep(app, 3); pc.keeps = 3
        val vs = (0 until 5).map { BackupRig.video(app, "v$it.mp4", 3_000_000 + it) }.toMutableList()
        BackupRig.include(app)
        night(r, pc); night(r, pc)
        as4220(r, pc)
        val clear = r.index.committed!!.chain.segs
        pc.room = clear.size + 2
        val new = BackupRig.video(app, "new.mp4", 50_000); vs += new
        night(r, pc)
        assertTrue("the new one is there after its first night", named(new) in r.index.committed!!.files)
        assertNull("all is backed up: nothing to complain of", PrivateState.read(app) { it.failure })
        // Room comes back as old backups go, and with it the rest.
        var n = 0
        while (r.index.committed!!.chain.segs.any { it in clear }) { assertTrue("it gets there", ++n < 12); night(r, pc) }
        repeat(4) { night(r, pc) }
        assertEquals(0 to emptyList<Int>(), SegmentSpy.estimate(r.index.committed!!.chain.segs.map(pc.disk::getValue)))
        val was = vs.associate { it.name to sha(BackupRig.file(it).readBytes()) }
        assertEquals(was, restored(r, pc.sets[0]))
    }

    @Test fun aNewVideoDoesntWaitBehindMaskingThatWasCutOff() = phone { r, pc ->
        repeat(3) { BackupRig.video(app, "v$it.mp4", 3_000_000 + it) }
        BackupRig.include(app)
        night(r, pc); as4220(r, pc)
        pc.room = r.index.committed!!.chain.segs.size + 1
        pc.before = { _, _ -> false }
        r.wall += BackupStatus.NIGHT_MS
        val laid = pc.plans.size
        r.hub.backUp(true, chain = true, urgent = false) { pc.plans.size > laid + 1 }; pc.settle()
        assertTrue(r.index.unverified().isNotEmpty())
        pc.before = { _, _ -> true }
        val new = BackupRig.video(app, "new.mp4", 50_000)
        night(r, pc)
        assertTrue(named(new) in r.index.committed!!.files)
        assertEquals(4, r.index.committed!!.files.size)
    }

    /* ---------- a copy on the PC that didn't hold ---------- */

    private fun last() = PrivateState.read(app) { it.last }
    private fun sent() = PrivateState.read(app) { it.sent to it.total }
    private fun failure() = PrivateState.read(app) { it.failure }
    private fun lines() = PrivateBackupDialog.lines(app, PrivateBackupDialog.realForTest(app), busy = false).joinToString("\n")
    private fun any(r: BackupRig, pc: BackupPc): BackupHub.End { r.wall += BackupStatus.NIGHT_MS; return r.hub.backUp(true, chain = true, urgent = false, stop = never).also { pc.settle() } }

    /** [vs] are backed up, then every segment on the PC rots, and the night that finds it out has passed. */
    private fun rotten(r: BackupRig, pc: BackupPc) {
        night(r, pc); night(r, pc)
        val old = r.index.committed!!.chain.segs
        for (s in old) pc.disk[s] = pc.disk.getValue(s).copyOf().also { b -> for (i in b.indices step 1000) b[i] = (b[i] + 1).toByte() }
        pc.room = pc.disk.keys.count { it in r.index.segs }
        assertEquals("found out", BackupHub.End.STOPPED, any(r, pc))
    }

    @Test fun aCopyThatDidntHoldIsNotCountedAsBackedUpOnAFullPc() = phone { r, pc ->
        val v = BackupRig.video(app, "a.mp4", 1_000_000); val was = sha(BackupRig.file(v).readBytes())
        BackupRig.include(app)
        rotten(r, pc)
        val before = last(); val old = r.index.committed!!.chain.segs
        repeat(3) {
            assertEquals("night $it", BackupHub.End.PC_FULL, any(r, pc))
            assertEquals("pc_full", failure())
            assertEquals("the date stands still", before, last())
            assertTrue("${sent()}", sent().first < sent().second)
            assertTrue("what is there stays meanwhile", r.index.committed!!.chain.segs == old && named(v) in r.index.committed!!.files)
            BackupIndex.resetForTest()   // The phone was restarted: it isn't forgotten.
        }
        // There is room again.
        pc.room = Int.MAX_VALUE
        night(r, pc); night(r, pc)
        assertNull(failure()); assertTrue(last() > before); assertEquals(sent().second, sent().first)
        assertTrue(r.index.committed!!.chain.segs.none { it in old })
        assertEquals(was, restored(r, pc.sets[0])["a.mp4"])
        assertTrue(pc.problems.joinToString(), pc.problems.isEmpty())
    }

    @Test fun aNewVideoGoesBeforeACopyThatIsSentAgain() = phone { r, pc ->
        repeat(2) { BackupRig.video(app, "v$it.mp4", 3_000_000) }
        BackupRig.include(app)
        rotten(r, pc)
        assertEquals(BackupHub.End.PC_FULL, any(r, pc))
        // Room for one more, and the resending was already laid out.
        pc.room++
        val new = BackupRig.video(app, "new.mp4", 50_000)
        assertEquals(BackupHub.End.PC_FULL, any(r, pc))
        assertTrue(named(new) in r.index.committed!!.files)
        assertEquals(3, r.index.committed!!.files.size)
        pc.room = Int.MAX_VALUE
        night(r, pc); night(r, pc)
        assertEquals(sent().second, sent().first)
    }

    /** A video whose copy didn't hold and whose file can't be read ([gone] took it away): told, and not tried for ever. */
    private fun cantBeMended(gone: (VideoRef) -> Unit, moves: Boolean) = phone { r, pc ->
        val a = BackupRig.video(app, "a.mp4", 1_000_000)
        BackupRig.include(app)
        rotten(r, pc)
        val before = last()
        gone(a); pc.room = Int.MAX_VALUE
        val n = pc.pulled.size
        repeat(3) { night(r, pc) }
        assertEquals("nothing but the public part goes", n + 6, pc.pulled.size)
        assertNull("nothing to wait for", failure()); assertFalse(PrivateState.read(app) { it.pending })
        assertTrue(lines(), "The PC's copy of 1 private video is damaged" in lines())
        assertFalse(lines(), "Everything is on your PC" in lines())
        assertEquals(lines(), moves, last() > before)
        assertTrue("what is there of it stays", named(a) in r.index.committed!!.files)
    }

    @Test fun aCopyThatDidntHoldOfAVideoThatCantBeReadIsTold() = cantBeMended({ v -> BackupRig.file(v).let { assertTrue(it.renameTo(java.io.File(it.parentFile, "away"))) } }, moves = false)

    /** As with one the backup never had, the date goes by the videos on the phone. */
    @Test fun aCopyThatDidntHoldOfAVideoKeptOnlyOnThePcIsTold() = cantBeMended({ v ->
        BackupRig.file(v).delete(); Store.relocate(v, v.asStored("0123456789abcdef0123456789abcdef"), private = true)
    }, moves = true)

    @Test fun anIndexFromBeforeLoads() = phone { r, pc ->
        BackupRig.video(app, "a.mp4", 1_000_000); BackupRig.include(app)
        night(r, pc); night(r, pc)
        // Neither 4.22.0 nor the version after it wrote whether a check had failed.
        for (holed in listOf(true, false)) {
            val o = r.index.json("dk")
            o.getJSONObject("segs").let { m -> for (k in m.keys()) m.getJSONObject(k).apply { remove("bad"); if (!holed) remove("holed") } }
            val ix = BackupIndex.parse(o)
            assertEquals(r.index.committed!!.files.keys, ix.committed!!.files.keys)
            assertEquals(r.index.sentBytes(), ix.sentBytes())
            assertTrue(ix.files.keys.all(ix::copied))
        }
    }

    /* ---------- 🎭 Back up the private area now ---------- */

    private fun pins() { Privacy.setPin("2468"); Privacy.setDecoyPin("1357") }

    /** An open private area with nothing in it, a key and the switch on: the real one, or a decoy session's. */
    private fun area(real: Boolean): BackupNow.Ask {
        assertTrue(Privacy.open(if (real) "2468" else "1357"))
        if (real) BackupRig.include(app)
        else { assertTrue(DecoyKeyBox.set(ByteArray(32) { 5 })); DecoyKeyBox.recordVerified(); DecoyMemory.update(PrivateBackupDialog.DECOY) { it.copy(included = true) } }
        return if (real) BackupNow.Ask.Private else BackupNow.Ask.Decoy
    }
    private fun does(a: BackupNow.Ask) { assertTrue(BackupNow.ask(app, a)); var n = 0; while (BackupNow.run(app, never) && ++n < 5) Unit }
    private fun startOver() { Privacy.lock(LockCause.MANUAL); Privacy.resetForTest(); app.getSharedPreferences("prefs", 0).edit().clear().commit(); BackupRig.fresh(app); BackupNow.start = { UserTransferJob.Companion.Started.JOB } }

    /** What the PC saw of the taps [taps] times, from having no backup at all: plans, files and commits, in order. */
    private fun seen(real: Boolean, taps: Int, before: (BackupRig, BackupPc) -> Unit = { _, _ -> }): List<Any> = phone { r, pc ->
        pins(); before(r, pc)
        val a = area(real)
        val out = ArrayList<Any>()
        repeat(taps) {
            does(a); pc.settle()
            r.wall += 60_000
            out.add(listOf(pc.sets.size, pc.plans.size, pc.plans.count { it.has("chain") }, pc.chains.size, pc.pulled.size,
                pc.sets.map { pc.disk.getValue(it.sealedId).size },
                // In the order it came: what the PC asked for and committed, and the events it got.
                pc.log.toList(), pc.seen.map { it.getString("type") }))
        }
        out
    }

    @Test fun theFirstPrivateBackupLooksTheSameFromAnEmptyRealAreaAndADecoyOne() {
        val real = seen(real = true, taps = 2); startOver()
        val decoy = seen(real = false, taps = 2)
        assertEquals(real, decoy)
        assertEquals("one tap, one backup in the list of dates", 1, (real[0] as List<*>)[0])
    }

    @Test fun afterThePcLostItsBackupsToo() {
        val lose = { r: BackupRig, pc: BackupPc -> does(BackupNow.Ask.Public); pc.settle(); pc.sets.clear(); pc.inventory(); r.wall += 60_000 }
        val real = seen(real = true, taps = 1, before = lose); startOver()
        assertEquals(real, seen(real = false, taps = 1, before = lose))
    }

    @Test fun withVideosTheFirstTapEndsWithASetThatListsThem() = phone { r, pc ->
        pins(); BackupRig.video(app, "v.mp4", 100_000)
        val a = area(real = true)
        does(a); pc.settle()
        assertEquals("the chain's plan names a set, and only one after it can list it", 2, pc.sets.size)
        assertEquals(1, restored(r, pc.sets[0]).size)
        does(a); pc.settle()
        assertEquals(3, pc.sets.size)
    }

    @Test fun aDecoySessionsBackupDoesntWaitForTheRealChain() = phone { r, pc ->
        pins(); repeat(4) { BackupRig.video(app, "v$it.mp4", 5_000_000) }
        BackupRig.include(app)
        assertEquals(BackupHub.End.DONE, r.hub.backUp(true, chain = false, urgent = false, stop = never)); pc.settle()
        val under = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        pc.before = { _, _ -> under.countDown(); go.await(); true }
        var night: BackupHub.End? = null
        val t = Thread { night = r.hub.backUp(false, chain = true, urgent = false, stop = never) }.apply { start() }
        under.await()
        val a = area(real = false)
        val tap = Thread { does(a) }.apply { start() }
        // The real chain can't go on, and yet it makes way.
        t.join(20_000); assertEquals(BackupHub.End.STOPPED, night)
        go.countDown(); tap.join(30_000); pc.settle()
        assertEquals(BackupHub.End.DONE, BackupNow.ended(a)); assertEquals(2, pc.sets.size)
        assertEquals("then it goes on", BackupHub.End.DONE, r.hub.backUp(false, chain = true, urgent = false, stop = never))
        assertEquals(4, r.index.committed!!.files.size)
    }

    @Test fun aPcThatDoesntComeLeavesTheSameBehindToo() {
        fun left(real: Boolean): List<Any?> = phone(comeMs = 100, start = false) { _, _ ->
            pins(); val a = area(real); does(a)
            listOf(BackupStatus.failure(app), BackupNow.ended(a), (if (real) PrivateState.read(app) { it.failure } else DecoyMemory.get(PrivateBackupDialog.DECOY).failure))
        }
        val real = left(true); startOver()
        assertEquals(real, left(false))
        assertNull("Settings says nothing of it", real[0])
    }
}
