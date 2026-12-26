package app.videobrowser.player

import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.EndReason
import app.videobrowser.player.desk.ScopeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🔒 Devices' private scopes on a fake clock: every transition, the windows, the cap and who is told. */
class DeskScopesTest {
    private var now = 1_000_000L
    private var lockAfter = 0L
    private val s = DeskScopes(clock = { now }, lockAfterMs = { lockAfter })
    private val ends = ArrayList<Triple<String, Long, EndReason>>()
    init { s.listeners += { fp, epoch, why -> ends += Triple(fp, epoch, why) } }

    private fun epoch(fp: String = "fp1", id: String = "id1") = s.scope(fp, id)?.epoch

    private fun open(kind: PinKind = PinKind.REAL, fp: String = "fp1", id: String = "id1"): ScopeState {
        val p = s.begin(fp, id, kind)!!
        assertTrue(s.confirm(p.token))
        return s.state(fp, id)
    }

    @Test fun everyTransition() {
        assertEquals(ScopeState.NONE, s.state("fp1", "id1"))
        val p = s.begin("fp1", "id1", PinKind.REAL)!!
        assertEquals(ScopeState.PENDING, s.state("fp1", "id1"))
        assertEquals("the kind stays inside", PinKind.REAL, s.pendingKindForTest("fp1"))
        val e1 = epoch()
        assertTrue(s.confirm(p.token))
        assertEquals(ScopeState.REAL, s.state("fp1", "id1"))
        assertNotEquals("a new epoch on start", e1, epoch())
        assertFalse("a token works once", s.confirm(p.token))
        s.end("fp1", EndReason.CLIENT)
        assertEquals(ScopeState.NONE, s.state("fp1", "id1"))
        assertEquals(ScopeState.DECOY, open(PinKind.DECOY))
        val d = s.begin("fp1", "id1", PinKind.REAL)!!
        assertEquals("a new unlock replaces the open scope", EndReason.REPLACED, ends.last().third)
        assertTrue(s.deny(d.token))
        assertEquals(ScopeState.NONE, s.state("fp1", "id1"))
        assertFalse(s.confirm(d.token))
        assertEquals(listOf(EndReason.CLIENT, EndReason.REPLACED, EndReason.DENIED), ends.map { it.third })
    }

    @Test fun onePendingPerDevice() {
        assertNotNull(s.begin("fp1", "id1", PinKind.DECOY))
        assertNull(s.begin("fp1", "id1", PinKind.REAL))
        assertNotNull("another device may", s.begin("fp2", "id2", PinKind.REAL))
    }

    @Test fun theConfirmWindowIsSixtySeconds() {
        val p = s.begin("fp1", "id1", PinKind.REAL)!!
        now += DeskMath.CONFIRM_MS
        assertFalse("too late", s.confirm(p.token))
        assertEquals(ScopeState.NONE, s.state("fp1", "id1"))
        assertEquals(EndReason.TIMEOUT, ends.single().third)
        val q = s.begin("fp1", "id1", PinKind.REAL)!!
        now += DeskMath.CONFIRM_MS - 1
        assertTrue(s.confirm(q.token))
        assertFalse(s.confirm(ByteArray(16)))
        assertFalse(s.confirm(null))
    }

    @Test fun idleIsTheLockTimerButAtLeastAMinute() {
        for ((timer, want) in listOf(0L to 60_000L, 60_000L to 60_000L, 300_000L to 300_000L, 900_000L to 900_000L)) {
            lockAfter = timer
            open()
            assertEquals(want, s.scope("fp1", "id1")!!.idleMs)
            now += want - 1
            assertEquals(ScopeState.REAL, s.state("fp1", "id1"))
            s.touch("fp1")
            now += want - 1
            assertEquals("touched: still open", ScopeState.REAL, s.state("fp1", "id1"))
            now += 1
            assertEquals(ScopeState.NONE, s.state("fp1", "id1"))
            assertEquals(EndReason.IDLE, ends.last().third)
        }
    }

    @Test fun twoHoursAtMostEvenWhileUsed() {
        lockAfter = 15 * 60_000L
        open()
        repeat(119) { now += 60_000; s.touch("fp1"); assertEquals(ScopeState.REAL, s.state("fp1", "id1")) }
        now += 60_000
        s.touch("fp1")
        assertEquals(ScopeState.NONE, s.state("fp1", "id1"))
        assertEquals(EndReason.CAP, ends.single().third)
    }

    @Test fun aNewEpochOnEveryStartAndEnd() {
        val seen = HashSet<Long>()
        repeat(5) {
            val p = s.begin("fp1", "id1", PinKind.REAL)!!
            seen += epoch()!!
            s.confirm(p.token)
            seen += epoch()!!
            s.end("fp1", EndReason.CLIENT)
        }
        seen += ends.map { it.second }
        assertEquals(15, seen.size)
        assertTrue(seen.all { it >= 0 })
    }

    @Test fun anotherDeviceIdIsNone() {
        open()
        assertEquals(ScopeState.NONE, s.state("fp1", "paired-again"))
        assertEquals(ScopeState.NONE, s.state("fp2", "id1"))
        assertEquals(ScopeState.REAL, s.state("fp1", "id1"))
    }

    @Test fun listenersAreToldOncePerEnd() {
        open(fp = "a", id = "1"); open(PinKind.DECOY, fp = "b", id = "2")
        s.endAll(EndReason.STOPPED)
        s.endAll(EndReason.STOPPED)
        s.end("a", EndReason.CLIENT)
        assertEquals(listOf("a", "b"), ends.map { it.first }.sorted())
        open(fp = "a", id = "1")
        now += 61_000
        s.sweep(); s.sweep()
        assertEquals(EndReason.IDLE, ends.last().third)
        assertEquals(3, ends.size)
        // Touch only counts while open.
        val p = s.begin("a", "1", PinKind.REAL)!!
        s.touch("a")
        now += DeskMath.CONFIRM_MS
        s.sweep()
        assertFalse(s.confirm(p.token))
    }

    @Test fun thePhonesLockEndsScopesOnlyAsTheOwnerChose() {
        open(fp = "a", id = "1")
        val hook = DeskScopes.phoneLockHook(s) { false }
        hook(LockCause.AUTO)
        hook(LockCause.SCREEN_OFF)
        assertEquals(ScopeState.REAL, s.state("a", "1"))
        hook(LockCause.MANUAL)
        assertEquals(EndReason.PHONE_LOCK, ends.last().third)
        open(fp = "a", id = "1")
        DeskScopes.phoneLockHook(s) { true }(LockCause.SCREEN_OFF)
        assertEquals(EndReason.SCREEN_OFF, ends.last().third)
        open(fp = "a", id = "1")
        hook(LockCause.PIN_CHANGED)
        assertEquals(EndReason.PIN_CHANGED, ends.last().third)
    }

    @Test fun theNotificationLineIsTheSameForRealAndDecoy() {
        open(fp = "a", id = "1"); open(PinKind.DECOY, fp = "b", id = "2")
        assertEquals(setOf("a", "b"), s.open().toSet())
        assertNull(DeskScopes.noteLine(emptyList()))
        assertEquals("🔒 Private area open on PC VB Desk on DESKTOP-1", DeskScopes.noteLine(listOf("PC VB Desk on DESKTOP-1")))
        assertEquals("🔒 Private area open on 2 devices", DeskScopes.noteLine(listOf("x", "y")))
    }

    @Test fun takesNoContextOrFile() {
        for (c in DeskScopes::class.java.declaredConstructors) for (t in c.parameterTypes)
            assertFalse(t.name, t.name.startsWith("android.") || t == java.io.File::class.java)
        for (f in DeskScopes::class.java.declaredFields)
            assertFalse(f.name, f.type.name.startsWith("android.") || f.type == java.io.File::class.java)
    }
}
