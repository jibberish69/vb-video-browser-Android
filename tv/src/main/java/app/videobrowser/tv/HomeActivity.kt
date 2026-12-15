package app.videobrowser.tv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 🏠 The phone's public library on the TV: a row of Clips and a grid of Videos, both moved
 * through with the remote. Wall plays clips side by side. The private area is not on the TV yet.
 */
class HomeActivity : SecureActivity() {
    private val videos = TileAdapter { TvSession.thumbs }
    private val clips = TileAdapter(widthDp = 172) { TvSession.thumbs }
    private lateinit var status: TextView
    @Volatile private var alive = false
    private val main = Handler(Looper.getMainLooper())
    private val disarm = Runnable { disarmForget() }
    /** True after the first OK on Forget phone, for [FORGET_WINDOW_MS]: the second OK unpairs. */
    internal var forgetArmed = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (TvSession.link == null && TvSession.library == null) {
            startActivity(Intent(this, StartActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_home)
        status = findViewById(R.id.status)
        findViewById<RecyclerView>(R.id.videos).apply {
            layoutManager = GridLayoutManager(this@HomeActivity, COLUMNS)
            adapter = videos
            itemAnimator = null
        }
        findViewById<RecyclerView>(R.id.clips).apply {
            layoutManager = LinearLayoutManager(this@HomeActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = clips
            itemAnimator = null
        }
        findViewById<Button>(R.id.wall).setOnClickListener { startActivity(Intent(this, WallActivity::class.java)) }
        findViewById<Button>(R.id.forget).apply {
            // A stray OK (Up from a right-hand clip lands here) must not unpair: it takes a second OK.
            setOnClickListener { if (forgetArmed) forget() else armForget(this) }
            setOnFocusChangeListener { _, has -> if (!has) disarmForget() }
        }
        TvSession.link?.phone?.let { findViewById<TextView>(R.id.title).text = "VB TV · ${it.name}" }
        show(TvSession.library)
    }

    override fun onStart() {
        super.onStart()
        alive = true
        if (TvSession.link == null) return
        if (TvSession.library == null) status.text = "Loading the phone's videos…"
        Thread {
            val result = runCatching { TvSession.refresh() }
            runOnUiThread {
                if (!alive) return@runOnUiThread
                result.onSuccess { show(it) }.onFailure {
                    status.text = when ((it as? PhoneLink.PhoneError)?.code) {
                        "not_paired" -> "The phone doesn't know this TV any more. Choose Forget phone and pair again."
                        else -> "Can't reach the phone. Is it on the same Wi-Fi, with Use on a PC turned on?"
                    }
                }
            }
        }.start()
    }

    override fun onStop() {
        alive = false
        disarmForget()
        super.onStop()
    }

    override fun onDestroy() {
        // Back out of Home leaves VB TV: let go of the names and pictures now, not when Android ends the process.
        if (isFinishing) TvSession.dropContent()
        main.removeCallbacks(disarm)
        super.onDestroy()
    }

    private fun armForget(button: Button) {
        forgetArmed = true
        button.setText(R.string.tab_forget_confirm)
        main.removeCallbacks(disarm)
        main.postDelayed(disarm, FORGET_WINDOW_MS)
    }

    private fun disarmForget() {
        main.removeCallbacks(disarm)
        if (!forgetArmed) return
        forgetArmed = false
        findViewById<Button>(R.id.forget)?.setText(R.string.tab_forget)
    }

    private fun forget() {
        disarmForget()
        PairedPhone.forget(applicationContext)
        TvSession.clear()
        startActivity(Intent(this, PairActivity::class.java))
        finish()
    }

    private fun show(lib: TvLibrary?) {
        if (lib == null) return
        val firstTime = videos.itemCount == 0
        videos.tiles = lib.videos.map { v ->
            Tile(v.mid, -1, v.name, TvFormat.time(v.durationMs)) { play(v.mid, -1, -1) }
        }
        clips.tiles = lib.clips.map { c ->
            val name = c.name.ifEmpty { lib.video(c.mid)?.name.orEmpty() }
            Tile(c.mid, c.start, name, "${TvFormat.time(c.start)} · ${TvFormat.time(c.lengthMs)}") { play(c.mid, c.start, c.end) }
        }
        findViewById<View>(R.id.clips).visibility = if (lib.clips.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.clips_label).visibility = if (lib.clips.isEmpty()) View.GONE else View.VISIBLE
        status.text = if (lib.videos.isEmpty()) "No public videos on the phone." else ""
        if (firstTime && lib.videos.isNotEmpty()) {
            val grid = findViewById<RecyclerView>(R.id.videos)
            grid.post { grid.getChildAt(0)?.requestFocus() }
        }
    }

    private fun play(mid: String, start: Long, end: Long) {
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.MID, mid).putExtra(PlayerActivity.START, start).putExtra(PlayerActivity.END, end),
        )
    }

    companion object {
        const val COLUMNS = 5
        /** How long Forget phone waits for its second OK. */
        const val FORGET_WINDOW_MS = 5000L
    }
}
