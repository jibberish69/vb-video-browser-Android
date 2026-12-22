package app.videobrowser.player

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.LockCause
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.pcvault.PcVaultActivity
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.ui.PrivateActivity
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * 🎭 ROADMAP-5 §0.4 rule 2: the private area's menu under the decoy PIN is item for item the menu
 * of a REAL private area with nothing in it, whatever the real one holds; and its PC-vault entry
 * opens the same "make a key" screen, backed by memory that ends with the decoy session.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivateMenuParityTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val controllers = mutableListOf<ActivityController<*>>()
    private val realKey = ByteArray(32) { (it * 7 + 3).toByte() }

    @Before fun setUp() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().putBoolean("helpSeen", true).putBoolean("tips", false)
            .putLong("seenVersion", Long.MAX_VALUE).commit()
        Store.resetForTest()
        Store.init(app)
        Privacy.resetForTest()
        DecoyMemory.clear()
        app.getSharedPreferences("pcvault", 0).edit().clear().commit()
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
        Privacy.setPin("2468")
        Privacy.setDecoyPin("1357")
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        Privacy.resetForTest()
        DecoyMemory.clear()
        VaultKey.forget(app)
        VaultKey.wrap = VaultKey.Keystore
        Store.resetForTest()
    }

    private fun idle(rounds: Int = 20) {
        repeat(rounds) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun <T : Activity> open(c: ActivityController<T>): T { controllers += c; return c.setup().get() }

    private fun all(v: View): List<View> = if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else listOf(v)

    /** Opens the ⋮ menu and reads the sheet's entries, in order, then closes it. */
    private fun menuOf(a: PrivateActivity): List<String> {
        a.onMenu(a.window.decorView)
        idle(3)
        val sheet = ShadowDialog.getLatestDialog()!!
        val items = all(sheet.window!!.decorView)
            .filter { (it.getTag(R.id.guide_tag) as? String)?.startsWith("sheet:") == true }
            .map { (it as TextView).text.toString() }
        sheet.dismiss()
        idle(2)
        return items
    }

    private fun privateMenu(): List<String> {
        val a = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        return menuOf(a).also { controllers.removeAt(controllers.lastIndex).let { c -> runCatching { c.pause().stop().destroy() } } }
    }

    private fun fillTheRealArea() {
        // What the real private area holds: added folders, a hidden video, a PC-vault key.
        Prefs.privateFolders = setOf("content://com.android.externalstorage.documents/tree/primary%3AHidden")
        Store.setPrivate(listOf(VideoRef("content://media/9", "secret.mp4", 1_000, 12_000, folder = "/Hidden")), true)
        assertTrue(VaultKey.set(app, realKey))
    }

    @Test fun theDecoyMenuIsTheMenuOfAnEmptyRealArea() {
        assertTrue(Privacy.open("2468"))
        val realEmpty = privateMenu()
        Privacy.lock(LockCause.MANUAL)
        assertTrue("every entry, the PC vault's too", realEmpty.any { it.contains("PC vault") })
        assertTrue("and the PC backups'", realEmpty.any { it.contains("Include the private area in PC backups") })

        fillTheRealArea()
        assertTrue(Privacy.open("1357"))
        assertTrue(Privacy.decoy)
        assertEquals(realEmpty, privateMenu())
        Privacy.lock(LockCause.MANUAL)

        // The real area with its folders shows one more: the decoy shows that only for folders added under it.
        assertTrue(Privacy.open("2468"))
        assertTrue(privateMenu().any { it.contains("Forget the added folders") })
    }

    @Test fun aFolderAddedUnderTheDecoyIsRememberedOnlyForThatSession() {
        val tree = android.net.Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADecoy")
        // REAL, empty, after adding a folder.
        assertTrue(Privacy.open("2468"))
        val real = open(Robolectric.buildActivity(PrivateActivity::class.java)); idle()
        real.folderPicked(tree); idle()
        val realAfter = menuOf(real)
        // Back as it was before the folder, for the decoy's turn.
        Prefs.privateFolders = emptySet()
        Privacy.lock(LockCause.MANUAL)
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()

        assertTrue(Privacy.open("1357"))
        val decoy = open(Robolectric.buildActivity(PrivateActivity::class.java)); idle()
        decoy.folderPicked(tree); idle()
        assertEquals(realAfter, menuOf(decoy))
        assertTrue("the real list of folders is never changed", Prefs.privateFolders.isEmpty())
        Privacy.lock(LockCause.MANUAL)
        assertTrue(Privacy.open("1357"))
        assertFalse("dropped on lock", privateMenu().any { it.contains("Forget the added folders") })
    }

    @Test fun findingHiddenVideosUnderTheDecoyReportsAsAnEmptyRealAreaDoes() {
        val tree = android.net.Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AEmpty")
        assertTrue(Privacy.open("2468"))
        val real = open(Robolectric.buildActivity(PrivateActivity::class.java)); idle()
        real.folderPicked(tree)
        val until = System.currentTimeMillis() + 10_000
        var realReport: android.app.Dialog? = null
        while (System.currentTimeMillis() < until) {
            idle(3)
            realReport = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            if (realReport != null) break
        }
        assertNotNull("REAL reports what it found", realReport)
        val realText = all(realReport!!.window!!.decorView).filterIsInstance<TextView>().joinToString("|") { it.text.toString() }
        realReport.dismiss()
        Prefs.privateFolders = emptySet()
        Privacy.lock(LockCause.MANUAL)
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()

        assertTrue(Privacy.open("1357"))
        val decoy = open(Robolectric.buildActivity(PrivateActivity::class.java)); idle()
        decoy.folderPicked(tree)
        idle(3)
        assertNull("not at once", ShadowDialog.getLatestDialog()?.takeIf { it.isShowing })
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(PrivateActivity.DECOY_SCAN_MS + 50))
        idle(3)
        val decoyReport = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
        assertNotNull("the decoy reports too", decoyReport)
        assertEquals(realText, all(decoyReport!!.window!!.decorView).filterIsInstance<TextView>().joinToString("|") { it.text.toString() })
    }

    /** The PC-vault entry, tapped; returns the screen it opened (null: none). */
    private fun tapPcVault(): PcVaultActivity? {
        val a = open(Robolectric.buildActivity(PrivateActivity::class.java))
        idle()
        a.onMenu(a.window.decorView)
        idle(3)
        val sheet = ShadowDialog.getLatestDialog()!!
        val entry = all(sheet.window!!.decorView).first { (it as? TextView)?.text?.contains("PC vault") == true }
        entry.performClick()
        idle(40)
        val next = shadowOf(a).nextStartedActivity ?: return null
        assertEquals(PcVaultActivity::class.java.name, next.component!!.className)
        return open(Robolectric.buildActivity(PcVaultActivity::class.java, next)).also { idle() }
    }

    private fun shown(a: Activity) = listOf("pcv:make", "pcv:restoreFile", "pcv:restoreWords", "pcv:key", "pcv:words", "pcv:backupFile", "pcv:checkArchive")
        .filter { a.window.decorView.findNamed(it) != null }

    @Test fun thePcVaultEntryUnderTheDecoyOpensTheMakeAKeyScreen() {
        assertTrue(Privacy.open("2468"))
        val realNoKey = tapPcVault()!!
        val realScreen = shown(realNoKey)
        assertEquals(listOf("pcv:make", "pcv:restoreFile", "pcv:restoreWords"), realScreen)
        Privacy.lock(LockCause.MANUAL)
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()

        fillTheRealArea()
        assertTrue(Privacy.open("1357"))
        val decoy = tapPcVault()
        assertNotNull("the entry opens a screen under the decoy too", decoy)
        assertEquals("the real key is never shown", realScreen, shown(decoy!!))
        assertFalse(decoy.isFinishing)
    }

    @Test fun aKeyMadeUnderTheDecoyLivesOnlyInMemoryUntilLock() {
        assertTrue(Privacy.open("1357"))
        val decoy = tapPcVault()!!
        decoy.window.decorView.findNamed("pcv:make")!!.performClick()
        idle()
        // The passphrase dialog for the key's backup opens, as under REAL; it is put aside here.
        ShadowDialog.getLatestDialog()?.dismiss()
        idle()
        assertNotNull("the decoy key shows", decoy.window.decorView.findNamed("pcv:key"))
        assertTrue((decoy.window.decorView.findNamed("pcv:key") as TextView).text.contains("not backed up yet"))
        assertFalse("nothing is saved", VaultKey.has(app))
        Privacy.lock(LockCause.MANUAL)
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()
        assertTrue(Privacy.open("1357"))
        val again = tapPcVault()!!
        assertNull("gone after the lock", again.window.decorView.findNamed("pcv:key"))
        assertNotNull(again.window.decorView.findNamed("pcv:make"))
        assertFalse(VaultKey.has(app))
    }

    @Test fun theDecoyKeyNeverOpensRealFilesAndNeverLeaksIntoReal() {
        assertTrue(VaultKey.set(app, realKey))
        assertTrue(Privacy.open("1357"))
        val decoy = tapPcVault()!!
        decoy.window.decorView.findNamed("pcv:make")!!.performClick(); idle()
        ShadowDialog.getLatestDialog()?.dismiss(); idle()
        val shownKey = (decoy.window.decorView.findNamed("pcv:key") as TextView).text.toString()
        assertFalse("not the real key", shownKey.contains(VaultCrypto.fingerprint(realKey)))
        Privacy.lock(LockCause.MANUAL)
        assertTrue(java.util.Arrays.equals(realKey, VaultKey.get(app)))
    }
}
