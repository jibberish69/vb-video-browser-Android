package app.videobrowser.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.PinAttempts
import app.videobrowser.player.data.PinKind
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 🔑 Which PIN was typed, with no side effects and the same work whichever it was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyClassifyTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun prepare() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
        PinAttempts.resetForTest()
    }

    @After fun reset() { Privacy.resetForTest(); PinAttempts.resetForTest() }

    /** [block]'s answer, and checks it worked out exactly two hashes. */
    private fun twoHashes(block: () -> PinKind): PinKind {
        val before = Privacy.hashCount
        val k = block()
        assertEquals("both hashes, every time", 2L, Privacy.hashCount - before)
        return k
    }

    @Test fun realDecoyAndWrong() {
        Privacy.setPin("1234")
        Privacy.setDecoyPin("98765")
        assertEquals(PinKind.REAL, twoHashes { Privacy.classify("1234") })
        assertEquals(PinKind.DECOY, twoHashes { Privacy.classify("98765") })
        assertEquals(PinKind.WRONG, twoHashes { Privacy.classify("1235") })
    }

    @Test fun noDecoyNoPinAndMalformedPins() {
        assertEquals("no PIN set", PinKind.WRONG, twoHashes { Privacy.classify("1234") })
        Privacy.setPin("1234")
        assertEquals("no decoy set", PinKind.WRONG, twoHashes { Privacy.classify("9999") })
        assertEquals(PinKind.REAL, twoHashes { Privacy.classify("1234") })
        for (bad in listOf("", "12", "123456789", "12a4", " 1234", "１２３４"))
            assertEquals(bad, PinKind.WRONG, twoHashes { Privacy.classify(bad) })
        Privacy.setDecoyPin("4321")
        Privacy.clearDecoy()
        assertEquals("a removed decoy", PinKind.WRONG, twoHashes { Privacy.classify("4321") })
    }

    @Test fun nothingChanges() {
        Privacy.setPin("1234")
        Privacy.setDecoyPin("5678")
        Prefs.wrongPinTimes = listOf(5L)
        PinAttempts.failed(1)
        for (p in listOf("1234", "5678", "0000", "x")) Privacy.classify(p)
        assertFalse(Privacy.unlocked)
        assertFalse(Privacy.decoy)
        assertEquals(1, PinAttempts.count())
        assertEquals(listOf(5L), Prefs.wrongPinTimes)
        // Open with the auto-lock timer running: classify neither locks nor resets it.
        Privacy.unlock(decoy = true)
        Privacy.classify("1234")
        assertTrue(Privacy.unlocked)
        assertTrue("still the decoy session", Privacy.decoy)
    }

    @Test fun openStillOpensAsBefore() {
        Privacy.setPin("1234")
        Privacy.setDecoyPin("5678")
        assertFalse(Privacy.open("0000"))
        assertFalse(Privacy.unlocked)
        assertTrue(Privacy.open("5678"))
        assertTrue(Privacy.unlocked && Privacy.decoy)
        Privacy.lock()
        assertTrue(Privacy.open("1234"))
        assertTrue(Privacy.unlocked && !Privacy.decoy)
        assertTrue(Privacy.check("1234") && Privacy.checkDecoy("5678") && !Privacy.check("5678"))
    }
}
