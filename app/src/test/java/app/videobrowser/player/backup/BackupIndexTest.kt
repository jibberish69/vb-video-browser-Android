package app.videobrowser.player.backup

import app.videobrowser.player.transfer.core.PackMath
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 💾 The arithmetic of the private chain (docs/ROADMAP-5.md §1.5.2, §3.4): what is laid where, what leaves, what stays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupIndexTest {
    private var n = 0
    private val ids = { "%032x".format(++n) }
    private val seg = 1_000L * 1024
    private val ix = BackupIndex().also { it.pc = "pc" }
    private val present get() = ix.files.keys.toSet()

    private fun add(h: String, size: Long) { ix.files[h] = BackupIndex.FileRec(ids(), size, 1, 100, "g") }
    private fun lay(vararg h: String, readable: Set<String> = present) = ix.lay(h.toList(), readable, "g", seg, 8 * seg, ids)
    private fun commit(): String { val c = ix.chain(ids)!!; c.segs.forEach { ix.verified(it, 5) }; assertTrue(ix.commit(c.id) { "aa" }); return c.id }

    /** Every byte of every file is in exactly one live segment, and nothing overlaps. */
    private fun whole() {
        for (f in ix.files.values) {
            assertTrue(f.gaps().isEmpty())
            assertEquals(f.sealed, f.pieces.sumOf { it.length })
            assertTrue(f.pieces.all { ix.segs.getValue(it.segId).live })
        }
        val byId = ix.files.values.associate { it.id to it.pieces }
        ix.segs.filterValues { it.live }.keys.forEach { PackMath.layout(it, byId, seg) }
    }

    @Test fun newVideosAreLaidEndToEndAndTheChainIsWhatIsLive() {
        add("a", 500_000); add("b", 2_000_000)
        val made = lay("a", "b")
        assertEquals(3, made.size)
        whole()
        val c = ix.chain(ids)!!
        assertEquals(made, c.segs)
        assertEquals("the same chain, asked again", c.id, ix.chain(ids)!!.id)
        assertFalse("not while a segment isn't checked", ix.commit(c.id) { "aa" })
        commit()
        assertNull("the PC has it all", ix.chain(ids))
        assertEquals(setOf("a", "b"), ix.committed!!.files.keys)
    }

    /** As VB Player 4.22.0 left it: every segment so far went unmasked. */
    private fun unmasked() {
        for (f in ix.files.values) f.pieces = f.pieces.map { it.copy(masked = false) }
        ix.committed = ix.committed!!.let { c -> BackupIndex.Committed(c.chain, c.files.mapValues { (_, s) -> BackupIndex.Sent(s.id, s.size, s.sealed, s.sha, s.pieces.map { it.copy(masked = false) }) }) }
    }

    @Test fun whatWentUnmaskedIsSentAgainInTurnAndEveryVideoIsWholeInEveryChain() {
        add("a", 2_500_000); add("b", 900_000); add("c", 3_000_000); add("d", 700_000)
        lay("a", "b", "c", "d"); commit(); unmasked()
        val ids4 = ix.files.mapValues { it.value.id }
        val old = ix.segs.keys.toSet()
        // What 4.22.0 wrote has four numbers a piece, and reads as unmasked.
        val o = ix.json("dk")
        for (h in listOf("a", "b", "c", "d")) o.getJSONObject("files").getJSONObject(h).getJSONArray("p").let { a -> for (i in 0 until a.length()) a.getJSONArray(i).remove(4) }
        assertTrue(BackupIndex.parse(o).files.values.all { f -> f.pieces.none { it.masked } })
        var turns = 0
        while (ix.segs.any { (id, s) -> s.live && ix.clear(id) }) {
            assertTrue("it comes to an end", ++turns < 20)
            val new = ix.lay(emptyList(), present, "g", seg, 2 * seg, ids)
            assertTrue("no more than a batch: ${new.size}", new.size in 1..2)
            assertTrue(new.none { it in old } && new.none(ix::clear))
            whole(); commit()
            assertEquals("none is ever missing from what a set would list", ids4, ix.committed!!.files.mapValues { it.value.id })
        }
        assertTrue(turns > 1)
        assertTrue("then nothing is sent again", ix.lay(emptyList(), present, "g", seg, 2 * seg, ids).isEmpty())
    }

    @Test fun anUnmaskedSegmentWithAVideoThatCantBeReadNowStaysForIt() {
        add("a", 400_000); add("b", 300_000)
        val s = lay("a", "b").single(); commit(); unmasked()
        assertTrue(lay(readable = setOf("a")).isEmpty())
        assertTrue(ix.segs.getValue(s).live)
        assertEquals("once it can", 1, lay().size)
        whole()
        assertTrue("until the new one is committed", s in ix.chain(ids)!!.segs)
        commit()
        assertFalse("then it goes", s in ix.chain(ids)!!.segs)
    }

    @Test fun aDeletedVideoTakesItsSegmentsAndTheOthersInThemAreSentAgain() {
        add("a", 400_000); add("b", 300_000); add("c", 2_900_000)
        lay("a", "b", "c"); commit()
        val old = ix.segs.keys.toSet()
        val bId = ix.files.getValue("b").id
        ix.reconcile(setOf("b", "c"), "g")
        assertEquals("the others keep their copy meanwhile", old, ix.segs.filterValues { it.live }.keys)
        assertTrue("which can't be made again", old.first() !in ix.servable(present))
        lay()
        whole()
        assertEquals("under the same id", bId, ix.files.getValue("b").id)
        assertTrue("still there until the new one is committed", ix.chain(ids)!!.segs.containsAll(old))
        commit(); commit()
        assertTrue("no set needs the old segment: it's forgotten", ix.segs.values.all { it.live })
        assertEquals(setOf("b", "c"), ix.committed!!.files.keys)
    }

    @Test fun whatAKeptSetNeedsStaysUntilThatSetGoes() {
        add("a", 400_000); lay("a")
        val c1 = commit()
        fun set(id: String) = BackupIndex.LastSet(id, 1, ids(), 1, "s", ids(), 1)
        ix.addSet(set("s1"), 2)
        ix.reconcile(emptySet(), "g")
        assertEquals("nothing private any more: an empty chain says so", emptySet<String>(), ix.chain(ids)!!.segs)
        val c2 = commit()
        assertEquals(setOf(c1, c2), ix.chains.keys)
        assertEquals("the key is still needed", setOf("g"), ix.generations())
        ix.addSet(set("s2"), 2); ix.addSet(set("s3"), 2)
        assertEquals(listOf("s2", "s3"), ix.sets.keys.toList())
        assertEquals(setOf(c2), ix.chains.keys)
        assertTrue(ix.generations().isEmpty())
        assertTrue(ix.trash.isNotEmpty())
    }

    @Test fun thePcsOwnListEndsWhatItNoLongerKeeps() {
        add("a", 400_000); lay("a"); commit()
        ix.addSet(BackupIndex.LastSet("s1", 1, ids(), 1, "s", ids(), 1), 7)
        ix.reconcile(emptySet(), null); commit()
        assertEquals(setOf("g"), ix.generations())
        ix.kept(emptySet())
        assertTrue(ix.generations().isEmpty())
    }

    @Test fun nearlyEmptySegmentsShareOneWhenThatSavesSome() {
        for (h in listOf("a", "b", "c")) {
            add(h, 200_000)
            assertEquals("a new one goes alone", 1, lay(h).size)
            assertEquals(setOf(h), ix.files.filterValues { f -> f.pieces.any { ix.segs.getValue(it.segId).at == 0L } }.keys)
            commit()
            while (lay().isNotEmpty() || ix.chain(ids) != null) commit()
        }
        // Each night's small video joined the last ones: never one segment a video.
        assertEquals(1, ix.segs.values.count { it.live })
        whole()
        val before = ix.segs.keys.toSet()
        assertTrue("alone there is nothing to save", ix.lay(emptyList(), present, "g", seg, 8 * seg, ids).isEmpty())
        assertEquals(before, ix.segs.keys)
    }

    @Test fun aVideoThatCantBeReadKeepsItsCopy() {
        add("a", 300_000); add("b", 300_000); lay("a", "b"); commit()
        // b's card is out, and a is deleted: the segment holding both can't be made again, so it stays.
        ix.reconcile(setOf("b"), "g")
        assertEquals(1, ix.segs.values.count { it.live })
        assertTrue(ix.servable(emptySet()).isEmpty())
        assertNull(ix.chain(ids))
        // It's back: b is sent again in a new one, and then the segment can go.
        ix.reconcile(setOf("b"), "g")
        val old = ix.segs.keys.single()
        lay(); whole(); commit(); commit()
        assertFalse(old in ix.segs)
    }

    /** Whatever happens to a move that isn't committed yet, every committed video keeps a whole copy in the next chain. */
    @Test fun aMoveThatFailsPutsThingsBackAndACopyIsNeverLetGoFirst() {
        fun copies() { val live = ix.segs.filterValues { it.live }.keys; for (f in ix.committed!!.files.values) assertTrue(f.pieces.all { it.segId in live } && f.pieces.sumOf { it.length } == f.sealed) }
        add("a", 1_500_000); add("b", 900_000); lay("a", "b"); commit(); unmasked()
        val old = ix.segs.keys.toSet()
        val new = lay()
        assertEquals(new, ix.chores())
        copies()
        // One lands, the others never do, and a can't be read any more.
        ix.verified(new.first(), 6)
        (new - new.first()).forEach(ix::unsend)
        copies(); whole0()
        val a = ix.files.getValue("a").pieces
        ix.lay(emptyList(), setOf("b"), "g", seg, 8 * seg, ids)
        assertEquals("nothing it can't read is moved", a, ix.files.getValue("a").pieces)
        commit(); copies()
        assertEquals(setOf("a", "b"), ix.committed!!.files.keys)
        // It can again: it ends as it would have.
        while (lay().isNotEmpty() || ix.chain(ids) != null) { copies(); commit(); copies() }
        whole()
        assertTrue(ix.segs.filterValues { it.live }.keys.none { it in old || ix.clear(it) })
    }
    private fun whole0() { for (f in ix.files.values) { assertTrue(f.gaps().isEmpty()); assertEquals(f.sealed, f.pieces.sumOf { it.length }) } }

    @Test fun aSegmentThePcLostIsNoCopyAndItsVideosAreSentAgainFirst() {
        add("a", 400_000); add("b", 300_000); lay("a", "b"); commit()
        ix.reconcile(setOf("b"), "g")
        ix.lost(ix.segs.keys.single())
        assertTrue(ix.files.getValue("b").missing > 0)
        assertTrue(ix.committed!!.files.isEmpty())
        val new = lay("b")
        assertTrue(ix.chores().isEmpty()); assertEquals(new, ix.chain(ids)!!.segs)
        commit(); whole()
    }

    @Test fun anotherKeyStartsOver() {
        add("a", 300_000); lay("a"); commit()
        ix.reconcile(setOf("a"), "other")
        assertTrue(ix.files.isEmpty())
        assertEquals("the old one is still needed for what is on the PC", setOf("g"), ix.generations())
    }

    @Test fun aChangedSetOfSegmentsIsAnotherChain() {
        add("a", 300_000); lay("a")
        val c = ix.chain(ids)!!
        ix.unsend(c.segs.single()); ix.prune()
        lay("a")
        assertNotEquals(c.id, ix.chain(ids)!!.id)
    }

    @Test fun itReadsBackAsItWas() {
        add("a", 300_000); add("b", 1_500_000); lay("a", "b"); commit()
        add("c", 10); lay("c"); assertNotNull(ix.chain(ids))
        ix.addSet(BackupIndex.LastSet("s1", 1, ids(), 1, "s", ids(), 1), 7)
        val j = ix.json("dk").toString()
        assertEquals(j, BackupIndex.parse(JSONObject(j)).json("dk").toString())
    }
}
