package app.videobrowser.player.pcvault

import android.app.Application
import android.view.WindowManager
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VaultKeyRecoveryTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val key = ByteArray(32) { it.toByte() }

    @Before fun setUp() {
        Prefs.init(app)
        Store.init(app)
        Privacy.resetForTest()
        Privacy.unlock()
        app.getSharedPreferences("pcvault", 0).edit().clear().commit()
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
        assertTrue(VaultKey.set(app, key))
    }

    @After fun tearDown() {
        Privacy.resetForTest()
        VaultKey.wrap = VaultKey.Keystore
        VaultKey.forget(app)
        Store.resetForTest()
    }

    @Test fun olderFlagsAndSavingAFileRequireAnIndependentCheck() {
        app.getSharedPreferences("pcvault", 0).edit().putBoolean("backedUp", true).commit()
        assertFalse(VaultKey.backedUp(app))
        VaultKey.recordFileSaved(app)
        assertFalse(VaultKey.backedUp(app))
        assertTrue(VaultKey.status(app).contains("backup file saved"))
        VaultKey.recordVerified(app)
        assertTrue(VaultKey.backedUp(app))
        assertTrue(VaultKey.set(app, VaultCrypto.newKey()))
        assertFalse(VaultKey.backedUp(app))
        assertEquals("not backed up yet", VaultKey.status(app))
    }

    @Test fun verifierRecognizesTheOriginalEvenAfterKeystoreInvalidation() {
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray): ByteArray = error("invalidated")
            override fun unwrap(wrapped: ByteArray): ByteArray = error("invalidated")
        }
        assertNull(VaultKey.get(app))
        assertEquals(true, VaultKey.matchesInstalled(app, key))
        assertEquals(false, VaultKey.matchesInstalled(app, ByteArray(32)))
    }

    @Test fun recoveryWordsStayProtectedAndOnlyMatchingInputVerifiesTheBackup() {
        Prefs.privateScreenshots = true
        val controller = Robolectric.buildActivity(PcVaultActivity::class.java).setup()
        try {
            val root = controller.get().window.decorView
            root.findNamed("pcv:words")!!.performClick()
            val words = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(words.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            words.dismiss()
            assertFalse(VaultKey.backedUp(app))

            fun check(candidate: ByteArray) {
                root.findNamed("pcv:checkWords")!!.performClick()
                val d = ShadowDialog.getLatestDialog() as AlertDialog
                val field = d.window!!.decorView.findNamed("pcv:wordsIn") as EditText
                field.setText(VaultCrypto.toWords(candidate).joinToString(" "))
                d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            check(ByteArray(32) { 42 })
            assertFalse(VaultKey.backedUp(app))
            assertArrayEquals(key, VaultKey.get(app))
            check(key)
            assertTrue(VaultKey.backedUp(app))
        } finally {
            controller.pause().stop().destroy()
            Prefs.privateScreenshots = false
        }
    }
}
