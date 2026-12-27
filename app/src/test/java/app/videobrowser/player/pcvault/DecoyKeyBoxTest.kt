package app.videobrowser.player.pcvault

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 🎭 The decoy session's PC-vault key answers as the phone's own key does (ROADMAP-5 §0.4 rule 2),
 * word for word, and is gone with the session; the phone's key is never touched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DecoyKeyBoxTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        Prefs.init(app)
        Privacy.resetForTest()
        DecoyMemory.clear()
        app.getSharedPreferences("pcvault", 0).edit().clear().commit()
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
    }

    @After fun tearDown() {
        Privacy.resetForTest()
        DecoyMemory.clear()
        VaultKey.forget(app)
        VaultKey.wrap = VaultKey.Keystore
    }

    /** The same steps on both boxes give the same answers at each step. */
    @Test fun theDecoyKeyAnswersAsTheRealOneDoes() {
        Privacy.unlock(decoy = true)
        val real = RealKeyBox(app)
        val boxes = listOf(real, DecoyKeyBox)
        fun same(what: String) {
            assertEquals(what, real.has(), DecoyKeyBox.has())
            assertEquals(what, real.status(), DecoyKeyBox.status())
            assertEquals(what, real.backedUp(), DecoyKeyBox.backedUp())
            assertEquals(what, real.generation() == null, DecoyKeyBox.generation() == null)
        }
        same("no key yet")
        assertNull(DecoyKeyBox.matchesInstalled(ByteArray(32)))
        assertEquals(real.matchesInstalled(ByteArray(32)), DecoyKeyBox.matchesInstalled(ByteArray(32)))
        val k = VaultCrypto.newKey()
        boxes.forEach { assertTrue(it.set(k)) }
        same("made")
        boxes.forEach { it.recordWordsShown() }
        same("words shown")
        boxes.forEach { it.recordFileSaved() }
        same("file saved")
        boxes.forEach { it.recordVerified() }
        same("checked")
        assertEquals(true, DecoyKeyBox.matchesInstalled(k))
        assertEquals(false, DecoyKeyBox.matchesInstalled(ByteArray(32)))
        val before = DecoyKeyBox.generation()
        boxes.forEach { assertTrue(it.set(VaultCrypto.newKey())) }
        same("a new key starts unchecked")
        assertNotEquals(before, DecoyKeyBox.generation())
    }

    @Test fun keysHandedOutAreCopiesAndTheKeptOneIsZeroedOnLock() {
        Privacy.unlock(decoy = true)
        val k = VaultCrypto.newKey()
        assertTrue(DecoyKeyBox.set(k))
        val got = DecoyKeyBox.get()!!
        assertArrayEquals(k, got)
        got.fill(0)
        assertArrayEquals("zeroing a copy leaves the key", k, DecoyKeyBox.get())
        val kept = DecoyMemory.get(DecoyKeyBox.slot).key!!
        Privacy.lock(LockCause.MANUAL)
        assertTrue("zeroed when the session ends", kept.all { it == 0.toByte() })
        Privacy.unlock(decoy = true)
        assertFalse(DecoyKeyBox.has())
    }

    @Test fun theDecoyKeyIsNeverTheRealOneAndNeverReachesIt() {
        val realKey = ByteArray(32) { 5 }
        assertTrue(VaultKey.set(app, realKey))
        Privacy.unlock(decoy = true)
        assertFalse("the decoy session sees no key", DecoyKeyBox.has())
        assertNull("and can't confirm the real one", DecoyKeyBox.matchesInstalled(realKey))
        assertTrue(DecoyKeyBox.set(VaultCrypto.newKey()))
        DecoyKeyBox.setAddress("192.168.1.9:8788")
        DecoyKeyBox.recordVerified()
        Privacy.lock(LockCause.MANUAL)
        assertArrayEquals(realKey, VaultKey.get(app))
        assertEquals("not backed up yet", VaultKey.status(app))
        assertEquals("", VaultKey.address(app))
    }

    @Test fun outsideADecoySessionNothingIsKept() {
        Privacy.unlock()
        assertFalse(DecoyKeyBox.set(VaultCrypto.newKey()))
        assertFalse(DecoyKeyBox.has())
    }
}
