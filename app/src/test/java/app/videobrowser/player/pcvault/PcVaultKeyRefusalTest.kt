package app.videobrowser.player.pcvault

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.util.findNamed
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File

/** 🔑 The PC-vault screen says why a key can't be put in place, and never blames the phone's storage for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcVaultKeyRefusalTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = app.getSharedPreferences("pcvault", 0)
    private val key = ByteArray(32) { it.toByte() }
    private val other = ByteArray(32) { 42 }
    private var broken = false

    private val backups = object : KeyDependents.Source {
        override val what = KeyDependents.What.BACKUPS
        var needs = emptySet<String>()
        override fun generations(context: Context) = needs
    }

    @Before fun setUp() {
        Prefs.init(app); Store.init(app)
        Privacy.resetForTest(); Privacy.unlock()
        prefs.edit().clear().commit()
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = byteArrayOf(1) + plain
            /** What was wrapped before the Keystore lost its key stays shut; what is wrapped after opens. */
            override fun unwrap(wrapped: ByteArray): ByteArray {
                if (broken && wrapped.copyOfRange(1, wrapped.size).contentEquals(key)) error("invalidated")
                return wrapped.copyOfRange(1, wrapped.size)
            }
        }
        KeyDependents.register(backups)
        assertTrue(VaultKey.set(app, key))
    }

    @After fun tearDown() {
        KeyDependents.unregister(backups)
        prefs.edit().clear().commit()
        VaultKey.wrap = VaultKey.Keystore
        Privacy.resetForTest(); Store.resetForTest()
    }

    /** An older installation's key the phone can't read any more, and videos sent with it. */
    private fun unreadableWithReceipt() {
        prefs.edit().putString("lastSent_" + VaultCrypto.fingerprint(key), "00ff").remove("keyDigest").commit()
        broken = true
        assertNull(VaultKey.get(app))
    }

    private fun screen(block: (View) -> Unit) {
        val c = Robolectric.buildActivity(PcVaultActivity::class.java).setup()
        try { block(c.get().window.decorView) } finally { c.pause().stop().destroy() }
    }

    private fun dialog() = (ShadowDialog.getLatestDialog() as AlertDialog).also { assertTrue(it.isShowing) }
    private fun AlertDialog.press(which: Int) { getButton(which).performClick(); ShadowLooper.idleMainLooper() }
    private fun AlertDialog.shows(): String {
        fun all(v: View): String = if (v is ViewGroup) (0 until v.childCount).joinToString("\n") { all(v.getChildAt(it)) } else (v as? TextView)?.text?.toString().orEmpty()
        return all(window!!.decorView)
    }

    private fun restoreFromWords(root: View, candidate: ByteArray) {
        root.findNamed("pcv:restoreWords")!!.performClick()
        val d = dialog()
        (d.window!!.decorView.findNamed("pcv:wordsIn") as EditText).setText(VaultCrypto.toWords(candidate).joinToString(" "))
        d.press(AlertDialog.BUTTON_POSITIVE)
    }

    @Test fun aRecoveredKeyThatOpensNoSentVideoAsksAndCanStillBeUsed() {
        unreadableWithReceipt()
        screen { root ->
            restoreFromWords(root, other)
            dialog().press(AlertDialog.BUTTON_POSITIVE) // Use recovered key
            val why = dialog()
            assertTrue(why.shows(), why.shows().contains("Is this the right key?"))
            assertTrue(why.shows(), why.shows().contains("not the key your videos were sent to the PC vault with"))
            assertNull("nothing is said about the phone's storage", ShadowToast.getLatestToast())
            why.press(AlertDialog.BUTTON_NEGATIVE)
            assertNull("Cancel leaves everything as it is", VaultKey.get(app))

            restoreFromWords(root, other)
            dialog().press(AlertDialog.BUTTON_POSITIVE)
            assertEquals("Replace it", dialog().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            dialog().press(AlertDialog.BUTTON_POSITIVE)
            assertArrayEquals(other, VaultKey.get(app))
            assertTrue(VaultKey.backedUp(app))
        }
    }

    @Test fun theKeyTheVideosWereSentWithComesBackWithoutTheQuestion() {
        unreadableWithReceipt()
        screen { root ->
            restoreFromWords(root, key)
            broken = false
            dialog().press(AlertDialog.BUTTON_POSITIVE)
            assertArrayEquals(key, VaultKey.get(app))
        }
    }

    @Test fun aNeededBackupGivesNoWayOn() {
        backups.needs = setOf(VaultKey.generation(app)!!)
        unreadableWithReceipt()
        screen { root ->
            restoreFromWords(root, other)
            dialog().press(AlertDialog.BUTTON_POSITIVE)
            val why = dialog()
            assertTrue(why.shows(), why.shows().contains("Restore your earlier key"))
            assertTrue(why.shows(), why.shows().contains("the private part of your PC backups"))
            assertEquals(View.GONE, why.getButton(AlertDialog.BUTTON_NEGATIVE).visibility)
            assertEquals("OK", why.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            why.press(AlertDialog.BUTTON_POSITIVE)
            assertFalse(why.isShowing)
            assertNull(VaultKey.get(app))
            assertNull(ShadowToast.getLatestToast())
        }
    }

    @Test fun aNewKeyIsNotMadeWhileBackupsWaitForTheOldOne() {
        val generation = VaultKey.generation(app)!!
        assertTrue(VaultKey.forget(app))
        backups.needs = setOf(generation)
        screen { root ->
            root.findNamed("pcv:make")!!.performClick()
            assertTrue(dialog().shows(), dialog().shows().contains("Restore it from its backup file or its words"))
            assertFalse(VaultKey.has(app))
            assertNull(ShadowToast.getLatestToast())
        }
    }

    /** Takes one new document, as a picked folder does. */
    class Folder : ContentProvider() {
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            check(method == "android:createDocument")
            return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUri(AUTHORITY, "new")) }
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(context!!.cacheDir, "out.vbv"), ParcelFileDescriptor.parseMode("rwt"))
        override fun getType(uri: Uri): String? = null
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?) = 0
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    }

    @Test fun aVideoSavedToAFolderMakesALaterKeyAskFirst() {
        Robolectric.setupContentProvider(Folder::class.java, AUTHORITY)
        val f = File(app.cacheDir, "in.mp4").apply { writeBytes(ByteArray(1000) { 5 }) }
        val ref = VideoRef(Uri.fromFile(f).toString(), "in.mp4", 1000)
        assertNull(VaultKey.refusal(app, other))
        PcVaultExport.toFolder(app, DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root"), ref, key, {}, { false })
        assertTrue(File(app.cacheDir, "out.vbv").length() > 1000)
        assertTrue(VaultKey.refusal(app, other)!!.canGoOn)
        assertFalse(VaultKey.set(app, other))
    }

    private companion object { const val AUTHORITY = "test.folder" }
}
