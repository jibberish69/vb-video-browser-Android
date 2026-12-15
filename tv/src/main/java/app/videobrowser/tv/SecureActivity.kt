package app.videobrowser.tv

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager

/**
 * 🛡 Every VB TV screen: no screenshots, no screen recording or casting of it, and no picture in
 * the recent-apps list (FLAG_SECURE).
 */
abstract class SecureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
    }
}
