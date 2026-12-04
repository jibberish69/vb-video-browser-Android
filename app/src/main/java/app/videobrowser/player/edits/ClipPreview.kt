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
import app.videobrowser.player.data.VideoRef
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
    private var parts: List<app.videobrowser.player.data.EditPart> = emptyList()

    private fun speedOf(part: app.videobrowser.player.data.EditPart) = part.speed.takeIf { it > 0f } ?: 1f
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

    /** 🔍 A part's zoom on the picture (as the job crops it); null: the whole picture. */
    private fun applyZoom(z: app.videobrowser.player.data.Zoom?) {
        val surface = view.videoSurfaceView ?: return
        val k = if (z != null && z.isZoomed) z.s else 1f
        // As the saved file frames it: the exporter's window (kept on the picture) is scaled up and
        // moved so its middle is the preview's middle.
        surface.pivotX = surface.width / 2f
        surface.pivotY = surface.height / 2f
        surface.scaleX = k; surface.scaleY = k
        if (z == null || !z.isZoomed) { surface.translationX = 0f; surface.translationY = 0f; return }
        val c = app.videobrowser.player.player.ExportPlan.crop(z)
        val px = ((c[0] + c[1]) / 2f + 1f) / 2f // the window's middle, as a share from the left
        val py = (1f - (c[2] + c[3]) / 2f) / 2f // and from the top
        surface.translationX = (0.5f - px) * surface.width * k
        surface.translationY = (0.5f - py) * surface.height * k
    }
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

    private fun ensure(): ExoPlayer = player ?: ExoPlayer.Builder(context).build().also { p ->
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

            /** Each part of [playParts] at its own speed, as the job will make it (loops too). */
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                parts.getOrNull(p.currentMediaItemIndex)?.let { p.setPlaybackSpeed(speedOf(it)); p.volume = loudness(); applyZoom(it.zoom) }
            }
        })
        main.post(watch)
    }

    private fun load(video: VideoRef, at: Long) {
        val p = ensure()
        if (uri != video.uri) {
            uri = video.uri
            parts = emptyList()
            player?.repeatMode = Player.REPEAT_MODE_OFF
            player?.setPlaybackSpeed(1f)
            p.setMediaItem(MediaItem.fromUri(Uri.parse(video.uri)), at.coerceAtLeast(0))
            p.prepare()
        }
    }

    /** Plays [video] from [from] to [to] (looping, unless [loop] is off). */
    fun play(video: VideoRef, from: Long, to: Long) {
        if (parts.isNotEmpty()) { parts = emptyList(); uri = null; applyZoom(null) }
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
        view.player = null
        keepScreenOn = false
        p.release()
    }

    /**
     * ▶ Plays [parts] one after another, round and round: what a job will make (each part's own
     * stretch of its video). Its speed shows too.
     */
    fun playParts(parts: List<app.videobrowser.player.data.EditPart>) {
        if (parts.isEmpty()) return
        val p = ensure()
        // One part: its own stretch is what's previewed (for the trim handles); several: none in particular.
        if (parts.size == 1) { a = parts[0].start.coerceAtLeast(0); b = maxOf(parts[0].end, a + 1) } else { a = 0; b = 0 }
        uri = null
        this.parts = parts
        p.setMediaItems(parts.map { part ->
            MediaItem.Builder().setUri(Uri.parse(part.video.uri))
                .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(part.start.coerceAtLeast(0)).setEndPositionMs(maxOf(part.end, part.start + 1)).build())
                .build()
        })
        p.repeatMode = Player.REPEAT_MODE_ALL
        p.setPlaybackSpeed(speedOf(parts.first()))
        p.volume = loudness()
        view.post { applyZoom(parts.first().zoom) }
        p.prepare()
        p.play()
    }

    /** For tests: the speed and loudness playing now. */
    internal fun playingForTest(): Pair<Float, Float> = (player?.playbackParameters?.speed ?: 1f) to (player?.volume ?: 1f)

    /** Which part of [playParts] is playing (0 when none). */
    fun partIndex(): Int = player?.currentMediaItemIndex ?: 0
}
