package app.videobrowser.player

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 🔒 ROADMAP-5 §0.5: what was worked out from a video while it was public follows it into the
 * private area (renamed by `HMAC(Dk, key)`, which says nothing without `Dk`), comes back when it is
 * unhidden, and goes when it is deleted. `Dk` itself is kept wrapped, in storage nothing backs up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyShiftTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    /** Software AES-GCM in place of the Keystore (the computer has none): wrapped is not plain. */
    private val testWrap = object : DerivedKey.Wrap {
        private val k = SecretKeySpec(ByteArray(32) { 9 }, "AES")
        override fun wrap(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
            return iv + Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv)) }.doFinal(plain)
        }
        override fun unwrap(wrapped: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, wrapped, 0, 12)) }
                .doFinal(wrapped, 12, wrapped.size - 12)
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    private fun scenes(c: Context) = File(c.filesDir, "scenes-test")
    private val step = PrivacyShift.FileStep("scenes", ::scenes, { sha(it) + ".txt" }, suffix = ".txt")

    private val a = VideoRef("content://media/1", "beach.mp4", 1_000_000, 60_000)
    private val b = VideoRef("content://media/2", "party.mp4", 2_000_000, 90_000)

    @Before fun setUp() {
        Prefs.init(app)
        Store.resetForTest()
        Store.init(app)
        PrivacyShift.resetForTest()
        DerivedKey.wrap = testWrap
        DerivedKey.resetForTest()
        DerivedKey.file(app).delete()
        scenes(app).deleteRecursively()
    }

    @After fun tearDown() {
        PrivacyShift.resetForTest()
        DerivedKey.resetForTest()
        DerivedKey.file(app).delete()
        DerivedKey.wrap = DerivedKey.Keystore
        scenes(app).deleteRecursively()
        Store.resetForTest()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PrivacyShift.awaitIdle())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun writePublic(ref: VideoRef, text: String) = step.publicFile(app, ref.key).apply { parentFile!!.mkdirs(); writeText(text) }

    /** Every file name kept for derived data, anywhere under the folder. */
    private fun names() = scenes(app).walkTopDown().filter { it.isFile }.map { it.name }.toList()

    @Test fun dkIsRandomWrappedAndKeptWhereNothingIsBackedUp() {
        val k = DerivedKey.key(app)!!
        assertEquals(32, k.size)
        val f = DerivedKey.file(app)
        assertEquals(File(app.noBackupFilesDir, "derived.key"), f)
        val saved = f.readBytes()
        assertFalse("never saved plain", saved.asList().windowed(32).any { it == k.asList() })
        // A new run reads the same key back.
        DerivedKey.resetForTest()
        assertArrayEquals(k, DerivedKey.key(app))
        // Names: HMAC(Dk, key), 64 hex characters, one per video, unlike the unsalted public names.
        val n = DerivedKey.name(app, a.key)!!
        assertTrue(n.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(n, DerivedKey.name(app, b.key))
        assertEquals(n, DerivedKey.name(app, a.key))
        val plainSha = MessageDigest.getInstance("SHA-256").digest(a.key.toByteArray()).joinToString("") { "%02x".format(it) }
        assertNotEquals(plainSha, n)
    }

    @Test fun anotherPhonesDkMakesOtherNames() {
        val mine = DerivedKey.name(app, a.key)
        DerivedKey.resetForTest()
        DerivedKey.file(app).delete()
        assertNotEquals("a new random key names differently", mine, DerivedKey.name(app, a.key))
    }

    @Test fun hidingMovesTheFilesUnderASaltedNameAndUnhidingBringsThemBack() {
        PrivacyShift.register(step)
        PrivacyShift.start(app)
        val pub = writePublic(a, "cuts of a")
        writePublic(b, "cuts of b")
        Store.setPrivate(listOf(a), true)
        idle()
        assertFalse("no public file names the private video", pub.exists())
        val priv = step.privateFile(app, a.key)!!
        assertEquals("cuts of a", priv.readText())
        assertEquals(File(scenes(app), "priv"), priv.parentFile)
        assertFalse("its unsalted name is nowhere", names().any { it.contains(sha(a.key)) })
        assertTrue("the public video's file stays", step.publicFile(app, b.key).exists())

        Store.setPrivate(listOf(a), false)
        idle()
        assertEquals("back under its public name", "cuts of a", pub.readText())
        assertFalse(priv.exists())
    }

    @Test fun deletingAPrivateVideoDropsWhatWasKeptForIt() {
        PrivacyShift.register(step)
        PrivacyShift.start(app)
        writePublic(a, "cuts")
        Store.setPrivate(listOf(a), true)
        idle()
        val priv = step.privateFile(app, a.key)!!
        assertTrue(priv.exists())
        Store.forget(listOf(a))
        idle()
        assertFalse(priv.exists())
        assertFalse(step.publicFile(app, a.key).exists())
        assertTrue(names().none { it != ".dk" })
    }

    @Test fun videosHiddenBeforeTheAppStartedAreDoneAtStart() {
        Store.setPrivate(listOf(a), true)
        val pub = writePublic(a, "from an older version")
        PrivacyShift.register(step)
        PrivacyShift.start(app)
        idle()
        assertFalse(pub.exists())
        assertEquals("from an older version", step.privateFile(app, a.key)!!.readText())
    }

    @Test fun aStepRegisteredLaterIsRunOverThePrivateVideosToo() {
        PrivacyShift.start(app)
        Store.setPrivate(listOf(a), true)
        idle()
        val pub = writePublic(a, "made before its step was registered")
        PrivacyShift.register(step)
        idle()
        assertFalse(pub.exists())
        assertTrue(step.privateFile(app, a.key)!!.exists())
    }

    @Test fun aStepThatFailsNeverStopsTheOthersAndNothingRunsOnTheCallersThread() {
        val threads = ArrayList<String>()
        val seen = ArrayList<Set<String>>()
        PrivacyShift.register(object : PrivacyShift.Step {
            override val name = "broken"
            override fun becamePrivate(context: Context, keys: Set<String>) = throw IllegalStateException("broken")
        })
        PrivacyShift.register(object : PrivacyShift.Step {
            override val name = "watch"
            override fun becamePrivate(context: Context, keys: Set<String>) {
                synchronized(threads) { threads += Thread.currentThread().name; seen += keys }
            }
        })
        PrivacyShift.register(step)
        PrivacyShift.start(app)
        writePublic(a, "x")
        Store.setPrivate(listOf(a, b), true)
        idle()
        assertEquals(listOf(setOf(a.key, b.key)), seen)
        assertTrue(threads.all { it == "vb-privacy-shift" })
        assertNotNull(step.privateFile(app, a.key)?.takeIf { it.exists() })
    }

    @Test fun aKindThatKeepsNothingPrivateDeletesInstead() {
        val drop = PrivacyShift.FileStep("prints", ::scenes, { "p-" + sha(it) }, keepPrivate = false)
        PrivacyShift.register(drop)
        PrivacyShift.start(app)
        val pub = drop.publicFile(app, a.key).apply { parentFile!!.mkdirs(); writeText("print") }
        Store.setPrivate(listOf(a), true)
        idle()
        assertFalse(pub.exists())
        assertTrue(names().none { it != ".dk" })
    }

    @Test fun whenDkIsLostThePrivateFilesItNamedAreEmptied() {
        PrivacyShift.register(step)
        PrivacyShift.start(app)
        writePublic(a, "old")
        Store.setPrivate(listOf(a), true)
        idle()
        val old = step.privateFile(app, a.key)!!
        assertTrue(old.exists())
        // The phone's screen lock was reset: the saved key can't be unwrapped any more.
        DerivedKey.file(app).writeBytes(byteArrayOf(1) + ByteArray(60) { 7 })
        DerivedKey.resetForTest()
        val renamed = step.privateFile(app, a.key)!!
        assertNotEquals(old.name, renamed.name)
        assertFalse("named under a key that is gone: emptied", old.exists())
    }

    @Test fun movedIntoThePrivateAreaUnderANewNameLeavesNothingUnderTheOldOne() {
        PrivacyShift.register(step)
        PrivacyShift.start(app)
        Store.setPrivate(listOf(a), false)
        Store.savePosition(a, 5_000, a.durationMs)
        val old = writePublic(a, "cuts")
        // Android gave the vault's copy another name (the first was taken).
        val moved = a.copy(uri = "file:///vault/beach (1).mp4", name = "beach (1).mp4")
        Store.relocate(a, moved, private = true)
        PrivacyShift.relocated(a.key, moved.key)
        idle()
        assertFalse("nothing keeps the old name", old.exists())
        assertTrue(names().none { it.contains(sha(a.key)) })
    }

    /** Whichever thread hears of it first, a rename is told as one: never as a video deleted. */
    @Test fun aRenameIsNeverTakenForADeletion() {
        val said = java.util.Collections.synchronizedList(ArrayList<String>())
        PrivacyShift.register(object : PrivacyShift.Step {
            override val name = "watch"
            override fun becamePrivate(context: Context, keys: Set<String>) {}
            override fun gone(context: Context, keys: Set<String>) { said += "gone $keys" }
            override fun renamed(context: Context, fromKey: String, toKey: String) { said += "$fromKey to $toKey" }
        })
        Store.relocateHook = { from, to, _ -> PrivacyShift.relocated(from.key, to.key) }
        PrivacyShift.start(app)
        Store.setPrivate(listOf(a), true)
        idle()
        val c = a.copy(name = "one.mp4"); val d = a.copy(name = "two.mp4")
        Store.relocate(a, c, private = true)
        assertTrue(PrivacyShift.awaitIdle())
        idle()
        assertEquals(setOf("${a.key} to ${c.key}"), said.toSet())
        // Twice before anybody hears of the first.
        said.clear()
        Store.relocate(c, a, private = true); Store.relocate(a, d, private = true)
        assertTrue(PrivacyShift.awaitIdle())
        idle()
        assertTrue("$said", said.none { it.startsWith("gone") } && "${a.key} to ${d.key}" in said)
        said.clear()
        Store.forget(listOf(d)); idle()
        assertEquals(listOf("gone [${d.key}]"), said.toList())
    }

    @Test fun aRestartedListenerIsNotStartedTwice() {
        var calls = 0
        PrivacyShift.register(object : PrivacyShift.Step {
            override val name = "count"
            override fun becamePrivate(context: Context, keys: Set<String>) { calls++ }
        })
        PrivacyShift.start(app)
        PrivacyShift.start(app)
        Store.setPrivate(listOf(a), true)
        idle()
        assertEquals(1, calls)
    }
    @Test fun aChangeMadeBeforeTheListenerIsAddedIsStillHandedOn() {
        val seen = ArrayList<Set<String>>()
        PrivacyShift.register(object : PrivacyShift.Step {
            override val name = "watch"
            override fun becamePrivate(context: Context, keys: Set<String>) { synchronized(seen) { seen += keys } }
        })
        // After the baseline, before the listener: this change fires no listener of PrivacyShift's.
        PrivacyShift.baselineHook = { Store.setPrivate(listOf(a), true) }
        PrivacyShift.start(app)
        idle()
        assertEquals(listOf(setOf(a.key)), synchronized(seen) { seen.toList() })
    }

    @Test fun storeChangedOnOtherThreadsNeverStopsTheWorker() {
        val seen = java.util.Collections.synchronizedSet(HashSet<String>())
        PrivacyShift.register(object : PrivacyShift.Step {
            override val name = "watch"
            override fun becamePrivate(context: Context, keys: Set<String>) { seen += keys }
        })
        PrivacyShift.start(app)
        val refs = (0 until 40).map { VideoRef("content://media/x$it", "v$it.mp4", 1_000L + it, 10_000) }
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val failures = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val writers = (0 until 2).map { w ->
            Thread {
                runCatching {
                    var n = 0
                    while (!stop.get()) {
                        val r = refs[(n * 7 + w) % refs.size]
                        Store.setPrivate(listOf(r), n % 2 == 0)
                        if (n % 5 == 0) Store.forget(listOf(r))
                        n++
                    }
                }.onFailure { failures.set(it) }
            }.apply { start() }
        }
        Thread.sleep(400)
        stop.set(true)
        writers.forEach { it.join(5_000) }
        assertEquals(null, failures.get())
        assertTrue("the worker still answers", PrivacyShift.awaitIdle())
        // And it still hands keys on.
        Store.setPrivate(listOf(b), true)
        idle()
        assertTrue(b.key in seen)
    }
}
