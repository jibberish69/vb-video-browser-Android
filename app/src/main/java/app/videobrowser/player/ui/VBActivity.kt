package app.videobrowser.player.ui

import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import app.videobrowser.player.util.Looks

/**
 * Every VB Player screen: it takes on the 🎨 look (theme, accent colour, text size) as it's made,
 * and is made again when it comes back after the look was changed.
 */
abstract class VBActivity : AppCompatActivity() {
    private var madeWith = -1

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        Looks.fontConfig(newBase)?.let { applyOverrideConfiguration(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Looks.styleFor(this)?.let { setTheme(it) }
        theme.applyStyle(Looks.accentStyle(this), true)
        madeWith = Looks.version
        super.onCreate(savedInstanceState)
    }

    /** 🖥 Opening the player on a PC video whose link has run out: a new link first ([PcLinks]). */
    override fun startActivity(intent: android.content.Intent?, options: android.os.Bundle?) {
        if (intent != null && app.videobrowser.player.pc.PcLinks.needed(this, intent)) {
            app.videobrowser.player.pc.PcLinks.renewThen(this, intent) { super.startActivity(it, options) }
            return
        }
        super.startActivity(intent, options)
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 3 &&
            app.videobrowser.player.data.Prefs.ready && app.videobrowser.player.data.Prefs.panicTouch &&
            app.videobrowser.player.data.QuickLock.panic(this)) return true
        return super.dispatchTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        if (madeWith != Looks.version) { madeWith = Looks.version; recreate() }
    }
}
