package app.videobrowser.player.catalog

import android.content.Context
import android.os.SystemClock
import app.videobrowser.player.catalog.CatalogMath.Look
import app.videobrowser.player.catalog.TasteMath.Choice
import app.videobrowser.player.catalog.TasteMath.Evidence
import app.videobrowser.player.catalog.TasteMath.Scene
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef

/**
 * 🧠 What VB Player learned from the owner's skips and star ratings, kept on this phone only.
 * Only videos looked through with 🔎 count. Never the private area's, never while watch history
 * is off, never VB Player's own practice video. Main thread only.
 */
object Taste {
    private var watching: Map<Scene, Evidence>? = null
    private var unsavedMs = 0L

    /** Whether watching [ref] teaches anything. */
    fun counts(ref: VideoRef): Boolean =
        Prefs.ready && !Prefs.incognito && !Store.isPrivate(ref.key) && !ref.uri.startsWith("android.resource:")

    /** A scanned video's looks, the scene of each and how far apart they are. */
    class Scenes(val looks: List<Look>, val scenes: List<Scene>, val stepMs: Long, val durationMs: Long) {
        fun tally(fromMs: Long, toMs: Long): LongArray =
            TasteMath.tally(looks, scenes, stepMs, fromMs, minOf(toMs, durationMs))
    }

    /** The original scan and the scenes within the current video, for the videos playing now. */
    private val scenesCache = object : LinkedHashMap<String, Pair<List<Look>, Scenes>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<List<Look>, Scenes>>?) = size > 24
    }

    /** [ref]'s scenes, if it was looked through. */
    fun scenesOf(c: Context, ref: VideoRef): Scenes? {
        val looks = Catalog.looks(c, ref.key) ?: return null
        if (looks.isEmpty()) return null
        val timing = CatalogMath.scanTiming(looks, ref.durationMs)
        scenesCache[ref.key]?.let { (scan, cached) ->
            if (scan === looks && cached.durationMs == timing.durationMs && cached.stepMs == timing.stepMs) return cached
        }
        val samples = CatalogMath.samplesBeforeEnd(looks, timing.durationMs)
        if (samples.isEmpty()) return null
        val stretches = CatalogMath.stretches(samples, timing.durationMs, timing.stepMs)
        return Scenes(samples, TasteMath.scenes(samples, stretches), timing.stepMs, timing.durationMs)
            .also { scenesCache[ref.key] = looks to it }
    }

    fun watching(): Map<Scene, Evidence> = watching ?: TasteMath.decode(Prefs.taste).also { watching = it }

    /** What the owner did while [ref] played. */
    fun record(c: Context, ref: VideoRef, seen: TasteMath.Seen) {
        if (!counts(ref)) return
        val s = scenesOf(c, ref) ?: return
        val ms = s.tally(seen.fromMs, seen.toMs)
        val sum = ms.sum()
        if (sum <= 0) return
        watching = TasteMath.add(watching(), ms, seen.skipped)
        unsavedMs += sum
        if (seen.skipped || unsavedMs >= 15_000) save()
        if (seen.skipped) evidenceAt = 0
    }

    /** Keeps what was added (also when playback pauses or the video closes). */
    fun save() {
        val w = watching ?: return
        if (unsavedMs == 0L) return
        unsavedMs = 0
        Prefs.taste = TasteMath.encode(w)
    }

    /**
     * Clips with stars (ordinary videos looked through; turned off ones too, their stars still
     * stand), and 👍 / 👎 given in 🔎 Found (as 5 and 1 stars), by scene.
     */
    fun ratings(c: Context): Map<Scene, Evidence> {
        val rated = Store.allClips(private = false, withOff = true).filter { it.clip.rating > 0 && counts(it.video) }.mapNotNull { cr ->
            val s = scenesOf(c, cr.video) ?: return@mapNotNull null
            cr.clip.rating to s.tally(cr.clip.start, cr.clip.end)
        }
        val judged = if (!Prefs.ready || Prefs.incognito) emptyList() else verdicts().filter { !Store.isPrivate(it.key) }
        return TasteMath.ratings(rated + FoundMath.ratings(judged))
    }

    /* 👍 and 👎 given in 🔎 Found, kept on this phone (never on a private video's: nothing is learned from those). */
    private var verdicts: List<FoundMath.Verdict>? = null

    fun verdicts(): List<FoundMath.Verdict> = verdicts ?: FoundMath.decode(Prefs.foundVerdicts).also { verdicts = it }

    /** 👍 (true), 👎 (false) or neither (null) on [s] of [ref]. */
    fun verdictFor(ref: VideoRef, s: CatalogMath.Stretch): Boolean? = FoundMath.verdictFor(verdicts(), ref.key, s)?.up

    /** Gives [s] of [ref] 👍 ([up] true), 👎 (false), or takes it back (null). Not on a private video. */
    fun judge(c: Context, ref: VideoRef, s: CatalogMath.Stretch, up: Boolean?) {
        if (Store.isPrivate(ref.key)) return
        // How much of each scene it holds, worked out now: it still counts if the video goes later.
        val sc = scenesOf(c, ref)
        val ms = sc?.tally(s.startMs, s.endMs)?.toList() ?: List(TasteMath.SCENES.size) { 0L }
        val now = FoundMath.set(verdicts(), ref.key, s, up, ms)
        verdicts = now
        Prefs.foundVerdicts = FoundMath.encode(now)
        evidenceAt = 0
    }

    /**
     * ✏ A video was renamed or moved ([Store.relocate]): its 👍 and 👎 follow it under its new key,
     * so a private one's stay out of learning, and an ordinary one's keep counting.
     */
    fun relocate(from: VideoRef, to: VideoRef) {
        if (from.key == to.key) return
        val now = FoundMath.moved(verdicts(), from.key, to.key)
        if (now == verdicts) return
        verdicts = now
        Prefs.foundVerdicts = FoundMath.encode(now)
        evidenceAt = 0
    }

    /**
     * 🗑 Private videos were forgotten (deleted): their 👍 and 👎 go too, as nothing would keep them
     * out of learning once the videos' private mark is gone.
     */
    fun forgotten(privateKeys: Set<String>) {
        val now = verdicts().filterNot { it.key in privateKeys }
        if (now.size == verdicts().size) return
        verdicts = now
        Prefs.foundVerdicts = FoundMath.encode(now)
        evidenceAt = 0
    }

    /** [ref]'s stretches turned down with 👎 in 🔎 Found (empty when it wasn't looked through, or is private). */
    fun turnedDown(c: Context, ref: VideoRef): List<CatalogMath.Stretch> {
        if (Store.isPrivate(ref.key)) return emptyList()
        val v = verdicts().filter { it.key == ref.key && !it.up }
        if (v.isEmpty()) return emptyList()
        return FoundMath.turnedDown(v, ref.key, Catalog.stretches(c, ref) ?: return emptyList())
    }

    private var evidence: Map<Scene, Evidence>? = null
    private var evidenceAt = 0L

    /** Watching and ratings together (worked out again at most every 30 seconds). */
    fun evidence(c: Context, fresh: Boolean = false): Map<Scene, Evidence> {
        val now = SystemClock.elapsedRealtime()
        evidence?.takeIf { !fresh && evidenceAt > 0 && now - evidenceAt < 30_000 }?.let { return it }
        return TasteMath.combine(watching(), ratings(c)).also { evidence = it; evidenceAt = now }
    }

    fun choices(): Map<Scene, Choice> = TasteMath.decodeChoices(Prefs.tasteChoices)

    fun choose(s: Scene, choice: Choice) {
        Prefs.tasteChoices = TasteMath.encodeChoices(choices() + (s to choice))
        evidenceAt = 0
    }

    /** The scenes to jump over now. */
    fun toSkip(c: Context): Set<Scene> = TasteMath.toSkip(evidence(c), choices())

    /**
     * Where [ref] has scenes to jump over (empty when it wasn't looked through): the kinds usually
     * skipped, and the stretches turned down with 👎 in 🔎 Found.
     */
    fun skipStretches(c: Context, ref: VideoRef): List<CatalogMath.Stretch> {
        val down = turnedDown(c, ref)
        val skip = toSkip(c)
        val s = if (skip.isEmpty()) null else scenesOf(c, ref)
        val learned = if (s == null) emptyList() else TasteMath.skipStretches(s.looks, s.scenes, s.stepMs, s.durationMs, skip)
        return if (down.isEmpty()) learned else TasteMath.union(learned, down)
    }

    /** The scene most of [fromMs] to [toMs] of [ref] is. */
    fun sceneIn(c: Context, ref: VideoRef, fromMs: Long, toMs: Long): Scene? {
        val s = scenesOf(c, ref) ?: return null
        val ms = s.tally(fromMs, toMs)
        val i = ms.indices.maxByOrNull { ms[it] } ?: return null
        return if (ms[i] > 0) TasteMath.SCENES[i] else null
    }

    /** Forgets what watching taught (ratings stay on their clips; choices stay as chosen). */
    fun forget() {
        watching = TasteMath.decode("")
        unsavedMs = 0
        Prefs.taste = ""
        evidenceAt = 0
    }

    /** For tests: nothing kept in memory (each test starts with its own settings). */
    internal fun resetForTest() {
        watching = null; unsavedMs = 0; evidence = null; evidenceAt = 0
        verdicts = null
        scenesCache.clear()
    }
}
