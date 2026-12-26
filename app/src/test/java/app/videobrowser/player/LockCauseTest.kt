package app.videobrowser.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.ScopeState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 🔒 Why the private area locks, and what that does to PCs' and TVs' scopes: the old [Privacy.lockHook]
 * still runs once, first; the chained hooks hear each cause; only the phone's lock button, quick lock,
 * PIN changes and (when set) the screen turning off end devices' scopes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LockCauseTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val causes = ArrayList<LockCause>()
    private val hook: (LockCause) -> Unit = { causes += it }

    @Before fun prepare() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
        Privacy.lockHooks.clear()
        Privacy.lockHooks += hook
    }

    @After fun reset() { Privacy.lockHooks.clear(); Privacy.lockHook = null; Privacy.resetForTest() }

    @Test fun theOldHookRunsOnceFirstThenTheChainedOnes() {
        val order = ArrayList<String>()
        Privacy.lockHook = { order += "lockHook open=${Privacy.unlocked}" }
        Privacy.lockHooks += { c -> order += "chained $c" }
        Privacy.unlock()
        Privacy.lock(LockCause.MANUAL)
        assertEquals(listOf("lockHook open=true", "chained MANUAL"), order)
        assertEquals(listOf(LockCause.MANUAL), causes)
        Privacy.lock()
        assertEquals("the default is AUTO", LockCause.AUTO, causes.last())
    }

    @Test fun pinChangesAreToldWithoutLocking() {
        Privacy.unlock()
        Privacy.setPin("1234")
        Privacy.setDecoyPin("5678")
        Privacy.clearDecoy()
        assertEquals(List(3) { LockCause.PIN_CHANGED }, causes)
        assertTrue("the phone stays open", Privacy.unlocked)
    }

    @Test fun eachCallSiteSaysWhy() {
        val src = File(System.getProperty("user.dir"), "src/main/java/app/videobrowser/player")
        fun calls(path: String) = Regex("""Privacy\.lock\(([^)]*)\)""").findAll(File(src, path).readText()).map { it.groupValues[1].substringAfterLast('.') }.toList()
        assertEquals(listOf("MANUAL"), calls("ui/NavBar.kt"))
        assertEquals(listOf("MANUAL", "MANUAL"), calls("ui/PrivateActivity.kt"))
        assertEquals(listOf("MANUAL"), calls("data/QuickLock.kt"))
        assertEquals(listOf("SCREEN_OFF"), calls("VBApp.kt"))
        assertEquals("the backup unlock: AUTO", listOf(""), calls("ui/SettingsActivity.kt"))
        // The lock timer and Guard.stop lock with the default.
        val privacy = File(src, "data/Privacy.kt").readText()
        assertTrue(Regex("""[^.]lock\(\)""").findAll(privacy).count() >= 2)
    }

    @Test fun onlyTheOwnersChoicesEndDevicesScopes() {
        val scopes = DeskScopes()
        Privacy.lockHooks += DeskScopes.phoneLockHook(scopes) { Prefs.deskLockOnScreenOff }
        fun open() { scopes.confirm(scopes.begin("fp", "id", PinKind.REAL)!!.token) }
        fun st() = scopes.state("fp", "id")
        open()
        Privacy.lock()
        assertEquals("AUTO never", ScopeState.REAL, st())
        Privacy.lock(LockCause.SCREEN_OFF)
        assertEquals("screen off, setting off (the default)", ScopeState.REAL, st())
        Prefs.deskLockOnScreenOff = true
        Privacy.lock(LockCause.SCREEN_OFF)
        assertEquals(ScopeState.NONE, st())
        open()
        Privacy.lock(LockCause.MANUAL)
        assertEquals(ScopeState.NONE, st())
        open()
        Privacy.setPin("2468")
        assertEquals(ScopeState.NONE, st())
        Prefs.resetSettings()
        assertEquals("in Reset to defaults", false, Prefs.deskLockOnScreenOff)
    }

    @Test fun screenOffClosesOpenScopesButARequestStillWaitsItsMinute() {
        val scopes = DeskScopes()
        Privacy.lockHooks += DeskScopes.phoneLockHook(scopes) { true }
        scopes.confirm(scopes.begin("open", "id1", PinKind.REAL)!!.token)
        scopes.confirm(scopes.begin("decoy", "id3", PinKind.DECOY)!!.token)
        val waiting = scopes.begin("waits", "id2", PinKind.REAL)!!
        Privacy.lock(LockCause.SCREEN_OFF)
        assertEquals(ScopeState.NONE, scopes.state("open", "id1"))
        assertEquals(ScopeState.NONE, scopes.state("decoy", "id3"))
        assertEquals("not denied by the screen going off", ScopeState.PENDING, scopes.state("waits", "id2"))
        assertTrue("and still answerable", scopes.confirm(waiting.token))
        assertEquals(ScopeState.REAL, scopes.state("waits", "id2"))
        // The phone's own lock button does cancel a waiting request.
        val again = scopes.begin("open", "id1", PinKind.REAL)!!
        Privacy.lock(LockCause.MANUAL)
        assertFalse(scopes.waiting(again.token))
    }
}
