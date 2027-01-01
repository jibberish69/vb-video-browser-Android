package app.videobrowser.player

import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.desk.ScopeBound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔒 Scope epochs (docs/ROADMAP-5.md §0.3): what a route binds to a device's scope lives exactly
 * as long as that scope, whatever ends it; and background work (`X-VB-Bg: 1`, §1.9) never counts as use.
 */
class ScopeEpochTest {
    private var now = 1_000_000L
    private val s = DeskScopes(clock = { now })
    private val ended = ArrayList<Pair<String, Long>>()
    init { s.endedListeners += { fp, epoch, _ -> ended += fp to epoch } }

    private fun open(kind: PinKind = PinKind.REAL, fp: String = "fp1", id: String = "id1"): Long {
        val p = s.begin(fp, id, kind)!!
        assertTrue(s.confirm(p.token))
        return s.epochOf(fp, id)!!
    }

    @Test fun theEndedListenerIsToldTheEpochThatEnded() {
        val e = open()
        s.end("fp1", EndReason.CLIENT)
        assertEquals(listOf("fp1" to e), ended)
        // A request that was never allowed ends with its own.
        s.begin("fp1", "id1", PinKind.REAL)
        val pending = s.scope("fp1", "id1")!!.epoch
        now += s.confirmMs
        s.sweep()
        assertEquals("fp1" to pending, ended.last())
    }

    @Test fun epochOfIsOnlyForAnOpenScopeOfThatDevice() {
        assertNull(s.epochOf("fp1", "id1"))
        s.begin("fp1", "id1", PinKind.REAL)
        assertNull("pending isn't open", s.epochOf("fp1", "id1"))
        s.end("fp1", EndReason.CLIENT)
        val e = open(PinKind.DECOY)
        assertEquals(e, s.epochOf("fp1", "id1"))
        assertNull("paired again: another device", s.epochOf("fp1", "id2"))
        assertTrue(s.isOpen("fp1", e))
        assertFalse("decoy is open, not real", s.isReal("fp1", e))
        assertFalse(s.isOpen("fp1", e + 1))
        now += 60_000
        assertFalse("run out", s.isOpen("fp1", e))
        val r = open()
        assertTrue(s.isReal("fp1", r))
        assertFalse("an old epoch never comes back", s.isOpen("fp1", e))
    }

    @Test fun whatIsBoundGoesWithItsScopeWhateverEndsIt() {
        val bound = ScopeBound<String, Int>(s)
        for (why in listOf(EndReason.IDLE, EndReason.CAP, EndReason.CLIENT, EndReason.PHONE_LOCK, EndReason.SCREEN_OFF,
            EndReason.PIN_CHANGED, EndReason.UNPAIRED, EndReason.STOPPED, EndReason.REPLACED)) {
            val e = open()
            assertTrue(bound.put("fp1", e, "render", 7))
            assertEquals(7, bound.get("fp1", e, "render"))
            when (why) {
                EndReason.IDLE -> { now += 60_000; s.sweep() }
                EndReason.CAP -> { repeat(130) { now += 59_000; s.touch("fp1") }; s.sweep() }
                EndReason.REPLACED -> s.begin("fp1", "id1", PinKind.REAL)
                else -> s.end("fp1", why)
            }
            assertNull(why.name, bound.get("fp1", e, "render"))
            assertEquals(why.name, 0, bound.size())
            s.end("fp1", EndReason.CLIENT)
        }
        bound.close()
    }

    @Test fun nothingIsKeptForAScopeThatIsntOpen() {
        val bound = ScopeBound<String, Int>(s)
        assertFalse(bound.put("fp1", 42, "k", 1))
        val e = open()
        assertFalse("another epoch", bound.put("fp1", e + 1, "k", 1))
        assertTrue(bound.put("fp1", e, "a", 1))
        assertTrue(bound.put("fp1", e, "b", 2))
        assertEquals(listOf("a" to 1, "b" to 2), bound.all("fp1", e))
        assertEquals(1, bound.remove("fp1", e, "a"))
        // Another device's scope is its own.
        val other = open(fp = "fp2", id = "id2")
        assertTrue(bound.put("fp2", other, "a", 9))
        s.end("fp1", EndReason.CLIENT)
        assertEquals(emptyList<Pair<String, Int>>(), bound.all("fp1", e))
        assertEquals(9, bound.get("fp2", other, "a"))
        bound.close()
        assertNull("closed: nothing kept", bound.get("fp2", other, "a"))
    }

    @Test fun backgroundWorkNeverKeepsAScopeOpen() {
        assertTrue(DeskScopes.background("1"))
        assertTrue(DeskScopes.background(" 1 "))
        for (v in listOf(null, "", "0", "true", "yes", "11")) assertFalse("$v", DeskScopes.background(v))
        val e = open()
        repeat(10) { now += 10_000; s.touch("fp1", background = true) }
        assertFalse("background touches never count: idle after a minute", s.isOpen("fp1", e))
        val e2 = open()
        repeat(10) { now += 10_000; s.touch("fp1", background = false) }
        assertTrue("the owner's own use does", s.isOpen("fp1", e2))
    }
}
