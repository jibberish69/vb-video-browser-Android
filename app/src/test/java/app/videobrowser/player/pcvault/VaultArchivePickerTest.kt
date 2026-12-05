package app.videobrowser.player.pcvault

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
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
class VaultArchivePickerTest {
    @Test fun choosingAnExportDisplaysItsCheckedSizeOnlyInThePrivateDialog() {
        val app: Application = ApplicationProvider.getApplicationContext()
        Prefs.init(app)
        Store.init(app)
        Privacy.resetForTest()
        Privacy.unlock()
        val oldWrap = VaultKey.wrap
        VaultKey.wrap = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.copyOf()
            override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
        }
        val key = VaultCrypto.newKey()
        val archive = File.createTempFile("archive-check", ".vbv", app.cacheDir)
        val controller = Robolectric.buildActivity(PcVaultActivity::class.java)
        try {
            assertTrue(VaultKey.set(app, key))
            archive.outputStream().use {
                VaultCrypto.seal(key, """{"name":"My video.mp4","size":25}""".toByteArray(), ByteArray(25).inputStream(), it)
            }
            val activity = controller.setup().get()
            activity.window.decorView.findNamed("pcv:checkArchive")!!.performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
            val chosen = Intent().setData(Uri.fromFile(archive))
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, chosen))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var result: AlertDialog? = null
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
                val text = dialog?.findViewById<TextView>(android.R.id.message)?.text.toString()
                if ("My video.mp4" in text && "25 bytes" in text) {
                    result = dialog
                    break
                }
                Thread.sleep(10)
            }
            val checked = requireNotNull(result) { "The checked video details did not appear" }
            assertTrue(checked.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertFalse(VaultKey.backedUp(app))
            controller.pause().stop()
            assertFalse(checked.isShowing)
        } finally {
            controller.destroy()
            VaultKey.wrap = oldWrap
            VaultKey.forget(app)
            Privacy.resetForTest()
            Store.resetForTest()
            archive.delete()
        }
    }
}
