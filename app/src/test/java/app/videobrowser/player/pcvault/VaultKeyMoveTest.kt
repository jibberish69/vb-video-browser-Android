package app.videobrowser.player.pcvault

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.backup.BackupIndex
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.offload.Reseal
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 🔑 Moving to a new vault key: both keys are on the phone until nothing needs the earlier one and the owner lets it go (ROADMAP-5 §16, decision 2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VaultKeyMoveTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = app.getSharedPreferences("pcvault", 0)
    private val old = ByteArray(32) { it.toByte() }
    private val new = ByteArray(32) { (it * 7 + 2).toByte() }
    /** Keys the Keystore has lost. */
    private val shut = ArrayList<ByteArray>()

    private class Kept(override var moves: Boolean) : KeyDependents.Source {
        override val what = KeyDependents.What.BACKUPS
        var needs: () -> Set<String> = { emptySet() }
        var told = 0
        /** Runs as the source is told. */
        var during: () -> Unit = {}
        override fun generations(context: Context) = needs()
        override fun moving(context: Context) { told++; during() }
    }
    private val backups = Kept(true)

    @Before fun setUp() {
        Prefs.init(app); Store.init(app)
        Privacy.resetForTest(); DecoyMemory.clear()
        prefs.edit().clear().commit()
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = byteArrayOf(1) + plain
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOfRange(1, wrapped.size).also { k -> if (shut.any { it.contentEquals(k) }) error("invalidated") }
        }
        KeyDependents.unregister(BackupIndex.keyDependents)
        KeyDependents.register(backups)
        assertTrue(VaultKey.set(app, old)); VaultKey.recordVerified(app)
    }
    @After fun tearDown() {
        KeyDependents.unregister(backups)
        KeyDependents.register(BackupIndex.keyDependents)
        prefs.edit().clear().commit()
        VaultKey.wrap = VaultKey.Keystore
        Privacy.resetForTest(); DecoyMemory.clear(); Store.resetForTest()
    }

    private fun move() { assertTrue(VaultKey.prepare(app, new)); VaultKey.recordNextVerified(app); assertTrue(VaultKey.useNext(app)) }

    @Test fun theNewKeyIsUsedForNothingBeforeItsBackupWasChecked() {
        val was = VaultKey.generation(app)
        assertTrue(VaultKey.prepare(app, new))
        assertArrayEquals(old, VaultKey.get(app)); assertEquals(was, VaultKey.generation(app))
        assertFalse("not checked yet", VaultKey.useNext(app)); assertArrayEquals(old, VaultKey.get(app))
        assertFalse("one at a time", VaultKey.prepare(app, ByteArray(32) { 9 }))
        assertFalse(KeyDependents.whileInstalled(app, VaultKey.generationOf(new)) {})
        assertTrue(VaultKey.dropNext(app)); assertFalse(VaultKey.hasNext(app)); assertTrue(VaultKey.backedUp(app))
    }

    @Test fun afterTheChangeBothKeysAreThereAndNewFilesUseTheNewOne() {
        backups.needs = { setOf(VaultKey.generationOf(old)) }
        assertFalse("a plain change is still refused", VaultKey.set(app, new))
        move()
        assertArrayEquals(new, VaultKey.get(app)); assertArrayEquals(old, VaultKey.earlier(app))
        assertEquals(VaultKey.generationOf(old), VaultKey.earlierGeneration(app)); assertTrue("it was checked", VaultKey.backedUp(app))
        assertEquals("before and after", 2, backups.told)
        assertTrue(KeyDependents.whileInstalled(app, VaultKey.generationOf(new)) {}); assertFalse(KeyDependents.whileInstalled(app, VaultKey.generationOf(old)) {})
        assertFalse("not another before this one is done", VaultKey.canMove(app)); assertFalse(VaultKey.prepare(app, ByteArray(32) { 9 }))
    }

    /** Whatever is on the disk at any moment has both keys: the write of the change is one. */
    @Test fun aPhoneThatStopsAnywhereHasBothKeys() {
        val f = java.io.File(app.dataDir, "shared_prefs/pcvault.xml")
        fun onDisk() = f.readText()
        fun has(k: ByteArray) = android.util.Base64.encodeToString(byteArrayOf(1) + k, android.util.Base64.NO_WRAP) in onDisk()
        assertTrue(VaultKey.prepare(app, new)); assertTrue(has(old) && has(new))
        VaultKey.recordNextVerified(app)
        val seen = ArrayList<Boolean>(); backups.during = { seen += has(old) && has(new) }
        assertTrue(VaultKey.useNext(app)); assertEquals(listOf(true, true), seen); assertTrue(has(old) && has(new))
    }

    @Test fun nothingChangesWhenAKeyCannotBeReadOrAFileCannotFollow() {
        assertTrue(VaultKey.prepare(app, new)); VaultKey.recordNextVerified(app)
        for (k in listOf(old, new)) { shut += k; assertFalse(VaultKey.useNext(app)); shut.clear(); assertArrayEquals(old, VaultKey.get(app)); assertArrayEquals(new, VaultKey.next(app)) }
        backups.moves = false
        assertFalse(VaultKey.useNext(app)); assertArrayEquals(old, VaultKey.get(app))
        VaultKey.dropNext(app); assertFalse(VaultKey.canMove(app)); assertFalse(VaultKey.prepare(app, new))
    }

    @Test fun theEarlierKeyStaysWhileAnythingNeedsItOrNobodyCanTell() {
        move()
        backups.needs = { setOf(VaultKey.generationOf(old), VaultKey.generationOf(new)) }
        assertFalse(VaultKey.earlierRefusal(app)!!.canGoOn); assertFalse(VaultKey.forgetEarlier(app, evenIfSent = true)); assertArrayEquals(old, VaultKey.earlier(app))
        backups.needs = { error("can't be read") }
        assertFalse(VaultKey.forgetEarlier(app, evenIfSent = true)); assertArrayEquals(old, VaultKey.earlier(app))
        backups.needs = { setOf(VaultKey.generationOf(new)) }
        VaultKey.recordExported(app, old)
        assertTrue(VaultKey.earlierRefusal(app)!!.canGoOn); assertFalse("videos sent with it: asked first", VaultKey.forgetEarlier(app)); assertArrayEquals(old, VaultKey.earlier(app))
        assertTrue(VaultKey.forgetEarlier(app, evenIfSent = true)); assertFalse(VaultKey.hasEarlier(app)); assertArrayEquals(new, VaultKey.get(app))
        assertTrue(VaultKey.canMove(app))
    }

    @Test fun anEarlierKeyThatCannotBeReadComesBackFromItsBackupOnly() {
        move(); shut += old
        assertNull(VaultKey.earlier(app)); assertNotNull(VaultKey.earlierGeneration(app))
        assertFalse(VaultKey.restoreEarlier(app, ByteArray(32) { 9 })); shut.clear(); assertTrue(VaultKey.restoreEarlier(app, old)); assertArrayEquals(old, VaultKey.earlier(app))
    }

    @Test fun withNoKeyInUseFilesOfTheEarlierOneDoNotKeepANewOneOut() {
        move(); assertTrue(VaultKey.forget(app))
        backups.needs = { setOf(VaultKey.generationOf(old)) }
        assertNull("they open with the earlier key, which stays", VaultKey.refusal(app, ByteArray(32) { 9 }))
        backups.needs = { setOf(VaultKey.generationOf(old), VaultKey.generationOf(new)) }
        assertNotNull(VaultKey.refusal(app, ByteArray(32) { 9 })); assertNull(VaultKey.refusal(app, new))
    }

    @Test fun aFileIsOpenedWithWhicheverKeyItIsUnderAndReadOnce() {
        val plain = ByteArray(2_500_000) { (it * 31).toByte() }
        fun sealed(k: ByteArray) = ByteArrayOutputStream().also { VaultCrypto.seal(k, "{}".toByteArray(), ByteArrayInputStream(plain), it) }.toByteArray()
        for (k in listOf(old, new)) {
            val b = sealed(k); var read = 0
            val src = object : InputStream() { val i = ByteArrayInputStream(b); override fun read() = i.read().also { if (it >= 0) read++ }; override fun read(x: ByteArray, o: Int, n: Int) = i.read(x, o, minOf(n, 100_000)).also { if (it > 0) read += it } }
            val keys = listOf(new, old)
            val (key, whole) = Reseal.pick(keys, src)
            assertArrayEquals(k, key); assertTrue("only its beginning so far", read < 1_000)
            val out = ByteArrayOutputStream(); VaultCrypto.open(key, whole, out); assertArrayEquals(plain, out.toByteArray()); assertEquals(b.size, read)
        }
        val keys = listOf(new, old)
        for (b in listOf(ByteArray(0), ByteArray(10), ByteArray(4_000) { 5 }, sealed(ByteArray(32) { 9 }), sealed(old).copyOf(40))) {
            val (key, whole) = Reseal.pick(keys, ByteArrayInputStream(b)); assertSame(keys[0], key); assertArrayEquals(b, whole.readBytes())
        }
    }

    /* ---------- the screen, the same under both PINs ---------- */

    private fun dialog() = (ShadowDialog.getLatestDialog() as AlertDialog).also { assertTrue(it.isShowing) }
    private fun AlertDialog.press(which: Int = AlertDialog.BUTTON_POSITIVE) { getButton(which).performClick(); ShadowLooper.idleMainLooper() }
    private fun texts(v: View): List<String> = listOfNotNull((v as? TextView)?.text?.toString()) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } }.orEmpty())
    private fun View.tap(n: String) { findNamed(n)!!.performClick(); ShadowLooper.idleMainLooper() }

    /** Every step from making a key to forgetting the earlier one: what the screen and its dialogs say, without the keys themselves. */
    private fun story(decoy: Boolean): List<String> {
        prefs.edit().clear().commit(); DecoyMemory.clear(); Privacy.unlock(decoy = decoy)
        val box: KeyBox = if (decoy) DecoyKeyBox else RealKeyBox(app)
        assertTrue(box.set(old)); box.recordVerified()
        val out = ArrayList<String>()
        val c = Robolectric.buildActivity(PcVaultActivity::class.java).setup()
        val root = c.get().window.decorView
        fun clean(s: String) = s.replace(Regex("\\b[0-9A-F]{8}\\b"), "KEY").replace(Regex("(?m)^\\s*\\d+\\. .*$"), "words")
        fun say() { out += clean(texts(root).joinToString("\n")) }
        fun ask() = dialog().also { out += clean(texts(it.window!!.decorView).joinToString("\n")) }
        try {
            say()
            root.tap("pcv:move"); ask().press(); say()
            assertNull(root.findNamed("pcv:useNext"))
            root.tap("pcv:dropNext"); say(); root.tap("pcv:move"); dialog().press()
            root.tap("pcv:nextWords"); ask().press()
            root.tap("pcv:checkWords")
            (dialog().window!!.decorView.findNamed("pcv:wordsIn") as EditText).setText(VaultCrypto.toWords(box.next()!!).joinToString(" ")); dialog().press(); say()
            val next = box.next()!!
            root.tap("pcv:useNext"); ask().press(); say()
            assertArrayEquals(next, box.get()); assertArrayEquals(old, box.earlier())
            root.tap("pcv:forgetEarlier"); ask().press(AlertDialog.BUTTON_NEGATIVE); assertTrue(box.hasEarlier())
            root.tap("pcv:forgetEarlier"); dialog().press(); say(); assertFalse(box.hasEarlier())
        } finally { c.pause().stop().destroy() }
        return out
    }

    @Test fun theScreenLeadsThroughItAndSaysTheSameUnderTheDecoyPin() {
        val real = story(false)
        assertTrue(real[1], "Keep the backups of both keys" in real[1])
        assertEquals(real, story(true))
        assertFalse(real.any { "—" in it })
    }

    @Test fun theWayInIsOnlyThereWhenEveryFileCanFollow() {
        Privacy.unlock(); backups.moves = false
        val c = Robolectric.buildActivity(PcVaultActivity::class.java).setup()
        try { assertNull(c.get().window.decorView.findNamed("pcv:move")) } finally { c.pause().stop().destroy() }
    }
}
