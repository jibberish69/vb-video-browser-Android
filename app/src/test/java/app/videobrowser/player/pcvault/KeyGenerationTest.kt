package app.videobrowser.player.pcvault

import android.app.Application
import androidx.test.core.app.ApplicationProvider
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 🔑 A vault key that something on the PC still needs is never replaced or dropped (ROADMAP-5 §16, decision 2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeyGenerationTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = app.getSharedPreferences("pcvault", 0)
    private val key = ByteArray(32) { it.toByte() }
    private val other = ByteArray(32) { 9 }
    private var count = 0

    private class Kept(override val what: KeyDependents.What) : KeyDependents.Source {
        @Volatile var needs: () -> Set<String> = { emptySet() }
        override fun generations(context: android.content.Context) = needs()
    }
    private val backups = Kept(KeyDependents.What.BACKUPS)
    private val stored = Kept(KeyDependents.What.STORED_VIDEOS)

    /** As the Keystore does: the same key never wraps to the same bytes twice. */
    private inner class Fresh : VaultKey.Wrap {
        override fun wrap(plain: ByteArray) = byteArrayOf((++count).toByte()) + plain
        override fun unwrap(wrapped: ByteArray) = wrapped.copyOfRange(1, wrapped.size)
    }
    private object Broken : VaultKey.Wrap {
        override fun wrap(plain: ByteArray): ByteArray = error("invalidated")
        override fun unwrap(wrapped: ByteArray): ByteArray = error("invalidated")
    }

    @Before fun setUp() {
        prefs.edit().clear().commit()
        VaultKey.wrap = Fresh()
        KeyDependents.register(backups)
        KeyDependents.register(stored)
        assertTrue(VaultKey.set(app, key))
    }

    @After fun tearDown() {
        KeyDependents.unregister(backups)
        KeyDependents.unregister(stored)
        prefs.edit().clear().commit()
        VaultKey.wrap = VaultKey.Keystore
    }

    @Test fun aKeyNothingNeedsCanBeReplacedAndForgotten() {
        assertNull(VaultKey.refusal(app, other))
        assertTrue(VaultKey.set(app, other))
        assertArrayEquals(other, VaultKey.get(app))
        assertTrue(VaultKey.forget(app))
        assertFalse(VaultKey.has(app))
        assertNull(VaultKey.generation(app))
    }

    @Test fun aKeyBackupsOrStoredVideosNeedStaysAsItIs() {
        VaultKey.recordVerified(app)
        val generation = VaultKey.generation(app)!!
        for (source in listOf(backups, stored)) {
            source.needs = { setOf(generation) }
            assertFalse(VaultKey.set(app, other))
            assertFalse("the owner's go-ahead for sent files is no way round", VaultKey.set(app, other, evenIfSent = true))
            assertFalse(VaultKey.forget(app))
            assertFalse(VaultKey.forget(app, evenIfSent = true))
            val why = VaultKey.refusal(app, other)!!
            assertEquals(setOf(source.what), why.neededBy)
            assertFalse(why.canGoOn)
            assertTrue(why.message, why.message.contains("PC"))
            assertArrayEquals(key, VaultKey.get(app))
            assertEquals(generation, VaultKey.generation(app))
            assertTrue("its checked backup still counts", VaultKey.backedUp(app))
            source.needs = { emptySet() }
        }
        assertTrue("nothing needs it any more", VaultKey.set(app, other))
    }

    @Test fun filesUnderAnotherKeyDoNotHoldThisOne() {
        backups.needs = { setOf(VaultKey.generationOf(other)) }
        assertTrue("moving on to the key they need", VaultKey.set(app, other))
        assertFalse(VaultKey.set(app, key))
    }

    @Test fun aKeyStaysUntilTheLastFileUnderItIsGoneThoughOthersUseTheNextOne() {
        val old = VaultKey.generation(app)!!
        val new = VaultKey.generationOf(other)
        backups.needs = { setOf(old, new) }
        assertFalse(VaultKey.set(app, other))
        backups.needs = { setOf(new) }
        assertTrue(VaultKey.set(app, other))
        assertEquals(new, VaultKey.generation(app))
    }

    @Test fun theSameKeyPutBackKeepsItsNameAndIsNeverRefused() {
        val generation = VaultKey.generation(app)!!
        val wrapped = prefs.getString("key", null)
        backups.needs = { setOf(generation) }
        stored.needs = { error("unreadable") }
        VaultKey.wrap = Broken
        assertNull(VaultKey.get(app))
        assertEquals("known without being read", generation, VaultKey.generation(app))
        assertFalse(VaultKey.set(app, other))
        VaultKey.wrap = Fresh()
        assertTrue(VaultKey.set(app, key))
        assertNotEquals("wrapped anew", wrapped, prefs.getString("key", null))
        assertEquals("what was sealed under it is still its own", generation, VaultKey.generation(app))
        assertFalse(VaultKey.set(app, other))
    }

    @Test fun anIndexThatCannotBeReadKeepsTheKey() {
        stored.needs = { error("unreadable") }
        assertFalse(VaultKey.set(app, other))
        assertFalse(VaultKey.forget(app))
        assertEquals(setOf(KeyDependents.What.STORED_VIDEOS), VaultKey.refusal(app, null)!!.neededBy)
    }

    @Test fun withNoKeyOnThePhoneOnlyTheNeededOneMayComeIn() {
        val generation = VaultKey.generation(app)!!
        assertTrue(VaultKey.forget(app))
        backups.needs = { setOf(generation) }
        assertFalse("a new key would hide that the old one is wanted", VaultKey.set(app, other))
        val why = VaultKey.refusal(app, other)!!
        assertTrue(why.keyGone && !why.canGoOn)
        assertTrue(why.message, why.message.contains("Restore it"))
        assertTrue(VaultKey.set(app, key))
        assertTrue("no key to lose: restoring is not held up by an unreadable index", run {
            backups.needs = { emptySet() }
            assertTrue(VaultKey.forget(app))
            backups.needs = { error("unreadable") }
            VaultKey.set(app, key)
        })
    }

    @Test fun videosSentToThePcVaultAskFirst() {
        prefs.edit().putString("lastSent_" + VaultCrypto.fingerprint(key), "00ff").commit()
        assertFalse("never silently", VaultKey.set(app, other))
        assertFalse(VaultKey.forget(app))
        val why = VaultKey.refusal(app, other)!!
        assertTrue(why.sentFiles && why.canGoOn && why.neededBy.isEmpty())
        assertEquals("Replace the vault key?", why.title)
        assertTrue(why.message, why.message.contains("Keep a backup of it"))
        assertTrue(VaultKey.set(app, key))
        assertTrue(VaultKey.set(app, other, evenIfSent = true))
        assertNull("the receipt was the old key's", VaultKey.refusal(app, key))
    }

    @Test fun filesSavedToAFolderAskFirstToo() {
        VaultKey.recordExported(app, other)
        assertNull("another key's files", VaultKey.refusal(app, other))
        VaultKey.recordExported(app, key)
        assertFalse(VaultKey.set(app, other))
        assertTrue(VaultKey.refusal(app, null)!!.canGoOn)
        assertTrue(VaultKey.forget(app, evenIfSent = true))
    }

    @Test fun sentVideosStillAskWhenTheKeyCannotBeRead() {
        prefs.edit().putString("lastSent_" + VaultCrypto.fingerprint(key), "00ff").commit()
        VaultKey.wrap = Broken
        assertTrue(VaultKey.refusal(app, other)!!.canGoOn)
        assertNull(VaultKey.refusal(app, key))
        // From before digests were kept: the receipt itself tells the right key.
        prefs.edit().remove("keyDigest").commit()
        val why = VaultKey.refusal(app, other)!!
        assertTrue(why.canGoOn)
        // The key can't be backed up from this phone any more: what helps is that the other one is probably the wrong backup.
        assertEquals("Is this the right key?", why.title)
        assertEquals("This is not the key your videos were sent to the PC vault with. " +
            "Restore that one from its backup file or its words, or those videos stay locked.", why.message)
        assertNull(VaultKey.refusal(app, key))
    }

    @Test fun anOlderInstallationsKeyGetsItsLastingName() {
        prefs.edit().remove("keyDigest").commit()
        val generation = VaultKey.generation(app)
        assertEquals(VaultKey.generationOf(key), generation)
        VaultKey.wrap = Broken
        assertEquals("still known once the key can't be read", generation, VaultKey.generation(app))
        assertEquals(true, VaultKey.matchesInstalled(app, key))
    }

    @Test fun anOldKeyThatCannotBeNamedStillHasAGeneration() {
        prefs.edit().remove("keyDigest").commit()
        VaultKey.wrap = Broken
        assertEquals(prefs.getString("key", null), VaultKey.generation(app))
    }

    @Test fun theNameGivesNothingOfTheKeyAway() {
        val g = VaultKey.generation(app)!!
        assertEquals(32, g.length)
        assertNotEquals(g, VaultKey.generationOf(other))
        val shown = VaultCrypto.hex(key)
        assertFalse(shown.contains(g) || g.contains(VaultCrypto.fingerprint(key).lowercase()))
    }

    @Test fun nothingIsRecordedUnderAKeyThatHasGone() {
        val old = VaultKey.generation(app)!!
        var ran = false
        assertTrue(KeyDependents.whileInstalled(app, old) { ran = true })
        assertTrue(ran)
        assertTrue(VaultKey.set(app, other))
        assertFalse(KeyDependents.whileInstalled(app, old) { throw AssertionError("sealed under a lost key") })
    }

    /** A task that has read the key is recording its first file as the owner picks another key. */
    @Test fun aKeyCannotChangeWhileAFileIsBeingRecorded() {
        val old = VaultKey.generation(app)!!
        val recording = CountDownLatch(1)
        val go = CountDownLatch(1)
        val task = thread {
            KeyDependents.whileInstalled(app, old) {
                recording.countDown()
                go.await(10, TimeUnit.SECONDS)
                backups.needs = { setOf(old) }
            }
        }
        assertTrue(recording.await(10, TimeUnit.SECONDS))
        var replaced: Boolean? = null
        val owner = thread { replaced = VaultKey.set(app, other) }
        // It is waiting for the record, not already through.
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (owner.state != Thread.State.BLOCKED && owner.isAlive && System.nanoTime() < until) Thread.sleep(5)
        assertEquals(Thread.State.BLOCKED, owner.state)
        go.countDown()
        task.join(10_000); owner.join(10_000)
        assertEquals(false, replaced)
        assertArrayEquals(key, VaultKey.get(app))
    }
}
