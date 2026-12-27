package app.videobrowser.player.data

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import app.videobrowser.player.dedupe.CopiesTask
import app.videobrowser.player.dedupe.CopyPairs
import app.videobrowser.player.dedupe.PHashMath
import app.videobrowser.player.edits.VideoFiles
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 🔍 What other apps can still see of the private area. The vault's own files are in VB Player's
 * storage, which Android opens to no other app; but the phone's gallery can hold the same video
 * again: an original that was never removed, a second copy under another name or in another folder,
 * or a smaller one a messaging app saved. Only looks: nothing is moved or deleted here.
 */
object Exposed {
    enum class Kind {
        /** The hidden video itself is still in the gallery. */
        ORIGINAL,
        /** Another file in the gallery, every byte the same. */
        SAME,
        /** As long and the same shape, and its pictures look the same. */
        LOOKS,
        /** Its name says it was made from the private one. */
        NAMED,
    }

    class Find(val kind: Kind, val private: VideoRef, val copy: VideoRef)

    /** [left]: pairs not compared yet when the time was up. [seen]: how much of the gallery VB Player may look at. */
    class Report(
        val checked: Int, val finds: List<Find>, val seen: MediaRepo.Access,
        /** Private videos other apps hid on the phone, by folder: not in the gallery, but not in the vault either. */
        val loose: Map<String, Int> = emptyMap(),
        /** Copies in the phone's own Recently deleted. */
        val binned: Int = 0,
        /** Android gave no answer about the gallery: nothing can be said. */
        val failed: Boolean = false,
        val left: Int = 0, val done: Boolean = true,
    )

    /** At most this long comparing pictures, when the owner asks, and after a move. */
    const val WORK_MS = 5 * 60_000L
    const val QUICK_MS = 20_000L

    @Volatile internal var clock: () -> Long = SystemClock::elapsedRealtime
    /** What comparing two videos' pictures gave, while VB Player runs: reading them takes a while. */
    private val said = ConcurrentHashMap<Pair<String, String>, PHashMath.Verdict>()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-exposed").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    fun later(work: () -> Unit) { io.execute { runCatching(work) } }
    internal fun awaitForTest() { io.submit {}.get(20, java.util.concurrent.TimeUnit.SECONDS) }
    internal fun resetForTest() { awaitForTest(); said.clear(); clock = SystemClock::elapsedRealtime }

    private fun base(name: String) = name.substringBeforeLast('.').lowercase()

    /** [copy] is called as something made from [private] is: its name, then something more ("Trip (1)", "Trip~2", "Trip clip 3"). */
    internal fun namedAfter(copy: String, private: String): Boolean {
        val a = base(copy)
        val b = base(private)
        return b.length >= 4 && a.length > b.length && a.startsWith(b) && !a[b.length].isLetterOrDigit()
    }

    /** As long as each other and the same shape, so worth comparing: a video made smaller keeps both. */
    internal fun alike(a: VideoRef, b: VideoRef): Boolean {
        if (minOf(a.width, a.height, b.width, b.height) <= 0 || a.durationMs <= 0 || b.durationMs <= 0) return false
        fun shape(v: VideoRef) = maxOf(v.width, v.height).toDouble() / minOf(v.width, v.height)
        return abs(a.durationMs - b.durationMs) <= (maxOf(a.durationMs, b.durationMs) / 200).coerceIn(1_000, 3_000) && abs(shape(a) - shape(b)) <= 0.03
    }

    /**
     * Looks through the gallery for the private videos ([only] some of them). Off the main thread.
     * [tell] is given what is known so far: first what names, sizes and bytes say, then each match
     * the pictures give. Null when [stop] said so.
     */
    fun look(
        c: Context, only: (VideoRef) -> Boolean = { true }, workMs: Long = WORK_MS, stop: () -> Boolean = { false }, tell: (Report) -> Unit = {},
    ): Report? {
        val began = clock()
        val seen = MediaRepo.access(c)
        val gallery = (if (seen == MediaRepo.Access.NONE) emptyList() else MediaRepo.loadOrNull(c)) ?: return Report(0, emptyList(), seen, failed = true)
        val here = gallery.mapTo(HashSet()) { it.uri }
        val entries = Vault.entries(c)
        val mine = (Store.all(Store.Viewer(private = true, decoy = false)).map { it.ref }.filter { it.onPhone && CopiesTask.here(it, here) } +
            VideoFiles.privateVideos(c) { 0L }).distinctBy { it.uri }.filter(only)
        if (mine.isEmpty()) return Report(0, emptyList(), seen)
        val finds = ArrayList<Find>()

        // The hidden videos themselves, and the originals the vault's copies were made from (renamed since or not).
        val from = entries.filter { it.from != null }.associateBy { it.from }
        val hidden = Store.privateIndex()
        val (own, others) = gallery.partition { hidden.isPrivate(it.key) || hidden.isPrivateNow(it) || Vault.madeFrom(from[it.uri], it) }
        for (g in own) {
            val p = from[g.uri]?.ref ?: mine.firstOrNull { it.key == g.key && it.uri != g.uri } ?: g
            if (only(p)) finds += Find(Kind.ORIGINAL, p, g)
        }

        // The same file again, whatever it's called and wherever it is.
        val bySize = mine.filter { it.size > 0 }.groupBy { it.size }
        val rest = ArrayList<VideoRef>()
        for (g in others) {
            if (stop()) return null
            val p = bySize[g.size]?.firstOrNull { Vault.sameFile(c, it.uri, g.uri) }
            if (p != null) finds += Find(Kind.SAME, p, g) else rest += g
        }
        fun apart(p: VideoRef, g: VideoRef) = CopyPairs.find(c, g.key, p.key)?.state.let { it == CopyPairs.State.APART || it == CopyPairs.State.DIFFERENT }

        val pairs = ArrayList<Pair<VideoRef, VideoRef>>()
        val full = mine.map { runCatching { CopiesTask.complete(c, it) }.getOrNull() ?: it }
        for (g in rest) {
            if (stop()) return null
            full.firstOrNull { namedAfter(g.name, it.name) && !apart(it, g) }?.let { finds += Find(Kind.NAMED, it, g) }
            // (Not a second time for one its name gave away.)
            if (finds.lastOrNull()?.copy !== g) full.filter { alike(it, g) && !apart(it, g) }.forEach { pairs += it to g }
        }
        val loose = mine.filter { !VideoFiles.isPrivateFile(c, it.uri) && it.uri !in here && !it.uri.startsWith("content://media/") }.groupingBy { it.folder.ifEmpty { "a folder" } }.eachCount()
        val binned = if (!Trash.supported()) 0 else runCatching { Trash.listOrNull(c) }.getOrNull().orEmpty()
            .count { b -> b.ref.uri !in here && bySize[b.ref.size]?.any { abs(it.durationMs - b.ref.durationMs) <= 1_000 || it.durationMs <= 0 } == true }
        fun report(left: Int, done: Boolean) = Report(mine.size, finds.sortedBy { it.kind }, seen, loose, binned, left = left, done = done)
        if (pairs.isEmpty()) return report(0, true)
        tell(report(pairs.size, false))

        // The pictures: one after another, newest first.
        val found = HashSet<String>()
        val order = pairs.sortedByDescending { it.second.modified }
        for ((i, pair) in order.withIndex()) {
            val (p, g) = pair
            if (stop()) return null
            if (clock() - began > workMs) return report(order.drop(i).count { it.second.uri !in found }, true)
            if (g.uri in found) continue
            // Too dark or plain to say counts too: the owner sees both, and it's their call.
            val verdict = said[p.key to g.key] ?: runCatching { CopiesTask.looksLike(c, g, p, stop) }.getOrDefault(PHashMath.Verdict.DIFFERENT)?.also { said[p.key to g.key] = it } ?: return null
            if (verdict != PHashMath.Verdict.DIFFERENT) { finds += Find(Kind.LOOKS, p, g); found += g.uri }
            tell(report(order.size - i - 1, false))
        }
        return report(0, true)
    }
}
