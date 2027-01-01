package app.videobrowser.desk

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * 🖼 libVLC's cover-art cache, kept free of private pictures (docs/DESK.md §8.13).
 *
 * libVLC 3 saves a video's embedded cover (an MP4 `covr` atom, an MKV attached picture, ID3
 * APIC) during plain playback, callback media included: `es_out`'s meta handling calls
 * `input_ExtractAttachmentAndCacheArt`, which writes `art.jpg` under
 * `<VLC's user folder>\art\artistalbum\<artist>\<album>\` or `...\art\arturl\<md5>\`. No libVLC
 * option turns that off. So while the private area is open:
 *
 * - [block]: VLC's `art` folder is put aside (renamed to [HELD]) and an empty file named `art`
 *   takes its place. libVLC's `mkdir` under it then fails, and so does its `fopen`: nothing is
 *   written. The empty file holds nothing.
 * - [release] (once every private player is let go): the empty file goes and the folder comes
 *   back. Then, in case the folder couldn't be put aside (a file in it held open by VLC itself),
 *   every file made under `art` since [block] is overwritten with zeros and deleted, with the
 *   folders made for it ([sweep], a fallback only: the bytes did reach the disk then).
 * - [recover] at start: a run that ended without [release] (a crash) is undone.
 *
 * [root] is VLC's user folder: `%APPDATA%\vlc` on Windows (or VLC's `portable` folder next to
 * the program, as libVLC looks there first), `~/.cache/vlc` elsewhere.
 */
class VlcArtCache(private val root: Path, private val now: () -> Long = System::currentTimeMillis) {
    private val art: Path get() = root.resolve("art")
    private val held: Path get() = root.resolve(HELD)
    /** When the current [block] began (wall time), or null. */
    @Volatile private var since: Long? = null

    /** Whether libVLC can't write art now (the marker file is in place). */
    val blocked: Boolean get() = isMarker(art)

    /** Private media may play from now: art can't be written. Never throws. */
    @Synchronized
    fun block() {
        if (since == null) since = now()
        runCatching {
            if (isMarker(art)) return
            if (Files.isDirectory(art, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.exists(held, LinkOption.NOFOLLOW_LINKS)) return
                Files.move(art, held, StandardCopyOption.ATOMIC_MOVE)
            } else if (Files.exists(art, LinkOption.NOFOLLOW_LINKS)) return
            Files.createDirectories(root)
            Files.createFile(art)
        }
    }

    /** Every private player is let go: the folder comes back, and anything made meanwhile goes. Never throws. */
    @Synchronized
    fun release() {
        val from = since ?: return
        since = null
        recover()
        runCatching { sweep(from) }
    }

    /** Undoes a [block] left behind (the marker goes, the folder comes back). Never throws. */
    @Synchronized
    fun recover() {
        runCatching {
            if (isMarker(art)) Files.delete(art)
            if (!Files.exists(art, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(held, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(held, art, StandardCopyOption.ATOMIC_MOVE)
            }
        }
    }

    /**
     * Every file under `art` made at [fromMs] or later is overwritten with zeros and deleted, then
     * every folder made then that is left empty (deepest first). Older entries stay.
     */
    internal fun sweep(fromMs: Long) {
        if (!Files.isDirectory(art, LinkOption.NOFOLLOW_LINKS)) return
        val made = Files.walk(art).use { s -> s.filter { it != art }.toList() }
            .filter { p -> runCatching { created(p) >= fromMs }.getOrDefault(false) }
        for (f in made.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }) runCatching { zeroAndDelete(f) }
        for (d in made.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.sortedByDescending { it.nameCount }) {
            runCatching { Files.delete(d) }
        }
    }

    private fun created(p: Path): Long =
        Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).creationTime().toMillis()

    private fun zeroAndDelete(f: Path) {
        runCatching {
            FileChannel.open(f, StandardOpenOption.WRITE).use { ch ->
                val zeros = ByteBuffer.allocate(64 * 1024)
                var left = ch.size()
                var at = 0L
                while (left > 0) {
                    zeros.clear().limit(minOf(left, zeros.capacity().toLong()).toInt())
                    val n = ch.write(zeros, at)
                    at += n; left -= n
                }
                ch.force(true)
            }
        }
        Files.delete(f)
    }

    private fun isMarker(p: Path): Boolean =
        Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && runCatching { Files.size(p) == 0L }.getOrDefault(false)

    companion object {
        /** What VB Desk renames VLC's `art` folder to while private media may play. */
        const val HELD = "art.vbdesk-held"

        /** VLC's user folder on this PC, as libVLC 3 finds it (`config_GetUserDir(VLC_CACHE_DIR)`). */
        fun forThisPc(): VlcArtCache {
            val root = if (DeskFiles.isWindows) {
                val exe = ProcessHandle.current().info().command().orElse(null)?.let { Path.of(it) }
                val portable = exe?.parent?.resolve("portable")
                if (portable != null && Files.isDirectory(portable)) portable
                else Path.of(System.getenv("APPDATA") ?: (System.getProperty("user.home") + "\\AppData\\Roaming"), "vlc")
            } else {
                val xdg = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
                Path.of(xdg ?: (System.getProperty("user.home") + "/.cache"), "vlc")
            }
            return VlcArtCache(root)
        }
    }
}
