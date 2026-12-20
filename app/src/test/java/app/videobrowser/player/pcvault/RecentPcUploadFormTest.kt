package app.videobrowser.player.pcvault

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class RecentPcUploadFormTest {
    private fun waitUntil(description: String, check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        throw AssertionError(description)
    }

    private fun caption(root: View, text: String): TextView {
        val matches = ArrayList<View>()
        root.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT)
        return matches.filterIsInstance<TextView>().single { it.text.toString() == text }
    }

    @Test fun choosingAnOlderUploadResetsItsRangeAndManualIdsSurviveAddressEntry() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("pcvault", Context.MODE_PRIVATE)
        val previousWrapper = VaultKey.wrap
        Prefs.init(app)
        Store.resetForTest()
        Store.init(app)
        Privacy.resetForTest()
        Privacy.unlock()
        PcRemoteCutJobs.forget(app)
        val key = ByteArray(32) { (it + 1).toByte() }
        val earlier = VideoRef("content://private/1", "First.mp4", 101L)
        val latest = VideoRef("content://private/2", "Second.mp4", 202L)
        val earlierId = "a".repeat(32)
        val latestId = "b".repeat(32)
        val server = "http://pc:8788"
        val controller = Robolectric.buildActivity(PcRemoteCutActivity::class.java)
        try {
            prefs.edit().clear().commit()
            VaultKey.wrap = object : VaultKey.Wrap {
                override fun wrap(plain: ByteArray) = plain.copyOf()
                override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()
            }
            assertTrue(VaultKey.set(app, key))
            VaultKey.setAddress(app, server)
            Store.setPrivate(listOf(earlier, latest), true)
            PcVaultExport.rememberConfirmed(app, key, server, earlierId, earlier)
            PcVaultExport.rememberConfirmed(app, key, server, latestId, latest)

            val activity = controller.setup().get()
            val root = activity.window.decorView
            fun field(text: String): EditText = root.findViewById(caption(root, text).labelFor)
            val source = field("PC source ID")
            val start = field("Start time")
            val end = field("End time")
            waitUntil("Latest private upload was not selected") { source.text.toString() == latestId }
            start.setText("1.25")
            end.setText("2.50")
            (caption(root, "Choose a recent upload") as Button).performClick()
            fun picker() = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing && it.listView != null }
            waitUntil("The recent upload picker did not open") { picker() != null }
            val dialog = requireNotNull(picker())
            assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            val list = dialog.listView
            val index = (0 until list.adapter.count).single { list.adapter.getItem(it).toString().startsWith("First.mp4") }
            list.performItemClick(list.adapter.getView(index, null, list), index, list.adapter.getItemId(index))
            assertEquals(earlierId, source.text.toString())
            assertEquals("0", start.text.toString())
            assertEquals("", end.text.toString())

            val address = field("PC vault address")
            address.setText("http://other:8788")
            assertEquals("", source.text.toString())
            val manual = "c".repeat(32)
            source.setText(manual)
            address.setText("http://third:8788")
            assertEquals(manual, source.text.toString())
        } finally {
            controller.pause().stop().destroy()
            prefs.edit().clear().commit()
            VaultKey.wrap = previousWrapper
            Privacy.resetForTest()
            Store.resetForTest()
        }
    }
}
