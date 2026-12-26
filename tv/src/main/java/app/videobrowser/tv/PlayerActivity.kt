package app.videobrowser.tv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * 📺 One video (or one clip, looping) from the phone, full screen. The remote: OK or play/pause
 * to pause, left and right to step 10 s, rewind and fast-forward for 30 s, Back to leave.
 *
 * 🔒 With [HomeActivity.PRIVATE] it plays a private video, the same way: through
 * [PhoneDataSource] with no cache, no media session and no title anywhere but this screen's own
 * OSD. When the private area locks, the player is released and the screen closes.
 *
 * 📱 With [RemoteLink.SESSION] it plays what the phone sent, one item after the other; the phone
 * and the TV's own remote both steer it (docs/ROADMAP-5.md §12). Leaving it ends the session.
 */
class PlayerActivity : SecureActivity(), PrivateScreen, RemoteScreen {
    private val isPrivate by lazy { intent.getBooleanExtra(HomeActivity.PRIVATE, false) }
    internal var player: ExoPlayer? = null
        private set
    /** Where to pick up after a stop (Home, another app, a system screen); -1 is from the start. */
    private var resumeMs = -1L
    private var resumePlaying = true
    /** What the phone plays here, or null when the owner chose it on the TV. */
    private var remote: RemoteSession? = null
    private var tile: RemoteTile? = null
    private lateinit var osd: TextView
    private val main = Handler(Looper.getMainLooper())
    private val hideOsd = Runnable { osd.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra(RemoteLink.SESSION)?.let { remote = RemoteLink.join(it) ?: run { finish(); return } }
        if (isPrivate && TvSession.privateArea == null) { remote?.let(RemoteLink::end); finish(); return }
        RemoteLink.attach(this)
        if (isPrivate) TvSession.register(this)
        setContentView(R.layout.activity_player)
        osd = findViewById(R.id.osd)
        window.decorView.keepScreenOn = true
        // Just a position and a play/pause flag: nothing of the library.
        savedInstanceState?.let {
            resumeMs = it.getLong(RESUME_MS, -1)
            resumePlaying = it.getBoolean(RESUME_PLAYING, true)
        }
    }

    override fun onStart() {
        super.onStart()
        val link = TvSession.link
        remote?.let { startRemote(link, it); return }
        val mid = intent.getStringExtra(MID)
        if (link == null || mid == null || (isPrivate && TvSession.privateArea == null)) { finish(); return }
        val start = intent.getLongExtra(START, -1)
        val end = intent.getLongExtra(END, -1)
        val p = TvPlayers.make(this, link, isPrivate = isPrivate)
        player = p
        p.setVideoSurfaceView(findViewById<SurfaceView>(R.id.surface))
        // A clip's position counts from its own start, as the player reports it.
        if (resumeMs >= 0) p.setMediaItem(TvPlayers.item(mid, start, end), resumeMs)
        else p.setMediaItem(TvPlayers.item(mid, start, end))
        // A clip loops, as on the phone's wall; a whole video plays once.
        p.repeatMode = if (end > 0) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = failed(error)
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && p.repeatMode == Player.REPEAT_MODE_OFF) finish()
            }
        })
        p.prepare()
        p.playWhenReady = resumePlaying
        show(TvSession.libraryOf(isPrivate)?.video(mid)?.name.orEmpty())
    }

    private fun startRemote(link: PhoneLink?, s: RemoteSession) {
        if (link == null || RemoteLink.session !== s || (isPrivate && TvSession.privateArea == null)) { RemoteLink.end(s); finish(); return }
        val p = TvPlayers.make(this, link, isPrivate = isPrivate)
        player = p
        p.setVideoSurfaceView(findViewById<SurfaceView>(R.id.surface))
        var shown = ""
        // Each video's name as it starts, and again once an error (which stays on the screen) is over.
        fun name() {
            val t = tile ?: return
            val now = if (t.error.isEmpty()) t.item.mid else ""
            if (now == shown) return
            shown = now
            if (now.isNotEmpty()) show(RemoteLink.video(now)?.name.orEmpty())
        }
        val t = RemoteTile(0, p, s.play.items, wrap = false, changed = { name(); RemoteLink.changed(s) }, ended = { RemoteLink.end(s) }, failed = ::failed)
        tile = t
        t.start(s.play.startAt, s.resume, s.paused)
        name()
        RemoteLink.opened(s, this)
    }

    private fun failed(error: PlaybackException) {
        // A private 404 may mean the phone closed the area: ask it (a 404 there wipes).
        if (isPrivate && error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) TvSession.checkPrivate()
        show("This video can't play here (the phone may be off the Wi-Fi, or the TV can't decode it).", keep = true)
    }

    override fun control(c: RemoteCommand.Ctl) {
        if (c.tile == null || c.tile == 0) tile?.control(c)
    }

    override fun remoteTiles(): List<RemoteTile> = listOfNotNull(tile)

    override fun closeRemote() = finish()

    override fun releasePrivatePlayers() {
        player?.release()
        player = null
        tile = null
        resumeMs = -1
    }

    override fun closePrivate() {
        main.removeCallbacks(hideOsd)
        if (::osd.isInitialized) osd.text = ""
        remote?.let(RemoteLink::end)
        finish()
    }

    override fun playingPrivate(): Boolean = player?.isPlaying == true

    override fun onDestroy() {
        if (isPrivate) TvSession.unregister(this)
        super.onDestroy()
    }

    override fun onStop() {
        player?.let {
            resumeMs = it.currentPosition
            resumePlaying = it.playWhenReady
        }
        remote?.let { s ->
            if (isChangingConfigurations) { s.remember(remoteTiles()); RemoteLink.paused(s, this) } else {
                // Left, or VB TV went off the screen: it doesn't come back by itself.
                RemoteLink.end(s)
                if (!isFinishing) finish()
            }
        }
        player?.release()
        player = null
        tile = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val p = player
        outState.putLong(RESUME_MS, p?.currentPosition ?: resumeMs)
        outState.putBoolean(RESUME_PLAYING, p?.playWhenReady ?: resumePlaying)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val p = player ?: return super.onKeyDown(keyCode, event)
        when (val a = Remote.action(keyCode) ?: return super.onKeyDown(keyCode, event)) {
            Remote.Action.Toggle -> p.playWhenReady = !p.playWhenReady
            Remote.Action.Play -> p.playWhenReady = true
            Remote.Action.Pause -> p.playWhenReady = false
            Remote.Action.Stop -> { finish(); return true }
            is Remote.Action.Seek -> p.seekTo(Remote.seekTarget(p.currentPosition, a.byMs, p.duration.coerceAtLeast(0)))
        }
        show((if (p.playWhenReady) "▶ " else "⏸ ") + TvFormat.time(p.currentPosition) +
            (if (p.duration > 0) " / " + TvFormat.time(p.duration) else ""))
        return true
    }

    private fun show(text: String, keep: Boolean = false) {
        main.removeCallbacks(hideOsd)
        osd.text = text
        osd.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (!keep) main.postDelayed(hideOsd, 3000)
    }

    companion object {
        const val MID = "mid"
        const val START = "start"
        const val END = "end"
        private const val RESUME_MS = "resume_ms"
        private const val RESUME_PLAYING = "resume_playing"
    }
}
