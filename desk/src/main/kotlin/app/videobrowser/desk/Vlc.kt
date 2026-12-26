package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.videobrowser.desk.clip.FrameClock
import app.videobrowser.desk.clip.FrameRing
import app.videobrowser.desk.clip.Transport
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * 🎬 libVLC, found on this PC (VLC 3.x, 64-bit, installed as usual). When it isn't there, VB Desk
 * still opens and says so plainly, instead of failing.
 *
 * libVLC runs quiet, with no media library, no title on the picture and no stats, and it gets
 * the phone's bytes through [PhoneMedia] callbacks, never a link (docs/DESK.md §10). Every player
 * comes from [factory], through [VlcTile]. No option stops libVLC from caching a video's embedded
 * cover on disk; [VlcArtCache] keeps it from doing so while the private area is open.
 */
object Vlc {
    val ARGS = arrayOf(
        "--quiet", "--no-stats", "--no-media-library", "--no-video-title-show", "--no-snapshot-preview",
        "--no-osd", "--no-metadata-network-access", "--no-sub-autodetect-file", "--intf=dummy",
        "--no-playlist-autostart",
    )

    const val MISSING = "VB Desk plays videos with VLC, and VLC isn't installed on this PC. " +
        "Install VLC 3 (64-bit) from videolan.org, then open VB Desk again."

    /**
     * `-Dvbdesk.vlc=links` (or `VBDESK_VLC=links` in the environment) plays through
     * [LoopbackProxy] links instead of callbacks, to compare the two in the 9-tile benchmark.
     * Off by default.
     */
    val useLinks: Boolean by lazy { (System.getProperty("vbdesk.vlc") ?: System.getenv("VBDESK_VLC")) == "links" }

    private val made = lazy {
        runCatching {
            if (!NativeDiscovery().discover()) error(MISSING)
            MediaPlayerFactory(*ARGS)
        }.recoverCatching { e -> throw IllegalStateException(if (e.message == MISSING) MISSING else "$MISSING (${e::class.simpleName})", e) }
    }

    /**
     * The factory, or the reason there's none. Made by [warmUp] off the window's thread (libVLC
     * loads its plugins then, which takes a moment); read it only once [ready].
     */
    val factory: Result<MediaPlayerFactory> by made

    /** True once [factory] has been made (or has failed); the screens wait for it. */
    var ready by mutableStateOf(false); private set
    private var starting: Thread? = null

    /** Starts libVLC in the background, once (called when the app opens). */
    @Synchronized
    fun warmUp() {
        if (starting != null) return
        starting = Thread({
            factory
            javax.swing.SwingUtilities.invokeLater { ready = true }
        }, "vbdesk-vlc-start").apply { isDaemon = true; start() }
    }

    /** What to show instead of a picture when there's no libVLC (null while it's still starting). */
    fun trouble(): String? = if (!ready) null else factory.exceptionOrNull()?.let { MISSING }

    /**
     * On quit: waits (at most [waitMs]) for every player to be stopped and released, then lets
     * libVLC itself go, so none of its threads is still calling into a JVM that is shutting down.
     */
    fun shutdown(waitMs: Long = 5_000) {
        val until = System.currentTimeMillis() + waitMs
        releaser.shutdown()
        runCatching { releaser.awaitTermination(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        starting?.let { t -> runCatching { t.join((until - System.currentTimeMillis()).coerceAtLeast(1)) } }
        if (releaser.isTerminated && made.isInitialized()) factory.getOrNull()?.let { f -> runCatching { f.release() } }
    }

    /** Later work for players (a failed tile's next try), off the window's thread. */
    internal val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vbdesk-vlc-timer").apply { isDaemon = true } }

    /** How long a wall tile whose clip failed waits before the next one: longer after each failure in a row. */
    fun retryDelayMs(failuresInARow: Int): Long = (1_500L shl (failuresInARow - 1).coerceIn(0, 5)).coerceAtMost(30_000)

    /** Options for one clip: from [startMs] to [endMs], played [plays] times. */
    fun clipOptions(startMs: Long, endMs: Long, plays: Int): Array<String> = arrayOf(
        ":start-time=${secs(startMs)}", ":stop-time=${secs(endMs)}", ":input-repeat=${(plays - 1).coerceAtLeast(0)}",
    )

    /**
     * Opens the media with no sound track picked (there is no track 99). Its sound is then never
     * decoded or opened, and [VlcTile.sound] can still pick one later. libVLC's own mute is one for
     * the whole program on Windows, so it can't silence one player and leave another.
     */
    internal const val SILENT = ":audio-track=99"

    private const val START = ":start-time="

    /** Where [options] start the media, in ms (0 when they don't say). */
    internal fun startMs(options: Array<out String>): Long =
        options.lastOrNull { it.startsWith(START) }?.removePrefix(START)?.toDoubleOrNull()?.let { Math.round(it * 1000) } ?: 0

    /** [options], starting at [ms] instead. */
    internal fun startingAt(options: Array<out String>, ms: Long): Array<String> =
        (options.filterNot { it.startsWith(START) } + (START + secs(ms))).toTypedArray()

    internal fun secs(ms: Long) = String.format(java.util.Locale.ROOT, "%.3f", ms / 1000.0)

    /** The picture size for a [srcW]×[srcH] video drawn at most [maxW] wide (even sizes, as libVLC likes). */
    fun fit(srcW: Int, srcH: Int, maxW: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return 2 to 2
        val w = minOf(srcW, maxW).coerceAtLeast(2)
        val h = (srcH.toLong() * w / srcW).toInt().coerceAtLeast(2)
        return (w and 1.inv()).coerceAtLeast(2) to (h and 1.inv()).coerceAtLeast(2)
    }

    /** Width over height of a [w]×[h] picture with [sar]:[base] pixels, filmed [turned] (0 when unknown). */
    internal fun shape(w: Int, h: Int, sar: Int, base: Int, turned: uk.co.caprica.vlcj.media.VideoOrientation?): Float {
        if (w <= 0 || h <= 0) return 0f
        val r = w.toFloat() / h * (if (sar > 0 && base > 0) sar.toFloat() / base else 1f)
        return when (turned) {
            uk.co.caprica.vlcj.media.VideoOrientation.LEFT_TOP, uk.co.caprica.vlcj.media.VideoOrientation.LEFT_BOTTOM,
            uk.co.caprica.vlcj.media.VideoOrientation.RIGHT_TOP, uk.co.caprica.vlcj.media.VideoOrientation.RIGHT_BOTTOM -> 1 / r
            else -> r
        }
    }

    /** Players are let go here, off the window's thread and libVLC's own (vlcj forbids both). */
    internal val releaser = Executors.newSingleThreadExecutor { r -> Thread(r, "vbdesk-vlc-release").apply { isDaemon = true } }

    /** Runs [f] once every player closed before this call has been let go (at once after [shutdown]). */
    fun afterReleases(f: () -> Unit) {
        val r = Runnable { runCatching(f) }
        try { releaser.execute(r) } catch (_: java.util.concurrent.RejectedExecutionException) { r.run() }
    }
}

/**
 * 🖼 libVLC's pictures for Compose: libVLC draws each frame (RV32, scaled to at most [maxW] wide)
 * into memory, and [frame] holds it as an image. Nothing is written anywhere.
 *
 * Each picture is a native Skia image, so they are not left for the garbage collector: a frame
 * that comes while the one before hasn't reached the window yet is dropped, and an image is
 * erased and closed once two newer ones have been shown (by then the window has drawn past it).
 * The picture shown two frames back is erased too (its pixels set to zero; the garbage
 * collector frees it). [wipe], once libVLC has let the player go, zeroes the staging bytes and
 * erases every picture still held, so a private video's last frames don't stay in memory.
 *
 * With a [ring] (the big player, ROADMAP-5 §4.7) every decoded frame is also kept a while with its
 * time from [FrameClock]: [back] and [forward] show the frame before or after at once, and
 * [shownMs] is the time of the frame on screen. The wall's tiles keep none.
 */
class FrameSink(
    private val maxW: Int,
    private val ring: FrameRing? = null,
    private val mono: () -> Long = { System.nanoTime() / 1_000_000 },
) : BufferFormatCallback, RenderCallback {
    var frame by mutableStateOf<ImageBitmap?>(null); private set
    /** The time of the frame on screen, in ms of the video (with a [ring] only). */
    var shownMs by mutableStateOf(0L); private set
    /** Guarded by this sink's monitor, as the [ring] is. */
    private val clock = FrameClock()
    /** Called (on libVLC's thread) for each new frame kept in the [ring]. */
    @Volatile internal var onTaken: (() -> Unit)? = null
    // The window's thread only: which kept frame is on screen, and whether the owner stepped back to it.
    private var shownSeq = 0L
    var steppedBack = false; private set
    /**
     * The picture's own shape, width over height (0: as [frame] is). libVLC gives the frame with the
     * decoder's padding counted as picture (640×386 for 640×360) and wide pixels squeezed, so the
     * frame's own size isn't it. It changes with the first frame shown after [shape] was read.
     */
    var aspect by mutableStateOf(0f); private set
    /** [aspect] of the media playing now, from its video track. */
    @Volatile internal var shape = 0f
    @Volatile private var info: ImageInfo? = null
    @Volatile var stopped = false
    private var bytes = ByteArray(0)
    private val pending = java.util.concurrent.atomic.AtomicBoolean(false)
    // The window's thread only.
    private var shown: Image? = null
    private var before: Image? = null
    /** The frame shown before [frame], erased when the next one comes. */
    private var frameBefore: ImageBitmap? = null

    override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
        val (w, h) = Vlc.fit(sourceWidth, sourceHeight, maxW)
        synchronized(this) {
            // A picture of another shape: the frames kept can't be drawn as it.
            if (info?.let { it.width != w || it.height != h } == true) ring?.cut()
            info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        }
        return RV32BufferFormat(w, h)
    }

    override fun allocatedBuffers(buffers: Array<out ByteBuffer>) {}

    /**
     * Once libVLC has let the player go (no frame comes after): the staging bytes are zeroed
     * here, and on the window's thread every picture still held is erased and let go.
     */
    internal fun wipe() {
        synchronized(this) { bytes.fill(0); ring?.wipe() }
        javax.swing.SwingUtilities.invokeLater { clearPictures() }
    }

    /** The window's thread: every picture held is erased (and the images closed). */
    internal fun clearPictures() {
        frame?.let(::erase)
        frameBefore?.let(::erase)
        frame = null
        frameBefore = null
        shown?.let(::scrub)
        before?.let(::scrub)
        shown = null
        before = null
    }

    override fun display(mediaPlayer: MediaPlayer, nativeBuffers: Array<out ByteBuffer>, bufferFormat: BufferFormat) {
        nativeBuffers.firstOrNull()?.let(::take)
    }

    /** One frame from libVLC's buffer [b] (libVLC's thread). */
    internal fun take(b: ByteBuffer) {
        if (stopped) return
        val i = info ?: return
        val n = i.width * i.height * 4
        b.rewind()
        if (b.remaining() < n) return
        if (ring != null) return keep(ring, b, n)
        // The window hasn't taken the last picture yet: skip this one.
        if (!pending.compareAndSet(false, true)) return
        val img = synchronized(this) {
            if (bytes.size != n) { bytes.fill(0); bytes = ByteArray(n) }
            b.get(bytes, 0, n)
            Image.makeRaster(i, bytes, i.width * 4)
        }
        javax.swing.SwingUtilities.invokeLater {
            pending.set(false)
            show(img)
        }
    }

    /** [img] on the window (its thread). */
    private fun show(img: Image) {
        if (stopped) { scrub(img); return }
        before?.let(::scrub)
        before = shown
        shown = img
        frameBefore?.let(::erase)
        frameBefore = frame
        aspect = shape
        frame = img.toComposeImageBitmap()
    }

    /* ---------- 🎞 the frames kept ---------- */

    /** [take] with a ring: the frame is kept with its time, and the window shows the newest one. */
    private fun keep(ring: FrameRing, b: ByteBuffer, n: Int) {
        synchronized(this) {
            if (stopped) return
            if (bytes.size != n) { bytes.fill(0); bytes = ring.array(n) }
            b.get(bytes, 0, n)
            val shot = clock.frame(mono()) { ring.same(bytes) } ?: return
            if (shot.cut) ring.cut()
            ring.add(shot.ms, bytes)
            bytes = ring.array(n)
        }
        onTaken?.invoke()
        // Frames that come faster than the window draws are kept but not each shown.
        if (pending.compareAndSet(false, true)) javax.swing.SwingUtilities.invokeLater {
            pending.set(false)
            if (!steppedBack) showKept { it.last }
        }
    }

    /** Shows the kept frame [pick] chooses (the window's thread). False when there's none. */
    private fun showKept(pick: (FrameRing) -> FrameRing.Frame?): Boolean {
        if (stopped) return false
        var ms = 0L
        val img = synchronized(this) {
            val f = ring?.let(pick) ?: return false
            val i = info ?: return false
            if (f.seq == shownSeq && frame != null) { shownMs = f.ms; return true }
            shownSeq = f.seq
            ms = f.ms
            Image.makeRaster(i, f.bytes, i.width * 4)
        }
        show(img)
        shownMs = ms
        return true
    }

    /** One frame back from the one on screen, from the frames kept. False when it isn't among them. */
    fun back(): Boolean = showKept { it.before(shownSeq) }.also { if (it) steppedBack = true }

    /** After [back]: one frame on, from the frames kept. False when the newest is on screen. */
    fun forward(): Boolean {
        if (!steppedBack) return false
        if (!showKept { it.after(shownSeq) }) { steppedBack = false; return false }
        if (synchronized(this) { ring?.last?.seq == shownSeq }) steppedBack = false
        return true
    }

    /** The player goes to [ms]: what's kept doesn't lead up to it, and that's the time shown from now on. */
    internal fun seeking(ms: Long) {
        synchronized(this) { ring?.cut(); clock.seek(ms, mono()) }
        steppedBack = false
        shownMs = ms
    }

    internal fun stepping() = synchronized(this) { clock.step(mono()) }
    internal fun playing(on: Boolean) = synchronized(this) { clock.playing(on, mono()) }
    internal fun rate(r: Float) = synchronized(this) { clock.rate(r, mono()) }
    internal fun vlcTime(ms: Long) = synchronized(this) { if (ring != null && clock.time(ms, mono())) ring.cut() }
    internal fun vlcLength(ms: Long) = synchronized(this) { clock.lengthMs = ms }
    var frameMs: Double
        get() = synchronized(this) { clock.frameMs }
        internal set(v) = synchronized(this) { clock.frameMs = v }

    /** For the tests: the staging bytes and the images held now. */
    internal fun stagingBytes(): ByteArray = synchronized(this) { bytes }
    internal fun heldImages(): List<Image> = listOfNotNull(shown, before)

    private companion object {
        /** A picture's pixels set to zero (if it is drawn once more, it shows black). */
        fun erase(b: ImageBitmap) { runCatching { b.asSkiaBitmap().erase(0) } }

        /** An image's pixels set to zero, then the image closed. */
        fun scrub(img: Image) {
            runCatching { img.peekPixels()?.let { px -> try { px.erase(0) } finally { px.close() } } }
            runCatching { img.close() }
        }
    }
}

/**
 * 📺 One libVLC player drawing into a [FrameSink]: the single player, or one tile of the wall.
 * [close] stops it, cuts its media and lets libVLC go (once; later calls do nothing).
 */
class VlcTile(factory: MediaPlayerFactory, maxW: Int, keepFrames: Boolean = false) : Closeable, Transport {
    val sink = FrameSink(maxW, if (keepFrames) FrameRing() else null)
    val player: EmbeddedMediaPlayer = factory.mediaPlayers().newEmbeddedMediaPlayer()
    private var media: PhoneMedia? = null
    /** Holds libVLC calls that change the media in order; [close] never takes it. */
    private val playing = java.util.concurrent.locks.ReentrantLock()
    /** Failures in a row (reset when a media plays), for [Vlc.retryDelayMs]. */
    @Volatile private var failures = 0
    /** The media before [media], kept reachable a while longer: libVLC may still hold its callbacks. */
    private var previous: PhoneMedia? = null
    @Volatile var closed = false; private set

    var timeMs by mutableStateOf(0L); private set
    var lengthMs by mutableStateOf(0L); private set
    var isPlaying by mutableStateOf(false); private set
    var failed by mutableStateOf(false); private set

    /** Meant to be playing (what was asked last; libVLC's own [isPlaying] follows a moment later). */
    override var going by mutableStateOf(false); private set
    /** The media played to its end: libVLC takes no seek then, it has to be opened again. */
    override var ended by mutableStateOf(false); private set
    /** Opens the media again from a time (what [play] was last given). The player's thread. */
    @Volatile private var again: ((Long) -> Unit)? = null
    /** [going], for libVLC's threads. */
    @Volatile private var wanted = false
    /** Opened again only to look at this time: pause there as soon as a frame is here (-1: no). */
    @Volatile private var holdAt = -1L

    /**
     * Called (on libVLC's thread, through [submit]) when a media ends, and also, after a pause
     * that grows with each failure in a row, when it fails: a wall tile moves on either way.
     */
    @Volatile var onFinished: (() -> Unit)? = null

    init {
        player.videoSurface().set(factory.videoSurfaces().newVideoSurface(sink, sink, true))
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) = run { sink.vlcTime(newTime); ui { timeMs = newTime } }
            override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) = run { sink.vlcLength(newLength); ui { lengthMs = newLength } }
            override fun playing(mediaPlayer: MediaPlayer) {
                failures = 0
                // Asked to pause meanwhile: the frames still coming are the last ones.
                if (!keepFrames || wanted) sink.playing(true)
                mediaPlayer.submit { readTrack(); useSound() }
                ui { isPlaying = true; failed = false }
            }
            override fun paused(mediaPlayer: MediaPlayer) { sink.playing(false); ui { isPlaying = false } }
            override fun stopped(mediaPlayer: MediaPlayer) { sink.playing(false); ui { isPlaying = false } }
            override fun error(mediaPlayer: MediaPlayer) {
                sink.playing(false)
                ui { isPlaying = false; failed = true; wants(false) }
                if (onFinished == null) return
                failures++
                Vlc.timer.schedule({
                    onFinished?.let { f -> if (!closed) mediaPlayer.submit { if (!closed) f() } }
                }, Vlc.retryDelayMs(failures), java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            override fun finished(mediaPlayer: MediaPlayer) {
                sink.playing(false)
                ui { isPlaying = false; wants(false); ended = true }
                // Never call the player from its own event thread.
                onFinished?.let { f -> mediaPlayer.submit { if (!closed) f() } }
            }
        })
        if (keepFrames) sink.onTaken = {
            val at = holdAt
            // A few frames have run on by the time it's paused: back to the one asked for.
            if (at >= 0) { holdAt = -1; ui { if (!going) { hold(); seek(at) } } }
        }
    }

    /** The picture's shape and one frame's length, from the video track (the player's thread, never libVLC's event thread). */
    private fun readTrack() {
        if (closed) return
        runCatching {
            val v = player.media().info()?.videoTracks()?.firstOrNull() ?: return
            sink.shape = Vlc.shape(v.width(), v.height(), v.sampleAspectRatio(), v.sampleAspectRatioBase(), v.orientation())
            if (v.frameRate() > 0 && v.frameRateBase() > 0) sink.frameMs = 1000.0 * v.frameRateBase() / v.frameRate()
        }
    }

    private fun ui(f: () -> Unit) = javax.swing.SwingUtilities.invokeLater { if (!closed) f() }

    /**
     * Plays [mid] from the phone through [upstream] (or through [proxy]'s link, see [Vlc.useLinks]).
     * Call it on the player's own thread ([EmbeddedMediaPlayer.submit]), not the window's.
     *
     * libVLC stops the old media inside this call and waits for its reader. When that hasn't
     * happened within [CUT_MS] (a read stuck on a phone that went quiet), the old media is cut,
     * so the read ends and the call returns. (It isn't cut at once: a media cut while it plays
     * reports an error, and the wall would skip a clip for nothing.) The monitor is held only to
     * swap the fields, never across a libVLC call, so [close] never waits for libVLC.
     */
    fun play(upstream: LoopbackProxy.Upstream, proxy: LoopbackProxy?, mid: String, size: Long, vararg options: String) {
        val start = Vlc.startMs(options)
        again = { at -> play(upstream, proxy, mid, size, *Vlc.startingAt(options, at)) }
        val hold = holdAt >= 0
        wanted = !hold
        ui { sink.seeking(start); going = !hold; ended = false }
        playing.lock()
        try {
            val links = Vlc.useLinks && proxy != null
            val m = if (links) null else PhoneMedia(upstream, mid, size)
            val old: PhoneMedia?
            synchronized(this) {
                if (closed) { m?.close(); return }
                old = media
                media = m
                previous = old
            }
            val cut = old?.let { o -> Vlc.timer.schedule({ o.close() }, CUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
            try {
                val o = if (loud) options else arrayOf(*options, Vlc.SILENT)
                if (m == null) player.media().play(proxy!!.url(mid), *o) else player.media().play(m, *o)
            } finally {
                cut?.cancel(false)
                old?.close()
            }
        } finally { playing.unlock() }
    }

    fun togglePause() { if (going) hold() else resume() }

    /* ---------- ⌨ what the keyboard drives (the window's thread) ---------- */

    override val shownMs: Long get() = sink.shownMs
    override val frameMs: Double get() = sink.frameMs

    override fun resume() {
        if (closed) return
        holdAt = -1
        // From the frame on screen: libVLC itself is ahead of one stepped back to.
        val at = shownMs
        val back = sink.steppedBack
        if (ended) return reopen(if (back) at else 0, hold = false)
        if (back) seek(at)
        wants(true)
        player.controls().setPause(false)
    }

    override fun hold() {
        if (closed) return
        wants(false)
        // From now on: a frame that still comes is one frame on, not a jump in time.
        sink.playing(false)
        if (!ended) player.controls().setPause(true)
    }

    private fun wants(on: Boolean) { going = on; wanted = on }

    override fun seek(ms: Long) {
        if (closed) return
        val at = ms.coerceAtLeast(0)
        if (ended) return reopen(at, hold = true)
        if (holdAt >= 0) holdAt = at
        sink.seeking(at)
        // Half a frame early: libVLC shows the first frame from there on, so this one, not the next.
        player.controls().setTime((at - Math.round(sink.frameMs / 2)).coerceAtLeast(0))
    }

    override fun step() {
        if (closed) return
        if (going) hold()
        if (sink.forward() || ended) return
        sink.stepping()
        player.controls().nextFrame()
    }

    override fun back() {
        if (closed) return
        if (going) hold()
        if (sink.back()) return
        val at = shownMs
        if (at > 0) seek((at - Math.round(sink.frameMs)).coerceAtLeast(0))
    }

    override fun rate(r: Float) {
        if (closed) return
        sink.rate(r)
        player.controls().setRate(r)
    }

    /** After the end: the media again, from [ms] ([hold]: only to show the frame there). */
    private fun reopen(ms: Long, hold: Boolean) {
        val f = again ?: return
        ended = false
        wants(!hold)
        holdAt = if (hold) ms else -1
        sink.seeking(ms)
        player.submit { if (!closed) f(ms) }
    }

    /* ---------- 🔊 sound, and the tracks ---------- */

    /** Whether its sound plays, and how loud (100: as recorded, up to 200). */
    @Volatile private var loud = false
    @Volatile private var volume = 100

    /** 🔊 Sound on or off, at [volume] percent; it stays so for whatever this player plays next. */
    fun sound(on: Boolean, volume: Int = this.volume) {
        loud = on
        this.volume = volume.coerceIn(0, 200)
        if (!closed) player.submit { useSound() }
    }

    /** Puts the sound as asked (the player's thread). Only one player at a time has sound, so the volume is that one's. */
    private fun useSound() {
        if (closed) return
        val a = player.audio()
        if (!loud) { if (a.track() != -1) a.setTrack(-1); return }
        if (a.track() == -1) a.trackDescriptions().firstOrNull { it.id() != -1 }?.let { a.setTrack(it.id()) }
        if (a.isMute) a.isMute = false
        a.setVolume(volume)
    }

    /** A sound or subtitle track of the video ([id] -1: none). */
    class Track(val id: Int, val name: String, val picked: Boolean)

    /** The sound tracks, for a menu. */
    fun soundTracks(): List<Track> = tracks({ player.audio().trackDescriptions() }, { player.audio().track() }).filter { it.id != -1 }

    /** The subtitle tracks inside the file, for a menu (the first is "off"). */
    fun subtitles(): List<Track> = tracks({ player.subpictures().trackDescriptions() }, { player.subpictures().track() })

    private fun tracks(all: () -> List<uk.co.caprica.vlcj.player.base.TrackDescription>, now: () -> Int): List<Track> = if (closed) emptyList() else
        runCatching { val at = now(); all().map { Track(it.id(), if (it.id() == -1) "Off" else it.description().orEmpty().ifBlank { "Track ${it.id()}" }, it.id() == at) } }.getOrDefault(emptyList())

    fun pickSound(id: Int) { if (!closed) { loud = true; player.submit { if (!closed) player.audio().setTrack(id) } } }
    fun pickSubtitles(id: Int) { if (!closed) player.submit { if (!closed) player.subpictures().setTrack(id) } }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        sink.stopped = true
        onFinished = null
        again = null
        sink.onTaken = null
        val m: PhoneMedia?
        val p: PhoneMedia?
        synchronized(this) {
            m = media
            p = previous
            media = null
            previous = null
        }
        // Cut the bytes first, so a stuck read can't hold libVLC's stop.
        m?.close()
        p?.close()
        val release = Runnable {
            // Never while a play() is inside libVLC (its media is cut above, so it ends).
            playing.lock()
            try {
                runCatching { player.controls().stop() }
                runCatching { player.release() }
            } finally { playing.unlock() }
            // No frame comes any more: the staging bytes and every picture held go.
            sink.wipe()
            // The callbacks stay reachable until libVLC has let them go.
            java.lang.ref.Reference.reachabilityFence(m)
            java.lang.ref.Reference.reachabilityFence(p)
        }
        // After Vlc.shutdown (quitting) there's no releaser: the player is let go here.
        try { Vlc.releaser.execute(release) } catch (_: java.util.concurrent.RejectedExecutionException) { release.run() }
    }

    companion object {
        /** How long [play] lets libVLC stop the old media before cutting its bytes. */
        const val CUT_MS = 2_000L
    }
}
