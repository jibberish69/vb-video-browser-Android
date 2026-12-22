package app.videobrowser.player.edits

import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    private var volume = 0f
    private var soundButton: android.widget.TextView? = null

    private fun toggleSound() {
        volume = if ((player?.volume ?: volume) > 0f) 0f else 1f
        player?.volume = volume
        soundButton?.text = if (volume > 0f) "🔊" else "🔇"
    }
    private var repeatMode: Int? = null
    private var player: CompositionPlayer? = null
    private var started = false
    private var loading: Thread? = null
    private var loadGeneration = 0
    private var previewEdit: Edit? = null
    private var previewRevision: Edit? = null
    private var previewAccepted: AcceptedRender? = null
    private var previewFactory: (() -> Composition)? = null
    private val handler = Handler(Looper.getMainLooper())
    private var pendingPosition: Long? = null
    private val rebuildPlayer = Runnable {
        val current = player ?: return@Runnable
        val requested = pendingPosition ?: return@Runnable
        pendingPosition = null
        if (!started || isFinishing || isDestroyed) return@Runnable
        if (readable() == null) { release(); finish(); return@Runnable }
        position = requested
        // A pause, play, volume or repeat change may follow the seek before this callback runs.
        play = current.playWhenReady
        volume = current.volume
        repeatMode = current.repeatMode
        startPlayer()
    }
    private lateinit var video: PlayerView
    private val editId get() = intent.getStringExtra(PlayerActivity.EXTRA_EDIT).orEmpty()
    private val checkEdit: () -> Unit = {
        val current = readable()
        if (current == null) { release(); finish() }
        else if (!sameAcceptedContent(current)) timelineChanged()
    }

    private fun sameAcceptedContent(current: Edit): Boolean {
        val revision = previewRevision ?: return true
        val accepted = previewAccepted ?: return true
        return TimelineHistory.sameContent(revision, current) && accepted.looks.all { (key, look) -> Store.look(key) == look }
    }

    private fun timelineChanged() {
        release()
        Toast.makeText(this, "Timeline changed. Open its preview again to see the current edit.", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun readable(): Edit? {
        if (privateScreen && (!Privacy.unlocked || Privacy.decoy)) return null
        return Store.edit(editId)?.takeIf { e -> e.parts.isNotEmpty() && (privateScreen || (
            (e.parts + previewEdit?.parts.orEmpty()).none {
                Store.isPrivateNow(it.video) || Store.isPrivateUri(it.video.uri) || VideoFiles.isPrivateFile(this, it.video.uri)
            } && listOfNotNull(e.layers.music, previewEdit?.layers?.music).filter { it.isNotBlank() }.none {
                Store.isPrivateUri(it) || VideoFiles.isPrivateFile(this, it)
            })) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // Restored from Recents after the process was let go: the edits must be read back first.
        app.videobrowser.player.data.Prefs.init(this)
        app.videobrowser.player.data.Store.init(this)
        if (privateScreen) guard.create() else Secure.apply(this)
        position = state?.getLong("position") ?: intent.getLongExtra(PlayerActivity.EXTRA_EDIT_AT, 0L)
        play = state?.getBoolean("play", true) ?: true
        // 🔇 Previews start silent (🔊 at the top turns the sound on).
        volume = state?.getFloat("volume", 0f) ?: 0f
        repeatMode = state?.takeIf { it.containsKey("repeatMode") }?.getInt("repeatMode")
        video = PlayerView(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(this@LayerPreviewActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(iconButton(R.drawable.ic_back, "Close preview") { finish() })
                addView(text("Timeline preview", 17f, R.color.text, bold = true), lp(0, WRAP, 1f))
                soundButton = barButton(if (volume > 0f) "🔊" else "🔇", "Sound on or off") { toggleSound() }.named("layer:sound")
                addView(soundButton)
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
        val accepted = runCatching { AcceptedRender.capture(e) }.getOrElse { failed(); return }
        started = true
        Store.addListener(checkEdit)
        val generation = ++loadGeneration
        loading = Thread {
            // 🖥 A PC video's link may have run out while this was away: renewed first, and played as renewed.
            val result = runCatching {
                val fresh = accepted.withSourceReferences(app.videobrowser.player.pc.PcLinks.renewParts(applicationContext, accepted.edit.parts))
                fresh to Exporter(applicationContext).preparePreview(fresh)
            }
            runOnUiThread {
                if (generation != loadGeneration || isFinishing || isDestroyed) return@runOnUiThread
                loading = null
                val current = readable() ?: run { finish(); return@runOnUiThread }
                result.onSuccess { (fresh, factory) ->
                    if ((!TimelineHistory.sameContent(e, current) && !TimelineHistory.sameContent(fresh.edit, current)) ||
                        fresh.looks.any { (key, look) -> Store.look(key) != look }) {
                        timelineChanged()
                        return@onSuccess
                    }
                    previewRevision = current
                    previewAccepted = fresh
                    previewEdit = fresh.edit
                    previewFactory = factory
                    startPlayer()
                }.onFailure { failed() }
            }
        }.apply { name = "timeline-preview-metadata"; start() }
    }

    private fun startPlayer() {
        val e = previewEdit ?: return
        val createComposition = previewFactory ?: return
        if (!started || isFinishing || isDestroyed) return
        val current = readable() ?: run { release(); finish(); return }
        if (!sameAcceptedContent(current)) { timelineChanged(); return }
        val blended = e.blend && e.fadeMs > 0 && e.parts.size > 1
        runCatching {
            releasePlayer(remember = false)
            // Audio processors are stateful. Rebuild them, retaining only resolved source metadata.
            val composition = createComposition()
            val p = CompositionPlayer.Builder(this)
                .setAudioAttributes(AudioAttributes.DEFAULT, true)
                .apply {
                    if (blended) setVideoGraphFactory(MultipleInputVideoGraph.Factory())
                    // 🖥 A part whose video is only on the PC plays from there.
                    if (e.parts.any { it.video.isStored }) setMediaSourceFactory(app.videobrowser.player.data.MediaOpener.mediaSourceFactory(this@LayerPreviewActivity))
                }.build()
            player = p
            video.player = p
            var initialized = false
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (player === p && pendingPosition == null) failed()
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (player === p) video.keepScreenOn = isPlaying
                }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (!initialized || player !== p || !blended || !started) return
                    if (reason != Player.DISCONTINUITY_REASON_SEEK && reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) return
                    // Media3 1.9.4's MultipleInputVideoGraph does not support seeking. A fresh
                    // player avoids its incomplete graph flush, including the seek used to loop.
                    // Upstream: https://github.com/androidx/media/issues/3541
                    // Posting coalesces rapid seeks and keeps only the latest requested position.
                    pendingPosition = newPosition.positionMs
                    handler.removeCallbacks(rebuildPlayer)
                    handler.post(rebuildPlayer)
                }
            })
            p.setComposition(composition, position.coerceIn(0, previewAccepted?.plan?.seekMaxMs ?: 0))
            p.repeatMode = repeatMode ?: if (e.loop) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
            p.volume = volume
            p.prepare()
            p.playWhenReady = play
            initialized = true
        }.onFailure { failed() }
    }

    private fun failed() {
        release()
        Toast.makeText(this, "Could not preview this timeline. Check that its video and music files are still readable.", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun release() {
        ++loadGeneration
        loading?.interrupt()
        loading = null
        handler.removeCallbacks(rebuildPlayer)
        releasePlayer(remember = true)
        pendingPosition = null
        previewFactory = null
        previewEdit = null
        previewRevision = null
        previewAccepted = null
    }

    private fun releasePlayer(remember: Boolean) {
        val old = player
        if (remember && old != null) {
            position = pendingPosition ?: old.currentPosition
            play = old.playWhenReady
            volume = old.volume
            repeatMode = old.repeatMode
        }
        // Release can deliver callbacks. They must never act on the replacement player.
        player = null
        video.player = null
        old?.release()
        video.keepScreenOn = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("position", pendingPosition ?: player?.currentPosition ?: position)
        outState.putBoolean("play", player?.playWhenReady ?: play)
        outState.putFloat("volume", player?.volume ?: volume)
        (player?.repeatMode ?: repeatMode)?.let { outState.putInt("repeatMode", it) }
    }

    override fun finish() {
        started = false
        handler.removeCallbacks(rebuildPlayer)
        super.finish()
    }

    override fun onStop() {
        started = false
        Store.removeListener(checkEdit)
        release()
        if (privateScreen) guard.stop()
        super.onStop()
    }
}
