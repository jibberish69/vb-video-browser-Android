package app.videobrowser.player.pcvault

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.util.findNamed
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VaultArchiveRestoreTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val bytes = ByteArray(91) { it.toByte() }
    private val key = VaultCrypto.newKey()
    private val ref = VideoRef("", "Summer.mp4", bytes.size.toLong(), durationMs = 5000)

    private fun waitFor(message: String): AlertDialog {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var last = ""
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
            last = dialog?.findViewById<TextView>(android.R.id.message)?.text.toString()
            if (dialog?.isShowing == true && message in last) return dialog
            Thread.sleep(10)
        }
        error("Expected a dialog containing '$message'. Last message was '$last'")
    }

    private fun write(file: File, media: ByteArray) {
        val details = """{"name":"Summer.mp4","size":91,"durationMs":5000,"marks":[57],"fav":true,
            "from":"content://other/document","path":"../../target","uri":"file:///outside",
            "clips":[{"id":"clip1","start":100,"end":900,"name":"Saved clip","rating":4}]}"""
        file.outputStream().use { VaultCrypto.seal(key, details.toByteArray(), media.inputStream(), it) }
    }

    private fun choose(activity: PcVaultActivity, file: File) {
        activity.window.decorView.findNamed("pcv:checkArchive")!!.performClick()
        val request = shadowOf(activity).nextStartedActivityForResult
        val chosen = Intent().setData(Uri.fromFile(file))
        assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, chosen))
    }

    private fun withArchive(test: (PcVaultActivity, File) -> Unit) {
        Prefs.init(app)
        Store.resetForTest()
        Store.init(app)
        Privacy.resetForTest()
        Privacy.unlock()
        val oldWrap = VaultKey.wrap
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
        val archive = File.createTempFile("test-restore", ".vbv", app.cacheDir)
        val controller = Robolectric.buildActivity(PcVaultActivity::class.java)
        try {
            assertTrue(VaultKey.set(app, key))
            write(archive, bytes)
            val activity = controller.setup().get()
            choose(activity, archive)
            test(activity, archive)
        } finally {
            controller.pause().stop().destroy()
            VaultKey.wrap = oldWrap
            VaultKey.forget(app)
            Privacy.resetForTest()
            Store.resetForTest()
            archive.delete()
        }
    }

    @Test fun confirmedRestoreIsPrivateAndPersistentAndCannotOverwriteAnExistingRecord() = withArchive { activity, file ->
        val original = file.readBytes()
        val review = waitFor("decrypted copy")
        assertTrue(Vault.entries(app).isEmpty())
        assertNull(Store.get(ref.key))
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor("The encrypted file is unchanged")
        val entry = Vault.entries(app).single()
        assertTrue(VideoFiles.isPrivateFile(app, entry.ref.uri))
        assertNotEquals(ref.name, entry.file.name)
        assertNull(entry.from)
        assertNull(entry.path)
        assertNull(entry.relativePath)
        assertArrayEquals(bytes, entry.file.readBytes())
        assertArrayEquals(original, file.readBytes())
        Store.resetForTest()
        Store.init(app)
        assertTrue(Store.isPrivate(ref.key))
        val recovered = requireNotNull(Store.get(ref.key))
        assertEquals(entry.ref.uri, recovered.ref.uri)
        assertTrue(recovered.fav)
        assertEquals("Saved clip", recovered.clips.single().name)
        assertEquals(listOf(57L), recovered.marks)
        choose(activity, file)
        waitFor("Nothing will be replaced")
        assertEquals(1, Vault.entries(app).size)
        assertArrayEquals(bytes, entry.file.readBytes())
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun replacingThePickedFileAfterConfirmationLeavesNoPlaintextOrRecords() = withArchive { _, file ->
        val review = waitFor("decrypted copy")
        write(file, bytes.reversedArray())
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor("complete, unchanged")
        assertNull(Store.get(ref.key))
        assertTrue(Vault.dir(app).listFiles().isNullOrEmpty())
    }

    @Test fun lockingTheSessionBeforeConsentBlocksTheSecondRead() = withArchive { _, _ ->
        val review = waitFor("decrypted copy")
        Privacy.lock()
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(Store.get(ref.key))
        assertTrue(Vault.dir(app).listFiles().isNullOrEmpty())
    }

    @Test fun interruptedWritesAndDiscardedCandidatesDoNotAppearInScans() {
        assertThrows(VaultCrypto.Cancelled::class.java) {
            Vault.stageArchive(app, ref) { out ->
                out.write(bytes, 0, 9)
                throw VaultCrypto.Cancelled()
            }
        }
        assertTrue(Vault.dir(app).listFiles().isNullOrEmpty())
        val pending = Vault.stageArchive(app, ref) { it.write(bytes) }
        assertTrue(Vault.entries(app).isEmpty())
        pending.finish(false)
        assertTrue(Vault.dir(app).listFiles().isNullOrEmpty())
    }
}
