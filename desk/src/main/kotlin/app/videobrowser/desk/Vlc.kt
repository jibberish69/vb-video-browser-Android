package app.videobrowser.desk

import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery

/**
 * 🎬 libVLC, found on this PC (VLC 3.x, 64-bit, installed as usual). When it isn't there, VB Desk
 * still opens and says so plainly, instead of failing.
 *
 * libVLC runs quiet, with no media library, no title on the picture and no stats: it logs the
 * links it plays, and VB Desk keeps those to itself (docs/DESK.md §10).
 */
object Vlc {
    val ARGS = arrayOf(
        "--quiet", "--no-stats", "--no-media-library", "--no-video-title-show", "--no-snapshot-preview",
        "--no-osd", "--no-metadata-network-access", "--no-sub-autodetect-file", "--intf=dummy",
    )

    const val MISSING = "VB Desk plays videos with VLC, and VLC isn't installed on this PC. " +
        "Install VLC 3 (64-bit) from videolan.org, then open VB Desk again."

    /** The factory, or the reason there's none. */
    val factory: Result<MediaPlayerFactory> by lazy {
        runCatching {
            if (!NativeDiscovery().discover()) error(MISSING)
            MediaPlayerFactory(*ARGS)
        }.recoverCatching { e -> throw IllegalStateException(if (e.message == MISSING) MISSING else "$MISSING (${e::class.simpleName})", e) }
    }

    /** Options for one clip: from [startMs] to [endMs], played [plays] times. */
    fun clipOptions(startMs: Long, endMs: Long, plays: Int): Array<String> = arrayOf(
        ":start-time=${secs(startMs)}", ":stop-time=${secs(endMs)}", ":input-repeat=${(plays - 1).coerceAtLeast(0)}", ":no-audio",
    )

    private fun secs(ms: Long) = String.format(java.util.Locale.ROOT, "%.3f", ms / 1000.0)
}
