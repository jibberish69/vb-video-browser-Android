package app.videobrowser.desk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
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
 * comes from [factory], through [VlcTile].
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

    /** Options for one clip: from [startMs] to [endMs], played [plays] times, without sound. */
    fun clipOptions(startMs: Long, endMs: Long, plays: Int): Array<String> = arrayOf(
        ":start-time=${secs(startMs)}", ":stop-time=${secs(endMs)}", ":input-repeat=${(plays - 1).coerceAtLeast(0)}", ":no-audio",
    )

    internal fun secs(ms: Long) = String.format(java.util.Locale.ROOT, "%.3f", ms / 1000.0)

    /** The picture size for a [srcW]×[srcH] video drawn at most [maxW] wide (even sizes, as libVLC likes). */
    fun fit(srcW: Int, srcH: Int, maxW: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return 2 to 2
        val w = minOf(srcW, maxW).coerceAtLeast(2)
        val h = (srcH.toLong() * w / srcW).toInt().coerceAtLeast(2)
        return (w and 1.inv()).coerceAtLeast(2) to (h and 1.inv()).coerceAtLeast(2)
    }

    /** Players are let go here, off the window's thread and libVLC's own (vlcj forbids both). */
    internal val releaser = Executors.newSingleThreadExecutor { r -> Thread(r, "vbdesk-vlc-release").apply { isDaemon = true } }
}

/**
 * 🖼 libVLC's pictures for Compose: libVLC draws each frame (RV32, scaled to at most [maxW] wide)
 * into memory, and [frame] holds it as an image. Nothing is written anywhere.
 *
 * Each picture is a native Skia image, so they are not left for the garbage collector: a frame
 * that comes while the one before hasn't reached the window yet is dropped, and an image is
 * closed once two newer ones have been shown (by then the window has drawn past it).
 */
class FrameSink(private val maxW: Int) : BufferFormatCallback, RenderCallback {
    var frame by mutableStateOf<ImageBitmap?>(null); private set
    @Volatile private var info: ImageInfo? = null
    @Volatile var stopped = false
    private var bytes = ByteArray(0)
    private val pending = java.util.concurrent.atomic.AtomicBoolean(false)
    // The window's thread only.
    private var shown: Image? = null
    private var before: Image? = null

    override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
        val (w, h) = Vlc.fit(sourceWidth, sourceHeight, maxW)
        info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        return RV32BufferFormat(w, h)
    }

    override fun allocatedBuffers(buffers: Array<out ByteBuffer>) {}

    /** The last picture's bytes zeroed (once libVLC has let the player go, so no frame comes after). */
    internal fun wipe() { synchronized(this) { bytes.fill(0) } }

    override fun display(mediaPlayer: MediaPlayer, nativeBuffers: Array<out ByteBuffer>, bufferFormat: BufferFormat) {
        if (stopped) return
        val i = info ?: return
        val b = nativeBuffers.firstOrNull() ?: return
        val n = i.width * i.height * 4
        b.rewind()
        if (b.remaining() < n) return
        // The window hasn't taken the last picture yet: skip this one.
        if (!pending.compareAndSet(false, true)) return
        val img = synchronized(this) {
            if (bytes.size != n) bytes = ByteArray(n)
            b.get(bytes, 0, n)
            Image.makeRaster(i, bytes, i.width * 4)
        }
        javax.swing.SwingUtilities.invokeLater {
            pending.set(false)
            if (stopped) { img.close(); return@invokeLater }
            before?.close()
            before = shown
            shown = img
            frame = img.toComposeImageBitmap()
        }
    }
}

/**
 * 📺 One libVLC player drawing into a [FrameSink]: the single player, or one tile of the wall.
 * [close] stops it, cuts its media and lets libVLC go (once; later calls do nothing).
 */
class VlcTile(factory: MediaPlayerFactory, maxW: Int) : Closeable {
    val sink = FrameSink(maxW)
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

    /**
     * Called (on libVLC's thread, through [submit]) when a media ends, and also, after a pause
     * that grows with each failure in a row, when it fails: a wall tile moves on either way.
     */
    @Volatile var onFinished: (() -> Unit)? = null

    init {
        player.videoSurface().set(factory.videoSurfaces().newVideoSurface(sink, sink, true))
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) = ui { timeMs = newTime }
            override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) = ui { lengthMs = newLength }
            override fun playing(mediaPlayer: MediaPlayer) { failures = 0; ui { isPlaying = true; failed = false } }
            override fun paused(mediaPlayer: MediaPlayer) = ui { isPlaying = false }
            override fun stopped(mediaPlayer: MediaPlayer) = ui { isPlaying = false }
            override fun error(mediaPlayer: MediaPlayer) {
                ui { isPlaying = false; failed = true }
                if (onFinished == null) return
                failures++
                Vlc.timer.schedule({
                    onFinished?.let { f -> if (!closed) mediaPlayer.submit { if (!closed) f() } }
                }, Vlc.retryDelayMs(failures), java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            override fun finished(mediaPlayer: MediaPlayer) {
                ui { isPlaying = false }
                // Never call the player from its own event thread.
                onFinished?.let { f -> mediaPlayer.submit { if (!closed) f() } }
            }
        })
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
                if (m == null) player.media().play(proxy!!.url(mid), *options) else player.media().play(m, *options)
            } finally {
                cut?.cancel(false)
                old?.close()
            }
        } finally { playing.unlock() }
    }

    fun togglePause() { if (!closed) player.controls().pause() }
    fun seek(ms: Long) { if (!closed) player.controls().setTime(ms.coerceAtLeast(0)) }
    fun mute(on: Boolean) { if (!closed) player.audio().setMute(on) }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        sink.stopped = true
        onFinished = null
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
            // No frame comes any more: the last one's bytes go.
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
