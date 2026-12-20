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
        "--no-playlist-autostart", "--no-plugins-cache",
    )

    const val MISSING = "VB Desk plays videos with VLC, and VLC isn't installed on this PC. " +
        "Install VLC 3 (64-bit) from videolan.org, then open VB Desk again."

    /**
     * `-Dvbdesk.vlc=links` (or `VBDESK_VLC=links` in the environment) plays through
     * [LoopbackProxy] links instead of callbacks, to compare the two in the 9-tile benchmark.
     * Off by default.
     */
    val useLinks: Boolean by lazy { (System.getProperty("vbdesk.vlc") ?: System.getenv("VBDESK_VLC")) == "links" }

    /** The factory, or the reason there's none. */
    val factory: Result<MediaPlayerFactory> by lazy {
        runCatching {
            if (!NativeDiscovery().discover()) error(MISSING)
            MediaPlayerFactory(*ARGS)
        }.recoverCatching { e -> throw IllegalStateException(if (e.message == MISSING) MISSING else "$MISSING (${e::class.simpleName})", e) }
    }

    /** What to show instead of a picture when there's no libVLC. */
    fun trouble(): String? = factory.exceptionOrNull()?.let { MISSING }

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
 */
class FrameSink(private val maxW: Int) : BufferFormatCallback, RenderCallback {
    var frame by mutableStateOf<ImageBitmap?>(null); private set
    @Volatile private var info: ImageInfo? = null
    @Volatile var stopped = false
    private var bytes = ByteArray(0)

    override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
        val (w, h) = Vlc.fit(sourceWidth, sourceHeight, maxW)
        info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        return RV32BufferFormat(w, h)
    }

    override fun allocatedBuffers(buffers: Array<out ByteBuffer>) {}

    override fun display(mediaPlayer: MediaPlayer, nativeBuffers: Array<out ByteBuffer>, bufferFormat: BufferFormat) {
        if (stopped) return
        val i = info ?: return
        val b = nativeBuffers.firstOrNull() ?: return
        val n = i.width * i.height * 4
        if (bytes.size != n) bytes = ByteArray(n)
        b.rewind()
        if (b.remaining() < n) return
        b.get(bytes, 0, n)
        val img = Image.makeRaster(i, bytes, i.width * 4).toComposeImageBitmap()
        javax.swing.SwingUtilities.invokeLater { if (!stopped) frame = img }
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
    /** The media before [media], kept reachable a while longer: libVLC may still hold its callbacks. */
    private var previous: PhoneMedia? = null
    @Volatile var closed = false; private set

    var timeMs by mutableStateOf(0L); private set
    var lengthMs by mutableStateOf(0L); private set
    var isPlaying by mutableStateOf(false); private set
    var failed by mutableStateOf(false); private set

    /** Called (on libVLC's thread, through [submit]) when a media ends. */
    var onFinished: (() -> Unit)? = null

    init {
        player.videoSurface().set(factory.videoSurfaces().newVideoSurface(sink, sink, true))
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) = ui { timeMs = newTime }
            override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) = ui { lengthMs = newLength }
            override fun playing(mediaPlayer: MediaPlayer) = ui { isPlaying = true; failed = false }
            override fun paused(mediaPlayer: MediaPlayer) = ui { isPlaying = false }
            override fun stopped(mediaPlayer: MediaPlayer) = ui { isPlaying = false }
            override fun error(mediaPlayer: MediaPlayer) = ui { isPlaying = false; failed = true }
            override fun finished(mediaPlayer: MediaPlayer) {
                ui { isPlaying = false }
                // Never call the player from its own event thread.
                onFinished?.let { f -> mediaPlayer.submit { if (!closed) f() } }
            }
        })
    }

    private fun ui(f: () -> Unit) = javax.swing.SwingUtilities.invokeLater { if (!closed) f() }

    /** Plays [mid] from the phone through [upstream] (or through [proxy]'s link, see [Vlc.useLinks]). */
    @Synchronized
    fun play(upstream: LoopbackProxy.Upstream, proxy: LoopbackProxy?, mid: String, size: Long, vararg options: String) {
        if (closed) return
        val old = media
        if (Vlc.useLinks && proxy != null) {
            media = null
            player.media().play(proxy.url(mid), *options)
        } else {
            val m = PhoneMedia(upstream, mid, size)
            media = m
            player.media().play(m, *options)
        }
        old?.close()
        previous = old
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
        val m = media
        val p = previous
        media = null
        previous = null
        // Cut the bytes first, so a stuck read can't hold libVLC's stop.
        m?.close()
        Vlc.releaser.execute {
            runCatching { player.controls().stop() }
            runCatching { player.release() }
            // The callbacks stay reachable until libVLC has let them go.
            java.lang.ref.Reference.reachabilityFence(m)
            java.lang.ref.Reference.reachabilityFence(p)
        }
    }
}
