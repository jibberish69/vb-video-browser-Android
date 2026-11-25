package app.videobrowser.player.ui

import android.app.Activity
import android.view.WindowManager
import app.videobrowser.player.data.Prefs

/** ⚙ Privacy → Block screenshots everywhere: no screenshots, screen recording or recent-apps preview. */
object Secure {
    fun apply(activity: Activity) {
        if (Prefs.secureEverywhere) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
