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
 */
class PlayerActivity : SecureActivity() {
    private var player: ExoPlayer? = null
    private lateinit var osd: TextView
    private val main = Handler(Looper.getMainLooper())
    private val hideOsd = Runnable { osd.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        osd = findViewById(R.id.osd)
        window.decorView.keepScreenOn = true
    }

    override fun onStart() {
        super.onStart()
        val link = TvSession.link
        val mid = intent.getStringExtra(MID)
        if (link == null || mid == null) { finish(); return }
        val start = intent.getLongExtra(START, -1)
        val end = intent.getLongExtra(END, -1)
        val p = TvPlayers.make(this, link)
        player = p
        p.setVideoSurfaceView(findViewById<SurfaceView>(R.id.surface))
        p.setMediaItem(TvPlayers.item(mid, start, end))
        // A clip loops, as on the phone's wall; a whole video plays once.
        p.repeatMode = if (end > 0) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                show("This video can't play here (the phone may be off the Wi-Fi, or the TV can't decode it).", keep = true)
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && p.repeatMode == Player.REPEAT_MODE_OFF) finish()
            }
        })
        p.prepare()
        p.playWhenReady = true
        show(TvSession.library?.video(mid)?.name.orEmpty())
    }

    override fun onStop() {
        player?.release()
        player = null
        super.onStop()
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
    }
}
