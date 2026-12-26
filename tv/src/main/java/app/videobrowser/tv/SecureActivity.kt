package app.videobrowser.tv

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.WindowManager

/**
 * 🛡 Every VB TV screen: no screenshots, no screen recording or casting of it, and no picture in
 * the recent-apps list (FLAG_SECURE, and no recents screenshot on Android 13+).
 *
 * 🔒 It also keeps the private area honest (docs/DESK.md §8.13): when VB TV leaves the screen
 * (the last screen stops: Home, another app, the screen saver, the TV going off) or the user
 * leaves it ([onUserLeaveHint]), the area locks; each key on the remote counts as use. Moves
 * inside VB TV start screens with [inApp], so they never count as leaving.
 */
abstract class SecureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        super.onCreate(savedInstanceState)
    }

    override fun onStart() {
        super.onStart()
        TvSession.screenStarted()
    }

    override fun onResume() {
        super.onResume()
        TvSession.screenResumed()
    }

    override fun onPause() {
        super.onPause()
        TvSession.screenPaused()
    }

    override fun onStop() {
        super.onStop()
        TvSession.screenStopped(isChangingConfigurations)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        TvSession.lockPrivate(PrivateArea.STOPPED)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        TvSession.touchPrivate()
    }

    /** [intent] for a move inside VB TV: not the user leaving, so [onUserLeaveHint] isn't called. */
    protected fun inApp(intent: android.content.Intent): android.content.Intent =
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NO_USER_ACTION)
}
