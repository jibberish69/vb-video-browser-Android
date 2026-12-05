package app.videobrowser.player.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.QuickLock

/** Dialogs have their own window: the activity's screenshot and touch rules must follow them. */
internal object PrivacyDialogs {
    fun <T : Dialog> protect(dialog: T, context: Context = dialog.context): T {
        val owner = dialog.ownerActivity ?: activity(context) ?: return dialog
        val window = dialog.window ?: return dialog
        dialog.setOwnerActivity(owner)
        if (owner.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val original = window.callback ?: return dialog
        if (original !is PanicCallback) window.callback = PanicCallback(original, owner, dialog)
        return dialog
    }

    private fun activity(context: Context): Activity? {
        var current = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            val next = current.baseContext
            if (next === current) break
            current = next
        }
        return current as? Activity
    }

    /** Preserve the dialog/AppCompat callbacks, including its normal touch and key handling. */
    private class PanicCallback(
        original: Window.Callback,
        private val owner: Activity,
        private val dialog: Dialog,
    ) : Window.Callback by original {
        private val delegate = original

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 3 &&
                Prefs.ready && Prefs.panicTouch && QuickLock.panic(owner)) {
                dialog.dismiss()
                return true
            }
            return delegate.dispatchTouchEvent(event)
        }
    }
}
