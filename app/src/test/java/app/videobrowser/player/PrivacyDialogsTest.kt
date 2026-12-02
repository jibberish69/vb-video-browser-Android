package app.videobrowser.player

import android.app.Application
import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.QuickLock
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.ui.Rename
import app.videobrowser.player.ui.VBActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyDialogsTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val controllers = mutableListOf<ActivityController<*>>()
    private val dialogs = mutableListOf<Dialog>()

    @Before fun prepare() {
        Prefs.init(app)
        app.getSharedPreferences("prefs", 0).edit().clear().commit()
        Privacy.resetForTest()
        Prefs.quickLock = QuickLock.OFF
        Prefs.panicTouch = true
    }

    @After fun reset() {
        dialogs.forEach { it.dismiss() }
        controllers.forEach { it.pause().stop().destroy() }
        Privacy.resetForTest()
    }

    class Owner : VBActivity() {
        private val guard = Privacy.Guard(this)
        private val privateScreen get() = intent.getBooleanExtra("private", false)
        override fun onCreate(state: Bundle?) {
            super.onCreate(state)
            if (privateScreen) guard.create()
        }
        override fun onStart() {
            super.onStart()
            if (privateScreen) guard.start()
        }
        override fun onStop() {
            if (privateScreen) guard.stop()
            super.onStop()
        }
    }

    private fun owner(private: Boolean): Owner {
        Privacy.unlock()
        val controller = Robolectric.buildActivity(Owner::class.java, Intent(app, Owner::class.java).putExtra("private", private))
        controllers += controller
        return controller.setup().get()
    }

    private fun touch(dialog: Dialog, pointers: Int) {
        val properties = Array(pointers) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coordinates = Array(pointers) { i -> MotionEvent.PointerCoords().apply { x = 40f + i * 30f; y = 80f; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(0, 10, MotionEvent.ACTION_POINTER_DOWN or ((pointers - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            pointers, properties, coordinates, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { dialog.window!!.callback.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun privateDialogKeepsItsCallbacksAndLocksBeforeAnActionCanRun() {
        val owner = owner(private = true)
        var shown = 0
        var dismissed = 0
        var saved = false
        val dialog = AlertDialog.Builder(owner).setTitle("Private folders")
            .setPositiveButton("Save") { _, _ -> saved = true }.create()
        dialogs += dialog
        dialog.setOnShowListener { shown++ }
        dialog.setOnDismissListener { dismissed++ }
        PrivacyDialogs.protect(dialog)
        assertTrue("secure before the dialog is shown", dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        dialog.show()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, shown)
        shadowOf(app).clearNextStartedActivities()

        touch(dialog, 3)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertFalse(Privacy.unlocked)
        assertTrue(owner.isFinishing)
        assertFalse(dialog.isShowing)
        assertEquals(1, dismissed)
        assertFalse(saved)
        assertTrue(shadowOf(app).nextStartedActivity!!.hasCategory(Intent.CATEGORY_HOME))
    }

    @Test fun disabledGestureAndOrdinaryTouchesStillReachTheOriginalDialogCallback() {
        val owner = owner(private = true)
        val dialog = AlertDialog.Builder(owner).setTitle("Private folder").create()
        dialogs += dialog
        var delivered = 0
        val original = dialog.window!!.callback
        dialog.window!!.callback = object : Window.Callback by original {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean { delivered++; return true }
        }
        PrivacyDialogs.protect(dialog)
        dialog.show()
        Prefs.panicTouch = false
        touch(dialog, 3)
        Prefs.panicTouch = true
        touch(dialog, 2)
        assertEquals(2, delivered)
        assertTrue(Privacy.unlocked)
        assertFalse(owner.isFinishing)
        assertTrue(dialog.isShowing)
    }

    @Test fun publicDialogCannotLockAnUnrelatedPrivateSessionAndOwnerlessDialogIsUntouched() {
        val owner = owner(private = false)
        val dialog = Rename.ask(owner, "Rename", "Existing name", "Name") { fail("No save was requested") }
        dialogs += dialog
        touch(dialog, 3)
        assertTrue(Privacy.unlocked)
        assertFalse(owner.isFinishing)
        assertTrue(dialog.isShowing)
        assertEquals(0, dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)

        val ownerless = Dialog(app)
        val original = ownerless.window!!.callback
        PrivacyDialogs.protect(ownerless)
        assertNull(ownerless.ownerActivity)
        assertSame(original, ownerless.window!!.callback)
    }
}
