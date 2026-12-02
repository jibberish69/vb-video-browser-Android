package app.videobrowser.player.edits

import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.AudioAttributes
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MultipleInputVideoGraph
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.ui.PlayerView
import app.videobrowser.player.R
import app.videobrowser.player.data.*
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.Secure
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.*

@OptIn(UnstableApi::class, ExperimentalApi::class)
class LayerPreviewActivity : VBActivity(), Looks.AlwaysDark {
    private val privateScreen by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private var position = 0L
    private var play = true
    private var player: CompositionPlayer? = null
    private var loading: Thread? = null
    private var loadGeneration = 0
    private lateinit var video: PlayerView
    private val editId get() = intent.getStringExtra(PlayerActivity.EXTRA_EDIT).orEmpty()
    private val checkEdit: () -> Unit = { if (readable() == null) { release(); finish() } }

    private fun readable(): Edit? {
        if (privateScreen && (!Privacy.unlocked || Privacy.decoy)) return null
        return Store.edit(editId)?.takeIf { e -> e.parts.isNotEmpty() && (privateScreen || e.parts.none {
            Store.isPrivateNow(it.video) || Store.isPrivateUri(it.video.uri) || VideoFiles.isPrivateFile(this, it.video.uri)
        }) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (privateScreen) guard.create() else Secure.apply(this)
        position = state?.getLong("position") ?: intent.getLongExtra(PlayerActivity.EXTRA_EDIT_AT, 0L)
        play = state?.getBoolean("play", true) ?: true
        video = PlayerView(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(this@LayerPreviewActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(iconButton(R.drawable.ic_back, "Close preview") { finish() })
                addView(text("Timeline preview", 17f, R.color.text, bold = true))
            })
            addView(video, lp(MATCH, 0, 1f))
        }
        setContentView(column)
        ViewCompat.setOnApplyWindowInsetsListener(column) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        if (privateScreen && !guard.start()) return
        val e = readable() ?: run { finish(); return }
        Store.addListener(checkEdit)
        val generation = ++loadGeneration
        loading = Thread {
            val result = runCatching { Exporter(applicationContext).previewComposition(e) }
            runOnUiThread {
                if (generation != loadGeneration || isFinishing || isDestroyed) return@runOnUiThread
                loading = null
                if (readable() == null) { finish(); return@runOnUiThread }
                result.onSuccess { startPlayer(e, it) }.onFailure { failed() }
            }
        }.apply { name = "timeline-preview-metadata"; start() }
    }

    private fun startPlayer(e: Edit, composition: Composition) {
        runCatching {
            val p = CompositionPlayer.Builder(this)
                .setAudioAttributes(AudioAttributes.DEFAULT, true)
                .apply {
                    if (e.blend && e.fadeMs > 0 && e.parts.size > 1) setVideoGraphFactory(MultipleInputVideoGraph.Factory())
                }.build()
            player = p
            video.player = p
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) { failed() }
                override fun onIsPlayingChanged(isPlaying: Boolean) { video.keepScreenOn = isPlaying }
            })
            p.setComposition(composition, position.coerceIn(0, (TimelineCaptionEditor.duration(e) - 1).coerceAtLeast(0)))
            p.repeatMode = if (e.loop) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
            p.prepare()
            p.playWhenReady = play
        }.onFailure { failed() }
    }

    private fun failed() {
        Toast.makeText(this, "Could not preview this timeline. Check that its video and music files are still readable.", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun release() {
        ++loadGeneration
        loading?.interrupt()
        loading = null
        player?.let {
            position = it.currentPosition
            play = it.playWhenReady
            video.player = null
            it.release()
        }
        player = null
        video.keepScreenOn = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("position", player?.currentPosition ?: position)
        outState.putBoolean("play", player?.playWhenReady ?: play)
    }

    override fun onStop() {
        Store.removeListener(checkEdit)
        release()
        if (privateScreen) guard.stop()
        super.onStop()
    }
}
