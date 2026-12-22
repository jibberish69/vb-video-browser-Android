package app.videobrowser.player.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 🔒 Which video is it really? The player can be started by any app, and a hidden video is known by its name and
 * size: a link that says no size, or a wrong one, would pass for another video. So before the player opens anything,
 * what isn't known for sure is looked up here. What VB Player itself asks for, sizes and all, is known: it
 * carries a [mark] no other app has, and opens as fast as ever.
 */
internal object LinkCheck {
    private const val EXTRA_MARK = "vbMark"
    private const val AT_ONCE = 8
    /** For all of them together. What hasn't been looked up by then doesn't open. */
    @Volatile internal var longestMs = 10_000L
    @Volatile private var mark: String? = null

    /** Kept, as Android keeps the widget's and the notifications' intents longer than VB Player runs. */
    private fun mark(c: Context): String = mark ?: synchronized(this) {
        mark ?: c.applicationContext.getSharedPreferences("player_intents", Context.MODE_PRIVATE).let { p ->
            (p.getString("mark", null) ?: java.util.UUID.randomUUID().toString().also { p.edit().putString("mark", it).apply() }).also { mark = it }
        }
    }
    fun sign(c: Context, i: Intent): Intent = i.putExtra(EXTRA_MARK, mark(c))
    /** Made by VB Player: its videos are what they say they are. */
    fun own(c: Context, i: Intent) = i.getStringExtra(EXTRA_MARK) == mark(c)

    fun needed(refs: List<VideoRef>, own: Boolean) = refs.any { !own || it.isRemote && it.size < 0 }

    /** "HTTP://…" is a link too. */
    fun plain(u: Uri): Uri = u.normalizeScheme()

    /**
     * [refs] as they really are, each at its place; null for one that mustn't open here. Asks the network and other
     * apps: off the main thread. [ownFile]: is it in VB Player's own storage, where no other app has a video to open?
     */
    fun look(c: Context, refs: List<VideoRef>, own: Boolean, private: Boolean, allowed: (VideoRef) -> Boolean, ownFile: (Uri) -> Boolean): List<VideoRef?> {
        // (The private player shows hidden videos: there a size only tells which saved data is the video's.)
        val hidden = if (private) emptySet() else Store.privateNames()
        fun one(r: VideoRef): VideoRef? {
            if (own && !(r.isRemote && r.size < 0)) return r.takeIf(allowed)
            val u = plain(Uri.parse(r.uri)); val v = r.copy(uri = u.toString())
            if (v.isStored) return Store.storedAt(v.uri)?.ref?.takeIf(allowed)
            if (!v.isRemote) {
                if (ownFile(u)) return null
                return v.takeIf { allowed(it) && allowed(MediaRepo.fromUri(c, u)) }
            }
            val named = MediaRepo.nameFromPath(u) ?: v.name
            val sized = MediaRepo.withRemoteSize(v.copy(size = -1))
            // Nobody says how big it is (a live stream, or the PC is off): opened as such, but not under a hidden video's name.
            if (sized.size < 0) return (if (own) v else sized).takeIf { allowed(v) && it.name.lowercase(java.util.Locale.ROOT) !in hidden && named.lowercase(java.util.Locale.ROOT) !in hidden }
            return sized.takeIf { allowed(it) && allowed(it.copy(name = named)) }
        }
        val each = refs.distinct()
        val io = Executors.newFixedThreadPool(each.size.coerceIn(1, AT_ONCE)) { r -> Thread(r, "vb-links").apply { isDaemon = true } }
        val found = try {
            io.invokeAll(each.map { Callable { one(it) } }, longestMs, TimeUnit.MILLISECONDS).map { f -> runCatching { if (f.isCancelled) null else f.get() }.getOrNull() }
        } finally { io.shutdownNow() }
        val by = each.indices.associate { each[it] to found[it] }
        return refs.map { by[it] }
    }
}
