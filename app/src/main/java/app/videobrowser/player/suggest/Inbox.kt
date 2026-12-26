package app.videobrowser.player.suggest

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.catalog.CatalogMath
import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.clips.FrameSource
import app.videobrowser.player.clips.SceneFiles
import app.videobrowser.player.clips.SceneScan
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** ✨ One suggested clip of the video [key]. [why]: see [SuggestMath.label]. */
data class Suggestion(val key: String, val start: Long, val end: Long, val score: Double, val why: String, val made: Long) {
    val range: LongRange get() = start..end
    val id: String get() = "$start-$end@$key"
}

/**
 * ⚙ Whether clips are suggested from new videos: off until the owner has rated
 * [SuggestMath.RATED_TO_START] clips, then on unless turned off. Counts ratings of **public** videos
 * only (docs/ROADMAP-5.md §0.4), so private ones never change what Settings shows.
 */
object SuggestGate {
    /** In the app's settings, so ⚙ Reset to defaults can take it with the others. */
    const val PREF = "suggestClips"
    private fun prefs(c: Context) = c.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    /** Enough public clips rated (turned off ones too: their stars still stand). */
    fun open(): Boolean = synchronized(Store) {
        Store.all(Store.Viewer(private = false, decoy = false)).filterNot { SuggestTask.builtIn(it.ref) }
            .sumOf { r -> r.clips.count { it.rating > 0 } } >= SuggestMath.RATED_TO_START
    }

    fun on(c: Context): Boolean = prefs(c).getBoolean(PREF, true) && open()

    /** Turned on or off by the owner. Nothing to choose before the gate is [open]. */
    fun set(c: Context, on: Boolean) { if (open()) prefs(c).edit().putBoolean(PREF, on).apply() }

    private const val RATE_FIRST = "Rate a few clips first so suggestions match your taste"

    /** What the ✨ Suggested screen says while nothing is suggested. */
    fun offText(): String = if (!open()) RATE_FIRST else "Off. Turn it on in ⚙ Settings → ✨ Suggest clips from new videos."

    /** What Settings says under the switch. */
    fun hint(): String = if (!open()) RATE_FIRST
    else "Looks at new videos while the phone charges, and suggests parts to keep as clips. Nothing leaves the phone."
}

/** ✨ The public videos' suggestions, for the library's home and the ✨ Suggested screen. */
object Inbox : SuggestBox(private = false)

/**
 * 🔒 The private videos' suggestions, from the overnight look the owner turned on in the private area
 * ([VaultSuggestTask]). Files of their own, read only by private screens, and the owner's answers
 * there teach nothing that shows outside.
 */
object VaultInbox : SuggestBox(private = true)

/** A suggestion with its video. */
data class SuggestItem(val video: VideoRef, val s: Suggestion)

/**
 * ✨ The suggestions waiting for an answer: `filesDir/suggest/inbox.json` for public videos,
 * `vault.json` there for [private] ones; the best [MAX], each for [KEEP_MS]. Every read leaves out
 * videos that are on the other side now, whatever the file still says. Any thread, except [keep]
 * and [reject] (main thread).
 */
sealed class SuggestBox(val private: Boolean) {
    val MAX = 50
    val KEEP_MS = 30L * 24 * 60 * 60_000

    /** Is [v] on this box's side of the private area now? */
    internal fun has(v: VideoRef): Boolean = if (private) Store.isPrivate(v.key) else !Store.isPrivate(v.key) && !Store.isPrivateNow(v)

    private val lock = Any()
    private var cache: List<Suggestion>? = null
    private var cachedFrom: File? = null
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-suggest").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val main = Handler(Looper.getMainLooper())

    /** Where the pictures for narrowing a kept clip come from (tests put a stand-in here). */
    @Volatile internal var frames: (Context, VideoRef) -> FrameSource = { c, r -> FrameSource.Retriever(c, r.uri) }

    internal fun file(c: Context) = File(File(c.filesDir, "suggest"), if (private) "vault.json" else "inbox.json")
    fun scenes(c: Context) = SceneFiles(File(c.filesDir, if (private) "scenes-vault" else "scenes"))

    /** Everything kept of these videos goes: their suggestions, and what was found of their scenes. */
    fun forget(c: Context, keys: Set<String>) {
        drop(c, keys)
        val files = scenes(c)
        keys.forEach { files.delete(it) }
    }

    /** As saved. Call with [lock] held. */
    private fun saved(c: Context): List<Suggestion> {
        val f = file(c)
        cache?.takeIf { cachedFrom == f }?.let { return it }
        return decode(runCatching { f.readText() }.getOrDefault("")).also { cache = it; cachedFrom = f }
    }

    private fun change(c: Context, f: (List<Suggestion>) -> List<Suggestion>) = synchronized(lock) {
        val was = saved(c)
        val now = f(was)
        if (now == was) return@synchronized
        cache = now
        runCatching {
            val to = file(c)
            to.parentFile?.mkdirs()
            val tmp = File(to.parentFile, to.name + ".tmp")
            tmp.writeText(encode(now))
            if (!tmp.renameTo(to)) tmp.delete()
        }
    }

    /** Everything waiting, the best first: not too old, and of videos still on this side. */
    fun all(c: Context, now: Long = System.currentTimeMillis()): List<Suggestion> {
        val list = synchronized(lock) { saved(c) }
        return list.filter { now - it.made < KEEP_MS && Store.isPrivate(it.key) == private }
    }

    /** 🙈 In a folder the owner left out of the library. */
    internal fun leftOut(v: VideoRef): Boolean = v.folder.isNotEmpty() && v.folder in Prefs.hiddenFolders

    /**
     * What to show, given the phone's [library]: only videos in it (a deleted one's suggestions
     * wait for the next night to go) and not in a folder left out of it (those wait for it to be
     * shown again), none on the other side now, none already covered by a clip.
     */
    fun shown(c: Context, library: Collection<VideoRef>, now: Long = System.currentTimeMillis()): List<SuggestItem> {
        val list = all(c, now)
        if (list.isEmpty()) return emptyList()
        val keys = list.mapTo(HashSet()) { it.key }
        val byKey = library.filter { it.key in keys && it.onPhone && (private || !leftOut(it)) }.associateBy { it.key }
        val hidden = Store.privateIndex()
        return list.mapNotNull { s ->
            val v = byKey[s.key] ?: return@mapNotNull null
            if ((hidden.isPrivate(v.key) || hidden.isPrivateNow(v)) != private || SuggestMath.covered(s.range, ranges(s.key)) > 0.5) null else SuggestItem(v, s)
        }
    }

    /** The video's clips (not its Main part, which says where it starts and ends). */
    internal fun ranges(key: String): List<LongRange> =
        Store.clips(key).filter { it.name != app.videobrowser.player.player.ClipNames.MAIN }.map { it.start..it.end }

    /** Adds [more] (one over the same moments as one there is replaces it); the best [MAX] stay. */
    fun add(c: Context, more: List<Suggestion>, now: Long = System.currentTimeMillis()) = change(c) { was ->
        val old = was.filter { o -> now - o.made < KEEP_MS && more.none { it.key == o.key && SuggestMath.covered(o.range, listOf(it.range)) > 0.5 } }
        (old + more).sortedWith(compareByDescending<Suggestion> { it.score }.thenByDescending { it.made }.thenBy { it.start }).take(MAX)
    }

    fun remove(c: Context, s: Suggestion) = change(c) { l -> l.filterNot { it.id == s.id } }

    /** Everything of these videos goes. */
    fun drop(c: Context, keys: Set<String>) = change(c) { l -> l.filterNot { it.key in keys } }

    /** ✏ The video was renamed or moved, and is still on this side. */
    fun moved(c: Context, from: String, to: String) = change(c) { l -> l.map { if (it.key == from) it.copy(key = to) else it } }

    /** Too old ones go, and with [library] (the keys of every video there is on this side) those of videos gone. */
    fun prune(c: Context, library: Set<String>?, now: Long) = change(c) { l ->
        l.filter { now - it.made < KEEP_MS && (library == null || it.key in library) }
    }

    /* ---------- the owner's answers (main thread) ---------- */

    /** Told as a like or not of that stretch: like 🔎 Found's, but as no kind of its own, so it never turns down a whole scene there. */
    private fun stretch(s: Suggestion) = CatalogMath.Stretch(s.start, s.end, CatalogMath.Kind.BREAK)

    /**
     * ✓ Keep: a clip, and a 👍 on that stretch. Its two cuts are then narrowed down to the exact frame
     * in the background. Null when the video changed sides (nothing is kept, and it goes).
     */
    fun keep(c: Context, i: SuggestItem): Clip? {
        if (gone(c, i)) return null
        remove(c, i.s)
        val clip = Store.addClip(i.video, i.s.start, i.s.end, 1, 0, null)
        judge(c, i, true)
        refine(c.applicationContext, i, clip)
        return clip
    }

    /** ✕ Reject: gone, and a 👎 on that stretch. */
    fun reject(c: Context, i: SuggestItem) {
        if (gone(c, i)) return
        remove(c, i.s)
        judge(c, i, false)
    }

    /** ↩ An answer taken back ([kept]: the clip it made). */
    fun undo(c: Context, i: SuggestItem, kept: Clip?) {
        if (kept != null) Store.deleteClip(i.video.key, kept.id)
        if (gone(c, i)) return
        judge(c, i, null)
        add(c, listOf(i.s))
    }

    /** (What's liked in private videos stays out of 🧠 what VB Player learned: that shows outside.) */
    private fun judge(c: Context, i: SuggestItem, up: Boolean?) { if (!private) Taste.judge(c, i.video, stretch(i.s), up) }

    private fun gone(c: Context, i: SuggestItem): Boolean {
        if (has(i.video)) return false
        drop(c, setOf(i.s.key))
        return true
    }

    /** The clip's ends that are scene changes, moved to their exact frames, unless the owner changed the clip (or hid the video) meanwhile. */
    private fun refine(c: Context, i: SuggestItem, clip: Clip) {
        worker.execute {
            runCatching {
                val key = i.video.key
                val f = scenes(c).found(key) ?: return@runCatching
                val ends = listOf(clip.start, clip.end).map { it in f.cuts }
                if (ends.none { it } || !has(i.video)) return@runCatching
                val (a, b) = frames(c, i.video).use { fr ->
                    fun at(t: Long, cut: Boolean) = if (cut) SceneScan.refineCut(fr, t, f.durationMs) ?: t else t
                    at(clip.start, ends[0]) to at(clip.end, ends[1])
                }
                if (b - a < SuggestMath.MIN_MS || (a == clip.start && b == clip.end)) return@runCatching
                main.post {
                    val now = Store.clips(key).firstOrNull { it.id == clip.id } ?: return@post
                    if (now.start == clip.start && now.end == clip.end) Store.updateClip(key, now.copy(start = a, end = b))
                }
            }
        }
    }

    /* ---------- kept as text ---------- */

    internal fun encode(l: List<Suggestion>): String = JSONArray().apply {
        l.forEach { s -> put(JSONObject().put("key", s.key).put("start", s.start).put("end", s.end).put("score", s.score).put("why", s.why).put("made", s.made)) }
    }.toString()

    /** What can't be read is left out. */
    internal fun decode(text: String): List<Suggestion> {
        val a = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { n ->
            val o = a.optJSONObject(n) ?: return@mapNotNull null
            val s = Suggestion(o.optString("key"), o.optLong("start", -1), o.optLong("end", -1), o.optDouble("score", 0.0), o.optString("why"), o.optLong("made"))
            s.takeIf { it.key.isNotEmpty() && it.start >= 0 && it.end > it.start && it.score.isFinite() }
        }
    }

    /** Waits for clips being narrowed down (tests). */
    internal fun awaitForTest() { worker.submit {}.get(10, TimeUnit.SECONDS) }

    internal fun resetForTest() {
        awaitForTest()
        synchronized(lock) { cache = null; cachedFrom = null }
        frames = { c, r -> FrameSource.Retriever(c, r.uri) }
    }
}

/**
 * 🔒 A video that became private loses its suggestions and what was found of its scenes (docs/ROADMAP-5.md
 * §0.5, §5.4), and one that left the private area loses what the look at private videos found: neither
 * side keeps anything of the other's. A video renamed keeps them.
 */
object SuggestStep : PrivacyShift.Step {
    override val name = "suggest"

    override fun becamePrivate(context: Context, keys: Set<String>) = Inbox.forget(context, keys)
    override fun becamePublic(context: Context, keys: Set<String>) = VaultInbox.forget(context, keys)
    override fun gone(context: Context, keys: Set<String>) { Inbox.forget(context, keys); VaultInbox.forget(context, keys) }

    /** Renamed inside the private area: what was found there goes along (whichever hears of it first, this or [relocated]). */
    override fun renamed(context: Context, fromKey: String, toKey: String) {
        Inbox.forget(context, setOf(fromKey))
        if (!Store.isPrivate(toKey)) { VaultInbox.forget(context, setOf(fromKey)); return }
        VaultInbox.moved(context, fromKey, toKey)
        VaultInbox.scenes(context).move(fromKey, toKey)
        // Unhidden while it was being moved.
        if (!Store.isPrivate(toKey)) VaultInbox.forget(context, setOf(toKey))
    }

    @Volatile private var app: Context? = null
    private val moved: (VideoRef, VideoRef) -> Unit = { from, to -> app?.let { relocated(it, from, to) } }

    private fun relocated(c: Context, from: VideoRef, to: VideoRef) {
        if (Store.isPrivate(to.key)) {
            Inbox.forget(c, setOf(from.key, to.key))
            // Renamed inside the private area: what was found there goes along.
            if (from.key != to.key) renamed(c, from.key, to.key)
            return
        }
        VaultInbox.forget(c, setOf(from.key, to.key))
        if (from.key == to.key) return
        Inbox.moved(c, from.key, to.key)
        Inbox.scenes(c).move(from.key, to.key)
        // Hidden while it was being moved: its own shift may have run before this.
        if (Store.isPrivate(to.key)) Inbox.forget(c, setOf(to.key))
    }

    /** Once, as the app starts (after [PrivacyShift.start]). Again: nothing more. */
    @Synchronized
    fun start(context: Context) {
        if (app != null) return
        app = context.applicationContext ?: context
        PrivacyShift.register(this)
        Store.addRelocateListener(moved)
    }

    @Synchronized
    internal fun resetForTest() {
        app = null
        PrivacyShift.unregister(this)
        Store.removeRelocateListener(moved)
    }
}
