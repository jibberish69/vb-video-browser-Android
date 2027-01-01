package app.videobrowser.player.edits

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.videobrowser.player.R
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.util.color

/**
 * ▶ A small player for building: plays a clip from A to B over and over, or shows the exact picture
 * at a time while A or B is dragged, or plays a job's parts in turn. Its player is made on first use
 * and let go only by [release] (moving it between parents keeps it playing), so its owner calls that.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class ClipPreview(context: Context) : FrameLayout(context) {
    private val view = PlayerView(context).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        setShutterBackgroundColor(context.color(R.color.surface2))
        setKeepContentOnPlayerReset(true)
    }
    private var player: ExoPlayer? = null
    private var uri: String? = null
    /** What [playParts] plays (empty when playing one video). */
    private var parts: List<EditPart> = emptyList()
    private var acceptedLooks: Map<String, Look>? = null
    private var effectsEnabled = false
    private data class Framing(val look: Look = Look(), val zoom: Zoom? = null)
    private var shownFraming = Framing()

    private fun speedOf(part: EditPart) = part.speed.takeIf { it > 0f } ?: 1f
    private val main = Handler(Looper.getMainLooper())

    /** The part that plays: [a] to [b] in the video. */
    var a = 0L; private set
    var b = 0L; private set
    /** Plays [a]–[b] again from [a] when it reaches [b]; off, it stops at [b]. */
    var loop = true
    /** 🔇 Previews start silent; the 🔇/🔊 button in the corner turns the sound on or off. */
    var muted = true
        set(v) { field = v; player?.volume = loudness(); paintSound() }

    /** How loud it plays: silent when muted, else the part's own volume (0..2, played up to full). */
    private fun loudness(): Float = if (muted) 0f else (parts.getOrNull(player?.currentMediaItemIndex ?: 0)?.volume ?: 1f).coerceIn(0f, 1f)

    /** 🖼 [part]'s picture as the export makes it from [look]: shape, turn and mirror, then the part's zoom. */
    internal fun pictureEffects(part: EditPart, look: Look = Store.look(part.video.key)) =
        partPictureEffects(look, part.zoom?.takeIf { it.isZoomed })

    /** For tests: the framing shown now. */
    internal fun shownLookForTest() = shownFraming.toString()

    private val sound = android.widget.TextView(context).apply {
        textSize = 16f
        setTextColor(android.graphics.Color.WHITE)
        setBackgroundResource(R.drawable.badge_bg)
        val pad = (6 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, pad / 2)
        isClickable = true
        setOnClickListener { muted = !muted }
        setTag(R.id.guide_tag, "preview:sound")
    }
    private fun paintSound() {
        sound.text = if (muted) "🔇" else "🔊"
        sound.contentDescription = if (muted) "Sound off: tap to hear the preview" else "Sound on: tap to mute the preview"
    }

    /** Told when playing starts or stops (for a ▶/⏸ button). */
    var onPlaying: ((Boolean) -> Unit)? = null

    init {
        setBackgroundColor(context.color(R.color.surface2))
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val m = (6 * resources.displayMetrics.density).toInt()
        addView(sound, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP or android.view.Gravity.END).apply { setMargins(m, m, m, m) })
        paintSound()
    }

    private val watch = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (parts.isEmpty() && p.isPlaying && b > a && p.currentPosition >= b) {
                if (loop) p.seekTo(a) else { p.pause(); p.seekTo(b) }
            }
            main.postDelayed(this, 40)
        }
    }

    private fun ensure(withEffects: Boolean = false): ExoPlayer {
        player?.let {
            if (!withEffects || effectsEnabled) return it
            // Media3 needs the effects pipeline before prepare, even if the first part is plain.
            release()
        }
        val p = ExoPlayer.Builder(context).setMediaSourceFactory(app.videobrowser.player.data.MediaOpener.mediaSourceFactory(context)).build()
        effectsEnabled = withEffects
        if (withEffects) p.setVideoEffects(emptyList())
        player = p
        view.player = p
        p.volume = loudness()
        p.addListener(object : Player.Listener {
            /** A part ending at the video's very end: the file ends before the watch sees B, so it starts again at A here. */
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && loop && parts.isEmpty() && b > a && p.playWhenReady) { p.seekTo(a); p.play() }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                keepScreenOn = isPlaying
                onPlaying?.invoke(isPlaying)
            }

            /** Apply each part's settings when starting, switching sources or looping. */
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem == null) return
                parts.getOrNull(p.currentMediaItemIndex)?.let { part ->
                    p.setPlaybackSpeed(speedOf(part))
                    p.volume = loudness()
                    applyFraming(p, part)
                }
            }
        })
        main.post(watch)
        return p
    }

    private fun applyFraming(p: ExoPlayer, part: EditPart?) {
        if (!effectsEnabled) return
        val look = part?.let { acceptedLooks?.get(it.video.key) } ?: Look()
        val zoom = part?.zoom?.takeIf { acceptedLooks != null && it.isZoomed }
        val framing = Framing(look, zoom)
        if (framing == shownFraming) return
        p.setVideoEffects(partPictureEffects(framing.look, framing.zoom))
        shownFraming = framing
    }

    private fun load(video: VideoRef, at: Long) {
        val p = ensure()
        if (uri != video.uri) {
            uri = video.uri
            parts = emptyList()
            acceptedLooks = null
            applyFraming(p, null)
            p.repeatMode = Player.REPEAT_MODE_OFF
            p.setPlaybackSpeed(1f)
            p.setMediaItem(MediaItem.fromUri(Uri.parse(video.uri)), at.coerceAtLeast(0))
            p.prepare()
        }
    }

    /** Plays [video] from [from] to [to] (looping, unless [loop] is off). */
    fun play(video: VideoRef, from: Long, to: Long) {
        if (parts.isNotEmpty()) { parts = emptyList(); uri = null }
        a = from.coerceAtLeast(0); b = maxOf(to, a + 1)
        load(video, a)
        val p = ensure()
        p.setSeekParameters(SeekParameters.EXACT)
        p.seekTo(a)
        p.play()
    }

    /** The part [from]–[to] changed while it plays (dragged A or B): it keeps playing within them. */
    fun setRange(from: Long, to: Long) { a = from.coerceAtLeast(0); b = maxOf(to, a + 1) }

    /** Shows the picture at [ms] of [video], paused. While dragging ([exact] false), the nearest key picture (fast). */
    fun showAt(video: VideoRef, ms: Long, exact: Boolean = true) {
        load(video, ms)
        val p = ensure()
        p.pause()
        p.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        p.seekTo(ms.coerceAtLeast(0))
    }

    fun isPlaying() = player?.isPlaying == true

    fun pause() { player?.pause() }

    /** Lets go of the player (it's made again on next use). */
    fun release() {
        main.removeCallbacks(watch)
        val p = player ?: return
        player = null
        uri = null
        parts = emptyList()
        acceptedLooks = null
        effectsEnabled = false
        shownFraming = Framing()
        view.player = null
        keepScreenOn = false
        p.release()
    }

    /**
     * ▶ Plays [parts] one after another at their own speeds and volumes. [looks] supplies the framing
     * (each video's shape, turn and mirror, and the parts' zoom): captured for a queued MP4 edit, or
     * the videos' saved looks for a timeline part (see [currentLooks]). Null: the source as it is.
     */
    fun playParts(parts: List<EditPart>, looks: Map<String, Look>? = null) {
        if (parts.isEmpty()) return
        val hasFraming = looks != null && parts.any { it.zoom?.isZoomed == true || looks[it.video.key]?.isPlain == false }
        val p = ensure(withEffects = hasFraming)
        // One part: its own stretch is what's previewed (for the trim handles); several: none in particular.
        if (parts.size == 1) { a = parts[0].start.coerceAtLeast(0); b = maxOf(parts[0].end, a + 1) } else { a = 0; b = 0 }
        uri = null
        this.parts = parts
        acceptedLooks = looks
        applyFraming(p, parts.first())
        p.setMediaItems(parts.map { part ->
            MediaItem.Builder().setUri(Uri.parse(part.video.uri))
                .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(part.start.coerceAtLeast(0)).setEndPositionMs(maxOf(part.end, part.start + 1)).build())
                .build()
        })
        p.repeatMode = Player.REPEAT_MODE_ALL
        p.setPlaybackSpeed(speedOf(parts.first()))
        p.volume = loudness()
        p.prepare()
        p.play()
    }

    companion object {
        /** The saved looks of [parts]' videos, for a part previewed as it will be saved. */
        fun currentLooks(parts: List<EditPart>): Map<String, Look> = parts.associate { it.video.key to Store.look(it.video.key) }
    }

    /** For tests: the speed and loudness playing now. */
    internal fun playingForTest(): Pair<Float, Float> = (player?.playbackParameters?.speed ?: 1f) to (player?.volume ?: 1f)

    /** Which part of [playParts] is playing (0 when none). */
    fun partIndex(): Int = player?.currentMediaItemIndex ?: 0
}
