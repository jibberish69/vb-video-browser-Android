package app.videobrowser.player.drone

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.videobrowser.player.clips.MainPart
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightTask
import app.videobrowser.player.suggest.Inbox
import app.videobrowser.player.suggest.SuggestGate
import app.videobrowser.player.suggest.SuggestMath
import app.videobrowser.player.suggest.SuggestStep
import app.videobrowser.player.suggest.SuggestTask
import app.videobrowser.player.suggest.Suggestion
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 🛩 Reads the flight data of drone videos (docs/ROADMAP-5.md §6) while the phone charges and isn't
 * used, sets their Main part as the owner chose, and suggests reveals and fast passes. A
 * private video's flight is kept on the private side, its Main part is set like any other's, and
 * nothing is suggested from it. Only with drone features on.
 */
object FlightTask : NightTask {
    override val id = "flight"
    override val needs = setOf(Need.CHARGING, Need.IDLE)

    /** At most this long a run. */
    const val WORK_MS = 8 * 60_000L
    /** Files read another way than before: every video is looked at again. */
    private const val READER = 1
    /** More `.SRT` files of one name than this aren't told apart. */
    private const val MAX_SAME = 6

    /** For tests: the phone's videos VB Player may see (null: Android gave no answer), and the clock. */
    @Volatile internal var videos: (Context) -> List<VideoRef>? = ::phoneVideos
    @Volatile internal var mono: () -> Long = SystemClock::elapsedRealtime

    private fun phoneVideos(c: Context) = if (MediaRepo.access(c) == MediaRepo.Access.NONE) null else MediaRepo.loadOrNull(c)

    private val running = AtomicBoolean(false)
    val busy: Boolean get() = running.get()

    override fun due(c: Context, now: Long): Boolean = DronePrefs.on(c)

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        if (!DronePrefs.on(c) || !running.compareAndSet(false, true)) return false
        try {
            val end = mono() + WORK_MS
            val halt = { stop() || mono() >= end || !DronePrefs.on(c) || asked.get() > 0 }
            return (work(c, false, halt) || work(c, true, halt)) && DronePrefs.on(c)
        } finally { running.set(false) }
    }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-flight").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    /** How many times the owner asked and hasn't been answered: any other look stops for it. */
    private val asked = AtomicInteger()

    /**
     * 🔄 The owner asked for it now, with the app open. [done] on the main thread once the public videos are
     * looked at. The private ones come after that without a word, and stop for the next time it's
     * asked: how long it takes must not tell that there are any.
     */
    fun now(c: Context, done: () -> Unit) {
        val app = c.applicationContext ?: c
        asked.incrementAndGet()
        worker.execute {
            try { alone { work(app, false) { !DronePrefs.on(app) } } }
            finally { asked.decrementAndGet(); main.post(done) }
            if (asked.get() == 0) alone { work(app, true) { !DronePrefs.on(app) || asked.get() > 0 } }
        }
    }

    /** [f], once a look by night has stopped (it does when [asked]). */
    private fun alone(f: () -> Unit) {
        while (!running.compareAndSet(false, true)) Thread.sleep(20)
        try { runCatching(f) } finally { running.set(false) }
    }

    private val main = Handler(Looper.getMainLooper())

    /* ---------- videos deleted ---------- */

    private const val SETTLE_MS = 5_000L
    @Volatile private var app: Context? = null
    private val tidyUp = Runnable { app?.let { c -> worker.execute { runCatching { tidy(c) } } } }

    /** 🗑 Android says something changed among the phone's videos: a deleted one's flight goes too. Once, as the app starts. */
    internal fun watch(c: Context) {
        if (app != null) return
        app = c
        runCatching {
            c.contentResolver.registerContentObserver(MediaRepo.collection(), true, object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) { main.removeCallbacks(tidyUp); main.postDelayed(tidyUp, SETTLE_MS) }
            })
        }
    }

    /**
     * What is kept of public videos that aren't there any more goes. One VB Player isn't let see any
     * more (Android's "selected videos") counts as gone: Android gives no way to tell the two apart.
     */
    private fun tidy(c: Context, list: List<VideoRef>? = null) {
        if (!FlightStore.anyPublic(c)) return
        // (None at all is taken for no answer: a card that isn't ready yet.)
        val there = shown((list ?: videos(c))?.takeIf { it.isNotEmpty() } ?: return)
        // One kept only on the PC, or outside the gallery, is there as long as something is saved for it.
        val others = Store.all(PUBLIC).map { it.ref }.filterNot { it.uri.startsWith("content://media/") }
        FlightStore.keepOnly(c, (there + others).map { it.key })
    }

    /** Runs [f] off the main thread once no look is under way. */
    fun whenIdle(f: () -> Unit) = worker.execute {
        while (busy) Thread.sleep(50)
        runCatching(f)
    }

    internal fun awaitForTest() { worker.submit {}.get() }

    private fun publicVideos(c: Context): List<VideoRef>? {
        val list = videos(c) ?: return null
        tidy(c, list)
        return shown(list).filterNot(Inbox::leftOut)
    }

    private fun shown(list: List<VideoRef>): List<VideoRef> {
        val index = Store.privateIndex()
        return list.filterNot { index.isPrivate(it.key) || index.isPrivateNow(it) }
    }

    /** Looks at the [private] videos or at the public ones. Whether more is left. */
    private fun work(c: Context, private: Boolean, halt: () -> Boolean): Boolean {
        val list = if (private) Store.all(Store.Viewer(private = true, decoy = false)).map { it.ref } else publicVideos(c) ?: return false
        val todo = list.filter { it.onPhone && !SuggestTask.builtIn(it) }.distinctBy { it.key }.sortedByDescending { it.modified }
        if (todo.isEmpty()) return false
        // The folder can't be read now (a card taken out): what is known stays as it is.
        val files = DroneFiles.index(c) ?: return false
        val dji = DroneFiles.savedByDji(c)
        val places = DroneFiles.maySeePlaces(c)
        for (v in todo) {
            if (halt()) return true
            if (!look(c, v, files, v.mediaId >= 0 && v.mediaId in dji, places, halt)) return true
        }
        return !finish(c, todo, halt)
    }

    private fun isPrivate(v: VideoRef) = Store.isPrivate(v.key) || Store.isPrivateNow(v)
    /** Still called what it was when it was listed: nothing may be saved for a name it no longer has. */
    private fun same(v: VideoRef) = FlightStore.files.now(v)?.key == v.key

    /** Reads [v]'s flight unless what it's made from is as it was. False when stopped before the end. */
    private fun look(c: Context, v: VideoRef, files: Map<String, List<DroneFiles.Item>>, savedByDji: Boolean, places: Boolean, halt: () -> Boolean): Boolean {
        val names = DroneNames.of(c, v)
        val named = savedByDji || names.any { DjiDetect.name(it) != null }
        val srts = if (!named) emptyList() else
            (names.flatMap { files[DjiDetect.base(it)].orEmpty() }.filter { it.isSrt } + listOfNotNull(DroneFiles.beside(c, v))).distinctBy { it.uri }.sortedBy { it.uri.toString() }
        val stamp = stamp(srts, places, savedByDji)
        val old = FlightStore.header(c, v)
        if (old != null && old.stamp == stamp) return true
        val f = try { read(c, v, named, srts, stamp, halt) } catch (_: java.io.IOException) { return true } catch (_: SecurityException) { return true }
        if (f == null) return !halt()
        FlightStore.save(c, v, f)
        return true
    }

    private fun stamp(srts: List<DroneFiles.Item>, places: Boolean, savedByDji: Boolean): Long {
        val s = "$READER|$places|$savedByDji|${DjmdReader.KNOWN.keys.sorted()}|" + srts.joinToString("|") { "${it.uri}*${it.size}*${it.modified}" }
        return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())).getLong()
    }

    /** What its files say of [v], the best source first; null when stopped, or when the video can't be opened now. */
    private fun read(c: Context, v: VideoRef, named: Boolean, srts: List<DroneFiles.Item>, stamp: Long, halt: () -> Boolean): Flight? {
        var bad = false
        var best: Pair<Long, List<FlightSample>>? = null
        for (s in srts.take(MAX_SAME)) {
            if (s.size > SrtParser.MAX_BYTES) { bad = true; continue }
            val track = DroneFiles.stream(c, s.uri)?.use { SrtParser.parse(it, stop = halt) }
            if (halt()) return null
            if (track == null) { bad = true; continue }
            // Not its length: another card's file of the same number.
            val fit = SrtParser.fit(track, v.durationMs) ?: continue
            val off = kotlin.math.abs(track.endMs - v.durationMs)
            if (best == null || off < best.first) best = off to fit
        }
        best?.let { return Flight(FlightSource.SRT, it.second, stamp) }
        val flags = if (bad) Flight.SRT_BAD else 0
        val mp4 = DroneFiles.open(c, v) ?: return null
        return mp4.use { src ->
            val m = Mp4Boxes.read(src)
            if (!named && m.djmd == null) return Flight(FlightSource.NONE, emptyList(), stamp)
            DjmdReader.read(m, stop = halt)?.let { return if (halt()) null else Flight(FlightSource.DJMD, it, stamp, flags) }
            m.place?.let { (lat, lon) -> return Flight(FlightSource.LOCATION, listOf(FlightSample(0, lat, lon)), stamp, flags) }
            Flight(FlightSource.NONE, emptyList(), stamp, flags)
        }
    }

    /* ---------- what comes of it ---------- */

    /** ✂ A Main part worked out from [video]'s flight, waiting for the owner's answer. */
    data class Proposal(val video: VideoRef, val range: LongRange)

    private val PUBLIC = Store.Viewer(private = false, decoy = false)

    private fun shot(v: VideoRef) = DjiDetect.Shot(v.key, v.name, v.folder, length(v), v.modified)
    /** (The player may know better than the gallery how long it is.) */
    private fun length(v: VideoRef) = maxOf(v.durationMs, Store.knownLength(v))

    /** The Main part [f] gives [v], in its place among the files of its flight. */
    private fun mainOf(v: VideoRef, f: Flight, places: Map<String, DjiDetect.Place>): LongRange? {
        val p = places[v.key]
        return FlightMath.mainPart(f.samples, length(v), p?.first ?: true, p?.last ?: true)
    }

    /** Sets or notes Main parts and makes suggestions from what was read. False when stopped before the end. */
    private fun finish(c: Context, videos: List<VideoRef>, halt: () -> Boolean): Boolean {
        val places = places(videos)
        val skip = DronePrefs.skip(c)
        for (v in videos) {
            if (halt()) return false
            if (!same(v)) continue
            val head = FlightStore.header(c, v) ?: continue
            if (head.source.code < FlightSource.DJMD.code) continue
            val main = skip == DronePrefs.Skip.ALWAYS && !head.has(Flight.MAIN_DONE)
            val suggest = !head.has(Flight.SUGGESTED) && !isPrivate(v) && SuggestGate.on(c)
            if (!main && !suggest) continue
            val f = FlightStore.load(c, v) ?: continue
            if (main) {
                val r = mainOf(v, f, places)
                if (r != null) setMain(v, r)
                FlightStore.mark(c, v, Flight.MAIN_DONE)
            }
            if (suggest) suggest(c, v, f)
        }
        return true
    }

    /** (The Store held still: a video hidden and renamed at this moment gets nothing under its old name.) */
    private fun setMain(v: VideoRef, r: LongRange): Boolean = Store.batch { same(v) && MainPart.setIfNone(v, r) }

    private fun suggest(c: Context, v: VideoRef, f: Flight) {
        val now = System.currentTimeMillis()
        val clips = Inbox.ranges(v.key)
        Inbox.add(c, FlightMath.moments(f.samples, length(v)).filter { SuggestMath.covered(it.range, clips) <= 0.5 }
            .map { Suggestion(v.key, it.range.first, it.range.last, it.why.score, it.why.label, now) })
        FlightStore.mark(c, v, Flight.SUGGESTED)
        // Hidden meanwhile: what was just written goes (its privacy shift may have run before it was).
        if (isPrivate(v)) SuggestStep.forget(c, setOf(v.key))
    }

    /** Public and private videos are never taken for one flight: a place on one side would tell of the other. */
    private fun places(videos: List<VideoRef>): Map<String, DjiDetect.Place> =
        videos.partition(::isPrivate).toList().fold(HashMap()) { all, side -> all.apply { putAll(DjiDetect.places(side.map(::shot))) } }

    /**
     * ✂ The Main parts waiting for an answer (choice "Ask each time", or not chosen yet), of the
     * public videos in [library] only: what Settings shows is the same with and without private ones.
     */
    fun proposals(c: Context, library: Collection<VideoRef>): List<Proposal> {
        if (!DronePrefs.on(c) || DronePrefs.skip(c) == DronePrefs.Skip.NEVER) return emptyList()
        val index = Store.privateIndex()
        val public = library.filter { it.onPhone && !index.isPrivate(it.key) && !index.isPrivateNow(it) && !Inbox.leftOut(it) }
        val places = DjiDetect.places(public.map(::shot))
        return public.mapNotNull { v ->
            val head = FlightStore.header(c, v.key, false) ?: return@mapNotNull null
            if (head.source.code < FlightSource.DJMD.code || head.has(Flight.MAIN_DONE) || MainPart.of(v.key) != null) return@mapNotNull null
            val f = FlightStore.load(c, v.key, false) ?: return@mapNotNull null
            mainOf(v, f, places)?.let { Proposal(v, it) }
        }.filterNot { isPrivate(it.video) }
    }

    /** ✓ or ✕ on a proposal. True when the Main part was set (not when the video has one by now, or was hidden). */
    fun answer(c: Context, p: Proposal, yes: Boolean): Boolean {
        if (isPrivate(p.video)) return false
        val set = yes && Store.batch { !isPrivate(p.video) && setMain(p.video, p.range) }
        FlightStore.mark(c, p.video, Flight.MAIN_DONE)
        return set
    }

    internal fun resetForTest() {
        awaitForTest()
        main.removeCallbacks(tidyUp)
        app = null
        videos = ::phoneVideos
        mono = SystemClock::elapsedRealtime
    }
}
