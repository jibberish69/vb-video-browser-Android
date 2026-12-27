#!/usr/bin/env python3
"""Lane 3A's second set of lines for Z3: "Move to a new key" reaches the PC backups and the PC's sealed renders.
Run from a repo root after 3a-z3.py and once both of 3A's commits are in. `--check` only looks. Nothing is written
unless every anchor is there. Until this is in, the PC vault screen doesn't offer the move (KeyDependents.canMove)."""
import sys
B = 'app/src/main/java/app/videobrowser/player/'
T = 'app/src/test/java/app/videobrowser/player/'
out, problems = {}, []
def text(f):
    if f not in out: out[f] = open(f, encoding='utf-8').read()
    return out[f]
def sub(f, a, b):
    s = text(f)
    if s.count(a) != 1: problems.append('%s: %d times: %s' % (f, s.count(a), a.strip()[:110])); return
    out[f] = s.replace(a, b)

I = B + 'backup/BackupIndex.kt'
if 'override val moves' in text(I): print('Already applied.'); sys.exit(1)
sub(I, ''' * committed, however long that takes and whether or not the video can be read meanwhile. The one
 * exception is a changed vault key: copies under the old one leave the committed chain at once, and
 * only the sets from before still have them.
''', ''' * committed, however long that takes and whether or not the video can be read meanwhile. That holds
 * for a move to a new vault key too: the copies under the earlier key stay while the phone still has that key.
 * Copies under any other key leave the committed chain at once, and only the sets from before still have them.
''')
sub(I, '''    val sets = LinkedHashMap<String, String>()
''', '''    val sets = LinkedHashMap<String, String>()
    /** The vault key ([app.videobrowser.player.pcvault.VaultKey.generation]) each of [sets] has its sealed records under, "" for the phone's own; one missing isn't known. */
    val setGens = LinkedHashMap<String, String>()
''')
sub(I, '''     * [gen] the key now. One gone, or sealed under another key, leaves, its copy too.
     */
    @Synchronized
    fun reconcile(present: Set<String>, gen: String?) {
        val gone = files.filter { (h, f) -> h !in present || f.gen != gen }.keys.toSet()
        committed = committed?.let { c -> Committed(c.chain, c.files.filter { (h, s) -> h in present && h !in gone && s.pieces.all { segs[it.segId]?.gen == gen } }) }
''', '''     * [gen] the key now. One gone, or sealed under another key, leaves, its copy too. Under the [earlier] key,
     * which the phone still has, only what is laid out leaves: the copy stays until the new one is committed.
     */
    @Synchronized
    fun reconcile(present: Set<String>, gen: String?, earlier: String? = null) {
        val gone = files.filter { (h, f) -> h !in present || f.gen != gen }.keys.toSet()
        fun stays(s: Sent) = s.pieces.map { segs[it.segId]?.gen }.toSet().let { g -> g.isEmpty() || g == setOf(gen) || (earlier != null && g == setOf(earlier)) }
        committed = committed?.let { c -> Committed(c.chain, c.files.filter { (h, s) -> h in present && stays(s) && (h !in gone || (earlier != null && s.pieces.all { segs[it.segId]?.gen == earlier })) }) }
''')
sub(I, '''    fun addSet(set: LastSet, keep: Int) {
        lastSet = set
''', '''    fun addSet(set: LastSet, keep: Int, gen: String? = null) {
        lastSet = set
        if (gen == null) setGens.remove(set.setId) else setGens[set.setId] = gen
''')
sub(I, '''    fun prune() {
''', '''    fun prune() {
        setGens.keys.retainAll(sets.keys)
''')
sub(I, '''    /** The pieces of every video, by file id, that lie''', '''    /** Does anything on the PC open only with the key [gen]: a segment, or a kept set's records (one that isn't known to be under another may)? */
    @Synchronized fun holds(gen: String): Boolean = gen in generations() || sets.keys.any { setGens[it].let { g -> g == null || g == gen } }

    /** The pieces of every video, by file id, that lie''')
sub(I, "sets.forEach { (id, ch) -> put(JSONArray().put(id).put(ch)) }", "sets.forEach { (id, ch) -> put(JSONArray().put(id).put(ch).apply { setGens[id]?.let { put(it) } }) }")
sub(I, "a.getJSONArray(i).let { sets[it.getString(0)] = it.getString(1) }", "a.getJSONArray(i).let { sets[it.getString(0)] = it.getString(1); if (it.length() > 2) setGens[it.getString(0)] = it.getString(2) }")
sub(I, '''            override fun generations(context: Context): Set<String> {
                val i = synchronized(BackupIndex) {
''', '''            /** Its files are on the phone: they are sealed again and sent, and what the PC has stays until then ([reconcile]). */
            override val moves = true
            override fun moving(context: Context) { if (BackupStatus.included(context)) PrivateState.edit(context) { it.pending = true } }
            override fun holds(context: Context, generation: String) = index(context)?.holds(generation) == true
            override fun holdsDecoy(context: Context, generation: String) = index(context)?.let { i ->
                synchronized(i) { i.sets.keys.any { i.setGens[it] == null || BackupRestore.decoyMadeWith(it, generation) } }
            } == true
            override fun generations(context: Context): Set<String> = index(context)?.generations().orEmpty()

            /** Null when there is none. */
            private fun index(context: Context): BackupIndex? =
                synchronized(BackupIndex) {
''')
sub(I, '''                        if (!f.isFile) return emptySet()
''', '''                        if (!f.isFile) return null
''')
sub(I, '''                    }
                }
                return i.generations()
            }
        }
''', '''                    }
                }
        }
''')

H = B + 'backup/BackupHub.kt'
sub(H, 'ix.addSet(plan.lastSet(), keep())', 'ix.addSet(plan.lastSet(), keep(), gen.orEmpty())')
sub(H, 'ix.reconcile(seen.keys, gen)', 'ix.reconcile(seen.keys, gen, gen?.let { VaultKey.earlierGeneration(c) })')

R = B + 'backup/BackupRestore.kt'
sub(R, '''        return open(VaultKey.get(c), set, b) ?: open(BackupKeys.bk(c), set, b)
''', '''        return open(VaultKey.get(c), set, b) ?: open(VaultKey.earlier(c), set, b) ?: open(BackupKeys.bk(c), set, b)
''')
sub(R, '''        val it = open(VaultKey.get(c), set, sealed)
''', '''        val it = open(VaultKey.get(c), set, sealed) ?: open(VaultKey.earlier(c), set, sealed)
''')
sub(R, '''        var back = 0; var bad = 0
''', '''        var back = 0; var bad = 0; var locked = 0
''')
sub(R, '''            val key = VaultKey.get(c) ?: throw Fail(NEEDS_KEY)
            try { bring(c, pc, v, key); back++ } catch (e: Stopped) { throw e } catch (e: Fail) { throw e } catch (_: Exception) { bad++ } finally { key.fill(0) }
            progress = back + bad to todo.size
''', '''            val keys = VaultKey.openers(c).ifEmpty { throw Fail(NEEDS_KEY) }
            // While the backups move to a new key, some of them open only with the one before.
            fun opener() = keys.firstOrNull { k -> Pieces(pc, v.sent, k).use { p -> Reseal.opens(k, p) } }
            try {
                val key = if (keys.size == 1) keys[0] else opener()
                if (key == null) locked++ else { bring(c, pc, v, key); back++ }
            } catch (e: Stopped) { throw e } catch (e: Fail) { throw e } catch (_: Exception) {
                val opens = try { opener() != null } catch (e: Stopped) { throw e } catch (e: Fail) { throw e } catch (_: Exception) { true }
                if (opens) bad++ else locked++
            } finally { keys.forEach { it.fill(0) } }
            progress = back + bad + locked to todo.size
''')
sub(R, '''        return if (bad == 0) Outcome(true, words) else Outcome(false, "$words, $bad couldn't be restored: their copy on the PC is damaged")
''', '''        return if (bad + locked == 0) Outcome(true, words) else Outcome(false, words +
            (if (bad > 0) ", $bad couldn't be restored: their copy on the PC is damaged" else "") +
            (if (locked > 0) ", $locked couldn't be opened: they may need the vault key you had before" else ""))
''')
sub(R, '''        if (theirs || (m != null && m.gen != decoyGen())) throw Fail(NEEDS_KEY)
''', '''        if (theirs || (m != null && m.gen != decoyGen() && m.gen != DecoyKeyBox.earlierGeneration())) throw Fail(NEEDS_KEY)
''')
sub(R, '''    /** 🎭 The backup [setId], begun''', '''    /** 🎭 Was the backup [setId] made in this decoy session, with its key [gen]? */
    internal fun decoyMadeWith(setId: String, gen: String): Boolean = DecoyMemory.get(MADE)[setId]?.gen == gen

    /** 🎭 The backup [setId], begun''')
sub(R, 'import app.videobrowser.player.pcvault.VaultKey\n', 'import app.videobrowser.player.offload.Reseal\nimport app.videobrowser.player.pcvault.VaultKey\n')

D = B + 'desk/DeskImport.kt'
sub(D, '''        val key = if (real) VaultKey.get(ctx) ?: throw Failed(Why.FAILED) else DecoyKey.get(ctx)
''', '''        // One rendered before the move to a new key is sealed under the earlier one.
        val keys = if (real) VaultKey.openers(ctx).ifEmpty { throw Failed(Why.FAILED) } else listOf(DecoyKey.get(ctx))
''')
sub(D, '''opening { VaultCrypto.open(key, src, counted, maxChunkBytes''', '''opening { val (key, whole) = app.videobrowser.player.offload.Reseal.pick(keys, src); VaultCrypto.open(key, whole, counted, maxChunkBytes''')
sub(D, '''        } finally { key.fill(0); part.delete() }
    }

    /** A file that can't be opened''', '''        } finally { keys.forEach { it.fill(0) }; part.delete() }
    }

    /** A file that can't be opened''')

M = 'docs/ROADMAP-5.md'
sub(M, '''   **Moving to a new key is not available yet** (lane 3A, §14.6): it will re-seal every dependent
''', '''   **Moving to a new key** (lane 3A): "Move to a new key" on the PC-vault screen. The new key waits, wrapped, until its
   backup was checked; one write then installs it and keeps the one before as the *earlier* key. Every private video in
   the backups is sealed again from the phone's own file and sent a part a night, and the copy under the earlier key stays in
   the committed chain until the new one is committed. Restores and the PC's sealed renders are opened with whichever of
   the two fits. The earlier key goes only when the owner says so, and not while a segment or a kept backup needs it; for
   videos sent to the PC vault or a folder, which the phone can't reach, the owner is warned. This differs from the plan
   that follows, which kept the new key pending until the end: exports made meanwhile would have gone on needing the old
   one. Private videos kept only on the PC would have to be fetched and sealed again; none are built. *The plan was:* it will re-seal every dependent
''')

out[T + 'backup/MoveKeyTest.kt'] = '''package app.videobrowser.player.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.pcvault.KeyDependents
import app.videobrowser.player.pcvault.VaultKey
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.annotation.Config

/** 🔑 Moving to a new vault key: every private video in the backups opens at every moment, and the earlier key stays while it is needed (docs/ROADMAP-5.md §16, decision 2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MoveKeyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var r: BackupRig
    private lateinit var pc: BackupPc
    private val old = BackupRig.K
    private val new = ByteArray(32) { (it * 11 + 3).toByte() }
    private val names = listOf("one.mp4", "two.mp4", "three.mp4")
    private lateinit var videos: List<VideoRef>
    private lateinit var was: Map<String, ByteArray>

    @Before fun setUp() {
        BackupRig.fresh(ctx); KeyDependents.register(BackupIndex.keyDependents)
        // Small batches: a move takes several nights.
        r = BackupRig(ctx, tmp.newFolder(), batch = 1); pc = BackupPc(r).start()
        videos = names.mapIndexed { i, n -> BackupRig.video(ctx, n, 3 * 1024 * 1024 + i) }
        was = videos.associate { it.name to BackupRig.file(it).readBytes() }
        BackupRig.include(ctx)
        night(); night()
        assertEquals(setOf(VaultKey.generationOf(old)), r.index.generations())
    }
    @After fun tearDown() { pc.stop(); r.stop(); KeyDependents.unregister(BackupIndex.keyDependents); BackupRig.clean(ctx) }

    private fun night(end: BackupHub.End? = BackupHub.End.DONE) {
        r.wall += BackupStatus.NIGHT_MS
        val e = r.hub.backUp(true, true, urgent = false, stop = { false }); if (end != null) assertEquals(end, e); pc.settle()
    }
    private fun move() { assertTrue(VaultKey.prepare(ctx, new)); VaultKey.recordNextVerified(ctx); assertTrue(VaultKey.useNext(ctx)) }
    private val oldGen get() = VaultKey.generationOf(old)
    private val newGen get() = VaultKey.generationOf(new)

    /** The newest backup, restored on a phone with nothing on it: how many came back, all of them right. */
    private fun restored(): Int {
        val files = File(ctx.filesDir, "hidden"); val aside = File(ctx.filesDir, "aside"); files.renameTo(aside)
        val saved = File(ctx.filesDir, "videos.json"); Store.saveNow(); val keep = saved.readBytes()
        Store.resetForTest(); saved.delete(); Store.init(ctx)
        BackupRestore.run(ctx, r.hub, BackupNow.Ask.Restore(pc.sets[0].setId, true)) { false }
        val back = Store.all(Store.Viewer(private = true, decoy = false)).filter { it.ref.name in was && BackupRig.file(it.ref).isFile }
        for (b in back) assertArrayEquals(b.ref.name, was.getValue(b.ref.name), BackupRig.file(b.ref).readBytes())
        app.videobrowser.player.edits.VideoFiles.privateDir(ctx).deleteRecursively()
        Store.resetForTest(); saved.writeBytes(keep); files.deleteRecursively(); aside.renameTo(files); Store.init(ctx)
        videos.forEach { BackupRig.file(it).setLastModified(1_700_000_000_000L) }
        return back.size
    }

    @Test fun everyVideoOpensAtEveryStepAndTheEarlierKeyGoesLast() {
        pc.keeps = 3; BackupStatus.setKeep(ctx, 3)
        move()
        assertTrue("the next window goes on with it", PrivateState.read(ctx) { it.pending })
        assertEquals("before anything was sent again", 3, restored())
        // One batch (two segments) a night, then the PC goes.
        var steps = 0
        do {
            val from = pc.pulled.size
            var n = 0; pc.before = { _, _ -> ++n <= 2 }
            r.wall += BackupStatus.NIGHT_MS
            val until = System.nanoTime() + 6_000_000_000
            r.hub.backUp(true, true, urgent = false, stop = { System.nanoTime() > until }); pc.settle()
            assertEquals("step $steps", 3, restored())
            if (oldGen in r.index.generations()) { assertFalse(VaultKey.forgetEarlier(ctx, evenIfSent = true)); assertNotNull(VaultKey.earlier(ctx)) }
        } while (++steps < 12 && r.index.committed!!.files.values.any { f -> f.pieces.any { r.index.segs[it.segId]!!.gen == oldGen } })
        assertTrue("it took more than one night: $steps", steps in 2..11)
        pc.before = { _, _ -> true }
        // The backups from before go as new ones come; until then the earlier key opens them.
        var kept = 0
        while (r.index.holds(oldGen)) { assertFalse(VaultKey.forgetEarlier(ctx, evenIfSent = true)); night(); check(++kept < 8) }
        assertTrue("also the last set sealed with it had to go", kept >= 1)
        assertEquals(setOf(newGen), r.index.generations())
        assertNull(VaultKey.earlierRefusal(ctx)); assertTrue(VaultKey.forgetEarlier(ctx))
        assertEquals(3, restored())
    }

    @Test fun aVideoThatCannotBeReadKeepsItsOldCopyAndTheOldKey() {
        pc.keeps = 3; BackupStatus.setKeep(ctx, 3)
        assertTrue(BackupRig.file(videos[1]).delete())
        move(); repeat(6) { night(null) }
        assertEquals("both are needed", setOf(oldGen, newGen), r.index.generations())
        assertFalse(VaultKey.forgetEarlier(ctx, evenIfSent = true))
        assertEquals(3, restored())
    }

    @Test fun aRestoreWithoutTheEarlierKeySaysWhichIsMissing() {
        assertTrue(BackupRig.file(videos[1]).delete())
        move(); repeat(2) { night(null) }
        // Another phone, with the new key only.
        ctx.getSharedPreferences("pcvault", 0).edit().remove("earlier").remove("earlierDigest").commit()
        assertEquals(2, restored())
        assertTrue(BackupRestore.private!!.text, "1 couldn't be opened: they may need the vault key you had before" in BackupRestore.private!!.text)
    }

    @Test fun turningThePrivatePartOffStillTakesEverythingOut() {
        move(); BackupStatus.setIncluded(ctx, false); night(null)
        assertTrue(r.index.committed!!.files.isEmpty())
    }

    @Test fun theIndexRemembersWhichKeyEachSetIsUnder() {
        move(); night()
        val i = BackupIndex.parse(r.index.json("dk"))
        assertEquals(newGen, i.setGens[pc.sets[0].setId]); assertEquals(oldGen, i.setGens[pc.sets[1].setId])
        i.setGens.clear(); i.segs.clear()
        assertTrue("a set from before this was kept may need any key", i.holds(oldGen))
    }

    private fun File(p: java.io.File, n: String) = java.io.File(p, n)
}
'''
if problems: print('\n'.join(['Nothing changed. Not found:'] + problems)); sys.exit(1)
if '--check' in sys.argv: print('Every anchor is there.'); sys.exit(0)
for f, s in out.items(): open(f, 'w', encoding='utf-8').write(s)
print('3A key: done', *sorted(out), sep='\n  ')
