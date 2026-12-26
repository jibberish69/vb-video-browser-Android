package app.videobrowser.player.dedupe

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import app.videobrowser.player.clips.FrameSource
import app.videobrowser.player.clips.SceneFinder
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightTask
import app.videobrowser.player.player.SceneMath
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs

/**
 * 🛩 Looks for smaller copies of the same video while the phone charges and isn't used
 * (docs/ROADMAP-5.md §7.2). It only finds them: nothing is moved or deleted without the owner's
 * tap. Stopped at any moment, what was compared so far is kept.
 */
object CopiesTask : NightTask {
    override val id = "copies"
    override val needs = setOf(Need.CHARGING, Need.IDLE)

    /** At most this long a run. */
    const val WORK_MS = 8 * 60_000L
    /** A pair that couldn't be read this many times is given up on. */
    const val MAX_TRIES = 3
    /** At most this long for a video just hidden, on the battery (the night does the rest). */
    const val NOW_MS = 60_000L
    /** Below this much battery, or while the phone saves it, a video just hidden waits for the night too. */
    private const val LOW_BATTERY = 20
    /** How far the search has come is written down after this many videos (and at its end). */
    private const val SAVE_EVERY = 100
    /** Lengths this close: only ruled out by key frames that have nothing in common. */
    private const val CLOSE_MS = 250L

    /** What a file says of itself, for a private video whose record doesn't. */
    class Facts(val durationMs: Long, val width: Int, val height: Int)

    /** For tests: the phone's videos (null: Android gave no answer), whether that is all of them, the pictures, what files say, the clock and the wait. */
    @Volatile internal var videos: (Context) -> List<VideoRef>? = ::phoneVideos
    @Volatile internal var allSeen: (Context) -> Boolean = { MediaRepo.access(it) == MediaRepo.Access.ALL }
    @Volatile internal var frames: (Context, VideoRef) -> FrameSource = { c, r -> FrameSource.Retriever(c, r.uri) }
    @Volatile internal var facts: (Context, VideoRef) -> Facts? = ::factsOf
    @Volatile internal var recorded: (Context, VideoRef) -> String? = ::recordedAt
    @Volatile internal var mono: () -> Long = SystemClock::elapsedRealtime
    @Volatile internal var pause: () -> Unit = { Thread.sleep(200) }

    /** For tests: how long a video just hidden may be looked at for ([NOW_MS] on the battery, 0: not now). */
    @Volatile internal var nowMs: (Context) -> Long = ::spare

    private fun spare(c: Context): Long {
        val b = c.getSystemService(android.os.BatteryManager::class.java)
        if (b?.isCharging == true) return WORK_MS
        if (c.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true) return 0
        val left = b?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0
        return if (left in 1 until LOW_BATTERY) 0 else NOW_MS
    }

    private fun phoneVideos(c: Context) = if (MediaRepo.access(c) == MediaRepo.Access.NONE) null else MediaRepo.loadOrNull(c)

    private fun <T> ask(c: Context, ref: VideoRef, f: (MediaMetadataRetriever) -> T): T? {
        val r = MediaMetadataRetriever()
        return try { MediaOpener.setSource(r, c, ref.uri); f(r) } catch (_: Exception) { null } finally { runCatching { r.release() } }
    }

    private fun factsOf(c: Context, ref: VideoRef): Facts? = ask(c, ref) { r ->
        fun n(k: Int) = r.extractMetadata(k)?.toLongOrNull() ?: 0L
        Facts(n(MediaMetadataRetriever.METADATA_KEY_DURATION), n(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt(), n(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt())
    }

    private fun recordedAt(c: Context, ref: VideoRef): String? = ask(c, ref) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE) }

    /** One look at a time: the night's, or the one for a video just hidden. */
    private val turn = ReentrantLock()
    private val now = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-copies").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    override fun due(c: Context, now: Long): Boolean = Store.loaded

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        val end = mono() + WORK_MS
        return look(c, null) { stop() || mono() >= end }
    }

    /**
     * 🔒 These videos have just become private: a public copy of one is looked for at once, not
     * overnight (docs/ROADMAP-5.md §0.5). What is found shows inside the private area only.
     */
    fun lookNow(c: Context, keys: Set<String>) {
        if (keys.isEmpty()) return
        val app = c.applicationContext ?: c
        now.execute {
            runCatching {
                val end = mono() + nowMs(app)
                if (mono() < end) look(app, keys) { mono() >= end }
            }
        }
    }

    /** Compares what hasn't been compared yet (with [only]: pairs with one of these). True when stopped before the end. */
    private fun look(c: Context, only: Set<String>?, halt: () -> Boolean): Boolean {
        while (!turn.tryLock(200, TimeUnit.MILLISECONDS)) if (halt()) return true
        try {
            if (!Store.loaded) return false
            val library = videos(c) ?: return false
            val public = publicOf(library)
            val keys = public.mapTo(HashSet()) { it.key }
            if (only == null) {
                // (None at all is taken as Android not ready to say, not as every video deleted.)
                if (library.isNotEmpty() && allSeen(c)) { CopyPairs.prune(c, keys); PrintFiles.keepOnly(c, keys) }
                CopyPairs.becamePublic(c, keys)
            }
            val private = ArrayList<VideoRef>()
            // Nowhere to keep what's found of private videos: they aren't looked at.
            val named = CopyPairs.name(c, "") != null
            if (named) for (v in privateHere(library)) { if (halt()) return true; complete(c, v)?.let { private += it } }

            val known = HashSet<Set<String>>()
            fun settled(e: CopyPairs.Entry) = e.state != CopyPairs.State.UNREAD || e.tries >= MAX_TRIES
            CopyPairs.publicPairs(c).filter(::settled).forEach { known += setOf(it.copy, it.original) }
            val names = HashMap<String, String>()
            for (v in private + (if (private.isEmpty()) emptyList() else public)) CopyPairs.name(c, v.key)?.let { names[it] = v.key }
            CopyPairs.privatePairs(c).filter(::settled).forEach { e -> known += setOf(names[e.copy] ?: return@forEach, names[e.original] ?: return@forEach) }

            // 🌙 The night's search goes on where the last one stopped. (Looking up one video just hidden is apart from it.)
            val far = if (only == null) CopyPairs.progress(c) else null
            fun nameOf(v: VideoRef) = CopyPairs.nameOf(c, v.key)
            far?.begin((public + private).mapNotNullTo(HashSet(), ::nameOf), allSeen(c))
            // One that couldn't be read on some nights is given up on, not left to hold up the rest.
            val hopeless = far?.bad?.filterValues { it >= MAX_TRIES }?.keys.orEmpty().toHashSet()
            val videos = if (hopeless.isEmpty()) public + private else (public + private).filter { nameOf(it) !in hopeless }
            // Whether every pair of the video being held against the others has been settled so far.
            var clean = true
            var unsaved = 0
            fun save() { if (far != null) CopyPairs.saveProgress(c, far); unsaved = 0 }

            val dates = HashMap<String, String?>()
            val pairs = CopyFinder.candidates(videos, { v -> dates.getOrPut(v.key) { recorded(c, v) } }, stop = halt,
                done = { v -> far != null && far.done.isNotEmpty() && nameOf(v) in far.done },
                finished = { v ->
                    if (clean && far != null) { nameOf(v)?.let { far.done[it] = far.night }; if (++unsaved >= SAVE_EVERY) save() }
                    clean = true
                }) { a, b ->
                (only == null || a.key in only || b.key in only) && setOf(a.key, b.key) !in known &&
                    (far == null || far.done.isEmpty() || nameOf(a)?.let { x -> nameOf(b)?.let { y -> far.met(x, y) } } != true)
            }
            val prints = HashMap<String, List<PHashMath.Print?>>()
            // One that can't be read is tried once a night, not once for each video of its length.
            val unread = HashSet<String>()
            try {
                for (p in pairs) {
                    if (halt()) return true
                    if (p.copy.key in unread || p.original.key in unread) { if (!p.named) clean = false; continue }
                    if (!compare(c, p, prints, unread, halt)) return true
                    if (!p.named && CopyPairs.find(c, p.copy.key, p.original.key)?.let { !settled(it) } == true) clean = false
                }
                return halt()
            } finally {
                if (far != null) { for (k in unread) CopyPairs.nameOf(c, k)?.let { far.bad[it] = (far.bad[it] ?: 0) + 1 }; save() }
            }
        } finally {
            turn.unlock()
        }
    }

    internal fun publicOf(library: List<VideoRef>): List<VideoRef> {
        val hidden = Store.privateIndex()
        return library.filterNot { hidden.isPrivate(it.key) || hidden.isPrivateNow(it) }
    }

    /** 🔒 The private videos whose files are on the phone. */
    internal fun privateHere(library: List<VideoRef>): List<VideoRef> {
        val gallery = library.mapTo(HashSet()) { it.uri }
        return Store.all(Store.Viewer(private = true, decoy = false)).map { it.ref }.filter { it.onPhone && here(it, gallery) }
    }

    /** Is [v]'s file on the phone? [gallery]: the addresses Android lists. */
    internal fun here(v: VideoRef, gallery: Set<String>): Boolean = when {
        !v.onPhone -> false
        v.uri.startsWith("file:") -> runCatching { File(Uri.parse(v.uri).path!!).isFile }.getOrDefault(false)
        v.uri.startsWith("content://media/") -> v.uri in gallery
        else -> true
    }

    /** [v] with its length and picture size, read from the file (once) when its record lacks them. */
    internal fun complete(c: Context, v: VideoRef): VideoRef? {
        if (v.durationMs > 0 && v.width > 0 && v.height > 0) return v
        val p = PrintFiles.load(c, v.key) ?: runCatching { facts(c, v) }.getOrNull()?.takeIf { it.durationMs > 0 && it.width > 0 && it.height > 0 }
            ?.let { f -> PrintFiles.Prints(f.durationMs, f.width, f.height, emptyList()).also { PrintFiles.save(c, v.key, it) } } ?: return null
        return v.copy(durationMs = if (v.durationMs > 0) v.durationMs else p.durationMs, width = p.width, height = p.height)
    }

    /** 🔒 [v] with the length and picture size its file gave when it was compared, if its record lacks them. Reads no video. */
    internal fun known(c: Context, v: VideoRef): VideoRef = if (v.durationMs > 0 && v.width > 0 && v.height > 0) v else
        PrintFiles.load(c, v.key)?.let { v.copy(durationMs = if (v.durationMs > 0) v.durationMs else it.durationMs, width = it.width, height = it.height) } ?: v

    /** False when stopped before the end. */
    private fun compare(c: Context, p: CopyFinder.Candidate, prints: HashMap<String, List<PHashMath.Print?>>, unread: MutableSet<String>, halt: () -> Boolean): Boolean {
        fun keep(state: CopyPairs.State, offset: Long = 0, tries: Int = 0, whole: Boolean = false, why: String = "") = CopyPairs.put(c, CopyPairs.Entry(p.copy.key, p.original.key, state, offset, tries, whole, why))
        // 🎬 The owner's own scan has the phone's video reader to itself.
        while (SceneFinder.busy) { if (halt()) return false; pause() }
        val before = CopyPairs.find(c, p.copy.key, p.original.key)
        // Said or found out meanwhile.
        if (before != null && before.state != CopyPairs.State.UNREAD) return true
        val tries = before?.tries ?: 0
        try {
            if (!p.named) {
                fun of(v: VideoRef) = prints[v.key] ?: try { keyFrames(c, v, halt)?.also { prints[v.key] = it } } catch (e: Exception) { unread += v.key; throw e }
                val a = of(p.copy) ?: return false
                val b = of(p.original) ?: return false
                // Not kept: with the prints at hand it's quick to say again.
                val close = abs(p.copy.durationMs - p.original.durationMs) <= CLOSE_MS
                if (PHashMath.ruledOut(a.zip(b) { x, y -> PHashMath.Two(x, y) }, if (close) PHashMath.QUICK_BITS_CLOSE else PHashMath.QUICK_BITS)) return true
            }
            // Counted before it starts: a pair that takes the app down with it is given up on too.
            keep(CopyPairs.State.UNREAD, tries = tries + 1)
            val found = exact(c, p, halt)
            // Stopped, not failed: it doesn't count.
            if (found == null) { if (stillOpen(c, p)) keep(CopyPairs.State.UNREAD, tries = tries); return false }
            // The owner's own word, said while it was being compared, stands.
            if (stillOpen(c, p)) keep(when (found.verdict) {
                PHashMath.Verdict.SAME -> CopyPairs.State.SAME
                PHashMath.Verdict.DIFFERENT -> CopyPairs.State.DIFFERENT
                PHashMath.Verdict.UNSURE -> CopyPairs.State.UNSURE
            }, found.offsetMs, whole = found.why == null, why = found.why.orEmpty())
        } catch (_: Exception) {
            // Left for another night, a few times.
            if (stillOpen(c, p)) keep(CopyPairs.State.UNREAD, tries = tries + 1)
        }
        return true
    }

    private fun stillOpen(c: Context, p: CopyFinder.Candidate) = CopyPairs.find(c, p.copy.key, p.original.key).let { it == null || it.state == CopyPairs.State.UNREAD }

    private fun print(f: FrameSource, ms: Long, exact: Boolean): PHashMath.Print? =
        f.at(ms, exact)?.let { PHashMath.print(PHashMath.grey(it, SceneMath.W, SceneMath.H)) }

    /** The video's nearest key frames, read once. Null when stopped. */
    private fun keyFrames(c: Context, v: VideoRef, halt: () -> Boolean): List<PHashMath.Print?>? {
        val had = PrintFiles.load(c, v.key)?.takeIf { it.frames.size == PHashMath.FRAMES }
        if (had != null && had.durationMs == v.durationMs) return had.frames
        val l = frames(c, v).use { f -> PHashMath.times(v.durationMs).map { t -> if (halt()) return null; print(f, t, false) } }
        check(l.any { it != null }) { "not one picture could be read" }
        PrintFiles.save(c, v.key, PrintFiles.Prints(v.durationMs, v.width, v.height, l))
        return l
    }

    /**
     * 🔍 Whether [a] and [b], as long as each other, show the same pictures at the same moments
     * ([app.videobrowser.player.data.Exposed]). Key frames first, which most strangers fail. Null
     * when stopped; throws when either can't be read.
     */
    internal fun looksLike(c: Context, a: VideoRef, b: VideoRef, halt: () -> Boolean): PHashMath.Verdict? {
        val x = keyFrames(c, a, halt) ?: return null
        val y = keyFrames(c, b, halt) ?: return null
        if (PHashMath.ruledOut(x.zip(y) { p, q -> PHashMath.Two(p, q) }, PHashMath.QUICK_BITS_CLOSE)) return PHashMath.Verdict.DIFFERENT
        return frames(c, a).use { f -> frames(c, b).use { g ->
            PHashMath.judge(PHashMath.times(minOf(a.durationMs, b.durationMs)).map { t -> if (halt()) return null; PHashMath.Two(print(f, t, true), print(g, t, true)) })
        } }
    }

    /** What exact frames say, and how much later the original shows them. Null when stopped. */
    private class Found(val verdict: PHashMath.Verdict, val offsetMs: Long, /** Null: the original has all that the copy has ([KeepCheck]). */ val why: String?)

    private fun exact(c: Context, p: CopyFinder.Candidate, halt: () -> Boolean): Found? =
        frames(c, p.copy).use { small -> frames(c, p.original).use { large ->
            val length = if (p.copy.durationMs > 0) p.copy.durationMs else p.original.durationMs
            check(length > 0)
            val times = PHashMath.times(length)
            val mine = times.map { t -> if (halt()) return null; print(small, t, true) }
            check(mine.count { it == null } <= PHashMath.FRAMES - PHashMath.SAME_FRAMES) { "the copy can't be read" }
            val seen = HashMap<Long, PHashMath.Print?>()
            fun inside(t: Long) = t >= 0 && (p.original.durationMs <= 0 || t < p.original.durationMs)
            fun theirs(t: Long) = if (!inside(t)) null else seen.getOrPut(t) { print(large, t, true) }
            val offset = PHashMath.offset(PHashMath.probes(mine).map { times[it] to mine[it]!! }, ::theirs, halt) ?: return null
            val two = times.indices.filter { inside(times[it] + offset) }.map { i -> if (halt()) return null; PHashMath.Two(mine[i], theirs(times[i] + offset)) }
            check(two.any { it.original != null }) { "the original can't be read" }
            val verdict = PHashMath.judge(two)
            // The same pictures aren't enough to delete the copy: the original has to have all of them, to its end.
            val had = times.indices.associate { times[it] to mine[it] }
            val why = if (verdict != PHashMath.Verdict.SAME) "" else KeepCheck.pictures(p.original.durationMs, p.copy.durationMs, offset,
                { t -> if (t in had) had[t] else print(small, t, true) }, ::theirs, halt) ?: KeepCheck.rest(c, p.original, p.copy, offset, quick = true, halt)
            if (halt()) return null
            Found(verdict, offset, why)
        } }

    /** Waits for [lookNow] (tests). */
    internal fun awaitForTest() { now.submit {}.get(20, TimeUnit.SECONDS) }

    internal fun resetForTest() {
        awaitForTest()
        videos = ::phoneVideos
        allSeen = { MediaRepo.access(it) == MediaRepo.Access.ALL }
        frames = { c, r -> FrameSource.Retriever(c, r.uri) }
        facts = ::factsOf
        recorded = ::recordedAt
        mono = SystemClock::elapsedRealtime
        pause = { Thread.sleep(200) }
        nowMs = ::spare
        KeepCheck.resetForTest()
    }
}

/** 🛩 What the owner is shown (docs/ROADMAP-5.md §7.4): each copy once, with its best original. Off the main thread. */
object CopyList {
    enum class Kind {
        /** Two public videos: in Settings. */
        PUBLIC,
        /** Two private ones: in the private area. */
        PRIVATE,
        /** [Card.copy] is public and [Card.original] private: said in the private area only. */
        LEAK,
    }

    data class Card(
        val kind: Kind, val copy: VideoRef, val original: VideoRef, val offsetMs: Long,
        /** Deleting [copy] may be offered: [original] was read all through and is the better file. ([KeepCheck.look] still has the last word.) */
        val canDelete: Boolean = false,
        /** Not [canDelete]: why, in words for the owner. */
        val why: String = "",
    )

    /**
     * [copy]'s file would go to Android's own Recently deleted, where the owner can take it back for
     * weeks. Only then is deleting offered: this feature never deletes anything for good. (A private
     * video would go for good, and Android 10 and older have no Recently deleted.)
     */
    fun comesBack(copy: VideoRef): Boolean = Trash.supported() && copy.uri.startsWith("content://media/") && !Store.isPrivateNow(copy)

    private fun card(kind: Kind, copy: VideoRef, original: VideoRef, offsetMs: Long, e: CopyPairs.Entry, turned: Boolean = false): Card {
        val why = when {
            turned || !better(original, copy) -> "the original is the smaller file, or its picture is"
            !e.whole -> e.why.ifEmpty { "it couldn't be read all the way through" }.let { "about the original, $it" }
            !comesBack(copy) -> FOR_GOOD
            copy.durationMs > KeepCheck.LONGEST_MS -> KeepCheck.TOO_LONG
            else -> ""
        }
        return Card(kind, copy, original, offsetMs, why.isEmpty(), why)
    }

    /** Why a copy that couldn't be brought back isn't deleted here. */
    const val FOR_GOOD = "it would be gone for good, with no Recently deleted to bring it back from. Look at both videos first; then you can delete the copy yourself"

    /** [keep] is no worse than [goes] in any way: only then may [goes] be deleted for it. */
    internal fun better(keep: VideoRef, goes: VideoRef) = CopyFinder.ordered(goes, keep).first === keep &&
        keep.width.toLong() * keep.height >= goes.width.toLong() * goes.height && keep.size >= goes.size

    private fun offered(e: CopyPairs.Entry, copy: String) = e.state == CopyPairs.State.SAME ||
        (e.state == CopyPairs.State.MOVED && (Store.clips(copy).isNotEmpty() || Store.marks(copy).isNotEmpty()))

    private fun once(l: List<Card>) = l.groupBy { it.copy.key }.values.map { g -> g.minWith(compareBy(CopyFinder.originalFirst) { it.original }) }
        .sortedWith(compareByDescending<Card> { it.kind == Kind.LEAK }.thenByDescending { it.copy.size })

    /** For [v], from the phone's [library]. Nothing under the 🎭 decoy PIN, and nothing private outside the private area. */
    fun of(c: Context, library: List<VideoRef>, v: Store.Viewer): List<Card> {
        if (v.private && v.decoy) return emptyList()
        val public = CopiesTask.publicOf(library).filter { it.onPhone }.associateBy { it.key }
        if (!v.private) return once(CopyPairs.publicPairs(c).mapNotNull { e ->
            if (!offered(e, e.copy)) return@mapNotNull null
            val copy = public[e.copy] ?: return@mapNotNull null
            val original = public[e.original] ?: return@mapNotNull null
            card(Kind.PUBLIC, copy, original, e.offsetMs, e)
        })
        val pairs = CopyPairs.privatePairs(c)
        if (pairs.isEmpty()) return emptyList()
        val private = CopiesTask.privateHere(library).map { CopiesTask.known(c, it) }
        val byName = HashMap<String, VideoRef>()
        (public.values + private).forEach { r -> CopyPairs.name(c, r.key)?.let { byName[it] = r } }
        val hidden = private.mapTo(HashSet()) { it.key }
        return once(pairs.mapNotNull { e ->
            val a = byName[e.copy] ?: return@mapNotNull null
            val b = byName[e.original] ?: return@mapNotNull null
            when {
                a.key in hidden && b.key in hidden -> if (offered(e, a.key)) card(Kind.PRIVATE, a, b, e.offsetMs, e) else null
                // Whichever is the smaller: the public one is what everybody sees.
                a.key in hidden || b.key in hidden -> if (e.state != CopyPairs.State.SAME && e.state != CopyPairs.State.MOVED) null
                    else if (a.key in hidden) card(Kind.LEAK, b, a, -e.offsetMs, e, turned = true) else card(Kind.LEAK, a, b, e.offsetMs, e)
                else -> null
            }
        })
    }
}

/**
 * 🔒 Picture prints and what is known of copies follow a video into the private area and out of it
 * (docs/ROADMAP-5.md §0.5, §7.4); one just hidden is looked up at once.
 */
object CopiesStep : PrivacyShift.Step {
    override val name = "copies"

    @Volatile private var app: Context? = null
    /** Private already: run over again at each start, not newly hidden. */
    private val seen = HashSet<String>()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-copies-step").apply { isDaemon = true } }

    override fun becamePrivate(context: Context, keys: Set<String>) {
        PrintFiles.becamePrivate(context, keys)
        CopyPairs.becamePrivate(context, keys)
        CopiesTask.lookNow(context, synchronized(seen) { keys.filterTo(HashSet()) { seen.add(it) } })
    }

    override fun becamePublic(context: Context, keys: Set<String>) {
        synchronized(seen) { seen -= keys }
        PrintFiles.becamePublic(context, keys)
        CopyPairs.becamePublic(context, Store.all(Store.Viewer(private = false, decoy = false)).mapTo(HashSet(keys)) { it.ref.key })
    }

    override fun gone(context: Context, keys: Set<String>) {
        synchronized(seen) { seen -= keys }
        PrintFiles.gone(context, keys)
        // Under a new name, not gone: what the owner said of it stays.
        val left = keys.filterTo(HashSet()) { k -> Store.renamedTo(k)?.let { CopyPairs.renamed(context, k, it); false } ?: true }
        if (left.isNotEmpty()) CopyPairs.gone(context, left)
    }

    private val moved: (VideoRef, VideoRef) -> Unit = { from, to ->
        val c = app
        if (c != null && from.key != to.key) io.execute {
            runCatching { PrintFiles.gone(c, setOf(from.key)); CopyPairs.renamed(c, from.key, to.key) }
        }
    }

    /** Once, as the app starts (after [PrivacyShift.start]). Again: nothing more. */
    @Synchronized
    fun start(context: Context) {
        if (app != null) return
        app = context.applicationContext ?: context
        synchronized(seen) { Store.all(Store.Viewer(private = true, decoy = false)).mapTo(seen) { it.ref.key } }
        PrivacyShift.register(this)
        Store.addRelocateListener(moved)
    }

    internal fun awaitForTest() { io.submit {}.get(10, TimeUnit.SECONDS) }

    @Synchronized
    internal fun resetForTest() {
        awaitForTest()
        app = null
        synchronized(seen) { seen.clear() }
        PrivacyShift.unregister(this)
        Store.removeRelocateListener(moved)
    }
}
