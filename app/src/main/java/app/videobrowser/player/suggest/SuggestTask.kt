package app.videobrowser.player.suggest

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.clips.FrameSource
import app.videobrowser.player.clips.SceneFiles
import app.videobrowser.player.clips.SceneFinder
import app.videobrowser.player.clips.SceneScan
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightTask
import app.videobrowser.player.player.ClipNames
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ✨ The public videos on the phone: a private one is never looked at by this task. */
object SuggestTask : SuggestLook(Inbox, "suggest") {
    override fun on(c: Context) = SuggestGate.on(c)
    override fun load(c: Context): List<VideoRef>? = if (MediaRepo.access(c) == MediaRepo.Access.NONE) null else MediaRepo.loadOrNull(c)
}

/**
 * 🔒 The private videos: the vault's, and hidden ones still in the gallery. Off until the owner turns
 * it on, in the private area. It runs while the area is locked; what it finds stays in VB Player's own
 * storage ([VaultInbox]) and shows only there, after the PIN.
 */
object VaultSuggestTask : SuggestLook(VaultInbox, "suggest-vault") {
    /** The switch. Not among the settings the Settings screen shows or resets. */
    private const val PREF = "suggestVault"
    private fun prefs(c: Context) = c.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    override fun on(c: Context) = prefs(c).getBoolean(PREF, false) && Privacy.hasPin()

    /** Turned on or off. Off: what was suggested so far stays to answer, and nothing new is looked at. */
    fun set(c: Context, on: Boolean) = prefs(c).edit().putBoolean(PREF, on).apply()

    override fun load(c: Context): List<VideoRef>? {
        val kept = VideoFiles.privateVideos(c) { f -> Store.get(VideoRef.keyOf(f.name, f.length()))?.ref?.durationMs ?: 0 }
        val gallery = if (MediaRepo.access(c) == MediaRepo.Access.NONE) emptyList() else MediaRepo.loadOrNull(c) ?: return null
        val have = kept.mapTo(HashSet()) { it.key }
        // (A length the vault's note doesn't have, as the player measured it.)
        return (kept + gallery.filter { Store.isPrivate(it.key) && it.key !in have })
            .map { r -> if (r.durationMs > 0) r else r.copy(durationMs = Store.get(r.key)?.ref?.durationMs ?: 0) }
    }

    /** How many of the private videos have been looked through, of how many. Reads files. */
    fun progress(c: Context): Pair<Int, Int> {
        val done = VaultInbox.scenes(c).let { f -> val names = f.done(); { key: String -> f.name(key) in names } }
        val all = pick(videos(c).orEmpty(), { false }, { !Store.isPrivate(it.key) })
        return all.count { done(it.key) } to all.size
    }
}

/**
 * ✨ Clip suggestions from new videos, made while the phone charges and isn't used
 * (docs/ROADMAP-5.md §5): newest first, as many as fit in [WORK_MS] of a run, a long video carried
 * on where the last run stopped. Only videos on [box]'s side of the private area: one hidden (or
 * unhidden) while it's being looked at leaves nothing behind. The owner's own 🎬 scan always goes first.
 */
sealed class SuggestLook(private val box: SuggestBox, override val id: String) : NightTask {
    override val needs = setOf(Need.CHARGING, Need.IDLE)

    /** At most this long a run. */
    val WORK_MS = 8 * 60_000L
    /** A video that couldn't be looked at from the same place this many times is given up on. */
    val MAX_TRIES = 3

    /** Turned on by the owner. */
    abstract fun on(c: Context): Boolean
    /** The videos on this side (null: Android gave no answer). */
    protected abstract fun load(c: Context): List<VideoRef>?

    /** For tests: the phone's videos (null: Android gave no answer), whether that is all of them, the pictures, the clocks and the wait. */
    @Volatile internal var videos: (Context) -> List<VideoRef>? = ::load
    @Volatile internal var allSeen: (Context) -> Boolean = { MediaRepo.access(it) == MediaRepo.Access.ALL }
    @Volatile internal var frames: (Context, VideoRef) -> FrameSource = { c, r -> FrameSource.Retriever(c, r.uri) }
    @Volatile internal var mono: () -> Long = SystemClock::elapsedRealtime
    @Volatile internal var pause: () -> Unit = { Thread.sleep(200) }

    private val main = Handler(Looper.getMainLooper())

    /** VB Player's own practice video. */
    internal fun builtIn(ref: VideoRef) = ref.uri.startsWith("android.resource:")

    /** The videos to look at, newest first: the phone's own, public, long enough, not looked at yet. */
    fun pick(videos: List<VideoRef>, looked: (String) -> Boolean, private: (VideoRef) -> Boolean): List<VideoRef> =
        videos.asSequence()
            .filter { it.durationMs >= SuggestMath.MIN_VIDEO_MS && it.onPhone && !builtIn(it) }
            .distinctBy { it.key }
            .filter { !private(it) && !looked(it.key) }
            .sortedByDescending { it.modified }.toList()

    override fun due(c: Context, now: Long): Boolean = on(c)

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        if (!on(c)) return false
        val end = mono() + WORK_MS
        val halt = { stop() || mono() >= end }
        val list = videos(c) ?: return false
        val files = box.scenes(c)
        val hidden = Store.privateIndex()
        val mine = list.filter { (hidden.isPrivate(it.key) || hidden.isPrivateNow(it)) == box.private }.mapTo(HashSet()) { it.key }
        // (None at all is taken as Android not ready to say, not as every video deleted.)
        val whole = list.isNotEmpty() && allSeen(c)
        box.prune(c, if (whole) mine else null, System.currentTimeMillis())
        if (whole) files.keepOnly(mine)
        val done = files.done()
        // 🙈 Folders left out of the library aren't looked at; what was found there stays, for when they're shown again.
        for (ref in pick(list.filterNot(::leftOut), { files.name(it) in done }, { it.key !in mine })) {
            if (halt()) return true
            if (!on(c)) return false
            if (leftOut(ref)) continue
            if (box.has(ref) && !look(c, files, ref, halt)) return true
        }
        return false
    }

    private fun leftOut(ref: VideoRef) = !box.private && box.leftOut(ref)

    /** Looks at one video and suggests from it. False when stopped before the end. */
    private fun look(c: Context, files: SceneFiles, ref: VideoRef, halt: () -> Boolean): Boolean {
        while (true) {
            // The owner is finding scenes: their scan has the phone's video reader to itself.
            while (SceneFinder.busy) { if (halt()) return false; pause() }
            val part = files.part(ref.key)?.takeIf { it.progress.durationMs == ref.durationMs }
            val at = part?.progress ?: SceneScan.Progress(ref.durationMs, 0, -1, DoubleArray(0))
            val tries = part?.tries ?: 0
            if (tries >= MAX_TRIES) { giveUp(files, ref); return true }
            // Counted before it starts: a video that takes the app down with it is given up on too.
            // (Looked through already, with only the suggesting left: nothing there to give up on.)
            if (!at.complete) keepPart(files, ref, at, tries + 1)
            val r = try {
                frames(c, ref).use { f ->
                    SceneScan(f) { halt() || SceneFinder.busy || !box.has(ref) }.run(ref.durationMs, at,
                        save = { p -> keepPart(files, ref, p, if (p.next > at.next) 0 else tries) })
                }
            } catch (_: Exception) {
                return true // tried again on another run, a few times
            }
            if (!box.has(ref)) { files.delete(ref.key); return true }
            if (r == null) { if (halt()) return false else continue }
            // Not one picture could be read: nothing to go by.
            if (!r.anyRead) { giveUp(files, ref); return true }
            val picks = picks(c, ref, r, halt) ?: return false
            box.add(c, picks)
            files.saveDone(ref.key, SceneFiles.Found(r.durationMs, r.stepMs, r.cuts, r.diffs))
            // Hidden (or unhidden) meanwhile: what was just written goes (its privacy shift may have run before it was).
            if (!box.has(ref)) box.forget(c, setOf(ref.key))
            return true
        }
    }

    private fun giveUp(files: SceneFiles, ref: VideoRef) {
        files.saveDone(ref.key, SceneFiles.Found(ref.durationMs, 1, emptyList(), DoubleArray(0)))
        if (!box.has(ref)) files.delete(ref.key)
    }

    private fun keepPart(files: SceneFiles, ref: VideoRef, p: SceneScan.Progress, tries: Int) {
        files.savePart(ref.key, SceneFiles.Part(p, tries))
        if (!box.has(ref)) files.delete(ref.key)
    }

    /** What to suggest from it. Null when stopped while waiting for the main thread ([Taste] lives there). */
    private fun picks(c: Context, ref: VideoRef, r: SceneScan.Result, halt: () -> Boolean): List<Suggestion>? {
        class Known(val taste: SuggestMath.Taste?, val rejected: List<LongRange>)
        // 🧠 What was learned comes from public videos only, and private ones aren't in it.
        val known = if (box.private) Known(null, emptyList()) else onMain(halt) {
            val s = Taste.scenesOf(c, ref)
            Known(s?.let { SuggestMath.Taste(it.looks, it.scenes, it.stepMs, Taste.evidence(c), Taste.choices()) },
                Taste.verdicts().filter { it.key == ref.key && !it.up }.map { it.startMs..it.endMs })
        } ?: if (halt()) return null else Known(null, emptyList())
        val bounds = Store.clips(ref.key).firstOrNull { it.name == ClipNames.MAIN }?.let { it.start..it.end }
        val now = System.currentTimeMillis()
        val segments = SuggestMath.candidates(r.cuts, r.diffs, r.stepMs, r.durationMs, box.ranges(ref.key), known.rejected, bounds)
        return SuggestMath.best(segments, r.diffs, r.stepMs, now - ref.modified, known.taste)
            .map { Suggestion(ref.key, it.range.first, it.range.last, it.score, it.why, now) }
    }

    /** [f]'s answer from the main thread; null when stopped before it came, or when it failed. */
    private fun <T : Any> onMain(halt: () -> Boolean, f: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(f).getOrNull()
        val told = CountDownLatch(1)
        var out: Result<T>? = null
        main.post { out = runCatching(f); told.countDown() }
        while (!told.await(100, TimeUnit.MILLISECONDS)) if (halt()) return null
        return out?.getOrNull()
    }

    internal fun resetForTest() {
        videos = ::load
        allSeen = { MediaRepo.access(it) == MediaRepo.Access.ALL }
        frames = { c, r -> FrameSource.Retriever(c, r.uri) }
        mono = SystemClock::elapsedRealtime
        pause = { Thread.sleep(200) }
    }
}
