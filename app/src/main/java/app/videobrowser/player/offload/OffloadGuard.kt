package app.videobrowser.player.offload

import android.content.Context
import app.videobrowser.player.data.VideoRef
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 🛡 The phone's file and the PC's copy of it never go at the same time (offload-rules S13).
 *
 * The PC is asked to delete its copy only because of a file on this phone. From then on ([hold], on disk
 * before the PC can hear of it) nothing in VB Player deletes, trashes or replaces that file until the PC
 * can't be at it any more. And the other way round: a file VB Player is about to delete, or asks Android
 * about, is no reason to delete anything on the PC ([take]).
 *
 * **Every way in VB Player to delete a video's file asks [take] first**, however it is deleted.
 * What is kept tells no video: only a hash of its address.
 */
object OffloadGuard {
    /** Asked last this long ago, the PC has deleted it or let the question go. */
    const val HELD_MS = 5 * 60_000L
    /** Android's question may stay open this long. (When it is over sooner, the PC's copy only stays a little longer.) */
    const val GOING_MS = 24 * 60 * 60_000L
    const val WORDS = "your PC may be deleting its copy of it right now. Try again in 5 minutes"
    /** [WORDS] as a message of its own. */
    const val SAID = "Not deleted from the phone: $WORDS"

    /** Milliseconds since the phone started, asleep or not. */
    @Volatile internal var clock: () -> Long = android.os.SystemClock::elapsedRealtime

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("offload.guard", Context.MODE_PRIVATE)
    private fun name(uri: String) = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    /** Before now: the phone was started again since, so all of its time counts. */
    private fun over(at: Long, ms: Long): Boolean = clock().let { now -> if (now >= at) now - at >= ms else now >= ms }

    /** By file: when it was last held, or taken. Null when that can't be read: then everything is. */
    private fun read(c: Context, key: String): MutableMap<String, Long>? = runCatching {
        val o = JSONObject(prefs(c).getString(key, null) ?: "{}")
        o.keys().asSequence().associateWithTo(HashMap()) { o.getLong(it) }
    }.getOrNull()

    private fun write(c: Context, key: String, m: Map<String, Long>, ms: Long): Boolean =
        prefs(c).edit().putString(key, JSONObject(m.filterValues { !over(it, ms) } as Map<*, *>).toString()).commit()

    /** The PC is about to be asked to delete its copy because [uri] is here. False: [uri] may be going itself, or it can't be written down. */
    @Synchronized internal fun hold(c: Context, uri: String): Boolean {
        if (going(c, uri)) return false
        return write(c, HELD, (read(c, HELD) ?: HashMap()).apply { put(name(uri), clock()) }, HELD_MS)
    }

    /** May the PC be deleting its copy of [uri] now? */
    @Synchronized fun held(c: Context, uri: String): Boolean = read(c, HELD).let { m -> m == null || m[name(uri)]?.let { !over(it, HELD_MS) } == true }

    /** Is VB Player deleting [uri], or Android asking about it? */
    @Synchronized internal fun going(c: Context, uri: String): Boolean = read(c, GOING).let { m -> m == null || m[name(uri)]?.let { !over(it, GOING_MS) } == true }

    /** Those of [refs] whose files must stay now, to be told with [WORDS]. The others may go: from here on the PC isn't asked to delete anything because of them. */
    @Synchronized fun take(c: Context, refs: Collection<VideoRef>): Set<VideoRef> {
        val stay = refs.filterTo(HashSet()) { held(c, it.uri) }
        val go = refs.filter { it !in stay && it.onPhone }
        if (go.isEmpty() || write(c, GOING, (read(c, GOING) ?: HashMap()).apply { go.forEach { put(name(it.uri), clock()) } }, GOING_MS)) return stay
        return refs.toHashSet()
    }

    /** [refs] stayed after all. */
    @Synchronized fun stayed(c: Context, refs: Collection<VideoRef>) { read(c, GOING)?.let { m -> if (refs.count { m.remove(name(it.uri)) != null } > 0) write(c, GOING, m, GOING_MS) } }

    internal fun resetForTest(c: Context) { prefs(c).edit().clear().commit(); clock = android.os.SystemClock::elapsedRealtime }

    private const val HELD = "held"
    private const val GOING = "going"
}
