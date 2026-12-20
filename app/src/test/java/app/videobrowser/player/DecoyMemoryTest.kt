package app.videobrowser.player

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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 🎭 What a decoy session keeps lives only for that session (ROADMAP-5 §0.4 rule 2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DecoyMemoryTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val words = DecoyMemory.Slot<List<String>>("words", { emptyList() })
    private val dropped = ArrayList<ByteArray>()
    private val secret = DecoyMemory.Slot<ByteArray>("secret", { ByteArray(0) }) { it.fill(0); dropped += it }

    @Before fun setUp() {
        Prefs.init(app)
        Privacy.resetForTest()
        DecoyMemory.clear()
        dropped.clear()
    }

    @After fun tearDown() { Privacy.resetForTest(); DecoyMemory.clear() }

    @Test fun keptForTheDecoySessionAndDroppedOnEveryKindOfLock() {
        for (cause in listOf(LockCause.MANUAL, LockCause.AUTO, LockCause.SCREEN_OFF)) {
            Privacy.unlock(decoy = true)
            assertTrue(DecoyMemory.set(words, listOf("a")))
            assertEquals(listOf("a", "b"), DecoyMemory.update(words) { it + "b" })
            assertEquals(listOf("a", "b"), DecoyMemory.get(words))
            Privacy.lock(cause)
            assertTrue("$cause clears it", DecoyMemory.isEmpty())
            Privacy.unlock(decoy = true)
            assertEquals("a new decoy session starts empty", emptyList<String>(), DecoyMemory.get(words))
            Privacy.lock(LockCause.MANUAL)
        }
    }

    @Test fun aPinChangeWithoutLockingKeepsTheSession() {
        Privacy.unlock(decoy = true)
        DecoyMemory.set(words, listOf("kept"))
        // Changing the decoy PIN tells the lock hooks without locking.
        Privacy.setDecoyPin("9753")
        assertEquals(listOf("kept"), DecoyMemory.get(words))
    }

    @Test fun nothingIsKeptOutsideADecoySession() {
        assertFalse("locked", DecoyMemory.set(words, listOf("x")))
        assertEquals(emptyList<String>(), DecoyMemory.get(words))
        Privacy.unlock()
        assertFalse("REAL", DecoyMemory.set(words, listOf("x")))
        assertEquals(emptyList<String>(), DecoyMemory.update(words) { it + "y" })
        assertTrue(DecoyMemory.isEmpty())
    }

    @Test fun whatADecoySessionKeptIsNeverSeenUnderReal() {
        Privacy.unlock(decoy = true)
        DecoyMemory.set(words, listOf("decoy"))
        // However the switch comes about, REAL never reads the decoy session's values.
        Privacy.resetForTest()
        Privacy.unlock()
        assertEquals(emptyList<String>(), DecoyMemory.get(words))
        assertTrue(DecoyMemory.isEmpty())
    }

    @Test fun stillDroppedOnLockAfterTheLockHooksWereEmptied() {
        Privacy.lockHooks.clear()
        Privacy.unlock(decoy = true)
        DecoyMemory.set(words, listOf("x"))
        Privacy.lock(LockCause.MANUAL)
        assertTrue(DecoyMemory.isEmpty())
    }

    @Test fun keysAreZeroedWhenLetGo() {
        Privacy.unlock(decoy = true)
        val first = byteArrayOf(1, 2, 3)
        val second = byteArrayOf(4, 5, 6)
        DecoyMemory.set(secret, first)
        DecoyMemory.set(secret, second)
        assertArrayEquals("replaced: the old one is zeroed", byteArrayOf(0, 0, 0), first)
        Privacy.lock(LockCause.MANUAL)
        assertArrayEquals("on lock", byteArrayOf(0, 0, 0), second)
        val refused = byteArrayOf(7, 8)
        assertFalse(DecoyMemory.set(secret, refused))
        assertArrayEquals("refused outside a session: zeroed too", byteArrayOf(0, 0), refused)
    }
}
