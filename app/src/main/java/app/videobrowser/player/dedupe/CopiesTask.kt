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
    /** Lengths this close: compared properly, whatever the key frames say. */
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
                val end = mono() + WORK_MS
                look(app, keys) { mono() >= end }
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

            val dates = HashMap<String, String?>()
            val pairs = CopyFinder.candidates(public + private, { v -> dates.getOrPut(v.key) { recorded(c, v) } }) { a, b ->
                (only == null || a.key in only || b.key in only) && setOf(a.key, b.key) !in known
            }
            val prints = HashMap<String, List<PHashMath.Print?>>()
            for (p in pairs) {
                if (halt()) return true
                if (!compare(c, p, prints, halt)) return true
            }
            return false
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
    private fun complete(c: Context, v: VideoRef): VideoRef? {
        if (v.durationMs > 0 && v.width > 0 && v.height > 0) return v
        val p = PrintFiles.load(c, v.key) ?: runCatching { facts(c, v) }.getOrNull()?.takeIf { it.durationMs > 0 && it.width > 0 && it.height > 0 }
            ?.let { f -> PrintFiles.Prints(f.durationMs, f.width, f.height, emptyList()).also { PrintFiles.save(c, v.key, it) } } ?: return null
        return v.copy(durationMs = if (v.durationMs > 0) v.durationMs else p.durationMs, width = p.width, height = p.height)
    }

    /** False when stopped before the end. */
    private fun compare(c: Context, p: CopyFinder.Candidate, prints: HashMap<String, List<PHashMath.Print?>>, halt: () -> Boolean): Boolean {
        fun keep(state: CopyPairs.State, offset: Long = 0, tries: Int = 0) = CopyPairs.put(c, CopyPairs.Entry(p.copy.key, p.original.key, state, offset, tries))
        // 🎬 The owner's own scan has the phone's video reader to itself.
        while (SceneFinder.busy) { if (halt()) return false; pause() }
        val before = CopyPairs.find(c, p.copy.key, p.original.key)
        // Said or found out meanwhile.
        if (before != null && before.state != CopyPairs.State.UNREAD) return true
        val tries = before?.tries ?: 0
        try {
            if (!p.named && abs(p.copy.durationMs - p.original.durationMs) > CLOSE_MS) {
                val a = prints.getOrPut(p.copy.key) { keyFrames(c, p.copy, halt) ?: return false }
                val b = prints.getOrPut(p.original.key) { keyFrames(c, p.original, halt) ?: return false }
                // Not kept: with the prints at hand it's quick to say again.
                if (PHashMath.ruledOut(a.zip(b) { x, y -> PHashMath.Two(x, y) })) return true
            }
            // Counted before it starts: a pair that takes the app down with it is given up on too.
            keep(CopyPairs.State.UNREAD, tries = tries + 1)
            val found = exact(c, p, halt)
            // Stopped, not failed: it doesn't count.
            if (found == null) { if (stillOpen(c, p)) keep(CopyPairs.State.UNREAD, tries = tries); return false }
            // The owner's own word, said while it was being compared, stands.
            if (stillOpen(c, p)) keep(when (found.first) {
                PHashMath.Verdict.SAME -> CopyPairs.State.SAME
                PHashMath.Verdict.DIFFERENT -> CopyPairs.State.DIFFERENT
                PHashMath.Verdict.UNSURE -> CopyPairs.State.UNSURE
            }, found.second)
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

    /** What exact frames say, and how much later the original shows them. Null when stopped. */
    private fun exact(c: Context, p: CopyFinder.Candidate, halt: () -> Boolean): Pair<PHashMath.Verdict, Long>? =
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
            PHashMath.judge(two) to offset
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

    data class Card(val kind: Kind, val copy: VideoRef, val original: VideoRef, val offsetMs: Long)

    private fun offered(e: CopyPairs.Entry, copy: String) = e.state == CopyPairs.State.SAME ||
        (e.state == CopyPairs.State.MOVED && (Store.clips(copy).isNotEmpty() || Store.marks(copy).isNotEmpty()))

    private fun once(l: List<Card>) = l.groupBy { it.copy.key }.values.map { g -> g.minWith(compareBy(CopyFinder.originalFirst) { it.original }) }
        .sortedWith(compareByDescending<Card> { it.kind == Kind.LEAK }.thenByDescending { it.copy.size })

    /** For [v], from the phone's [library]. Nothing under the 🎭 decoy PIN, and nothing private outside the private area. */
    fun of(c: Context, library: List<VideoRef>, v: Store.Viewer): List<Card> {
        if (v.private && v.decoy) return emptyList()
        val public = CopiesTask.publicOf(library).filter { it.onPhone }.associateBy { it.key }
        if (!v.private) return once(CopyPairs.publicPairs(c).mapNotNull { e ->
            if (!offered(e, e.copy)) null else Card(Kind.PUBLIC, public[e.copy] ?: return@mapNotNull null, public[e.original] ?: return@mapNotNull null, e.offsetMs)
        })
        val pairs = CopyPairs.privatePairs(c)
        if (pairs.isEmpty()) return emptyList()
        val private = CopiesTask.privateHere(library)
        val byName = HashMap<String, VideoRef>()
        (public.values + private).forEach { r -> CopyPairs.name(c, r.key)?.let { byName[it] = r } }
        val hidden = private.mapTo(HashSet()) { it.key }
        return once(pairs.mapNotNull { e ->
            val a = byName[e.copy] ?: return@mapNotNull null
            val b = byName[e.original] ?: return@mapNotNull null
            when {
                a.key in hidden && b.key in hidden -> if (offered(e, a.key)) Card(Kind.PRIVATE, a, b, e.offsetMs) else null
                // Whichever is the smaller: the public one is what everybody sees.
                a.key in hidden || b.key in hidden -> if (e.state != CopyPairs.State.SAME && e.state != CopyPairs.State.MOVED) null
                    else if (a.key in hidden) Card(Kind.LEAK, b, a, 0) else Card(Kind.LEAK, a, b, 0)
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
