package app.videobrowser.player.pc

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.core.content.IntentCompat
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity

/**
 * 🖥 A PC video's play link runs out after some hours. Whatever is about to open the player
 * (a whole video, a loop of clips, one clip, the clip wall, an edit or a timeline) passes through
 * here first: links old enough to have run out are renewed off the main thread, what was saved
 * for those videos follows the new links, and then the player opens.
 */
object PcLinks {
    /**
     * [parts] with their PC videos' run-out links renewed (blocking: call off the main thread), for a
     * saving job that may have waited hours. A link that can't be renewed stays as it was.
     */
    fun renewParts(c: android.content.Context, parts: List<app.videobrowser.player.data.EditPart>): List<app.videobrowser.player.data.EditPart> {
        if (!PcBrowser.isSignedIn(c)) return parts
        val fresh = HashMap<String, VideoRef>()
        // A newer link already fetched for a video (by another job or screen) is used as it is, if it's still fresh.
        parts.map { it.video }.filter { it.isRemote }.distinctBy { it.key }.forEach { r ->
            PcBrowser.latest(c, r).takeIf { it.uri != r.uri && !PcBrowser.stale(c, it) }?.let { fresh[r.key] = it }
        }
        parts.map { it.video }.filter { it.isRemote && it.key !in fresh }.distinctBy { it.key }.filter { PcBrowser.stale(c, it) }.forEach { r ->
            runCatching { PcBrowser.fresh(c, r, andFollow = false) }.onSuccess { fresh[r.key] = it }
        }
        if (fresh.isEmpty()) return parts
        // What was saved for those videos follows the new links (it tells the library screens: on the main thread).
        android.os.Handler(android.os.Looper.getMainLooper()).post { fresh.values.forEach { PcBrowser.follow(it) } }
        return parts.map { p -> fresh[p.video.key]?.let { p.copy(video = it) } ?: p }
    }

    private fun refs(i: Intent): List<VideoRef> = IntentCompat.getParcelableArrayListExtra(i, PlayerActivity.EXTRA_REFS, VideoRef::class.java).orEmpty()

    /** The PC videos this launch will play whose links have run out. */
    private fun stale(a: Activity, i: Intent): List<VideoRef> {
        if (i.component?.className != PlayerActivity::class.java.name || !PcBrowser.isSignedIn(a)) return emptyList()
        val wanted = ArrayList<VideoRef>(refs(i))
        i.getStringExtra(PlayerActivity.EXTRA_EDIT)?.let { id -> Store.edit(id)?.parts?.forEach { wanted += it.video } }
        // ▦ The clip wall plays clips of any video: every PC video that has clips.
        // (The private area's wall plays its own clips; from the Clips tab with private clips showing, both.)
        if (i.getStringExtra(PlayerActivity.EXTRA_MODE) == PlayerActivity.MODE_WALL) {
            val private = i.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false)
            val areas = if (private && i.getBooleanExtra(PlayerActivity.EXTRA_ALL_CLIPS, false)) listOf(false, true) else listOf(private)
            areas.forEach { p -> Store.all(private = p).forEach { if (it.ref.isRemote && it.clips.isNotEmpty()) wanted += it.ref } }
        }
        return wanted.filter { it.isRemote }.distinctBy { it.key }.filter { PcBrowser.stale(a, it) }
    }

    fun needed(a: Activity, i: Intent): Boolean = runCatching { stale(a, i).isNotEmpty() }.getOrDefault(false)

    /** Renews the links [i] needs, then runs [launch] with the intent (its videos pointing at the new links). */
    fun renewThen(a: Activity, i: Intent, launch: (Intent) -> Unit) {
        val old = stale(a, i)
        Thread {
            val fresh = HashMap<String, VideoRef>()
            var failed: String? = null
            // The network work here; moving what was saved (which tells the library screens) on the main thread.
            for (r in old) runCatching { PcBrowser.fresh(a, r, andFollow = false) }.onSuccess { fresh[r.key] = it }.onFailure { failed = it.message }
            a.runOnUiThread {
                fresh.values.forEach { PcBrowser.follow(it) }
                if (a.isDestroyed) return@runOnUiThread
                failed?.let { Toast.makeText(a, it, Toast.LENGTH_LONG).show() }
                val asked = refs(i)
                if (asked.isNotEmpty()) i.putParcelableArrayListExtra(PlayerActivity.EXTRA_REFS, ArrayList(asked.map { fresh[it.key] ?: it }))
                launch(i)
            }
        }.start()
    }
}
