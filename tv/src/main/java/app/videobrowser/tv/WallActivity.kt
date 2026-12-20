package app.videobrowser.tv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * 🧱 The wall: 1 to 4 tiles, each looping the phone's public clips (or, with
 * [HomeActivity.PRIVATE], the private area's, released when it locks). Up and down change how many
 * tiles; OK pauses them all. Only the first tile has sound.
 *
 * 4 is the most on purpose: a TV's video chip can rarely decode more than 2 to 4 videos at once
 * (Fire TV sticks often only 2 in HD), and beyond that tiles stay black.
 */
class WallActivity : SecureActivity(), PrivateScreen {
    private val isPrivate by lazy { intent.getBooleanExtra(HomeActivity.PRIVATE, false) }
    internal val players = mutableListOf<ExoPlayer>()
    private lateinit var osd: TextView
    private val main = Handler(Looper.getMainLooper())
    private val hideOsd = Runnable { osd.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isPrivate && TvSession.privateArea == null) { finish(); return }
        if (isPrivate) TvSession.register(this)
        setContentView(R.layout.activity_wall)
        osd = findViewById(R.id.osd)
        window.decorView.keepScreenOn = true
    }

    @Volatile private var alive = false
    private var loading = false

    override fun onStart() {
        super.onStart()
        alive = true
        build()
    }

    override fun onStop() {
        alive = false
        release()
        super.onStop()
    }

    private fun release() {
        players.forEach { it.release() }
        players.clear()
        findViewById<LinearLayout>(R.id.tiles)?.removeAllViews()
    }

    override fun releasePrivatePlayers() = release()

    override fun closePrivate() {
        main.removeCallbacks(hideOsd)
        if (::osd.isInitialized) osd.text = ""
        finish()
    }

    override fun playingPrivate(): Boolean = players.any { it.isPlaying }

    override fun onDestroy() {
        if (isPrivate) TvSession.unregister(this)
        super.onDestroy()
    }

    private fun build() {
        release()
        val link = TvSession.link ?: run { finish(); return }
        if (isPrivate && TvSession.privateArea == null) { finish(); return }
        val lib = TvSession.libraryOf(isPrivate)
        if (lib == null) { load(); return }
        val clips = lib.clips
        if (clips.isEmpty()) {
            show(if (isPrivate) getString(R.string.empty_private_clips) else "No public clips yet. Save some clips on the phone first.", keep = true)
            return
        }
        val n = tiles.coerceIn(1, MAX_TILES)
        val order = clips.shuffled()
        val rows = findViewById<LinearLayout>(R.id.tiles)
        val perRow = if (n == 1) 1 else 2
        var row: LinearLayout? = null
        for (i in 0 until n) {
            if (i % perRow == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                rows.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            }
            val surface = SurfaceView(this)
            row!!.addView(surface, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { setMargins(2, 2, 2, 2) })
            // Each tile takes every n-th clip; with fewer clips than tiles, tiles share them.
            val mine = order.filterIndexed { k, _ -> k % n == i }.ifEmpty { listOf(order[i % order.size]) }
            val p = TvPlayers.make(this, link, isPrivate = isPrivate)
            p.setVideoSurfaceView(surface)
            p.setMediaItems(mine.map { TvPlayers.item(it.mid, it.start, it.end) })
            p.repeatMode = Player.REPEAT_MODE_ALL
            if (isPrivate) p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    // A private 404 may mean the phone closed the area: ask it (a 404 there wipes).
                    if (error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) TvSession.checkPrivate()
                }
            })
            p.volume = if (i == 0) 1f else 0f
            p.prepare()
            p.playWhenReady = true
            players += p
        }
        show("$n of $MAX_TILES tiles · up/down for more or fewer")
    }

    /** Opened before Home's first library came: fetch it here, then build (never a false "no clips"). */
    private fun load() {
        if (loading) return
        loading = true
        show("Loading the phone's clips…", keep = true)
        Thread {
            val result = runCatching { if (isPrivate) TvSession.refreshPrivate() else TvSession.refresh() }
            runOnUiThread {
                loading = false
                if (!alive || (isPrivate && TvSession.privateArea == null)) return@runOnUiThread
                if (result.getOrNull() != null) build()
                else show("Can't reach the phone. Is it on the same Wi-Fi, with Use on a PC turned on?", keep = true)
            }
        }.start()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (tiles >= MAX_TILES) show("$MAX_TILES tiles is the most: TV video chips can rarely play more at once.")
                else { tiles++; build() }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (tiles > 1) { tiles--; build() }
                return true
            }
        }
        when (Remote.action(keyCode)) {
            Remote.Action.Toggle -> { val go = players.firstOrNull()?.playWhenReady != true; players.forEach { it.playWhenReady = go } }
            Remote.Action.Play -> players.forEach { it.playWhenReady = true }
            Remote.Action.Pause -> players.forEach { it.playWhenReady = false }
            is Remote.Action.Seek -> players.forEach { if (it.hasNextMediaItem() || it.repeatMode == Player.REPEAT_MODE_ALL) it.seekToNextMediaItem() }
            Remote.Action.Stop -> finish()
            null -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private fun show(text: String, keep: Boolean = false) {
        main.removeCallbacks(hideOsd)
        osd.text = text
        osd.visibility = View.VISIBLE
        if (!keep) main.postDelayed(hideOsd, 3000)
    }

    companion object {
        /** The most tiles at once (see above). */
        const val MAX_TILES = 4
        /** How many tiles, while the app runs (not saved). */
        @Volatile var tiles = 2
    }
}
