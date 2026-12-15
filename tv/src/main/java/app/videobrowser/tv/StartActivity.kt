package app.videobrowser.tv

import android.content.Intent
import android.os.Bundle
import android.widget.TextView

/** 🚪 The launcher's entry: on to the library when the TV is paired, to pairing when it isn't. */
class StartActivity : SecureActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = getString(R.string.app_name); textSize = 28f; setPadding(96, 54, 96, 54) })
        Thread {
            // The Keystore key is made here the first time, which can take a moment.
            val link = runCatching { TvSession.connect(applicationContext) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                startActivity(Intent(this, if (link != null) HomeActivity::class.java else PairActivity::class.java))
                finish()
            }
        }.start()
    }
}
