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
 *
 * 📱 With [RemoteLink.SESSION] the tiles play what the phone sent instead, in its order, with its
 * tile count and sound; the phone and the TV's own remote both steer them (docs/ROADMAP-5.md
 * §12). Leaving it ends the session.
 */
class WallActivity : SecureActivity(), PrivateScreen, RemoteScreen {
    private val isPrivate by lazy { intent.getBooleanExtra(HomeActivity.PRIVATE, false) }
    internal val players = mutableListOf<ExoPlayer>()
    /** What the phone plays here, or null when the owner opened the Wall on the TV. */
    private var remote: RemoteSession? = null
    private val remoteTiles = mutableListOf<RemoteTile>()
    private lateinit var osd: TextView
    private val main = Handler(Looper.getMainLooper())
    private val hideOsd = Runnable { osd.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra(RemoteLink.SESSION)?.let { remote = RemoteLink.join(it) ?: run { finish(); return } }
        if (isPrivate && TvSession.privateArea == null) { remote?.let(RemoteLink::end); finish(); return }
        RemoteLink.attach(this)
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
        val s = remote
        if (s == null) build()
        else if (RemoteLink.session !== s) finish()
        else { build(); if (players.isNotEmpty()) RemoteLink.opened(s, this) }
    }

    override fun onStop() {
        alive = false
        remote?.let { s ->
            if (isChangingConfigurations) { s.remember(remoteTiles); RemoteLink.paused(s, this) } else {
                // Left, or VB TV went off the screen: it doesn't come back by itself.
                RemoteLink.end(s)
                if (!isFinishing) finish()
            }
        }
        release()
        super.onStop()
    }

    private fun release() {
        players.forEach { it.release() }
        players.clear()
        remoteTiles.clear()
        findViewById<LinearLayout>(R.id.tiles)?.removeAllViews()
    }

    override fun releasePrivatePlayers() = release()

    override fun closePrivate() {
        main.removeCallbacks(hideOsd)
        if (::osd.isInitialized) osd.text = ""
        remote?.let(RemoteLink::end)
        finish()
    }

    override fun remoteTiles(): List<RemoteTile> = remoteTiles

    override fun closeRemote() = finish()

    override fun control(c: RemoteCommand.Ctl) {
        val s = remote ?: return
        when {
            c.what == RemoteCommand.Do.TILES -> setRemoteTiles(s, c.n)
            c.tile != null -> remoteTiles.getOrNull(c.tile)?.control(c)
            // Where a seek goes when no tile is named: the one with sound.
            c.what == RemoteCommand.Do.SEEK -> remoteTiles.getOrNull(soundTile(s.tiles))?.control(c)
            else -> remoteTiles.forEach { it.control(c) }
        }
    }

    private fun soundTile(n: Int): Int = remote?.play?.sound?.takeIf { it < n } ?: 0

    /** [n] tiles from now on; what plays goes on where it was. */
    private fun setRemoteTiles(s: RemoteSession, n: Int) {
        if (n == s.tiles) return
        s.remember(remoteTiles)
        s.tiles = n
        // The phone hears of it once the new tiles are all there.
        RemoteLink.paused(s, this)
        build()
        if (players.isNotEmpty()) RemoteLink.opened(s, this)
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
        remote?.let { s ->
            lay(s.tiles) { i, surface ->
                val mine = share(s.play.items, s.tiles, i)
                val p = TvPlayers.make(this, link, isPrivate = isPrivate)
                p.setVideoSurfaceView(surface)
                p.volume = if (i == soundTile(s.tiles)) 1f else 0f
                players += p
                remoteTiles += RemoteTile(i, p, mine, wrap = true, changed = { RemoteLink.changed(s) }, failed = ::failed)
                    .also { it.start(s.play.startAt, s.resume, s.paused) }
            }
            main.removeCallbacks(hideOsd)
            osd.visibility = View.GONE
            return
        }
        val lib = TvSession.libraryOf(isPrivate)
        if (lib == null) { load(); return }
        val clips = lib.clips
        if (clips.isEmpty()) {
            show(if (isPrivate) getString(R.string.empty_private_clips) else "No public clips yet. Save some clips on the phone first.", keep = true)
            return
        }
        val n = tiles.coerceIn(1, MAX_TILES)
        val order = clips.shuffled()
        lay(n) { i, surface ->
            val mine = share(order, n, i)
            val p = TvPlayers.make(this, link, isPrivate = isPrivate)
            p.setVideoSurfaceView(surface)
            p.setMediaItems(mine.map { TvPlayers.item(it.mid, it.start, it.end) })
            p.repeatMode = Player.REPEAT_MODE_ALL
            if (isPrivate) p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) = failed(error)
            })
            p.volume = if (i == 0) 1f else 0f
            p.prepare()
            p.playWhenReady = true
            players += p
        }
        show("$n of $MAX_TILES tiles · up/down for more or fewer")
    }

    private fun failed(error: PlaybackException) {
        // A private 404 may mean the phone closed the area: ask it (a 404 there wipes).
        if (isPrivate && error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) TvSession.checkPrivate()
    }

    /** Tile [i] of [n] takes every n-th of [all]; with fewer than tiles, tiles share them. */
    private fun <T> share(all: List<T>, n: Int, i: Int): List<T> =
        all.filterIndexed { k, _ -> k % n == i }.ifEmpty { listOf(all[i % all.size]) }

    /** [n] tiles, up to two in a row, each handed to [fill]. */
    private fun lay(n: Int, fill: (Int, SurfaceView) -> Unit) {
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
            fill(i, surface)
        }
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
                val s = remote
                if ((s?.tiles ?: tiles) >= MAX_TILES) show("$MAX_TILES tiles is the most: TV video chips can rarely play more at once.")
                else if (s != null) setRemoteTiles(s, s.tiles + 1)
                else { tiles++; build() }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                val s = remote
                if (s != null) { if (s.tiles > 1) setRemoteTiles(s, s.tiles - 1) }
                else if (tiles > 1) { tiles--; build() }
                return true
            }
        }
        when (val a = Remote.action(keyCode)) {
            Remote.Action.Toggle -> { val go = players.firstOrNull()?.playWhenReady != true; players.forEach { it.playWhenReady = go } }
            Remote.Action.Play -> players.forEach { it.playWhenReady = true }
            Remote.Action.Pause -> players.forEach { it.playWhenReady = false }
            is Remote.Action.Seek ->
                if (remote != null) remoteTiles.forEach { it.step(if (a.byMs < 0) -1 else 1) }
                else players.forEach { if (it.hasNextMediaItem() || it.repeatMode == Player.REPEAT_MODE_ALL) it.seekToNextMediaItem() }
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
