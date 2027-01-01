package app.videobrowser.player.player

import kotlin.math.sign
import kotlin.math.roundToLong
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import app.videobrowser.player.R
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRecord
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.util.buzz
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * One video on screen, with its own player, zoom, controls and gestures.
 * The player screen holds one to twelve of these.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
@OptIn(UnstableApi::class)
class VideoTile(context: Context, private val host: Host) : FrameLayout(context) {

    interface Host {
        /** ⏭ Videos are waiting in the queue: a video doesn't play again by itself, the next one comes. */
        fun hasQueue(): Boolean = false
        /** ⏭ The next video in the queue for [tile], taken off it (null: none). */
        fun nextInQueue(tile: VideoTile): VideoRef? = null
        /** ⏭ What plays after this video ends (⚙ When a video ends → Play the next video), or null. */
        fun nextUp(tile: VideoTile): VideoRef? = null
        fun playUpNext(tile: VideoTile, ref: VideoRef) { tile.open(ref) }
        fun tileCount(): Int
        fun isFirst(tile: VideoTile): Boolean
        fun isAudible(tile: VideoTile): Boolean
        fun toggleSound(tile: VideoTile)
        /** A touch somewhere: keep the controls up (bringing them back if they were away). */
        fun onUserActivity()
        /** The controls have dropped away (the pictures grown to fill their tiles). */
        fun controlsAway(): Boolean = false
        /** True once if this touch only woke the controls (so it should not also pause). */
        fun consumeWakeTap(): Boolean
        fun onPlayingChanged()
        fun onBack()
        fun onAdd(tile: VideoTile)
        fun onClose(tile: VideoTile)
        fun onMove(tile: VideoTile)
        fun onSolo(tile: VideoTile)
        fun onClips(tile: VideoTile)
        /** 🎬 The edit tools for a tile playing an edit. */
        fun onEdit(tile: VideoTile) {}
        /** The tile was given something new to play (a video, clips loop, wall clip or edit). */
        fun onModeChanged(tile: VideoTile) {}
        /** Clip wall: when a tile moves on to another clip by itself. */
        fun wallAdvance(): WallAdvance = Prefs.wallAdvance
        /** Clip wall: the clips of [video] the wall plays, in time order. */
        fun wallClipsOf(video: VideoRef): List<ClipRef> = emptyList()
        /** ▦ Is this screen a clip wall? */
        fun onClipWall(): Boolean = false
        fun onFill()
        fun onMore(tile: VideoTile, anchor: View)
        /** Clip wall: the next clip for this tile. */
        fun nextClip(tile: VideoTile): ClipRef?
        /** Screen brightness for this window, 0..1 (swipe on the left half). */
        fun brightness(): Float = 0.5f
        fun setBrightness(level: Float) {}
        /** Media volume and its maximum (swipe on the right half). */
        fun volume(): Pair<Int, Int> = 0 to 0
        fun setVolume(level: Int) {}
        /** The picture's shape is known (for "follow the video" rotation). */
        fun onVideoAspect(tile: VideoTile, aspect: Float) {}
        /** The video just opened in [tile] is ready to play (once per video opened, its length known). */
        fun onVideoReady(tile: VideoTile) {}
        /** 📊 Playback stats are on for this screen. */
        fun showStats(): Boolean = false
        /** ? on the top bar. */
        fun onHelp() {}
        /** May this screen show that video now? (Outside the private area, not one hidden since.) */
        fun mayShow(video: VideoRef): Boolean = true
        /** 🔗 A finger came down on this tile (in sync, it leads from now on). */
        fun onTileTouched(tile: VideoTile) {}
    }

    /** NORMAL: one video. WALL: the clip wall. CLIPS: a video's saved clips (and any queued after it) in a loop. */
    enum class Mode { NORMAL, WALL, CLIPS, EDIT }

    /** An A–B loop over the whole video; [remaining] < 0 repeats until stopped. */
    data class Loop(val start: Long, val end: Long, var remaining: Int, val label: String)

    val player: ExoPlayer
    /** 👆 Told what was just done with fingers (the gesture practice listens). */
    var onGesture: ((Gesture) -> Unit)? = null
    var ref: VideoRef? = null
        private set
    var mode = Mode.NORMAL
        private set
    /**
     * The A–B loop, if any. While one is on, the whole video doesn't repeat by itself (the loop
     * goes round at B, even when B is the very end); off again, ⚙ When a video ends applies.
     */
    var loop: Loop? = null
        private set(v) {
            field = v
            if (mode == Mode.NORMAL) player.repeatMode = if (v == null && Prefs.atEnd == "repeat" && !host.hasQueue()) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }
    /** Clip wall: the clip playing now. */
    var wallClip: ClipRef? = null
        private set
    private val wallItems = HashMap<String, ClipRef>()
    private var wallSerial = 0

    /** Clips loop: one video of the playlist (an id, so a video queued twice is two entries). */
    private data class Entry(val id: Int, val video: VideoRef)
    /** Clips loop: one part of the playlist, and the id of the entry it belongs to. */
    private data class Part(val seg: Segment, val entry: Int)
    private val entries = mutableListOf<Entry>()
    private var entrySerial = 0
    /** Entries counted as viewed in this loop (each video once, however often it comes round). */
    private val viewedEntries = HashSet<Int>()
    /** Clips loop: the videos this tile plays one after another, each as its clips (or whole). */
    val playlist: List<VideoRef> get() = entries.map { it.video }
    /** 📃 Playing a playlist (its name): the same loop, each video whole. Null for a clips loop. */
    var listName: String? = null
        private set
    /** Clips loop: the part playing now. */
    var segment: Segment? = null
        private set
    private var entry = 0
    private val parts = mutableListOf<Part>()
    private val partItems = HashMap<String, Part>()
    private var clipFailures = 0

    /** 🎬 Edit mode: the edit playing, one player item per part, in order. */
    var edit: Edit? = null
        private set
    /** The edit was just made from the video playing and isn't saved yet (it is at the first change). */
    var editDraft = false
        private set
    val editParts: List<EditPart> get() = edit?.parts ?: emptyList()
    /** Videos of the edit counted as viewed since it was opened (each once). */
    private val viewedKeys = HashSet<String>()
    /** Earlier versions of the edit playing, for ↩ Undo (the newest last). */
    private val editHistory = ArrayDeque<Edit>()

    /** Clips loop: the parts in the order they play (what "Save this loop as an edit" keeps). */
    val loopSegments: List<Segment> get() = parts.map { it.seg }

    private val viewport = FrameLayout(context)
    private val fadeShade = View(context)
    /** 💬 Subtitles: the video's own, or a subtitle file's. Above the picture, so zooming leaves them readable. */
    private val subtitleView = SubtitleView(context)
    private var shownCues: List<Cue> = emptyList()
    /** A subtitle file showing on this video instead of its own subtitles, and which video it belongs to. */
    private var ext: SubtitleFiles.Track? = null
    private var extUri: String? = null
    private var extName: String? = null
    private var extFor: String? = null
    private var extShiftMs = 0L
    /** Which subtitle choice is the latest: a file read that finishes after a newer choice is dropped. */
    private var subsChoice = 0
    private val texture = TextureView(context)
    val zoom = ZoomState()
    /** Zoomed in by hand (pinched, or double-tapped) on this wall clip: a sideways drag pans it instead of skipping (a clip's own saved zoom doesn't count). */
    private var pinchedHere = false
    /** 👉 Sideways swipes that skipped on (for tests: the next clip can be the same one again when there's only it). */
    internal var skips = 0
    private var aspect = 16f / 9f
    private var aspectKnown = false

    /** The picture's shape as shown (turned, forced shape), width / height; 0 before the video says. */
    fun shownAspect(): Float = if (!aspectKnown) 0f else LookMath.aspect(aspect, look) ?: aspect

    /* ---------- 🎯 auto-framing (experimental) ---------- */

    private var framer: AutoFramer? = null
    /** Where the view is headed (the picture point for the tile's middle, 0..1). */
    private var aimX = 0.5f
    private var aimY = 0.5f

    /**
     * 🎯 The picture fills the tile and the view follows the action: faces, else what moves.
     * Pinching or moving the picture by hand turns it off. Videos on the phone only (a PC video
     * just fills the tile, centred).
     */
    var autoFrame = false
        set(v) {
            if (field == v || (v && released)) return
            field = v
            removeCallbacks(frameTick); removeCallbacks(frameLook)
            framer?.release(); framer = null
            if (v) {
                framer = AutoFramer(context) { spot ->
                    // A turned or mirrored picture keeps to its middle: the spot is in the file's own picture.
                    if (look.isPlain) { aimX = FocusMath.aim(aimX, spot.x, spot.sure); aimY = FocusMath.aim(aimY, spot.y, spot.sure) }
                }
                aimX = 0.5f; aimY = 0.5f
                post(frameTick); post(frameLook)
            }
            host.onModeChanged(this)
        }

    private val frameLook: Runnable = object : Runnable {
        override fun run() {
            if (!autoFrame || released) return
            val r = ref
            if (r != null && r.onPhone && player.isPlaying) framer?.look(r.uri, videoTime())
            postDelayed(this, LOOK_MS)
        }
    }

    private val frameTick: Runnable = object : Runnable {
        override fun run() {
            if (!autoFrame || released) return
            val shape = shownAspect().takeIf { it > 0f } ?: aspect
            val k = ZoomState.coverRatio(width, height, shape).coerceIn(1f, zoom.maxK)
            val (ck, cx, cy) = zoom.normalized()
            zoom.applyNormalized(FocusMath.glide(ck, k, 0.15f), FocusMath.glide(cx, aimX), FocusMath.glide(cy, aimY))
            pendingZoom = null
            applyZoom()
            postDelayed(this, 33)
        }
    }
    /** 🖼 How the picture of the video showing is shown (remembered per video). */
    var look = Look()
        private set
    /** The picture's box as it shows (turned), at fit or fill, before zooming. */
    private var boxW = 0
    private var boxH = 0
    /** A saved framing to start at (a clip's, an edit part's), once the picture's size is known. */
    private var pendingZoom: Zoom? = null
        set(v) { field = v; chosen = null }
    /**
     * Where the picture was moved or zoomed to by hand (as [ZoomState.normalized]). Kept while the
     * picture can't show it (the controls back, and the picture fitted to the tile again), so it
     * goes back there when it can.
     */
    private var chosen: Triple<Float, Float, Float>? = null

    private val topBar = LinearLayout(context)
    private val bottomBar = LinearLayout(context)
    private val title: TextView
    private val zoomLabel: TextView
    private val favButton: ImageView
    private val backButton: ImageView
    private val helpButton: View
    private val playButton: ImageView
    private val soundButton: ImageView
    private val nextButton: ImageView
    private val prevButton: ImageView
    /** ▦ The wall's own big ▶ and ⏭ (spread across a small tile; the bar's own stay at its start elsewhere). */
    private var wallPlay: ImageView? = null
    private fun wallPlayButton(): ImageView = wallPlay ?: context.iconButton(R.drawable.ic_pause, "Play or pause") { togglePlay() }.named("tile:wallplay").also { wallPlay = it }
    private val wallPrevButton: ImageView by lazy { context.iconButton(R.drawable.ic_prev, "Clip before") { previous() }.named("tile:wallprev") }
    private val wallNextButton: ImageView by lazy { context.iconButton(R.drawable.ic_next, "Next clip") { next() }.named("tile:wallnext") }
    private fun paintWallPlay(playing: Boolean = player.playWhenReady) {
        wallPlay?.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        wallPlay?.contentDescription = if (playing) "Pause" else "Play"
    }
    private val jumpBack: ImageView
    private val jumpAhead: ImageView
    private val time: TextView
    private val seek = FineSeekBar(context)
    /** 🎯 A picture of where the seek bar is dragged, with the time. */
    private val scrubPreview = ScrubPreview(context)
    /** 🎯 One frame back / ahead (while paused; holding: a second). */
    private lateinit var frameBack: TextView
    private lateinit var frameAhead: TextView
    private val buttonsRow = LinearLayout(context)
    private val compactSlot = LinearLayout(context)
    /** A narrow tile (four on an upright phone): how far along, as a thin line where the seek bar has no room. */
    private val thinLine = android.widget.ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    /** A narrow tile: its bar holds ▶, 🔊, ✕ and ⋯ (and jumps below) instead of a seek bar too short to use. */
    private var narrow = false

    private fun showAt(progress: Int) {
        seek.progress = progress
        if (narrow) thinLine.progress = progress
    }
    private val bubble: TextView
    /** ⏩ The double-tap jump's ripple on the tapped side. */
    private val ripple = JumpRipple(context)
    private val loopChip: TextView
    private val message: TextView
    private val buffering = ProgressBar(context)

    private var seeking = false
    private var lastSeekAt = 0L
    private var controlsShown = true
    private var compact = false
    /** Controls have dropped away: the picture grows to fill the tile. */
    private var idle = false
    private var animating = false

    // Gestures
    private val scale = ScaleGestureDetector(context, ScaleListener())
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f; private var downY = 0f; private var downT = 0L
    private var lastX = 0f; private var lastY = 0f
    private var moved = false; private var multi = false
    /**
     * This touch began with the controls away, on a picture that's cut off: a drag moves the
     * picture, and the controls stay away (bringing them back shrinks the picture). Anything else
     * (a tap, a hold, a swipe) brings them back.
     */
    private var wakeLater = false
    private var pendingTap: Runnable? = null
    private var lastTapT = 0L; private var lastTapX = 0f; private var lastTapY = 0f
    private val skipRun = SkipRun()
    private val hideBubble = Runnable { bubble.visibility = GONE }

    /** A one-finger drag: moving a zoomed picture, or a swipe gesture (⚙ Settings → Gestures). */
    private enum class Drag { NONE, PAN, SEEK, BRIGHTNESS, VOLUME, SKIP }
    private var drag = Drag.NONE
    private var dragStartPos = 0L
    private var dragTarget = -1L
    private var dragStartLevel = 0f
    private var dragStartVolume = 0
    private var dragStartBoost = 100

    /** Touch and hold: plays fast until the finger lifts. */
    private var holding = false
    /** 👉 How far a sideways swipe on a wall tile has gone (left: on; right: back), and whether there's a clip to go back to. */
    private var skipDx = 0f
    private var skipHasBefore = false
    private var speedBeforeHold = 1f
    private val startHold = Runnable {
        if (released || moved || multi || Prefs.holdSpeed <= 0f || !player.playWhenReady) return@Runnable
        holding = true
        cancelPendingTap()
        speedBeforeHold = player.playbackParameters.speed
        player.setPlaybackSpeed(Prefs.holdSpeed)
        showBubble("${Format.speed(Prefs.holdSpeed)} ▶▶", Gravity.CENTER, keep = true)
        onGesture?.invoke(Gesture.HOLD)
    }

    // 📊 Playback stats
    private val stats: TextView
    private var videoDecoder = ""
    private var videoDecoderKind = ""

    // Bookkeeping
    private var playStartedAt = 0L
    private var lastPosSave = 0L
    private var countedView = false

    init {
        setBackgroundColor(Color.BLACK)
        clipChildren = true

        // ⚙ Video decoding: hardware first (Android's order), hardware only, or software first.
        val decoders = MediaCodecSelector { mime, secure, tunneling ->
            DecoderOrder.order(MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling), Prefs.decoder, MimeTypes.isVideo(mime)) { it.softwareOnly }
        }
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true).setMediaCodecSelector(decoders)
        // 🧠 Its read-ahead is a share of one budget for all the videos on screen.
        BufferBudget.join()
        player = ExoPlayer.Builder(context, renderers)
            .setLoadControl(BufferBudget.loadControl())
            // 🖥 A video kept only on the PC is read from there; everything else as before.
            .setMediaSourceFactory(app.videobrowser.player.data.MediaOpener.mediaSourceFactory(context))
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.setVideoTextureView(texture)
        player.addListener(PlayerEvents())
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                droppedTotal += droppedFrames
            }
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                videoDecoder = decoderName
                val mime = player.videoFormat?.sampleMimeType
                videoDecoderKind = runCatching {
                    MediaCodecUtil.getDecoderInfos(mime ?: "", false, false).firstOrNull { it.name == decoderName }
                        ?.let { if (it.softwareOnly) "software" else if (it.hardwareAccelerated) "hardware" else "" } ?: ""
                }.getOrDefault("")
            }
        })
        zoom.maxK = Prefs.maxZoom

        viewport.clipChildren = true
        viewport.addView(texture, flp(MATCH, MATCH, Gravity.CENTER))
        viewport.setOnTouchListener { _, e -> onViewportTouch(e) }
        addView(viewport, flp(MATCH, MATCH))
        // 🌗 Darkens the picture as an edit fades from one part to the next.
        addView(fadeShade.apply { setBackgroundColor(Color.BLACK); alpha = 0f; isClickable = false; named("tile:fade") }, flp(MATCH, MATCH))
        applySubtitleStyle()
        addView(subtitleView, flp(MATCH, MATCH))

        buffering.visibility = GONE
        addView(buffering, flp(dp(44), dp(44), Gravity.CENTER))

        message = context.text("", 14f, R.color.text).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setBackgroundResource(R.drawable.badge_bg)
            visibility = GONE
        }
        addView(message, flp(WRAP, WRAP, Gravity.CENTER).apply { setMargins(dp(16), 0, dp(16), 0) })

        addView(ripple, flp(MATCH, MATCH))
        bubble = context.text("", 20f, R.color.text, bold = true).apply {
            setBackgroundResource(R.drawable.bubble_bg)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = GONE
        }
        addView(bubble, flp(WRAP, WRAP, Gravity.CENTER_VERTICAL or Gravity.START))

        stats = context.text("", 11f, R.color.text).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundResource(R.drawable.badge_bg)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = GONE
        }
        addView(stats, flp(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(56), dp(8), 0) })

        // Top bar: back (first tile), title, zoom, favorite
        backButton = context.iconButton(R.drawable.ic_back, "Back") { host.onBack() }
        title = context.text("", 14f, R.color.text, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        zoomLabel = context.barButton("1×", "Reset the zoom") { resetZoom() }.apply { textSize = 13f }
        favButton = context.iconButton(R.drawable.ic_fav_border, "Favorite") { toggleFav() }
        // ? on the first video: what the buttons do.
        helpButton = context.iconButton(R.drawable.ic_help, "What the buttons do") { host.onHelp() }.named("tile:help")
        topBar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bar_bg_top)
            setPadding(dp(4), dp(2), dp(4), dp(10))
            addView(backButton)
            addView(title, lp(0, WRAP, 1f).apply { marginStart = dp(8) })
            addView(zoomLabel)
            addView(helpButton)
            addView(favButton)
        }
        addView(topBar, flp(MATCH, WRAP, Gravity.TOP))

        loopChip = context.text("", 13f, R.color.text, bold = true).apply {
            setBackgroundResource(R.drawable.bubble_bg)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = GONE
            setOnClickListener { stopLoop() }
            contentDescription = "Stop the loop"
        }

        // Bottom bar: play, seek, time; then the buttons
        playButton = context.iconButton(R.drawable.ic_pause, "Play or pause") { togglePlay() }
        soundButton = context.iconButton(R.drawable.ic_volume, "Sound on this video") { host.toggleSound(this) }
        nextButton = context.iconButton(R.drawable.ic_next, "Next clip") { next() }.apply { visibility = GONE }
        prevButton = context.iconButton(R.drawable.ic_prev, "Clip before") { previous() }.apply { visibility = GONE; named("tile:prev") }
        jumpBack = context.iconButton(R.drawable.ic_rewind, "Jump back") { seekBy(-backSecs() * 1000L) }.apply { visibility = GONE }
        jumpAhead = context.iconButton(R.drawable.ic_forward, "Jump ahead") { seekBy(fwdSecs() * 1000L) }.apply { visibility = GONE }
        time = context.text("0:00", 12f, R.color.text).apply {
            setShadowLayer(3f, 0f, 1f, Color.BLACK)
            // Tap: the length, or the time left.
            setOnClickListener { Prefs.showRemaining = !Prefs.showRemaining; tick() }
            contentDescription = "Time; tap to show the time left"
        }
        seek.max = SEEK_MAX
        seek.progressTintList = ColorStateList.valueOf(context.color(R.color.accent))
        seek.thumbTintList = ColorStateList.valueOf(context.color(R.color.accent))
        seek.setOnSeekBarChangeListener(SeekEvents())
        seek.onFineness = { scrubPreview.fineness(it) }
        frameBack = context.barButton("◀|", "Back one frame (hold: back a second)") { stepFrames(-1) }.apply {
            setOnLongClickListener { stepFrames(-framesPerSecond()); true }
            named("tile:frameback")
        }
        frameAhead = context.barButton("|▶", "Ahead one frame (hold: ahead a second)") { stepFrames(1) }.apply {
            setOnLongClickListener { stepFrames(framesPerSecond()); true }
            named("tile:frameahead")
        }
        compactSlot.orientation = LinearLayout.HORIZONTAL

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(jumpBack)
            addView(prevButton)
            addView(playButton)
            addView(jumpAhead)
            addView(nextButton)
            addView(frameBack)
            addView(frameAhead)
            addView(seek, lp(0, WRAP, 1f))
            addView(time)
            addView(compactSlot)
        }
        buttonsRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bottomBar.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bar_bg)
            setPadding(dp(4), dp(14), dp(4), dp(2))
            addView(loopChip, lp(WRAP, WRAP).apply { marginStart = dp(8); bottomMargin = dp(4) })
            thinLine.max = SEEK_MAX
            thinLine.progressTintList = ColorStateList.valueOf(context.color(R.color.accent))
            thinLine.visibility = GONE
            addView(thinLine, lp(MATCH, dp(3)).apply { marginStart = dp(6); marginEnd = dp(6) })
            addView(row1, lp(MATCH, WRAP))
            addView(buttonsRow, lp(MATCH, WRAP))
        }
        addView(bottomBar, flp(MATCH, WRAP, Gravity.BOTTOM))
        addView(scrubPreview, flp(WRAP, WRAP, Gravity.BOTTOM or Gravity.START))
        buildButtons()
    }

    /* ---------- opening ---------- */

    /** Plays a whole video, from where it was left (unless [startMs] says otherwise). */
    /** How many times this tile has been given something to play, so late answers for an older one can be ignored. */
    var opens = 0
        private set

    /** Whether [Host.onVideoReady] was called for the video open now. */
    private var readyTold = false

    fun open(ref: VideoRef, startMs: Long = -1, loopSpec: Loop? = null) {
        ripple.hide()
        dropUpNext()
        opens++
        // ⏭ An offer made for the video before (skip its intro) doesn't carry over.
        dropOfferNow()
        readyTold = false
        saveProgress()
        // The old video's watch time goes to the old video, before the tile switches.
        addPlayTime(SystemClock.elapsedRealtime())
        this.ref = ref
        partVolume = 1f
        mode = Mode.NORMAL
        leftWall()
        cancelDecoderRetry(); freshDecoder()
        clearClipsLoop()
        // ⚙ When a video ends: stop, or play it again (unless ⏭ others are waiting in the queue).
        player.repeatMode = if (Prefs.atEnd == "repeat" && !host.hasQueue()) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        startSettings()
        wallClip = null
        loop = loopSpec
        countedView = false
        message.visibility = GONE
        title.text = ref.name
        val start = when {
            loopSpec != null -> loopSpec.start
            startMs >= 0 -> startMs
            Prefs.resume -> Store.position(ref.key)
            else -> 0L
        }
        player.setMediaItem(MediaItem.Builder().setUri(Uri.parse(ref.uri)).setMediaMetadata(titled(ref)).build(), start)
        player.prepare()
        player.playWhenReady = true
        // ⏮ Picked up where it was left: Start over is offered once it's ready.
        resumedAt = if (loopSpec == null && startMs < 0 && start >= START_OVER_MIN_MS) start else -1
        pendingZoom = null
        zoom.reset(); applyZoom()
        paintLoop(); paintFav(); paintSound(); buildButtons()
        syncSubtitles()
        host.onModeChanged(this)
    }

    /**
     * Clip wall: plays clips one after another, asking the host for each next one. [goingOn]: after
     * a clip that couldn't play; the tile keeps the clips it came through and 🎞 its own video.
     */
    fun openWall(first: ClipRef, goingOn: Boolean = false) {
        if (!goingOn) { sameVideo = false; trail.clear() }
        opens++
        saveProgress()
        addPlayTime(SystemClock.elapsedRealtime())
        mode = Mode.WALL
        pinned = false
        cancelDecoderRetry(); freshDecoder()
        clearClipsLoop()
        loop = null
        wallItems.clear()
        startSettings()
        message.visibility = GONE
        player.setMediaItem(wallItem(first))
        player.prepare()
        player.playWhenReady = true
        showWallClip(first)
        paintLoop(); paintFav(); paintSound(); buildButtons()
        newWallClip()
        host.onModeChanged(this)
    }

    /**
     * Queues the clip after this one, a moment later: the player reports a new clip at once (even
     * while the wall is still giving the other tiles their first clips), and the choice has to
     * see every tile to avoid the videos they show or are about to show.
     */
    private var released = false

    /** After a clip fails, the wall moves on a moment later (cancelled if playback is paused meanwhile). */
    private val recoverWall = Runnable {
        if (!released && mode == Mode.WALL && player.playWhenReady) {
            // 🎞 None of its video's clips play: the tile goes on to other videos.
            if (sameVideo && ++wallFailures >= (wallClip?.let { host.wallClipsOf(it.video).size } ?: 0)) sameVideo = false
            // What was queued behind the clip that failed (the one ⏮ came from, say) still comes first.
            val queued = dropQueued()
            if (!sameVideo) trail.putAhead(queued)
            comingClip()?.let { openWall(it, goingOn = true) }
        }
    }
    private var wallFailures = 0

    /**
     * A decoder that couldn't start is tried again a moment later (twice at most): with several
     * videos starting together, another one's decoder is often just being freed. One that fails
     * while playing (the phone took it back for a moment, or it hiccuped with several playing) is
     * tried again from where it was, twice at most for the same place: a failure well on from the
     * last one starts afresh, so a damaged file still ends in its message rather than going round.
     */
    private var decoderRetries = 0
    private var decodeRetries = 0
    private var lastDecodeFailMs = -1L
    private var retryingAfter: PlaybackException? = null

    /** A new video: no tries used yet. */
    private fun freshDecoder() {
        decoderRetries = 0
        decodeRetries = 0
        lastDecodeFailMs = -1L
    }
    private val retryDecoder = Runnable {
        retryingAfter = null
        if (!released && player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    private fun cancelDecoderRetry() {
        removeCallbacks(retryDecoder)
        retryingAfter = null
    }

    /** ⏮ The clips this tile came through, and those it went back from. */
    private val trail = WallTrail<ClipRef>()
    /** How many times the clip showing has started, and how long it has played (while not 📌 pinned). */
    private var wallPlays = 1
    private var wallPlayedMs = 0L
    private var pacedAt = 0L
    /** The player item gone back to with ⏮: the clip it came from waits ahead, not behind. */
    private var backItem: String? = null

    /** Clip wall: the clip playing now is on its last play, the next one comes when it ends. */
    private fun onLastPlay() = !pinned && host.wallAdvance().lastPlay(wallPlays)

    private val queueNext = Runnable {
        if (!released && mode == Mode.WALL && onLastPlay() && !player.hasNextMediaItem()) comingClip()?.let { player.addMediaItem(wallItem(it)) }
    }

    /** The clip starts once more (also called by tests, where nothing really plays). */
    internal fun wallClipAgain() {
        wallPlays++
        paceWall()
    }

    private fun newWallClip() {
        wallPlays = 1
        wallPlayedMs = 0
        paceWall()
    }

    /** Clip wall: the clip repeats, or plays out with the next one ready behind it. */
    private fun paceWall() {
        if (mode != Mode.WALL) return
        val last = onLastPlay()
        player.repeatMode = if (last) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        if (last) queueNextSoon()
    }

    /** ⏱ When tiles move on by themselves was changed: counted from now (the play under way is the first). */
    fun wallAdvanceChanged() {
        wallPlays = 1
        wallPlayedMs = 0
        paceWall()
    }

    /** ⏱ After so many seconds of playing, another clip. Not under a finger, and not while paused or 📌 pinned. */
    private fun paceTick() {
        val now = SystemClock.elapsedRealtime()
        val since = now - pacedAt
        pacedAt = now
        if (mode != Mode.WALL || pinned || !player.isPlaying) return
        val secs = host.wallAdvance().secs
        if (secs > 0) wallPlayed(since.coerceIn(0, 1_000), secs)
    }

    /** Also called by tests, where nothing really plays. */
    internal fun wallPlayed(ms: Long, secs: Int) {
        wallPlayedMs += ms
        if (wallPlayedMs < secs * 1000L || seeking || holding || drag != Drag.NONE) return
        wallPlayedMs = 0
        if (!player.hasNextMediaItem()) {
            // The only clip there is goes on round and round, not back to its start half way.
            val c = comingClip()?.takeIf { it.video.key != wallClip?.video?.key || it.clip.id != wallClip?.clip?.id } ?: return
            player.addMediaItem(wallItem(c))
        }
        wallNext()
    }

    /**
     * 📌 A pinned wall tile keeps its clip, round and round: it doesn't move on by itself, and
     * showing another category or playlist leaves it as it is (⏭ or a swipe still moves it on).
     */
    var pinned = false
        set(v) {
            if (mode != Mode.WALL && v) return
            field = v
            if (mode == Mode.WALL) {
                wallPlays = 1
                wallPlayedMs = 0
                paceWall()
                wallClip?.let { title.text = wallTitle(it) }
            }
        }

    /** 🎞 A wall tile that stays with its video: ⏮ and ⏭ (and moving on by itself) step through that video's clips. */
    var sameVideo = false
        set(v) {
            if (field == v || (mode != Mode.WALL && v)) return
            field = v
            if (mode == Mode.WALL) {
                // The clip queued was chosen the other way.
                val queued = dropQueued()
                if (v) trail.putAhead(queued)
                paceWall()
                wallClip?.let { title.text = wallTitle(it) }
            }
        }

    /** The tile plays something else than the wall's clips now: 📌 and 🎞, only shown and changed there, end with it. */
    private fun leftWall() {
        pinned = false
        sameVideo = false
    }

    private fun wallTitle(c: ClipRef) = (if (pinned) "📌 " else "") + (if (sameVideo) "🎞 " else "") + ClipNames.shown(c.video, c.clip)

    private fun queueNextSoon() {
        removeCallbacks(queueNext)
        post(queueNext)
    }

    /** [c] as it's saved now (its times may have changed since the tile showed it), or null: deleted, or switched off. */
    private fun clipNow(c: ClipRef): ClipRef? = Store.loopableClips(c.video.key).firstOrNull { it.id == c.clip.id }?.let { ClipRef(c.video, it) }

    private fun mayShowClip(c: ClipRef) = host.mayShow(c.video) && clipNow(c) != null

    /** 🎞 The clip one step ([by]: 1 or -1) from the one showing, among its video's clips on the wall. */
    private fun clipBeside(by: Int): ClipRef? {
        val now = wallClip ?: return null
        val own = host.wallClipsOf(now.video)
        return own.getOrNull(ClipSteps.beside(own.size, own.indexOfFirst { it.clip.id == now.clip.id }, by))
    }

    /** The clip that comes after this one: its video's next (🎞), one gone back from with ⏮, or a new one from the wall. */
    private fun comingClip(): ClipRef? {
        if (sameVideo) clipBeside(1)?.let { return it }
        trail.refresh(::clipNow)
        return trail.nextAhead(::mayShowClip) ?: host.nextClip(this)
    }

    /** The clips queued after the one showing are taken off the player. */
    private fun dropQueued(): List<ClipRef> {
        val from = player.currentMediaItemIndex + 1
        if (mode != Mode.WALL || from >= player.mediaItemCount) return emptyList()
        val out = (from until player.mediaItemCount).mapNotNull { wallItems.remove(player.getMediaItemAt(it).mediaId) }
        player.removeMediaItems(from, player.mediaItemCount)
        return out
    }

    /** Clip wall: [c] shows now, in place of whatever was queued. */
    private fun goToClip(c: ClipRef, back: Boolean) {
        dropQueued()
        val item = wallItem(c)
        if (back) backItem = item.mediaId
        player.addMediaItem(item)
        player.seekToNextMediaItem()
        stepped()
    }

    /** ⏮ ⏭ was used: a clip that couldn't play doesn't move the tile on again a moment later. */
    private fun stepped() {
        removeCallbacks(recoverWall)
        removeCallbacks(recoverClips)
        if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
            message.visibility = GONE
            player.prepare()
        }
    }

    /**
     * ▤ Clip wall: [c], picked by hand. ⏮ goes back to the clip showing now. What was to come next
     * comes after it, unless the wall [goesOnFrom] the clip picked (one played in order).
     */
    fun playWallClip(c: ClipRef, goesOnFrom: Boolean = false) {
        if (mode != Mode.WALL || wallClip == null) { openWall(c); return }
        if (goesOnFrom) trail.dropAhead() else if (!sameVideo) trail.putAhead(listOfNotNull(upcomingClip()))
        goToClip(c, back = false)
    }

    /** ▦ The wall shows something else from now on: this (📌 pinned) tile's ⏮ and ⏭ no longer lead back to what it showed before. */
    fun forgetWallTrail() {
        dropQueued()
        trail.clear()
        // 🎞 Its video has no clips on the wall as it is now: nothing to step through.
        if (sameVideo && wallClip?.let { host.wallClipsOf(it.video).isEmpty() } != false) sameVideo = false
        paceWall()
    }

    /** Clip wall: the clip queued to play next in this tile, if any. */
    fun upcomingClip(): ClipRef? {
        if (mode != Mode.WALL || !player.hasNextMediaItem()) return null
        return wallItems[player.getMediaItemAt(player.currentMediaItemIndex + 1).mediaId]
    }

    private fun wallItem(c: ClipRef): MediaItem {
        val id = "w${wallSerial++}"
        wallItems[id] = c
        return MediaItem.Builder()
            .setUri(Uri.parse(c.video.uri))
            .setMediaId(id)
            .setMediaMetadata(titled(c.video))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(c.clip.start)
                    .setEndPositionMs(maxOf(c.clip.end, c.clip.start + 200))
                    .build(),
            )
            .build()
    }

    /**
     * ✏ [old] was renamed to [now]: everything this tile keeps of it follows (the edit, its undo
     * steps, the clips playlist, the wall's queued clips). If its file moved (a private video's),
     * the queued items are pointed at the new file, so the next ones still open.
     */
    fun renamed(old: VideoRef, now: VideoRef) {
        fun hit(v: VideoRef) = v.key == old.key || v.uri == old.uri
        val moved = old.uri != now.uri
        when (mode) {
            Mode.EDIT -> edit?.let { e ->
                val history = editHistory.map { h -> h.copy(parts = h.parts.map { if (hit(it.video)) it.copy(video = now) else it }) }
                editHistory.clear()
                editHistory.addAll(history)
                if (e.parts.any { hit(it.video) }) {
                    val fixed = e.copy(parts = e.parts.map { if (hit(it.video)) it.copy(video = now) else it })
                    if (moved) {
                        val m = editMark()
                        loadEdit(fixed, EditPlan.timeAt(fixed.parts, m.index, m.at - fixed.parts[m.index].start), play = player.playWhenReady)
                    } else edit = fixed
                }
            }
            Mode.CLIPS -> {
                entries.replaceAll { if (hit(it.video)) it.copy(video = now) else it }
                parts.replaceAll { if (hit(it.seg.video)) it.copy(seg = it.seg.copy(video = now)) else it }
                for (k in partItems.keys.toList()) partItems[k]?.let { p -> if (hit(p.seg.video)) partItems[k] = p.copy(seg = p.seg.copy(video = now)) }
                segment = segment?.let { if (hit(it.video)) it.copy(video = now) else it }
                if (moved) repoint(old.uri) { id -> partItems[id]?.let { partItem(it) } }
            }
            Mode.WALL -> {
                for (k in wallItems.keys.toList()) wallItems[k]?.let { c -> if (hit(c.video)) wallItems[k] = ClipRef(now, c.clip) }
                wallClip = wallClip?.let { if (hit(it.video)) ClipRef(now, it.clip) else it }
                trail.replace { if (hit(it.video)) ClipRef(now, it.clip) else it }
                if (moved) repoint(old.uri) { id -> wallItems[id]?.let { wallItem(it) } }
            }
            // The whole video, moved (a video VB Player made, renamed): its source follows it, at the same place.
            Mode.NORMAL -> if (moved) repoint(old.uri) { _ -> player.currentMediaItem?.buildUpon()?.setUri(now.uri)?.build() }
        }
        if (ref?.let { hit(it) } == true) {
            ref = now
            if (mode == Mode.NORMAL) title.text = now.name
        }
    }

    /** Player items still reading [oldUri] are swapped for ones at the new address (the one playing goes on from where it was). */
    private fun repoint(oldUri: String, rebuild: (String) -> MediaItem?) {
        for (i in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(i)
            if (item.localConfiguration?.uri?.toString() != oldUri) continue
            val fresh = rebuild(item.mediaId) ?: continue
            if (i == player.currentMediaItemIndex) {
                val at = player.currentPosition
                player.replaceMediaItem(i, fresh)
                player.seekTo(i, at)
            } else player.replaceMediaItem(i, fresh)
        }
    }

    /**
     * 🗑 Clip wall: videos deleted while it plays. Their queued clips go, and a tile showing one
     * moves on to its next clip. False if it has none to move on to (the deleted video's were the
     * only clips left for it): it must close rather than go on showing the deleted file.
     */
    fun dropWallVideos(keys: Set<String>): Boolean = dropWallClips { it.video.key in keys }

    /** The same for the clips that are [gone] (deleted, or ✕ taken off the wall). */
    fun dropWallClips(gone: (ClipRef) -> Boolean): Boolean {
        if (mode != Mode.WALL) return true
        trail.drop(gone)
        for (i in player.mediaItemCount - 1 downTo 0) {
            if (i == player.currentMediaItemIndex) continue
            val id = player.getMediaItemAt(i).mediaId
            if (wallItems[id]?.let(gone) == true) { player.removeMediaItem(i); wallItems.remove(id) }
        }
        val now = wallClip
        if (now != null && !gone(now)) return true
        // Gone: not a clip to come back to, and 🎞 its video has no clips to step through.
        sameVideo = false
        wallClip = null
        return wallNext()
    }

    private fun showWallClip(c: ClipRef) {
        pinchedHere = false
        // Watch time so far belongs to the clip that just ended; a new interval starts for this one.
        val now = SystemClock.elapsedRealtime()
        addPlayTime(now)
        if (player.isPlaying) playStartedAt = now
        wallClip = c
        ref = c.video
        title.text = wallTitle(c)
        pendingZoom = c.clip.zoom ?: Zoom(1f, 0.5f, 0.5f)
        applyPendingZoom()
        paintFav()
        syncSubtitles()
    }

    /** On to the next clip; false if there is none. */
    fun wallNext(): Boolean {
        if (mode != Mode.WALL) return false
        if (!player.hasNextMediaItem()) comingClip()?.let { player.addMediaItem(wallItem(it)) }
        if (!player.hasNextMediaItem()) return false
        player.seekToNextMediaItem()
        stepped()
        return true
    }

    /* ---------- clips loop: A–B, C–D, ... of each video, round and round ---------- */

    /**
     * Plays [videos] one after another, each as its saved clips (or whole, if it has none), and
     * starts again at the first after the last, until stopped. [fromMs] carries on from that
     * point of the first video (the clip playing there, or the next one).
     */
    fun openClips(videos: List<VideoRef>, fromMs: Long = -1, list: String? = null) {
        // An edit part's own volume (quieter, muted) doesn't follow the tile into clips.
        partVolume = 1f
        if (videos.isEmpty()) return
        opens++
        saveProgress()
        addPlayTime(SystemClock.elapsedRealtime())
        mode = Mode.CLIPS
        leftWall()
        listName = list
        cancelDecoderRetry(); freshDecoder()
        removeCallbacks(recoverClips)
        clipFailures = 0
        loop = null
        wallClip = null
        wallItems.clear()
        countedView = false
        message.visibility = GONE
        clearClipsLoop()
        entries += videos.map { Entry(entrySerial++, it) }
        val items = entries.flatMap { partsOf(it) }.map { partItem(it) }
        val (index, offset) = ClipPlan.startAt(parts.map { it.seg }, fromMs)
        player.repeatMode = Player.REPEAT_MODE_ALL
        startSettings()
        player.setMediaItems(items, index, offset)
        player.prepare()
        player.playWhenReady = true
        showPart(parts[index])
        paintFav(); paintSound(); buildButtons()
        host.onModeChanged(this)
    }

    /** Queues [next] after what this tile plays (its clips, or the whole video); a plain video becomes a loop of both. */
    fun playNext(next: VideoRef) {
        when (mode) {
            Mode.CLIPS -> {
                val e = Entry(entrySerial++, next)
                entries += e
                player.addMediaItems(partsOf(e).map { partItem(it) })
                paintLoop()
            }
            Mode.NORMAL -> {
                val cur = ref
                if (cur == null) open(next) else openClips(listOf(cur, next), fromMs = player.currentPosition)
            }
            Mode.WALL, Mode.EDIT -> Unit
        }
    }

    /** ⏭ The queue changed: a whole video plays again by itself only while nothing waits. */
    fun refreshRepeat() {
        if (mode == Mode.NORMAL && loop == null) player.repeatMode = if (Prefs.atEnd == "repeat" && !host.hasQueue()) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    /** Back to playing the video now showing, whole, from where it is. */
    fun stopClips() {
        if (mode != Mode.CLIPS) return
        val r = ref ?: return
        val at = (segment?.clip?.start ?: 0L) + player.currentPosition
        // Leaving a playlist says nothing about how this video likes to play.
        if (listName == null) Store.setLoopClips(r, false)
        open(r, startMs = at)
    }

    /* ---------- 🎬 edits ---------- */

    /**
     * Plays an edit: its parts one after another as one video, each at its speed and with its
     * framing, from [atMs] into the edit, and round again after the last if the edit loops.
     * A [draft] is an edit just made from the video playing, saved at its first change.
     */
    fun openEdit(e: Edit, atMs: Long = 0, draft: Boolean = false) {
        if (e.parts.isEmpty()) return
        opens++
        saveProgress()
        addPlayTime(SystemClock.elapsedRealtime())
        mode = Mode.EDIT
        leftWall()
        cancelDecoderRetry(); freshDecoder()
        loop = null
        wallClip = null
        wallItems.clear()
        countedView = false
        message.visibility = GONE
        clearClipsLoop()
        startSettings()
        editDraft = draft
        loadEdit(e, atMs, play = true)
        paintSound(); buildButtons()
        host.onModeChanged(this)
    }

    /** (Re)builds the player's list from [e], at [atMs] into it. */
    private fun loadEdit(e: Edit, atMs: Long, play: Boolean) {
        removeCallbacks(recoverClips)
        clipFailures = 0
        edit = e
        partItems.clear()
        val items = e.parts.map { editItem(it) }
        val (index, offset) = EditPlan.locate(e.parts, atMs)
        player.repeatMode = if (e.loop) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
        player.setMediaItems(items, index, offset)
        player.prepare()
        player.playWhenReady = play
        showEditPart(index)
        removeCallbacks(fadeTick)
        if (e.fadeMs > 0 && e.parts.size > 1) post(fadeTick) else paintFade(1f)
    }

    /** 🌗 How loud the fade lets the sound be now (1 away from a change of part). */
    private var fadeVolume = 1f

    /** 🌗 While an edit with fades plays: darker and quieter near each change of part. */
    private val fadeTick = object : Runnable {
        override fun run() {
            val e = edit
            if (released || mode != Mode.EDIT || e == null || e.fadeMs <= 0 || e.parts.size < 2) { paintFade(1f); return }
            val i = editIndex()
            val p = e.parts.getOrNull(i)
            val inPart = editPosition() - EditPlan.startOf(e.parts, i)
            paintFade(if (p == null) 1f else EditPlan.fadeLevel(i, e.parts.size, inPart, EditPlan.playMs(p), e.fadeMs))
            postDelayed(this, 33)
        }
    }

    private fun paintFade(level: Float) {
        fadeShade.alpha = 1f - level
        if (fadeVolume != level) {
            fadeVolume = level
            if (host.isAudible(this)) player.volume = (level * partVolume).coerceIn(0f, 1f)
        }
    }

    /** 🔊 An edit's part playing: how loud it is set (louder than as it is only shows in the saved file). */
    private var partVolume = 1f

    /** ⏭ A one-tap offer over the picture (skip the intro), gone by itself after a few seconds or once taken. */
    private var offerChip: android.widget.TextView? = null
    private val dropOffer = Runnable { offerChip?.visibility = GONE }
    /** Takes the offer away (the tile shows another video now). */
    /** ⏮ Where this video was picked up (or -1): offered once, as ⏮ Start over. */
    private var resumedAt = -1L

    /** ⏮ Offers to start over a video picked up part way, once it's ready. False: nothing to offer. */
    fun offerStartOver(): Boolean {
        // Kept until another video opens or it's taken: told ready twice, it shows again rather than going.
        val at = resumedAt
        val r = ref ?: return false
        if (at < START_OVER_MIN_MS || mode != Mode.NORMAL || loop != null) return false
        val asked = opens
        offer("⏮ Start over (was at ${Format.dur(at)})") {
            if (opens == asked && ref?.key == r.key && mode == Mode.NORMAL) { resumedAt = -1; userSeeked(); player.seekTo(0) }
        }
        return true
    }

    fun dropOfferNow() { removeCallbacks(dropOffer); offerChip?.visibility = GONE }

    fun offer(text: String, onTap: () -> Unit) {
        val c = offerChip ?: context.text("", 14f, R.color.text, bold = true).apply {
            setBackgroundResource(R.drawable.bubble_bg)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            named("tile:offer")
            this@VideoTile.addView(this, flp(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(120); marginEnd = dp(12) })
            offerChip = this
        }
        c.text = text
        c.visibility = VISIBLE
        c.setOnClickListener { removeCallbacks(dropOffer); c.visibility = GONE; onTap() }
        removeCallbacks(dropOffer)
        postDelayed(dropOffer, 10_000)
    }

    /* ⏭ Up next: a card counting down to the next video, with Play now and Cancel. */
    private var upNextCard: LinearLayout? = null
    private var upNextLabel: android.widget.TextView? = null
    private var upNextRef: VideoRef? = null
    private var upNextLeft = 0
    private val upNextTick = object : Runnable {
        override fun run() {
            val r = upNextRef ?: return
            upNextLeft--
            if (upNextLeft <= 0) { playUpNextNow(); return }
            upNextLabel?.text = UpNextMath.label(upNextLeft, r.name)
            postDelayed(this, 1000)
        }
    }

    internal fun showUpNext(r: VideoRef) {
        upNextRef = r
        upNextLeft = UpNextMath.COUNTDOWN_S
        val card = upNextCard ?: LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundResource(R.drawable.bubble_bg)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            named("tile:upNext")
            val label = context.text("", 15f, R.color.text, bold = true).apply { gravity = Gravity.CENTER; maxLines = 3 }
            upNextLabel = label
            addView(label)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
                addView(context.barButton("▶ Play now", "Play the next video now") { playUpNextNow() }.named("tile:upNextPlay"))
                addView(context.barButton("✕ Cancel", "Stay on this video") { dropUpNext() }.named("tile:upNextCancel"))
            })
            this@VideoTile.addView(this, flp(WRAP, WRAP, Gravity.CENTER))
            upNextCard = this
        }
        upNextLabel?.text = UpNextMath.label(upNextLeft, r.name)
        card.visibility = VISIBLE
        card.bringToFront()
        removeCallbacks(upNextTick)
        postDelayed(upNextTick, 1000)
    }

    private fun playUpNextNow() {
        val r = upNextRef ?: return
        dropUpNext()
        // The queue first, also one added during the countdown.
        host.nextInQueue(this)?.let { open(it); return }
        // Asked again: a video added meanwhile, or a list changed since, means it isn't next any more.
        val still = host.nextUp(this)?.takeIf { it.key == r.key } ?: return
        host.playUpNext(this, still)
    }

    /** The video the countdown is aimed at was renamed or moved: it follows. */
    fun upNextMoved(old: VideoRef, now: VideoRef) {
        val r = upNextRef ?: return
        if (r.key == old.key || r.uri == old.uri) { upNextRef = now; upNextLabel?.text = UpNextMath.label(upNextLeft, now.name) }
    }

    /** No next video after all (Cancel, a new video, or this one playing again). */
    fun dropUpNext() {
        removeCallbacks(upNextTick)
        upNextRef = null
        upNextCard?.visibility = GONE
    }

    /** For tests: the Up next card's words, while shown. */
    internal fun upNextText(): String? = upNextLabel?.text?.toString()?.takeIf { upNextCard?.visibility == VISIBLE }

    /** ✂ What's being made of this video (trimming, how far along), or null: a small note over the picture. */
    private var jobNote: android.widget.TextView? = null
    fun setJobNote(text: String?) {
        if (text == null) { jobNote?.visibility = GONE; return }
        val n = jobNote ?: context.text("", 12f, R.color.text, bold = true).apply {
            setBackgroundResource(R.drawable.bubble_bg)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            named("tile:job")
            this@VideoTile.addView(this, flp(WRAP, WRAP, Gravity.TOP or Gravity.END).apply { topMargin = dp(52); marginEnd = dp(8) })
            jobNote = this
        }
        n.text = text
        n.visibility = VISIBLE
    }

    /** 📉 Pictures its decoder has dropped so far (it couldn't keep up). */
    var droppedTotal = 0L
        private set

    /** For tests: as if the decoder had dropped [n] more pictures. */
    fun dropForTest(n: Int) { droppedTotal += n }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) host.onTileTouched(this)
        return super.dispatchTouchEvent(ev)
    }

    /** For tests: how dark the fade has made the picture (0: not at all). */
    fun fadeForTest() = fadeShade.alpha

    /**
     * The edit was changed (a cut, a part moved, a speed…): saves it and plays on from [atMs]
     * into the changed edit, playing or paused as before. False: not saved (already said why).
     */
    fun changeEdit(e: Edit, atMs: Long): Boolean {
        if (mode != Mode.EDIT || e.parts.isEmpty()) return false
        edit?.let { before ->
            editHistory.addLast(before)
            while (editHistory.size > 50) editHistory.removeFirst()
        }
        // Not saved (saving paused): the change is undone here too, history and all.
        val saved = app.videobrowser.player.edits.EditSaves.save(context, e) ?: run { if (edit != null) editHistory.removeLastOrNull(); return false }
        editDraft = false
        loadEdit(saved, atMs, play = player.playWhenReady)
        return true
    }

    fun canUndoEdit() = mode == Mode.EDIT && editHistory.isNotEmpty()

    /** ↩ Takes back the last change to the edit (saved again as it was), staying about where it was. */
    fun undoEdit() {
        if (!canUndoEdit()) return
        // Not the parts of a video hidden since that change: they stay in the private area.
        val then = editHistory.removeLast().let { h -> h.copy(parts = h.parts.filter { host.mayShow(it.video) }) }
        if (then.parts.isEmpty()) return
        val before = app.videobrowser.player.edits.EditSaves.save(context, then) ?: return
        loadEdit(before, editPosition().coerceAtMost(EditPlan.totalMs(before.parts)), play = player.playWhenReady)
    }

    /** Renames the edit (saving it, if it was a draft). */
    fun renameEdit(name: String) {
        val e = edit ?: return
        edit = app.videobrowser.player.edits.EditSaves.save(context, e.copy(name = name)) ?: return
        editDraft = false
        paintLoop()
    }

    /** ⏱ The speed of the part playing now, kept in the edit. */
    fun setPartSpeed(speed: Float) {
        val e = edit ?: return
        val m = editMark()
        val parts = e.parts.toMutableList()
        parts[m.index] = parts[m.index].copy(speed = speed)
        changeEdit(e.copy(parts = parts), EditPlan.timeAt(parts, m.index, m.at - parts[m.index].start))
    }

    private fun editItem(p: EditPart): MediaItem {
        val id = "e${wallSerial++}"
        return MediaItem.Builder().setUri(Uri.parse(p.video.uri)).setMediaId(id).setMediaMetadata(titled(p.video))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(p.start)
                    .setEndPositionMs(maxOf(p.end, p.start + EditPlan.MIN_PART_MS))
                    .build(),
            )
            .build()
    }

    /** The part playing now: its speed and framing, its video's name, sound and ♥. */
    private fun showEditPart(i: Int) {
        val p = editParts.getOrNull(i) ?: return
        val now = SystemClock.elapsedRealtime()
        addPlayTime(now)
        if (player.isPlaying) playStartedAt = now
        ref = p.video
        if (player.playWhenReady) countView()
        title.text = p.video.name
        // Touch and hold keeps playing fast; letting go goes back to this part's speed.
        if (holding) speedBeforeHold = p.speed else player.setPlaybackSpeed(p.speed)
        partVolume = p.volume
        if (host.isAudible(this)) player.volume = (fadeVolume * partVolume).coerceIn(0f, 1f)
        pendingZoom = p.zoom ?: Zoom(1f, 0.5f, 0.5f)
        applyPendingZoom()
        paintFav()
        paintLoop()
        syncSubtitles()
    }

    /** The part playing now (an index into [editParts]). */
    fun editIndex(): Int = player.currentMediaItemIndex.coerceIn(0, (editParts.size - 1).coerceAtLeast(0))

    /** Where the edit is: the part, and the time in that part's video. */
    fun editMark(): EditPlan.Mark {
        val i = editIndex()
        val p = editParts.getOrNull(i) ?: return EditPlan.Mark(0, 0)
        return EditPlan.Mark(i, (p.start + player.currentPosition).coerceIn(p.start, p.end))
    }

    /** How far into the whole edit it is (its own time: parts at their speeds). */
    fun editPosition(): Long = EditPlan.timeAt(editParts, editIndex(), player.currentPosition)

    /** Goes to [m] in the edit, paused there to show the exact frame ([exact]) or playing on. */
    fun seekEdit(m: EditPlan.Mark, exact: Boolean = false) {
        val parts = editParts
        if (parts.isEmpty()) return
        val c = EditPlan.clamp(parts, m)
        if (exact) {
            player.pause()
            player.setSeekParameters(SeekParameters.EXACT)
        }
        player.seekTo(c.index, c.at - parts[c.index].start)
    }

    /** Leaves the edit: plays the video now showing, whole, from where it is. */
    fun stopEdit() {
        if (mode != Mode.EDIT) return
        val m = editMark()
        val p = editParts.getOrNull(m.index) ?: return
        open(p.video, startMs = m.at)
    }

    /** Turns the edit's looping on or off (saved, unless it's a draft). */
    fun setEditLoop(on: Boolean) {
        val e = edit ?: return
        val changed = e.copy(loop = on)
        edit = if (editDraft) changed else (app.videobrowser.player.edits.EditSaves.save(context, changed) ?: return)
        player.repeatMode = if (on) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
    }

    /* ---------- seek bar and jumps: the video's time, or the whole edit's ---------- */

    /** The position the seek bar, swipes and jumps use: in the video, or (an edit) in the whole edit. */
    private fun barPosition(): Long = if (mode == Mode.EDIT) editPosition() else player.currentPosition

    private fun barDuration(): Long = if (mode == Mode.EDIT) EditPlan.totalMs(editParts) else duration()

    /* ---------- 📍 marks ---------- */

    /** Ticks on the bar where this video is marked (playing it whole: the bar is the whole video). */
    internal fun paintMarks() {
        val r = ref
        seek.marks = if (mode == Mode.NORMAL && r != null) MarkMath.shares(Store.marks(r.key), duration()) else FloatArray(0)
        // 🔎 Where the scene catalog found the action and close-ups (videos it has looked through).
        seek.spans = if (mode == Mode.NORMAL && r != null) app.videobrowser.player.catalog.Catalog.stretches(context, r)
            ?.let { app.videobrowser.player.catalog.CatalogMath.spans(it, duration().takeIf { d -> d > 0 } ?: r.durationMs) }.orEmpty() else emptyList()
    }

    /** For tests: the catalog's band under the bar. */
    internal fun spansForTest() = seek.spans

    /** Marks can be made and used: a whole video playing (not a clip loop, an edit or the wall). */
    fun canMark(): Boolean = mode == Mode.NORMAL && ref != null && !ref!!.uri.startsWith("android.resource:")

    /** 📍 Marks the moment playing now; the time, or null if one is that close already. */
    fun markHere(): Long? {
        val r = ref?.takeIf { canMark() } ?: return null
        val at = player.currentPosition
        if (!Store.addMark(r, at)) return null
        paintMarks()
        return at
    }

    /** This video's marks, in time order. */
    fun marks(): List<Long> = ref?.let { Store.marks(it.key) }.orEmpty()

    /** ⏭ / ⏮ to the next or previous mark; false if there's none that way. */
    fun toMark(next: Boolean): Boolean {
        if (!canMark()) return false
        val pos = player.currentPosition
        val to = if (next) MarkMath.next(marks(), pos) else MarkMath.previous(marks(), pos)
        to ?: return false
        seekToMark(to)
        return true
    }

    fun seekToMark(ms: Long) {
        if (!canMark()) return
        userSeeked()
        player.seekTo(ms)
        host.onUserActivity()
    }

    fun deleteMark(ms: Long) {
        val r = ref ?: return
        Store.removeMark(r.key, ms)
        paintMarks()
    }

    private fun seekOnBar(t: Long) {
        if (mode == Mode.EDIT) {
            val (i, o) = EditPlan.locate(editParts, t)
            player.seekTo(i, o)
        } else {
            player.seekTo(t)
        }
    }

    /** ⏭: the next clip on the wall, or the next different part of the clips loop. */
    fun next() {
        when (mode) {
            Mode.WALL -> wallNext()
            Mode.CLIPS -> {
                val n = player.mediaItemCount
                val cur = player.currentMediaItemIndex
                player.seekTo((1 until n).map { (cur + it) % n }.firstOrNull { !sameClip(it, cur) } ?: cur, 0)
                stepped()
            }
            Mode.EDIT -> {
                val i = editIndex()
                when {
                    i + 1 < player.mediaItemCount -> player.seekTo(i + 1, 0)
                    edit?.loop == true -> player.seekTo(0, 0)
                }
            }
            Mode.NORMAL -> Unit
        }
    }

    /** Do two places of the clips loop hold the same clip (one that repeats)? */
    private fun sameClip(a: Int, b: Int): Boolean {
        val p = partItems[player.getMediaItemAt(a).mediaId] ?: return false
        val q = partItems[player.getMediaItemAt(b).mediaId] ?: return false
        return p.entry == q.entry && p.seg.clip?.id == q.seg.clip?.id
    }

    /**
     * ⏮: the clip this wall tile showed before (🎞 its video's clip before), or the clip before in
     * the clips loop. False if there's none: the clip starts again.
     */
    fun previous(): Boolean {
        when (mode) {
            Mode.WALL -> {
                if (!hasPrevious()) { wallPlayedMs = 0; player.seekTo(0); stepped(); return false }
                trail.refresh(::clipNow)
                val c = if (sameVideo) clipBeside(-1) else trail.back(wallClip?.let { clipNow(it) ?: it }, listOfNotNull(upcomingClip()), ::mayShowClip)
                c?.let { goToClip(it, back = !sameVideo) }
                return c != null
            }
            Mode.CLIPS -> {
                val any = hasPrevious()
                player.seekTo(ClipSteps.clipBefore(player.mediaItemCount, player.currentMediaItemIndex, ::sameClip), 0)
                stepped()
                return any
            }
            Mode.EDIT, Mode.NORMAL -> return false
        }
    }

    /** Is there a clip for ⏮ to go to? */
    fun hasPrevious(): Boolean = when (mode) {
        Mode.WALL -> if (sameVideo) clipBeside(-1)?.let { it.clip.id != wallClip?.clip?.id } == true else trail.canGoBack(wallClip, ::mayShowClip)
        Mode.CLIPS -> player.currentMediaItemIndex.let { cur -> (0 until player.mediaItemCount).any { !sameClip(it, cur) } }
        Mode.EDIT, Mode.NORMAL -> false
    }

    /** Settings that apply whenever the tile is given something new: start speed and zoom limit. */
    private fun startSettings() {
        endHold()
        player.setPlaybackSpeed(Prefs.defaultSpeed)
        zoom.maxK = Prefs.maxZoom
        applySubtitleStyle()
        // ⚙ The phone's language for the sound track (when there are several) and, if chosen, subtitles.
        val lang = java.util.Locale.getDefault().language
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(if (Prefs.soundMyLanguage) lang else null)
            .setPreferredTextLanguage(if (Prefs.subsMyLanguage) lang else null)
            .build()
    }

    /** 🎧 What media controls (notification, lock screen) show for a video. */
    private fun titled(r: VideoRef): MediaMetadata =
        MediaMetadata.Builder().setTitle(r.name.substringBeforeLast('.').ifBlank { r.name }).setArtist("VB Player").build()

    /** 🎧 Sound only (in the background): the picture isn't decoded, which saves battery. */
    fun setPictureOff(off: Boolean) {
        val params = player.trackSelectionParameters
        if ((C.TRACK_TYPE_VIDEO in params.disabledTrackTypes) != off) {
            player.trackSelectionParameters = params.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, off).build()
        }
    }

    /* ---------- 🔊 volume boost ---------- */

    /** Louder than the phone's top volume: 100 (no boost) to 200 %. Stays with the tile until changed. */
    var boost = 100
        private set
    private var enhancer: android.media.audiofx.LoudnessEnhancer? = null

    fun setBoost(percent: Int) {
        boost = percent.coerceIn(100, BoostMath.MAX)
        applyBoost()
    }

    /** For tests: whether Android's loudness effect is on for this tile. */
    fun boostActive(): Boolean = runCatching { enhancer?.enabled == true }.getOrDefault(false)

    /** Android's loudness effect on this tile's sound (made when first needed). */
    private fun applyBoost() {
        if (boost <= 100) {
            enhancer?.let { e -> runCatching { e.enabled = false } }
            return
        }
        val session = player.audioSessionId
        if (session == C.AUDIO_SESSION_ID_UNSET) return
        val e = enhancer ?: runCatching { android.media.audiofx.LoudnessEnhancer(session) }.getOrNull()?.also { enhancer = it } ?: return
        runCatching {
            e.setTargetGain(BoostMath.gainMb(boost))
            e.enabled = true
        }
    }

    /* ---------- 🌙 night sound ---------- */

    private var night: android.media.audiofx.AudioEffect? = null

    /** For tests: whether night sound is working on this tile's sound now. */
    fun nightActive(): Boolean = runCatching { night?.enabled == true }.getOrDefault(false)

    /** For tests: why night sound couldn't be made here, if it couldn't. */
    var nightError: String? = null
        private set

    /**
     * 🌙 ⚙ Night sound on (or off) for this tile: Android's dynamics effect (Android 9+) evens the
     * sound out, quiet talking up and loud bangs down, with a limiter so it never clips.
     */
    fun applyNight() {
        if (!Prefs.nightSound || android.os.Build.VERSION.SDK_INT < 28) {
            night?.let { e -> runCatching { e.enabled = false } }
            return
        }
        val session = player.audioSessionId
        if (session == C.AUDIO_SESSION_ID_UNSET) return
        val made = night?.let { Result.success(it) } ?: runCatching { NightSound.make(session) }
        nightError = made.exceptionOrNull()?.let { it.javaClass.simpleName + ": " + it.message }
        val e = made.getOrNull()?.also { night = it } ?: return
        runCatching { e.enabled = true }.onFailure { nightError = "enable: ${it.message}" }
    }

    /* ---------- 💬 subtitles and 🔈 sound tracks ---------- */

    /** ⚙ Subtitle look. */
    private fun applySubtitleStyle() {
        when (Prefs.subsStyle) {
            "system" -> subtitleView.setUserDefaultStyle()
            "box" -> subtitleView.setStyle(CaptionStyleCompat(Color.WHITE, 0xCC000000.toInt(), Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, null))
            "yellow" -> subtitleView.setStyle(CaptionStyleCompat(Color.YELLOW, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
            else -> subtitleView.setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
        }
        placeSubtitles()
    }

    /**
     * Subtitles cover the picture (not the whole tile: upright, the picture is a band across the
     * middle), sized from its height but never too small to read in a small tile, and clear of the
     * controls while they show.
     */
    private fun placeSubtitles() {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return
        val sw = if (boxW > 0) minOf(boxW, w) else w
        val sh = if (boxH > 0) minOf(boxH, h) else h
        val lpS = subtitleView.layoutParams as LayoutParams
        if (lpS.width != sw || lpS.height != sh || lpS.gravity != Gravity.CENTER) {
            lpS.width = sw; lpS.height = sh; lpS.gravity = Gravity.CENTER
            subtitleView.layoutParams = lpS
        }
        if (Prefs.subsStyle == "system") {
            subtitleView.setUserDefaultTextSize()
        } else {
            val least = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
            val size = maxOf(sh * SubtitleView.DEFAULT_TEXT_SIZE_FRACTION, least) * Prefs.subsSize
            subtitleView.setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size)
        }
        // Where the controls start, while they show: lines that would be under them move up.
        val barTop = if (controlsShown) h - barRoom - (bottomBar.height.takeIf { it > 0 } ?: dp(96)) else h
        val pictureBottom = (h + sh) / 2f
        val under = (pictureBottom - barTop).coerceAtLeast(0f)
        subtitleView.setBottomPaddingFraction(maxOf(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION, (under + dp(6)) / sh))
    }

    private fun showCues(cues: List<Cue>) {
        if (cues == shownCues) return
        shownCues = cues
        subtitleView.setCues(cues)
    }

    /** Where the video showing is, in its own time (a clip or part is a stretch of it). */
    fun videoTime(): Long = when (mode) {
        Mode.NORMAL -> player.currentPosition
        Mode.CLIPS -> (segment?.clip?.start ?: 0L) + player.currentPosition
        Mode.EDIT -> editMark().at
        Mode.WALL -> (wallClip?.clip?.start ?: 0L) + player.currentPosition
    }

    /** A subtitle file's lines, shown at the video's time plus the file's shift. */
    private val subsTick = object : Runnable {
        override fun run() {
            val e = ext ?: return
            val here = ref?.key == extFor
            showCues(if (here) e.at((videoTime() - extShiftMs) * 1000) else emptyList())
            postDelayed(this, 80)
        }
    }

    private fun setTextTracksOff(off: Boolean) {
        val params = player.trackSelectionParameters
        if ((C.TRACK_TYPE_TEXT in params.disabledTrackTypes) != off) {
            player.trackSelectionParameters = params.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, off).build()
        }
    }

    private fun setExternal(track: SubtitleFiles.Track?, uri: String?, key: String?, name: String? = null) {
        ext = track
        extUri = uri
        extName = name
        extFor = key
        removeCallbacks(subsTick)
        // While a file's subtitles show, the video's own stay off (they would overlap).
        if (track != null) {
            setTextTracksOff(true)
            post(subsTick)
        } else {
            showCues(emptyList())
        }
    }

    /** 🖼 Shows the picture this way, remembered for the video. */
    fun setLook(l: Look) {
        look = l
        ref?.let { Store.setLook(it, l) }
        refit()
        LookMath.aspect(aspect, look)?.let { host.onVideoAspect(this, it) }
    }

    /** The subtitles chosen for the video now showing: a file (read once), none, or the video's own. */
    private fun syncSubtitles() {
        val r = ref ?: return
        // And how its picture is shown.
        val l = Store.look(r.key)
        if (l != look) {
            look = l
            refit()
        }
        val (subs, shift) = Store.subtitles(r.key)
        extShiftMs = shift
        when {
            subs.isEmpty() || subs == VideoRecord.SUBS_OFF -> {
                subsChoice++
                setExternal(null, null, null)
                setTextTracksOff(subs == VideoRecord.SUBS_OFF)
            }
            subs.startsWith(VideoRecord.SUBS_TRACK) -> {
                // One of its own tracks: chosen once they are known (now, or when they come).
                subsChoice++
                setExternal(null, null, null)
                setTextTracksOff(false)
                subsFor = null
                applySavedSubtitleTrack()
            }
            subs == extUri && extFor == r.key -> Unit
            else -> readSubtitles(r, subs, name = null, done = null)
        }
    }

    /** Reads a subtitle file in the background; [done] gets null when it's showing, else why not. */
    private fun readSubtitles(r: VideoRef, uri: String, name: String?, done: ((String?) -> Unit)?) {
        val choice = ++subsChoice
        readCache[uri]?.let { (track, shown) -> setExternal(track, uri, r.key, name ?: shown); done?.invoke(null); return }
        val app = context.applicationContext
        val asked = r.key
        Thread {
            val u = Uri.parse(uri)
            val result = runCatching {
                val shown = name ?: runCatching {
                    app.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull() ?: u.lastPathSegment ?: ""
                val bytes = app.contentResolver.openInputStream(u)!!.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_SUBTITLE_BYTES) throw IllegalStateException("too big for a subtitle file")
                    }
                    out.toByteArray()
                }
                SubtitleFiles.parse(bytes, shown)?.let { it to shown }
            }
            post {
                // Another video since, or another choice (off, the video's own, another file): not this one.
                if (released || ref?.key != asked || choice != subsChoice) return@post
                val read = result.getOrNull()
                when {
                    result.isFailure -> done?.invoke("VB Player can't read that file")
                    read == null -> done?.invoke("That isn't a subtitle file VB Player knows (.srt, .vtt, .ssa or .ass)")
                    else -> {
                        readCache[uri] = read
                        setExternal(read.first, uri, asked, read.second)
                        done?.invoke(null)
                    }
                }
            }
        }.start()
    }

    /** 📄 Shows a subtitle file on this video (remembered for it); [done] gets null when it shows, else why not. */
    fun loadSubtitleFile(uri: Uri, name: String?, done: (String?) -> Unit) {
        val r = ref ?: return
        readSubtitles(r, uri.toString(), name) { problem ->
            if (problem == null) {
                extShiftMs = 0
                Store.setSubtitles(r, uri.toString(), 0)
            }
            done(problem)
        }
    }

    /** The subtitle file showing, if any (its address). */
    fun subtitleFile(): String? = extUri?.takeIf { ext != null && extFor == ref?.key }

    /** Its name, as shown in the menu. */
    fun subtitleFileName(): String = extName?.takeIf { it.isNotBlank() } ?: "Subtitle file"

    fun subtitleShift(): Long = extShiftMs

    /** Moves the subtitle file's lines later (+) or earlier (−); remembered for the video. */
    fun shiftSubtitles(byMs: Long, reset: Boolean = false) {
        val r = ref ?: return
        val uri = subtitleFile() ?: return
        extShiftMs = if (reset) 0 else (extShiftMs + byMs).coerceIn(-600_000, 600_000)
        Store.setSubtitles(r, uri, extShiftMs)
        removeCallbacks(subsTick)
        post(subsTick)
    }

    /** A sound or subtitle track that can be chosen. */
    class TrackChoice(val label: String, val selected: Boolean, internal val group: Tracks.Group, internal val index: Int)

    private fun choices(type: Int, name: (androidx.media3.common.Format, Int) -> String): List<TrackChoice> {
        var n = 0
        return player.currentTracks.groups.filter { it.type == type }.flatMap { g ->
            (0 until g.length).filter { g.isTrackSupported(it) }.map { i -> TrackChoice(name(g.getTrackFormat(i), ++n), g.isTrackSelected(i), g, i) }
        }
    }

    fun soundTracks(): List<TrackChoice> = choices(C.TRACK_TYPE_AUDIO, TrackNames::audio)

    /** The video's own subtitle tracks. */
    fun subtitleTracks(): List<TrackChoice> = choices(C.TRACK_TYPE_TEXT, TrackNames::text)

    /** Plays this sound track, and remembers it for the video. */
    fun chooseSound(c: TrackChoice) {
        val n = soundTracks().indexOfFirst { it.group == c.group && it.index == c.index } + 1
        ref?.let { if (n > 0) Store.setSoundTrack(it, n) }
        soundFor = soundKey()
        selectSound(c)
    }

    private fun selectSound(c: TrackChoice) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(c.group.mediaTrackGroup, c.index)).build()
    }

    /** The item playing now (and its video), to pick the remembered sound track once for each. */
    private var soundFor: String? = null
    private fun soundKey() = "${player.currentMediaItem?.mediaId}|${ref?.key}"

    /** The video's tracks are known: its remembered sound track, if it has one. */
    private fun applySavedSound() {
        val r = ref ?: return
        val key = soundKey()
        if (soundFor == key) return
        val tracks = soundTracks()
        if (tracks.isEmpty()) return
        soundFor = key
        val c = tracks.getOrNull(Store.soundTrack(r.key) - 1) ?: return
        if (!c.selected) selectSound(c)
    }

    /** The item (and video) the remembered subtitle track was picked for, once for each. */
    private var subsFor: String? = null

    /** The video's tracks are known: its remembered subtitle track (one of its own), if it has one. */
    private fun applySavedSubtitleTrack() {
        val r = ref ?: return
        val subs = Store.subtitles(r.key).first
        if (!subs.startsWith(VideoRecord.SUBS_TRACK)) return
        val key = soundKey()
        if (subsFor == key) return
        val tracks = subtitleTracks()
        if (tracks.isEmpty()) return
        subsFor = key
        val c = tracks.getOrNull((subs.removePrefix(VideoRecord.SUBS_TRACK).toIntOrNull() ?: 0) - 1) ?: return
        if (!c.selected) selectSubtitles(c)
    }

    /** ▤ In a clips loop: goes to the saved clip [clipId] (the loop carries on from there). False if it isn't in the loop. */
    fun jumpToClip(clipId: String): Boolean {
        if (mode != Mode.CLIPS) return false
        val i = parts.indexOfFirst { it.seg.clip?.id == clipId }
        if (i < 0 || i >= player.mediaItemCount) return false
        player.seekTo(i, 0)
        player.play()
        showPart(parts[i])
        return true
    }

    /** Every video this tile shows, or has lined up to show next. */
    fun videosInPlay(): List<VideoRef> = when (mode) {
        Mode.NORMAL -> listOfNotNull(ref)
        Mode.CLIPS -> playlist
        Mode.EDIT -> editParts.map { it.video }
        Mode.WALL -> listOfNotNull(wallClip?.video, upcomingClip()?.video)
    }

    /** One of the video's own subtitle tracks (instead of a file, and remembered as "the video's own"). */
    fun chooseSubtitles(c: TrackChoice) {
        subsChoice++
        val n = subtitleTracks().indexOfFirst { it.group == c.group && it.index == c.index } + 1
        ref?.let { Store.setSubtitles(it, if (n > 0) VideoRecord.SUBS_TRACK + n else "", 0) }
        subsFor = soundKey()
        setExternal(null, null, null)
        selectSubtitles(c)
    }

    private fun selectSubtitles(c: TrackChoice) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(c.group.mediaTrackGroup, c.index)).build()
    }

    /** No subtitles on this video (remembered for it). */
    fun subtitlesOff() {
        subsChoice++
        ref?.let { Store.setSubtitles(it, VideoRecord.SUBS_OFF, 0) }
        setExternal(null, null, null)
        setTextTracksOff(true)
    }

    /** For tests: the subtitle text showing. */
    fun subtitleText(): String = shownCues.joinToString("\n") { it.text?.toString() ?: "" }

    private fun clearClipsLoop() {
        entries.clear()
        viewedEntries.clear()
        parts.clear()
        partItems.clear()
        segment = null
        entry = 0
        edit = null
        editDraft = false
        viewedKeys.clear()
        editHistory.clear()
    }

    private fun partsOf(e: Entry): List<Part> =
        ClipPlan.segments(listOf(e.video)) { if (listName != null) emptyList() else Store.clips(it.key) }.map { Part(it, e.id) }.also { parts += it }

    /** Deleted videos leave the clips loop; false when nothing is left to play. */
    fun dropFromPlaylist(keys: Set<String>): Boolean {
        if (mode == Mode.EDIT) {
            val e = edit ?: return false
            // Undo mustn't bring them back either, even ones already taken out of the edit by hand.
            val history = editHistory.mapNotNull { h -> h.copy(parts = h.parts.filter { it.video.key !in keys }).takeIf { it.parts.isNotEmpty() } }
            editHistory.clear()
            editHistory.addAll(history)
            if (e.parts.none { it.video.key in keys }) return true
            val left = e.parts.filter { it.video.key !in keys }
            if (left.isEmpty()) return false
            // Play on from the same place, or (if that part went) from the next part left.
            val m = editMark()
            val before = e.parts.take(m.index).count { it.video.key !in keys }
            val at = when {
                e.parts[m.index].video.key !in keys -> EditPlan.timeAt(left, before, m.at - e.parts[m.index].start)
                before < left.size -> EditPlan.startOf(left, before)
                else -> 0L
            }
            // Only this tile's copy: the saved edit loses those parts as the video is forgotten, just after.
            loadEdit(e.copy(parts = left), at, play = player.playWhenReady)
            return true
        }
        if (mode != Mode.CLIPS) return ref?.key !in keys
        for (i in player.mediaItemCount - 1 downTo 0) {
            val id = player.getMediaItemAt(i).mediaId
            val p = partItems[id] ?: continue
            if (p.seg.video.key in keys) {
                player.removeMediaItem(i)
                partItems.remove(id)
                parts.remove(p)
            }
        }
        entries.removeAll { it.video.key in keys }
        if (player.mediaItemCount == 0) return false
        partItems[player.currentMediaItem?.mediaId]?.let { showPart(it) }
        return true
    }

    /** A view for this video: once per opening, and in a clips loop once per video in it. */
    private fun countView() {
        when (mode) {
            Mode.WALL -> Unit
            Mode.CLIPS -> if (viewedEntries.add(entry)) ref?.let { Store.addView(it) }
            Mode.EDIT -> ref?.let { if (viewedKeys.add(it.key)) Store.addView(it) }
            Mode.NORMAL -> if (!countedView) { ref?.let { Store.addView(it) }; countedView = true }
        }
    }

    /** The screen as it is, so it comes back the same when Android recreates the player (not the clip wall). */
    fun saveState(): android.os.Bundle? = stateOf()?.apply {
        // Paused or playing, as it was (leaving the app pauses every tile before this is saved).
        putBoolean("playing", player.playWhenReady)
    }

    private fun stateOf(): android.os.Bundle? = when (mode) {
        Mode.WALL -> null
        Mode.NORMAL -> ref?.let { r ->
            android.os.Bundle().apply {
                putString("mode", "normal")
                putParcelableArrayList("videos", arrayListOf(r))
                putLong("pos", player.currentPosition)
                // A clip or A–B section looping, with how many times are left, and the framing.
                loop?.let { l ->
                    putLong("loopStart", l.start); putLong("loopEnd", l.end)
                    putInt("loopLeft", l.remaining); putString("loopLabel", l.label)
                }
                val z = currentZoom()
                if (z.isZoomed) { putFloat("zs", z.s); putFloat("zx", z.x); putFloat("zy", z.y) }
            }
        }
        Mode.CLIPS -> android.os.Bundle().apply {
            putString("mode", "clips")
            listName?.let { putString("list", it) }
            putParcelableArrayList("videos", ArrayList(playlist))
            putInt("index", player.currentMediaItemIndex)
            putLong("pos", player.currentPosition)
        }
        Mode.EDIT -> {
            val m = editMark()
            val v = editParts.getOrNull(m.index)?.video
            when {
                v == null -> null
                // An unsaved edit is still just the video: it comes back playing it from here.
                editDraft -> android.os.Bundle().apply {
                    putString("mode", "normal")
                    putParcelableArrayList("videos", arrayListOf(v))
                    putLong("pos", m.at)
                }
                else -> android.os.Bundle().apply {
                    putString("mode", "edit")
                    putString("edit", edit?.id)
                    putParcelableArrayList("videos", arrayListOf(v))
                    putInt("index", m.index)
                    putLong("pos", m.at)
                }
            }
        }
    }

    fun restoreState(b: android.os.Bundle) {
        reopen(b)
        if (!b.getBoolean("playing", true)) pause()
    }

    private fun reopen(b: android.os.Bundle) {
        val videos = androidx.core.os.BundleCompat.getParcelableArrayList(b, "videos", VideoRef::class.java) ?: return
        if (videos.isEmpty()) return
        val pos = b.getLong("pos")
        val e = b.getString("edit")?.let { Store.edit(it) }
        if (b.getString("mode") == "edit" && e != null) {
            openEdit(e)
            seekEdit(EditPlan.Mark(b.getInt("index"), pos))
            return
        }
        if (b.getString("mode") == "clips") {
            openClips(videos, list = b.getString("list"))
            val i = b.getInt("index").coerceIn(0, player.mediaItemCount - 1)
            player.seekTo(i, pos)
            partItems[player.getMediaItemAt(i).mediaId]?.let { showPart(it) }
        } else {
            val loopEnd = b.getLong("loopEnd", -1)
            if (loopEnd > 0) {
                val l = Loop(b.getLong("loopStart"), loopEnd, b.getInt("loopLeft", -1), b.getString("loopLabel") ?: "A–B")
                open(videos[0], loopSpec = l)
                if (pos in l.start..l.end) player.seekTo(pos)
            } else {
                open(videos[0], startMs = pos)
            }
            if (b.containsKey("zs")) presetZoom(Zoom(b.getFloat("zs"), b.getFloat("zx"), b.getFloat("zy")))
        }
    }

    private fun partItem(p: Part): MediaItem {
        val id = "c${wallSerial++}"
        partItems[id] = p
        val b = MediaItem.Builder().setUri(Uri.parse(p.seg.video.uri)).setMediaId(id).setMediaMetadata(titled(p.seg.video))
        p.seg.clip?.let { c ->
            b.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(c.start)
                    .setEndPositionMs(maxOf(c.end, c.start + ClipPlan.MIN_CLIP_MS))
                    .build(),
            )
        }
        return b.build()
    }

    private fun showPart(p: Part) {
        // Watch time so far belongs to the part that just ended.
        val now = SystemClock.elapsedRealtime()
        addPlayTime(now)
        if (player.isPlaying) playStartedAt = now
        pinchedHere = false
        segment = p.seg
        entry = p.entry
        ref = p.seg.video
        // A video coming round in a playing loop counts as watched (once per video in the loop; a paused
        // one counts when Play is pressed).
        if (player.playWhenReady) countView()
        title.text = p.seg.video.name
        // Each clip with its saved framing; a whole video with the whole picture.
        pendingZoom = p.seg.clip?.zoom ?: Zoom(1f, 0.5f, 0.5f)
        applyPendingZoom()
        paintFav()
        paintLoop()
        syncSubtitles()
    }

    /** "Clip 2/3 · video 1/2" */
    private fun clipsLabel(): String {
        listName?.let { name ->
            val n = entries.indexOfFirst { it.id == entry } + 1
            return "📃 $name" + if (entries.size > 1) " · ${n.coerceAtLeast(1)}/${entries.size}" else ""
        }
        val s = segment ?: return "Clips"
        val c = s.clip
        val what = if (c == null) "Whole video" else {
            val mine = parts.filter { it.entry == entry && it.seg.clip != null }.map { it.seg.clip!!.id }.distinct()
            "Clip ${mine.indexOf(c.id) + 1}/${mine.size}"
        }
        val n = entries.indexOfFirst { it.id == entry } + 1
        return what + if (entries.size > 1) " · video $n/${entries.size}" else ""
    }

    /** A part that can't play is skipped a moment later (not while paused); gives up once every part has failed. */
    private val recoverClips = Runnable {
        if (!released && (mode == Mode.CLIPS || mode == Mode.EDIT) && player.playWhenReady) {
            next()
            player.prepare()
        }
    }

    /* ---------- loops ---------- */

    fun startLoop(start: Long, end: Long, times: Int, label: String) {
        if (end - start < 100) return
        loop = Loop(start, end, times, label)
        player.seekTo(start)
        player.play()
        paintLoop()
    }

    fun stopLoop() {
        if (mode == Mode.CLIPS) { stopClips(); return }
        if (mode == Mode.EDIT) { stopEdit(); return }
        loop = null
        paintLoop()
    }

    private fun paintLoop() {
        if (mode == Mode.EDIT) {
            val e = edit
            loopChip.visibility = if (e != null) VISIBLE else GONE
            if (e != null) {
                val n = e.parts.size
                loopChip.text = "🎬 ${e.name}" + (if (n > 1) " · part ${editIndex() + 1}/$n" else "") + "   ✕"
            }
            loopChip.contentDescription = "Leave the edit and play this video normally"
            return
        }
        if (mode == Mode.CLIPS) {
            loopChip.visibility = VISIBLE
            loopChip.text = (if (listName != null) clipsLabel() else "🔁 ${clipsLabel()}") + "   ✕"
            loopChip.contentDescription = if (listName != null) "Leave the playlist and play this video normally" else "Stop the clips loop and play this video normally"
            return
        }
        val l = loop
        loopChip.visibility = if (l != null) VISIBLE else GONE
        loopChip.contentDescription = "Stop the loop"
        if (l != null) loopChip.text = "↻ ${l.label}   ✕"
    }

    /* ---------- controls ---------- */

    /** Plays, whatever state it's in (▦ all tiles at once). */
    fun play() {
        if (player.mediaItemCount > 0 && !isPlaying()) togglePlay()
    }

    fun togglePlay() {
        if (player.playbackState == Player.STATE_ENDED) {
            // Finished: Play starts again (the player still holds "play" from before, so don't just flip it).
            if (mode == Mode.EDIT) player.seekTo(0, 0) else player.seekTo(if (mode == Mode.WALL) 0L else loop?.start ?: 0L)
            player.play()
            onGesture?.invoke(Gesture.PLAY)
            return
        }
        if (player.playbackState == Player.STATE_IDLE) {
            // After an error (or a paused retry): Play means try again and play, whatever the player held before.
            cancelDecoderRetry()
            player.prepare()
            player.play()
            onGesture?.invoke(Gesture.PLAY)
            return
        }
        player.playWhenReady = !player.playWhenReady
        onGesture?.invoke(if (player.playWhenReady) Gesture.PLAY else Gesture.PAUSE)
    }

    /**
     * At B (or the end of the video, when B is there): go round again. After the last of its
     * times it stops there, unless ⚙ "When a video or clip ends" is "Play it again" (then it
     * keeps going round until stopped).
     */
    private fun loopAround(l: Loop) {
        if (l.remaining == 1 && Prefs.atEnd != "repeat") {
            loop = null
            player.pause()
            player.seekTo(l.end)
            paintLoop()
        } else {
            if (l.remaining > 1) l.remaining--
            player.seekTo(l.start)
            player.play()
        }
    }

    private fun setPlayIcon(playing: Boolean) {
        playButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = if (playing) "Pause" else "Play"
        paintWallPlay(playing)
        paintFrameSteps(playing)
    }

    /** 🎯 The frame steps show while paused, on a tile big enough (not the clip wall). */
    private fun paintFrameSteps(playing: Boolean = player.playWhenReady) {
        if (!::frameBack.isInitialized) return
        val v = if (!playing && !compact && mode != Mode.WALL) VISIBLE else GONE
        frameBack.visibility = v
        frameAhead.visibility = v
    }

    private fun framesPerSecond(): Int = (1000 / ScrubMath.frameMs(player.videoFormat?.frameRate ?: -1f)).toInt().coerceAtLeast(1)

    /**
     * 🎯 [n] frames ahead (or back): paused, to the exact frame, the time shown to the hundredth.
     * Across an edit's parts too.
     */
    fun stepFrames(n: Int) {
        host.onUserActivity()
        if (player.playWhenReady) player.playWhenReady = false
        val frame = ScrubMath.frameMs(player.videoFormat?.frameRate ?: -1f)
        val d = barDuration()
        // In an edit the bar runs in the edit's time: a part at 3× shows a frame of its video in a third
        // of the time, so a step is one frame of the video itself.
        val speed = if (mode == Mode.EDIT) editParts.getOrNull(editIndex())?.speed?.coerceIn(0.1f, 16f) ?: 1f else 1f
        val step = (n * frame / speed).roundToLong().let { if (it == 0L && n != 0) n.sign.toLong() else it }
        val t = (barPosition() + step).coerceIn(0L, if (d > 0) d else Long.MAX_VALUE)
        player.setSeekParameters(SeekParameters.EXACT)
        seekOnBar(t)
        if (d > 0) showAt(((t * SEEK_MAX) / d).toInt())
        time.text = Format.hundredths(t)
        lastStepAt = SystemClock.elapsedRealtime()
    }

    /** When a frame step last set the time (the ticking leaves it be for a moment); none yet: long ago. */
    private var lastStepAt = Long.MIN_VALUE / 2

    /** Where in which file the seek bar's time [t] is (an edit's part, or a clip's place in its video). */
    private fun frameSource(t: Long): Pair<String, Long>? {
        if (mode == Mode.EDIT) {
            val (i, o) = EditPlan.locate(editParts, t)
            val p = editParts.getOrNull(i) ?: return null
            return p.video.uri to (p.start + o)
        }
        val item = player.currentMediaItem ?: return null
        val uri = item.localConfiguration?.uri?.toString() ?: return null
        return uri to (item.clippingConfiguration.startPositionMs + t)
    }

    /** Puts the preview over the seek bar's thumb at [progress], above the bottom bar. */
    private fun placePreview(progress: Int) {
        var x = seek.left.toFloat()
        var v = seek.parent as? View
        while (v != null && v !== this) { x += v.left; v = v.parent as? View }
        val track = seek.width - seek.paddingLeft - seek.paddingRight
        val cx = x + seek.paddingLeft + track.toFloat() * progress / SEEK_MAX
        val w = scrubPreview.width.takeIf { it > 0 } ?: dp(168)
        scrubPreview.translationX = (cx - w / 2f).coerceIn(0f, (width - w).toFloat().coerceAtLeast(0f))
    }

    /** Playing or about to (not paused, finished or failed). */
    fun isPlaying() = player.playWhenReady && (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)

    fun position(): Long = player.currentPosition
    fun duration(): Long = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: (ref?.durationMs ?: 0)

    fun seekBy(ms: Long) {
        val d = barDuration()
        // Stop just short of the end so the video doesn't finish; very short videos have no room for that.
        val max = when {
            d > 1000 -> d - 250
            d > 0 -> d
            else -> Long.MAX_VALUE
        }
        val target = (barPosition() + ms).coerceIn(0L, max)
        player.setSeekParameters(jumpPrecision())
        userSeeked()
        seekOnBar(target)
    }

    /** ⚙ Precise jumps: the exact frame, or the nearest key frame (quicker). */
    private fun jumpPrecision() = if (Prefs.exactJumps) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC

    fun setSpeed(speed: Float) = player.setPlaybackSpeed(speed)

    fun paintSound() {
        val audible = host.isAudible(this)
        player.volume = if (audible) (fadeVolume * partVolume).coerceIn(0f, 1f) else 0f
        // A muted tile doesn't decode its sound at all: four videos then need five decoders instead
        // of eight, which phones (and their batteries) may not have to spare.
        val params = player.trackSelectionParameters
        if ((C.TRACK_TYPE_AUDIO in params.disabledTrackTypes) == audible) {
            player.trackSelectionParameters = params.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !audible).build()
        }
        soundButton.setImageResource(if (audible) R.drawable.ic_volume else R.drawable.ic_volume_off)
        soundButton.contentDescription = if (audible) "Mute" else "Sound on this video"
    }

    private fun toggleFav() {
        val r = ref ?: return
        Store.setFavorite(r, !Store.isFavorite(r.key))
        paintFav()
    }

    private fun paintFav() {
        val r = ref
        val fav = r != null && Store.isFavorite(r.key)
        favButton.setImageResource(if (fav) R.drawable.ic_fav else R.drawable.ic_fav_border)
        favButton.imageTintList = ColorStateList.valueOf(if (fav) context.color(R.color.accent) else Color.WHITE)
    }

    fun controlsVisible() = controlsShown

    /** Seconds the jump-back button and a left double-tap move (the buttons use 10 when double-taps are off). */
    fun backSecs() = Prefs.skipBackSecs.takeIf { it > 0 } ?: 10

    /** Seconds the jump-ahead button and a right double-tap move. */
    fun fwdSecs() = Prefs.skipFwdSecs.takeIf { it > 0 } ?: 10

    /** While the controls are away the picture grows to fill the tile; it shrinks back when they return. */
    fun setIdle(value: Boolean) {
        if (idle == value) return
        idle = value
        refit(animate = true)
    }

    /** How much the picture may grow while the controls are away. */
    private fun enlargeLimit(w: Int, h: Int, shown: Float): Float {
        if (!idle || !Prefs.enlargeIdle || Prefs.fill) return 1f
        val cover = ZoomState.coverRatio(w, h, shown)
        // Several videos: grow by up to 40 % (crops at most about a quarter of the picture).
        // One video: only when that fills the screen, as with a phone held sideways.
        return if (host.tileCount() > 1) IDLE_ENLARGE else if (cover <= 1.3f) cover else 1f
    }

    fun setControlsVisible(show: Boolean, animate: Boolean = true) {
        controlsShown = show
        // Subtitles move up out of the way of the controls while they show.
        placeSubtitles()
        for (v in listOf(topBar, bottomBar)) {
            v.animate().cancel()
            if (show) {
                v.visibility = VISIBLE
                if (animate) v.animate().alpha(1f).setDuration(150).start() else v.alpha = 1f
            } else if (animate) {
                v.animate().alpha(0f).setDuration(250).withEndAction { if (!controlsShown) v.visibility = INVISIBLE }.start()
            } else {
                v.alpha = 0f; v.visibility = INVISIBLE
            }
        }
    }

    /** ▦ The height left free under this tile's buttons: the wall's All tiles strip lies there while the controls show. */
    var barRoom = 0
        set(v) {
            if (field == v) return
            field = v
            bottomBar.translationY = -v.toFloat()
            // (Set while the grid is being laid out.)
            post { if (!released) { placeSubtitles(); buildButtons() } }
        }

    /** The buttons depend on how big the tile is and how many videos are showing. */
    fun buildButtons() {
        val many = host.tileCount() > 1
        compact = many && (width in 1 until dp(380) || height in 1 until dp(230))
        paintFrameSteps()
        backButton.visibility = if (host.isFirst(this)) VISIBLE else GONE
        helpButton.visibility = if (host.isFirst(this) && !compact) VISIBLE else GONE
        nextButton.visibility = if (mode != Mode.NORMAL) VISIBLE else GONE
        val clips = mode == Mode.WALL || mode == Mode.CLIPS
        // ⏮ beside ▶; a narrow screen's clips loop has it in the row below (the frame steps need the room).
        val prevBelow = mode == Mode.CLIPS && !compact && width in 1 until dp(400)
        prevButton.visibility = if (clips && !prevBelow) VISIBLE else GONE
        playButton.visibility = VISIBLE
        compactSlot.removeAllViews()
        buttonsRow.removeAllViews()
        val c = context
        val more = c.iconButton(R.drawable.ic_more, "More: everything else for this video") { host.onMore(this, it) }.named("tile:more")
        // ▦ On the clip wall a small tile's seek bar is too small to use: big buttons take its place.
        narrow = compact && (width in 1 until dp(330) || mode == Mode.WALL)
        seek.visibility = if (narrow) GONE else VISIBLE
        thinLine.visibility = if (narrow) VISIBLE else GONE
        if (narrow) {
            // No room for a seek bar worth touching: the row is ▶ 🔊 ✕ ⋯, spread out, with a thin line
            // for how far along, and the jumps on a row below when the tile is tall enough.
            thinLine.progress = seek.progress
            fun spread(v: View) { compactSlot.addView(v, lp(0, WRAP, 1f)) }
            val tall = height == 0 || (height >= dp(190) && height - barRoom >= dp(150))
            // Room for all six in one row; if not, 🔊 goes to the row below, or (no room below) ⏮ is left to a swipe right and ⋯.
            val roomy = width == 0 || width >= dp(240)
            if (clips) {
                // ⏮ ▶ ⏭ 🔊 ✕ ⋯ spread across the tile, each easy to hit.
                playButton.visibility = GONE
                nextButton.visibility = GONE
                prevButton.visibility = GONE
                if (roomy || tall) spread(wallPrevButton)
                spread(wallPlayButton().also { paintWallPlay() })
                spread(wallNextButton)
            }
            val soundBelow = clips && tall && !roomy
            if (!soundBelow) spread(soundButton)
            if (many) spread(c.iconButton(R.drawable.ic_close, if (host.onClipWall()) "Close this tile" else "Close this video") { host.onClose(this@VideoTile) }.named("tile:close"))
            spread(more)
            (compactSlot.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
            compactSlot.requestLayout()
            time.visibility = GONE
            jumpBack.visibility = GONE
            jumpAhead.visibility = GONE
            buttonsRow.visibility = if (tall) VISIBLE else GONE
            // ＋ stays in sight on the clip wall's first tile: below with the jumps, or in the row when there's no room below.
            val add = if (mode == Mode.WALL && host.isFirst(this)) c.iconButton(R.drawable.ic_add, "Add videos") { host.onAdd(this@VideoTile) }.named("tile:add") else null
            if (tall) {
                val back = backSecs()
                val ahead = fwdSecs()
                // Up to four share a narrow row: the numbers need the width more than the space beside them, and stay on one line.
                fun jump(v: android.widget.TextView) = v.apply { maxLines = 1; setPadding(dp(2), 0, dp(2), 0) }
                if (soundBelow) buttonsRow.addView(soundButton, lp(0, WRAP, 1f))
                buttonsRow.addView(jump(c.barButton("−$back", "Back $back seconds") { seekBy(-back * 1000L) }).named("tile:back"), lp(0, WRAP, 1f))
                add?.let { buttonsRow.addView(it, lp(0, WRAP, 1f)) }
                buttonsRow.addView(jump(c.barButton("+$ahead", "Ahead $ahead seconds") { seekBy(ahead * 1000L) }).named("tile:ahead"), lp(0, WRAP, 1f))
            } else add?.let { compactSlot.addView(it, compactSlot.childCount - 1, lp(0, WRAP, 1f)) }
            return
        }
        (compactSlot.layoutParams as LinearLayout.LayoutParams).apply { width = WRAP; weight = 0f }
        if (compact) {
            compactSlot.addView(soundButton)
            // ＋ stays in sight on the first video (with several, the others keep just sound and ⋯).
            if (host.isFirst(this) && (width == 0 || width >= dp(170))) {
                compactSlot.addView(c.iconButton(R.drawable.ic_add, "Add videos") { host.onAdd(this@VideoTile) }.named("tile:add"))
            }
            compactSlot.addView(more)
            buttonsRow.visibility = GONE
            time.visibility = if (width in 1 until dp(330)) GONE else VISIBLE
            // Jump buttons beside play when the tile is wide enough (double-tapping the sides always works).
            val jumps = if (width == 0 || width >= (if (clips) dp(480) else dp(320))) VISIBLE else GONE
            jumpBack.visibility = jumps
            jumpAhead.visibility = jumps
            return
        }
        jumpBack.visibility = GONE
        jumpAhead.visibility = GONE
        time.visibility = VISIBLE
        buttonsRow.visibility = VISIBLE
        val back = backSecs()
        val ahead = fwdSecs()
        // Each button with its place on the bar and how much it matters; what doesn't fit is in ⋯.
        data class B(val place: Int, val rank: Int, val view: View)
        val all = buildList {
            // 🖐 One-hand mode: Back and ♥ down here too, in thumb's reach.
            if (Prefs.oneHand) {
                if (host.isFirst(this@VideoTile)) add(B(-2, 0, c.iconButton(R.drawable.ic_back, "Back") { host.onBack() }.named("tile:backlow")))
                if (ref != null) add(B(-1, 3, c.iconButton(if (Store.isFavorite(ref!!.key)) R.drawable.ic_fav else R.drawable.ic_fav_border, "Favorite") { toggleFav(); buildButtons() }.named("tile:favlow")))
            }
            if (prevBelow) add(B(0, 2, c.iconButton(R.drawable.ic_prev, "Clip before") { previous() }.named("tile:prevlow")))
            add(B(0, 6, c.barButton("−$back", "Back $back seconds") { seekBy(-back * 1000L) }))
            add(B(1, 7, c.barButton("+$ahead", "Ahead $ahead seconds") { seekBy(ahead * 1000L) }))
            add(B(2, 1, soundButton))
            if (mode == Mode.NORMAL) add(B(3, 2, c.iconButton(R.drawable.ic_cut, "Clips: mark A and B") { host.onClips(this@VideoTile) }.named("tile:clips")))
            if (mode == Mode.EDIT) add(B(3, 2, c.iconButton(R.drawable.ic_cut, "Edit tools: cut out parts") { host.onEdit(this@VideoTile) }))
            add(B(4, 5, c.iconButton(if (Prefs.fill) R.drawable.ic_fit else R.drawable.ic_fill, if (Prefs.fill) "Fit the whole picture" else "Fill the tile (crop the edges)") { host.onFill() }))
            if (many) {
                add(B(5, 9, c.iconButton(R.drawable.ic_swap, "Move this video one place") { host.onMove(this@VideoTile) }))
                add(B(6, 8, c.iconButton(R.drawable.ic_solo, "Only this video") { host.onSolo(this@VideoTile) }))
            }
            add(B(7, 4, c.iconButton(R.drawable.ic_add, "Add another video") { host.onAdd(this@VideoTile) }.named("tile:add")))
            if (many) add(B(8, 3, c.iconButton(R.drawable.ic_close, "Close this video") { host.onClose(this@VideoTile) }))
        }
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        fun w(v: View): Int { v.measure(unspecified, unspecified); return v.measuredWidth }
        var room = if (width > 0) width - bottomBar.paddingLeft - bottomBar.paddingRight - w(more) else Int.MAX_VALUE
        val kept = all.sortedBy { it.rank }.filter { b -> val bw = w(b.view); (bw <= room).also { if (it) room -= bw } }
        kept.sortedBy { it.place }.forEach { buttonsRow.addView(it.view) }
        buttonsRow.addView(View(c), lp(0, 1, 1f))
        buttonsRow.addView(more)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post {
            refit(animate = animating)
            buildButtons()
        }
    }

    /** Sizes the picture to the tile (fit, fill or enlarged), keeping the zoom where it was. */
    fun refit(animate: Boolean = false) {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return
        // Where it was moved or zoomed to by hand, even if the picture couldn't show all of that just now.
        val norm = chosen ?: zoom.normalized()
        // What the picture looks like now, to grow or shrink smoothly from there.
        val shownScale = if (texture.width > 0) kotlin.math.abs(texture.scaleX) else 0f
        val shownW = if (texture.width > 0) boxW * shownScale else 0f
        val shownTx = texture.translationX
        val shownTy = texture.translationY
        // 🖼 The picture's shape on screen (its own, forced, turned), or stretched over the tile.
        val shown = LookMath.aspect(aspect, look)
        val (bw, bh) = if (shown == null) w to h else ZoomState.picture(w, h, shown, Prefs.fill, enlargeLimit(w, h, shown))
        boxW = bw; boxH = bh
        // The picture view is laid out unturned: turned sideways, its width and height swap.
        val (cw, ch) = if (look.sideways) bh to bw else bw to bh
        val lpT = texture.layoutParams as LayoutParams
        if (lpT.width != cw || lpT.height != ch) {
            lpT.width = cw; lpT.height = ch; lpT.gravity = Gravity.CENTER
            texture.layoutParams = lpT
        }
        // Zooming works on the picture as it shows.
        zoom.setSizes(w.toFloat(), h.toFloat(), bw.toFloat(), bh.toFloat())
        placeSubtitles()
        if (pendingZoom != null) { applyPendingZoom(); return }
        zoom.applyNormalized(norm.first, norm.second, norm.third)
        if (animate && shownW > 0f && bw > 0) {
            texture.animate().cancel()
            val from = shownW / bw
            val (fx, fy) = flips()
            texture.rotation = look.turn.toFloat()
            texture.scaleX = from * fx; texture.scaleY = from * fy
            texture.translationX = shownTx; texture.translationY = shownTy
            animating = true
            texture.animate().scaleX(zoom.k * fx).scaleY(zoom.k * fy).translationX(zoom.tx).translationY(zoom.ty)
                .setDuration(350).setInterpolator(DecelerateInterpolator())
                .withEndAction { animating = false }
                .start()
            paintZoomLabel()
        } else {
            applyZoom()
        }
    }

    /** For tests: the picture's width on screen. */
    fun pictureWidth(): Float = boxW * kotlin.math.abs(texture.scaleX)

    /** Back to the whole picture, for good (a clip's saved zoom doesn't come back when the controls fade). */
    fun resetZoom() {
        pinchedHere = false
        pendingZoom = null
        zoom.reset()
        applyZoom()
        onGesture?.invoke(Gesture.WHOLE)
    }

    /** Starts at a saved zoom (a clip's), once the picture size is known. */
    fun presetZoom(z: Zoom?) {
        pendingZoom = z
        applyPendingZoom()
    }

    private fun applyPendingZoom() {
        val z = pendingZoom ?: return
        if (width <= 0) return
        zoom.applyNormalized(z.s, z.x, z.y)
        applyZoom()
    }

    /**
     * 🖼 The signs of the picture view's scale: mirrored left to right on screen, which for a
     * picture turned sideways is its own up-down.
     */
    private fun flips(): Pair<Float, Float> {
        val m = if (look.mirror) -1f else 1f
        return if (look.sideways) 1f to m else m to 1f
    }

    fun applyZoom() {
        texture.animate().cancel()
        animating = false
        val (fx, fy) = flips()
        texture.rotation = look.turn.toFloat()
        texture.scaleX = zoom.k * fx
        texture.scaleY = zoom.k * fy
        texture.translationX = zoom.tx
        texture.translationY = zoom.ty
        paintZoomLabel()
    }

    private fun paintZoomLabel() {
        zoomLabel.visibility = if (zoom.k > 1.01f) VISIBLE else GONE
        zoomLabel.text = String.format(java.util.Locale.US, if (zoom.k < 10) "%.1f×" else "%.0f×", zoom.k)
    }

    fun currentZoom(): Zoom { val (s, x, y) = zoom.normalized(); return Zoom(s, x, y) }

    /* ---------- gestures ---------- */

    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var fx = 0f; private var fy = 0f
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            fx = d.focusX; fy = d.focusY
            multi = true
            cancelPendingTap()
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            autoFrame = false
            pinchedHere = true
            zoom.pinch(d.scaleFactor, d.focusX, d.focusY)
            zoom.pan(d.focusX - fx, d.focusY - fy)
            fx = d.focusX; fy = d.focusY
            pendingZoom = null
            chosen = zoom.normalized()
            applyZoom()
            if (zoom.k > 1.2f) onGesture?.invoke(Gesture.ZOOM)
            return true
        }
    }

    private fun onViewportTouch(e: MotionEvent): Boolean {
        // The controls away and part of the picture out of sight: wait to see whether it's moved.
        if (e.actionMasked == MotionEvent.ACTION_DOWN) wakeLater = host.controlsAway() && zoom.cutOff
        if (!wakeLater) host.onUserActivity()
        scale.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; downT = e.eventTime
                lastX = e.x; lastY = e.y
                moved = false; multi = false
                drag = Drag.NONE
                parent?.requestDisallowInterceptTouchEvent(true)
                removeCallbacks(startHold)
                postDelayed(startHold, HOLD_MS)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multi = true
                cancelPendingTap()
                removeCallbacks(startHold)
                endHold()
                endDrag(commit = false)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scale.isInProgress && e.pointerCount == 1) {
                    if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
                        moved = true
                        removeCallbacks(startHold)
                        if (!holding && !multi) beginDrag(e.x - downX, e.y - downY)
                    }
                    if (moved && (drag == Drag.PAN || (drag == Drag.NONE && zoom.k > 1f))) {
                        autoFrame = false
                        zoom.pan(e.x - lastX, e.y - lastY)
                        pendingZoom = null
                        chosen = zoom.normalized()
                        applyZoom()
                        if (zoom.k > 1.01f) onGesture?.invoke(Gesture.PAN)
                    } else {
                        when (drag) {
                            Drag.SEEK -> dragSeek(e.x - downX)
                            Drag.SKIP -> {
                                skipDx = e.x - downX
                                showBubble(when (WallMath.step(skipDx, width)) {
                                    1 -> "⏭ Next clip"
                                    -1 -> if (skipHasBefore) "⏮ Clip before" else "⏮ From the start"
                                    else -> if (skipDx < 0) "⏭ …" else "⏮ …"
                                }, Gravity.CENTER, keep = true)
                            }
                            Drag.BRIGHTNESS -> {
                                val level = SwipeMath.level(dragStartLevel, e.y - downY, height)
                                host.setBrightness(level)
                                showBubble("☀ ${(level * 100).roundToInt()} %", Gravity.CENTER, keep = true)
                            }
                            Drag.VOLUME -> {
                                val max = host.volume().second
                                // ⚙ Past the top, on into the boost (when that's turned on).
                                val (v, b) = BoostMath.swipe(dragStartVolume, dragStartBoost, max, e.y - downY, height, Prefs.swipeBoost)
                                host.setVolume(v)
                                if (b != boost) setBoost(b)
                                showBubble(if (b > 100) "🔊 Boost $b %" else (if (v == 0) "🔇" else "🔊") + " $v / $max", Gravity.CENTER, keep = true)
                            }
                            else -> Unit
                        }
                    }
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(startHold)
                // Not a move of the picture or a pinch: now the controls come back (before the tap
                // is handled, so it only wakes them, as when they come back at the first touch).
                if (wakeLater && drag != Drag.PAN && !multi) host.onUserActivity()
                wakeLater = false
                when {
                    holding -> endHold()
                    drag != Drag.NONE && drag != Drag.PAN -> endDrag(commit = true)
                    !moved && !multi && e.eventTime - downT < TAP_MAX_MS -> onTap(e.x, e.y, e.eventTime)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                wakeLater = false
                removeCallbacks(startHold)
                endHold()
                endDrag(commit = false)
            }
        }
        return true
    }

    /** The touch starting with [down] reached this cut-off picture with the controls away: they come back unless it moves the picture. */
    fun wakesLater(down: MotionEvent) = wakeLater && downT == down.eventTime

    /**
     * The first move of one finger decides: move the picture (zoomed in, or along a way it's cut
     * off), or a swipe (⚙ Settings → Gestures).
     */
    private fun beginDrag(dx: Float, dy: Float) {
        // 👉 On the clip wall, sideways moves this tile to its next clip (left) or the one before (right); zoomed in, it moves the picture.
        // (A wall clip's own saved zoom doesn't count; a clips loop's does, as everywhere else.)
        val skips = (mode == Mode.WALL || (mode == Mode.CLIPS && host.onClipWall() && zoom.k <= 1.01f)) && Prefs.wallSwipeSkip && !pinchedHere
        drag = if (skips && kotlin.math.abs(dx) > kotlin.math.abs(dy)) { skipDx = dx; skipHasBefore = hasPrevious(); Drag.SKIP }
        else if (zoom.drags(dx, dy)) Drag.PAN
        else when (
            SwipeMath.kind(dx, dy, downX, width, Prefs.swipeSeek && barDuration() > 0, Prefs.swipeBrightness, Prefs.swipeVolume)
        ) {
            SwipeMath.Kind.SEEK -> { dragStartPos = barPosition(); dragTarget = -1; Drag.SEEK }
            SwipeMath.Kind.BRIGHTNESS -> { dragStartLevel = host.brightness(); Drag.BRIGHTNESS }
            SwipeMath.Kind.VOLUME -> { dragStartVolume = host.volume().first; dragStartBoost = boost; Drag.VOLUME }
            SwipeMath.Kind.NONE -> Drag.NONE
        }
        if (drag != Drag.NONE && drag != Drag.PAN) cancelPendingTap()
        // Not a move of the picture (a swipe): the controls come back now, as for any other touch.
        if (wakeLater && drag != Drag.PAN) { wakeLater = false; host.onUserActivity() }
    }

    private fun dragSeek(dx: Float) {
        val d = barDuration()
        val target = SwipeMath.seekTarget(dragStartPos, dx, width, d)
        dragTarget = target
        val delta = (target - dragStartPos) / 1000
        showBubble("${if (delta >= 0) "+" else "−"}${Format.dur(kotlin.math.abs(delta) * 1000)}\n${Format.dur(shownTime(target))}", Gravity.CENTER, keep = true)
        // Follow the finger with quick (key frame) seeks; the exact spot when it lifts.
        val now = SystemClock.uptimeMillis()
        if (now - lastSeekAt > 150) {
            lastSeekAt = now
            player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            seekOnBar(target)
        }
    }

    private fun endDrag(commit: Boolean) {
        if (drag == Drag.SEEK && commit && dragTarget >= 0) {
            player.setSeekParameters(jumpPrecision())
            userSeeked()
            seekOnBar(dragTarget)
        }
        if (drag == Drag.SKIP && commit) when (WallMath.step(skipDx, width)) {
            1 -> { skips++; next() }
            -1 -> previous()
        }
        if (drag == Drag.SEEK || drag == Drag.BRIGHTNESS || drag == Drag.VOLUME || drag == Drag.SKIP) hideBubbleSoon()
        if (commit) when (drag) {
            Drag.SEEK -> onGesture?.invoke(Gesture.SEEK)
            Drag.BRIGHTNESS -> onGesture?.invoke(Gesture.BRIGHTNESS)
            Drag.VOLUME -> onGesture?.invoke(Gesture.VOLUME)
            else -> Unit
        }
        drag = Drag.NONE
        dragTarget = -1
    }

    private fun endHold() {
        if (!holding) return
        holding = false
        player.setPlaybackSpeed(speedBeforeHold)
        hideBubbleSoon(0)
    }

    /** The bubble in the middle or at a side; [keep] leaves it up until [hideBubbleSoon]. */
    private fun showBubble(text: String, gravity: Int, keep: Boolean = false) {
        bubble.text = text
        (bubble.layoutParams as LayoutParams).apply {
            this.gravity = gravity
            marginStart = dp(24); marginEnd = dp(24)
            bubble.layoutParams = this
        }
        bubble.gravity = Gravity.CENTER
        bubble.visibility = VISIBLE
        removeCallbacks(hideBubble)
        if (!keep) postDelayed(hideBubble, 800)
    }

    private fun hideBubbleSoon(ms: Long = 600) {
        removeCallbacks(hideBubble)
        postDelayed(hideBubble, ms)
    }

    /** Video time for a position in what's playing (a clip in a clips loop starts at its A). */
    private fun shownTime(pos: Long): Long = (segment?.clip?.takeIf { mode == Mode.CLIPS }?.start ?: 0L) + pos

    /** For tests: whether a touch-and-hold is playing fast. */
    fun holdingFast() = holding

    private fun onTap(x: Float, y: Float, t: Long) {
        val side = TapMath.side(x, width)
        // ⚙ Seconds for a double-tap on this side (the left jumps back, the right ahead); 0 = off.
        val secs = when (side) { -1 -> Prefs.skipBackSecs; 1 -> Prefs.skipFwdSecs; else -> 0 }
        // Further taps on the same side keep adding to the jump.
        if (secs > 0 && skipRun.continues(side, t)) {
            cancelPendingTap()
            doSkip(side, secs, t, x, y)
            return
        }
        if (pendingTap != null && t - lastTapT < DOUBLE_TAP_MS && hypot(x - lastTapX, y - lastTapY) < dp(80)) {
            cancelPendingTap()
            if (secs > 0) doSkip(side, secs, t, x, y)
            else when (Prefs.middleDoubleTap) {
                "play" -> togglePlay()
                "none" -> Unit
                else -> {
                    zoom.toggleAt(x, y)
                    pinchedHere = zoom.k > 1.01f
                    pendingZoom = null
                    // Zoomed in there, or back to the whole picture (centred).
                    chosen = if (zoom.k > 1.01f) zoom.normalized() else null
                    applyZoom()
                    onGesture?.invoke(if (zoom.k > 1.01f) Gesture.ZOOM else Gesture.WHOLE)
                }
            }
            return
        }
        lastTapT = t; lastTapX = x; lastTapY = y
        // A second quick tap somewhere else replaces the first, so only one is waiting (and pausing can cancel it).
        cancelPendingTap()
        val wake = host.consumeWakeTap()
        val r = Runnable {
            pendingTap = null
            if (!wake) togglePlay()
        }
        pendingTap = r
        postDelayed(r, DOUBLE_TAP_MS)
    }

    private fun cancelPendingTap() {
        pendingTap?.let { removeCallbacks(it) }
        pendingTap = null
    }

    private fun doSkip(side: Int, secs: Int, t: Long, x: Float, y: Float) {
        val total = skipRun.add(side, secs, t)
        buzz()
        seekBy(side * secs * 1000L)
        // ⏩ The ripple on that side with the total so far (in place of the bubble).
        removeCallbacks(hideBubble); bubble.visibility = GONE
        ripple.tapped(side, x, y, Format.jump(total))
        onGesture?.invoke(if (side < 0) Gesture.SKIP_BACK else Gesture.SKIP_AHEAD)
    }

    /* ---------- player events ---------- */

    private inner class PlayerEvents : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) {
            applySavedSound()
            applySavedSubtitleTrack()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val was = shownAspect()
                aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                aspectKnown = true
                refit()
                // 📱📱 Upright now (or no longer): the grid may pair it with another upright one.
                if ((was > 0f && was < TileMath.TALL_ASPECT) != (shownAspect() < TileMath.TALL_ASPECT)) (parent as? TileGrid)?.shapeChanged(this@VideoTile)
                LookMath.aspect(aspect, look)?.let { host.onVideoAspect(this@VideoTile, it) }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            setPlayIcon(isPlaying)
            val now = SystemClock.elapsedRealtime()
            if (isPlaying) {
                playStartedAt = now
                decoderRetries = 0
                clipFailures = 0
                wallFailures = 0
                countView()
            } else {
                addPlayTime(now)
                saveProgress()
            }
            host.onPlayingChanged()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            setPlayIcon(playWhenReady)
            host.onPlayingChanged()
        }

        override fun onPlaybackStateChanged(state: Int) {
            buffering.visibility = if (state == Player.STATE_BUFFERING) VISIBLE else GONE
            if (state == Player.STATE_READY) {
                message.visibility = GONE
                PlayOutcome.started()
                // ⏱ The real length, now the player knows it: a gallery, vault or hidden-file length
                // a little short of it is raised (never lowered), with the timelines' copies.
                if (mode == Mode.NORMAL && !player.isCurrentMediaItemLive) ref?.let { r ->
                    player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { Store.learnLength(r, it) }
                }
                // 🌙 The sound session is known by now (Media3 may never report a change of it).
                applyNight()
                if (!readyTold) { readyTold = true; host.onVideoReady(this@VideoTile) }
            }
            if (state == Player.STATE_ENDED && mode == Mode.WALL) wallNext()
            // A loop whose B is the very end can reach the end before the ticker sees B.
            val l = loop
            if (state == Player.STATE_ENDED && mode == Mode.NORMAL && l != null) { loopAround(l); return }
            // ⏭ The next one in the queue.
            if (state == Player.STATE_ENDED && mode == Mode.NORMAL) {
                saveProgress()
                host.nextInQueue(this@VideoTile)?.let { open(it); return }
                host.nextUp(this@VideoTile)?.let { showUpNext(it) }
            }
            if (state != Player.STATE_ENDED) dropUpNext()
            if (state == Player.STATE_ENDED) { setPlayIcon(false); saveProgress() }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mode == Mode.EDIT && mediaItem != null) {
                showEditPart(player.currentMediaItemIndex)
                host.onPlayingChanged()
                return
            }
            if (mode == Mode.CLIPS && mediaItem != null) {
                partItems[mediaItem.mediaId]?.let { showPart(it) }
                host.onPlayingChanged()
                return
            }
            if (mode != Mode.WALL || mediaItem == null) return
            val moved = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
            // ⏮ comes back to the clip moved on from (not to one it was itself used on).
            if (moved && mediaItem.mediaId != backItem) wallClip?.let { trail.passed(it) }
            if (moved) backItem = null
            wallItems[mediaItem.mediaId]?.let { showWallClip(it) }
            // Keep one clip queued ahead; drop the ones already played.
            val idx = player.currentMediaItemIndex
            if (idx > 0) {
                for (i in 0 until idx) wallItems.remove(player.getMediaItemAt(i).mediaId)
                player.removeMediaItems(0, idx)
            }
            when {
                moved -> newWallClip()
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> wallClipAgain()
                // Its file moved, or openWall is setting it up.
                else -> queueNextSoon()
            }
            host.onPlayingChanged()
        }

        override fun onPlayerError(error: PlaybackException) = handleError(error)

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            // The effect belongs to the old sound session: make it again on the new one.
            enhancer?.let { runCatching { it.release() } }
            enhancer = null
            applyBoost()
            night?.let { runCatching { it.release() } }
            night = null
            applyNight()
        }

        override fun onCues(cueGroup: CueGroup) {
            // The video's own subtitles (a subtitle file, when there is one, shows instead).
            if (ext == null) showCues(cueGroup.cues)
        }
    }

    /** Also called by tests, which can't make a real decoder fail on demand. */
    internal fun handleError(error: PlaybackException) {
        app.videobrowser.player.util.CrashLog.note("video: can't play (${error.errorCodeName}), ${host.tileCount()} showing")
        if (mode != Mode.WALL && error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED && decoderRetries < 2) {
            decoderRetries++
            retryingAfter = error
            removeCallbacks(retryDecoder)
            postDelayed(retryDecoder, 1000L * decoderRetries)
            return
        }
        if (mode != Mode.WALL && (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED || error.errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)) {
            val at = player.currentPosition
            if (DecodeMath.afresh(lastDecodeFailMs, at)) decodeRetries = 0
            lastDecodeFailMs = at
            if (decodeRetries < DecodeMath.TRIES) {
                decodeRetries++
                retryingAfter = error
                removeCallbacks(retryDecoder)
                postDelayed(retryDecoder, 1000L * decodeRetries)
                return
            }
        }
        cancelDecoderRetry()
        showError(error)
        // Skip a clip that can't play, so the wall keeps going; not when it was paused (left the app),
        // since moving on starts playing. Play on the paused tile tries the clip again.
        if (mode == Mode.WALL && player.playWhenReady) {
            removeCallbacks(recoverWall)
            postDelayed(recoverWall, 1500)
        }
        // A clips loop skips a part that can't play, the same way.
        if ((mode == Mode.CLIPS || mode == Mode.EDIT) && player.playWhenReady && player.mediaItemCount > 1 && ++clipFailures < player.mediaItemCount) {
            removeCallbacks(recoverClips)
            postDelayed(recoverClips, 1500)
        }
    }

    private fun showError(error: PlaybackException) {
        PlayOutcome.failed()
        buffering.visibility = GONE
        message.text = explain(error)
        message.visibility = VISIBLE
    }

    private fun explain(e: PlaybackException): String {
        val name = ref?.name ?: "this video"
        val ext = name.substringAfterLast('.', "").uppercase()
        // 🖥 Only on the PC, and it can't be asked now.
        if (app.videobrowser.player.data.MediaOpener.unavailable(e)) return app.videobrowser.player.data.MediaOpener.UNAVAILABLE
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ->
                if (host.tileCount() > 1) "The phone can't decode this many videos at once. Close one, or pick smaller files."
                else "The phone couldn't start playing this video."
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ->
                "This phone can't play ${if (ext.isNotEmpty()) "$ext files like this one" else "this file"}.\nVideo Browser on your PC can convert it."
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "Can't reach the PC. Is it on, and is the phone on the home Wi-Fi?"
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                "The PC refused this link. Play links last 12 hours: open it again from Video Browser."
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                "This video isn't on the phone any more."
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ->
                "VB Player can't read this file. Open it again from the library."
            else -> "Couldn't play this video (${e.errorCodeName})."
        }
    }

    /* ---------- seek bar ---------- */

    private inner class SeekEvents : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser) return
            host.onUserActivity()
            val d = barDuration()
            if (d <= 0) return
            val target = d * progress / SEEK_MAX
            time.text = Format.dur(target)
            // 🎯 The picture there, over the thumb; finer scrubbing shows the time to the hundredth.
            val src = frameSource(target)
            scrubPreview.at(src?.first, src?.second ?: 0, if (seek.fineness < 1f) Format.hundredths(target) else Format.dur(target))
            placePreview(progress)
            val now = SystemClock.uptimeMillis()
            if (now - lastSeekAt > 120) {
                lastSeekAt = now
                player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                seekOnBar(target)
            }
        }

        override fun onStartTrackingTouch(sb: SeekBar) {
            seeking = true
            (scrubPreview.layoutParams as LayoutParams).bottomMargin = barRoom + bottomBar.height + dp(4)
            scrubPreview.begin(width)
            placePreview(sb.progress)
        }

        override fun onStopTrackingTouch(sb: SeekBar) {
            seeking = false
            scrubPreview.end()
            val d = barDuration()
            if (d > 0) {
                player.setSeekParameters(SeekParameters.EXACT)
                userSeeked()
                seekOnBar(d * sb.progress / SEEK_MAX)
            }
        }
    }

    /* ---------- ticking: time, loops, saving ---------- */

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            paceTick()
            postDelayed(this, if (loop != null) 30 else 200)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(ticker)
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        dropUpNext()
        super.onDetachedFromWindow()
    }

    /* ⏭ Skipping the breaks the scene catalog found (Prefs.skipBreaks), and 🧠 the scenes learned to be usually skipped (Prefs.skipLearned). */
    private var breaksOf: List<app.videobrowser.player.catalog.CatalogMath.Look>? = null
    private var breaks: List<app.videobrowser.player.catalog.CatalogMath.Stretch> = emptyList()
    private var learned: List<app.videobrowser.player.catalog.CatalogMath.Stretch> = emptyList()
    private var learnedAt = 0L
    private val skipper = app.videobrowser.player.catalog.CatalogMath.BreakSkipper()
    private var breaksKey: String? = null
    private fun skipBreak(pos: Long) {
        val r = ref ?: return
        val looks = app.videobrowser.player.catalog.Catalog.looks(context, r.key) ?: return
        if (r.key != breaksKey) { breaksKey = r.key; skipper.reset(); learnedAt = 0 }
        if (looks !== breaksOf) {
            breaksOf = looks
            breaks = app.videobrowser.player.catalog.Catalog.stretches(context, r).orEmpty()
                .filter { it.kind == app.videobrowser.player.catalog.CatalogMath.Kind.BREAK }
            learnedAt = 0
        }
        // What was learned changes slowly: worked out again every few seconds.
        val now = SystemClock.elapsedRealtime()
        if (learnedAt == 0L || now - learnedAt > 5000) {
            learnedAt = now
            learned = if (Prefs.skipLearned) app.videobrowser.player.catalog.Taste.skipStretches(context, r) else emptyList()
        }
        val skips = app.videobrowser.player.catalog.TasteMath.union(if (Prefs.skipBreaks) breaks else emptyList(), if (Prefs.skipLearned) learned else emptyList())
        val to = skipper.next(skips, pos, player.isPlaying, seeking) ?: return
        val len = to - pos
        player.seekTo(to)
        tasteWatcher.movedTo(to)
        val ownSkip = learned.any { pos < it.endMs && to > it.startMs }
        // 👎 Turned down in 🔎 Found, or a kind of scene usually skipped: said which.
        val down = ownSkip && app.videobrowser.player.catalog.Taste.turnedDown(context, r).any { pos < it.endMs && to > it.startMs }
        val why = if (ownSkip && !down) app.videobrowser.player.catalog.Taste.sceneIn(context, r, pos, to) else null
        showBubble(when {
            down -> "⏭ Skipped ${app.videobrowser.player.util.Format.dur(len)}: turned down 👎"
            why == null -> "⏭ Break skipped (${app.videobrowser.player.util.Format.dur(len)})"
            else -> "⏭ Skipped ${app.videobrowser.player.util.Format.dur(len)}: ${why.label.lowercase()}"
        }, Gravity.CENTER)
    }

    /** The owner moved playback: a skipped stretch they land in plays, and a move ahead teaches 🧠 a skip. */
    private fun userSeeked() {
        skipper.userMoved()
        tasteWatcher.userMoved()
    }

    /** VB Player's own jump (keeping videos in step, a preview's cut): not the owner's skip, never learned from. */
    fun ownSeekTo(ms: Long) {
        player.seekTo(ms)
        tasteWatcher.movedTo(ms)
    }

    /* 🧠 Learning from what the owner watches and jumps over (videos looked through with 🔎 only). */
    private val tasteWatcher = app.videobrowser.player.catalog.TasteMath.Watcher()
    private var tasteKey: String? = null
    private fun learn(pos: Long) {
        val r = ref ?: return
        if (r.key != tasteKey) { tasteKey = r.key; tasteWatcher.reset() }
        val seen = tasteWatcher.next(pos, player.isPlaying, seeking || drag == Drag.SEEK) ?: return
        app.videobrowser.player.catalog.Taste.record(context, r, seen)
    }

    private fun tick() {
        val pos = player.currentPosition
        if (controlsShown) paintMarks()
        // An edit plays each part at its own speed, held to should anything else change it (not while
        // touch and hold plays fast).
        if (mode == Mode.EDIT && !holding) {
            editParts.getOrNull(editIndex())?.let { p -> if (player.playbackParameters.speed != p.speed) player.setPlaybackSpeed(p.speed) }
        }
        val l = loop
        if (l != null && player.isPlaying && (pos >= l.end - 30 || pos < l.start - 1500)) loopAround(l)
        if (mode == Mode.NORMAL && l == null) {
            learn(pos)
            if (Prefs.skipBreaks || Prefs.skipLearned) skipBreak(pos) else skipper.reset()
        } else { skipper.reset(); tasteWatcher.reset() }
        if (!seeking && controlsShown && mode == Mode.EDIT && SystemClock.elapsedRealtime() - lastStepAt > 1500) {
            // An edit: the whole edit's time (its parts at their speeds), the bar spanning all of it.
            val t = editPosition()
            val d = barDuration()
            if (d > 0) showAt(((t * SEEK_MAX) / d).toInt())
            val left = Prefs.showRemaining
            time.text = when {
                compact -> if (left) "−${Format.dur((d - t).coerceAtLeast(0))}" else Format.dur(t)
                left -> "${Format.dur(t)} / −${Format.dur((d - t).coerceAtLeast(0))}"
                else -> "${Format.dur(t)} / ${Format.dur(d)}"
            }
        } else if (!seeking && controlsShown && SystemClock.elapsedRealtime() - lastStepAt > 1500) {
            val d = duration()
            if (d > 0) showAt(((pos * SEEK_MAX) / d).toInt())
            // A clip in a clips loop: the time in the video, and where the clip ends (the bar spans the clip).
            val clip = segment?.clip?.takeIf { mode == Mode.CLIPS }
            val left = Prefs.showRemaining
            time.text = when {
                clip != null -> if (compact) Format.dur(clip.start + pos)
                    else if (left) "${Format.dur(clip.start + pos)} / −${Format.dur((clip.end - clip.start - pos).coerceAtLeast(0))}"
                    else "${Format.dur(clip.start + pos)} / ${Format.dur(clip.end)}"
                d <= 0 -> Format.dur(pos)
                compact -> if (left) "−${Format.dur((d - pos).coerceAtLeast(0))}" else Format.dur(pos)
                left -> "${Format.dur(pos)} / −${Format.dur((d - pos).coerceAtLeast(0))}"
                else -> "${Format.dur(pos)} / ${Format.dur(d)}"
            }
        }
        paintStats()
        val now = SystemClock.elapsedRealtime()
        if (player.isPlaying && now - lastPosSave > 5000) {
            lastPosSave = now
            saveProgress()
        }
    }

    /** 📊 What is playing and how: decoder, picture, frame rate, bit rate, dropped frames, speed. */
    private fun paintStats() {
        if (!host.showStats()) { stats.visibility = GONE; return }
        val f = player.videoFormat
        val dropped = player.videoDecoderCounters?.let { it.ensureUpdated(); it.droppedBufferCount } ?: 0
        val lines = buildList {
            add(if (videoDecoder.isEmpty()) "decoder: –" else "decoder: $videoDecoder" + (if (videoDecoderKind.isNotEmpty()) " ($videoDecoderKind)" else ""))
            if (f != null) {
                add(listOfNotNull(
                    "${f.width}×${f.height}",
                    f.frameRate.takeIf { it > 0 }?.let { String.format(java.util.Locale.US, "%.2f fps", it) },
                    f.sampleMimeType?.substringAfter('/'),
                    f.bitrate.takeIf { it > 0 }?.let { String.format(java.util.Locale.US, "%.1f Mb/s", it / 1_000_000.0) },
                ).joinToString(" · "))
            }
            add("dropped frames $dropped · speed ${Format.speed(player.playbackParameters.speed)} · decoding: ${Prefs.decoder}")
        }
        stats.text = lines.joinToString("\n")
        stats.visibility = VISIBLE
    }

    /** 📊 Turned on or off for the screen. */
    fun refreshStats() = paintStats()

    /** For tests: the stats text, when shown. */
    fun statsText(): String? = if (stats.visibility == VISIBLE) stats.text.toString() else null

    /** For tests: the video decoder it got, and whether hardware or software. */
    internal fun decoderUsed() = videoDecoder + (if (videoDecoderKind.isNotEmpty()) " ($videoDecoderKind)" else "")

    private fun addPlayTime(now: Long) {
        if (playStartedAt > 0) {
            ref?.let { Store.addPlayTime(it, now - playStartedAt) }
            playStartedAt = 0
        }
    }

    /** Remembers where this video was (not for clip wall tiles). */
    fun saveProgress() {
        app.videobrowser.player.catalog.Taste.save()
        val r = ref ?: return
        if (mode != Mode.NORMAL) return
        val d = duration()
        val p = player.currentPosition
        if (p > 0 || d > 0) Store.savePosition(r, p, d)
    }

    fun pause() {
        // ⏭ Paused or left (the screen stopped): no next video starts by itself.
        dropUpNext()
        removeCallbacks(recoverWall)
        removeCallbacks(recoverClips)
        removeCallbacks(startHold)
        endHold()
        // Waiting to try a decoder again: stop waiting, and say why it isn't playing (Play tries again).
        retryingAfter?.let { showError(it) }
        cancelDecoderRetry()
        cancelPendingTap()
        player.pause()
        saveProgress()
    }

    fun release() {
        if (released) return
        dropUpNext()
        framer?.release(); framer = null
        addPlayTime(SystemClock.elapsedRealtime())
        saveProgress()
        released = true
        BufferBudget.leave()
        removeCallbacks(ticker)
        removeCallbacks(queueNext)
        removeCallbacks(recoverWall)
        removeCallbacks(fadeTick)
        removeCallbacks(recoverClips)
        removeCallbacks(retryDecoder)
        removeCallbacks(hideBubble)
        removeCallbacks(startHold)
        removeCallbacks(subsTick)
        cancelPendingTap()
        enhancer?.let { runCatching { it.release() } }
        enhancer = null
        night?.let { runCatching { it.release() } }
        night = null
        player.release()
    }

    /** For tests: what the tile is showing. */
    fun describe(): String = "${ref?.name}|$mode|${if (compact) "compact" else "full"}"
    fun bubbleText(): String? = if (bubble.visibility == VISIBLE) bubble.text.toString() else ripple.text

    /** For tests: the double-tap ripple's side and words while it shows. */
    internal fun rippleShown(): String? = ripple.text
    fun messageText(): String? = if (message.visibility == VISIBLE) message.text.toString() else null
    fun textureView(): TextureView = texture

    companion object {
        /** ⏮ Resumed at least this far in: Start over is offered. */
        const val START_OVER_MIN_MS = 10_000L
        /** The saved edit a tile's [saveState] would play again (null if it plays videos, not an edit). */
        fun savedEdit(b: android.os.Bundle): app.videobrowser.player.data.Edit? =
            b.getString("edit")?.takeIf { b.getString("mode") == "edit" }?.let { Store.edit(it) }

        /** Every video a tile's [saveState] would play again: an edit's, all its parts' videos. */
        fun savedVideos(b: android.os.Bundle): List<VideoRef> =
            androidx.core.os.BundleCompat.getParcelableArrayList(b, "videos", VideoRef::class.java).orEmpty() +
                savedEdit(b)?.parts?.map { it.video }.orEmpty()

        const val SEEK_MAX = 10_000
        const val DOUBLE_TAP_MS = 300L
        const val TAP_MAX_MS = 350L
        /** Touch and hold this long to play fast. */
        const val HOLD_MS = 450L
        /** 🎯 How often auto-framing looks at the picture. */
        const val LOOK_MS = 900L
        const val IDLE_ENLARGE = 1.4f
        /** Larger than any real subtitle file. */
        const val MAX_SUBTITLE_BYTES = 10 * 1024 * 1024
        /** Subtitle files already read (by address), shared by the tiles: a loop comes round to them often. */
        private val readCache = object : LinkedHashMap<String, Pair<SubtitleFiles.Track, String>>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<SubtitleFiles.Track, String>>?) = size > 8
        }
    }
}
