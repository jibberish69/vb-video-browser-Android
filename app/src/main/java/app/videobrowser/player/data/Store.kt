package app.videobrowser.player.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.edits.CaptionAuthoring
import app.videobrowser.player.edits.ClipCaptionCodec
import app.videobrowser.player.edits.immutableList
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.player.MarkMath
import app.videobrowser.player.player.StatsMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Per-video memory: resume point, views, favorites, play time and clips, and the 🎬 edits.
 * Kept in one JSON file in the app's private storage. Call from the main thread;
 * writes happen in the background, shortly after the last change.
 */
object Store {
    private const val FILE = "videos.json"
    private val records = LinkedHashMap<String, VideoRecord>()
    /** Videos that belong to the private area: hidden everywhere else. */
    private val privateKeys = LinkedHashSet<String>()
    /** 🎬 Edits, by id. */
    private val edits = LinkedHashMap<String, Edit>()
    /** 📃 Playlists, by id. */
    private val playlists = LinkedHashMap<String, Playlist>()
    /** 📊 Time watched each day (yyyy-mm-dd, the phone's time zone), of ordinary videos only. */
    private val days = java.util.TreeMap<String, Long>()
    /** The last time stamp given to a saved edit (each save gets a later one, even within a millisecond). */
    private var lastEditStamp = 0L
    private var file: File? = null
    private val writer = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val saveSoon = Runnable { writeNow() }
    private val listeners = mutableSetOf<() -> Unit>()

    enum class ProblemKind { INVALID_DOCUMENT, INVALID_EDIT, INVALID_CAPTIONS, UNSUPPORTED_CAPTIONS, IO }

    /** An input failure never contains video names, caption text or the original private JSON. */
    data class PersistenceProblem(
        val kind: ProblemKind,
        val reason: String,
        val editId: String? = null,
        /** Zero based, matching the saved parts array. */
        val partIndex: Int? = null,
        val path: String? = null,
        val code: String? = null,
    ) {
        val message: String get() = buildString {
            append(reason)
            if (partIndex != null) append(" (Part ${partIndex + 1}.)")
        }
    }

    class PersistenceException(val problem: PersistenceProblem) : IllegalStateException(problem.message)

    sealed interface SaveEditResult {
        data class Saved(val edit: Edit) : SaveEditResult
        data class Rejected(val problem: PersistenceProblem) : SaveEditResult
    }

    /** Most recent failed load, restore, edit save, backup or disk write; safe for a UI explanation. */
    @Volatile var lastError: PersistenceProblem? = null
        private set
    @Volatile private var blockedProblem: PersistenceProblem? = null
    /** A failed initial load must never be replaced by an empty automatic save or backup. */
    val writeBlocked: Boolean get() = blockedProblem != null
    /** Invalidates queued writes when a document is loaded/restored or the test instance is reset. */
    private var writeGeneration = 0L

    /** Track live changes while a restore is being encoded and checked off the UI thread. */
    private var revision = 0L

    internal data class StagedDocument(
        val records: Map<String, VideoRecord>,
        val privateKeys: Set<String>,
        val edits: List<Edit>,
        val playlists: List<Playlist>,
        val days: Map<String, Long>,
        val bin: Map<String, VideoRecord>,
    ) {
        val empty get() = records.isEmpty() && edits.isEmpty() && playlists.isEmpty()
        fun contents() = BackupContents(
            videos = records.size, privateVideos = records.keys.count { it in privateKeys },
            clips = records.values.sumOf { it.clips.size }, marks = records.values.sumOf { it.marks.size },
            edits = edits.size, playlists = playlists.size,
        )
    }

    private fun stage(text: String): StagedDocument = try {
        // Optional legacy sections may be absent, but a present section cannot silently
        // become empty because it has the wrong JSON shape.
        val root = JSONObject(text)
        if (root.has("version") && root.opt("version") != 1 && root.opt("version") != 1L) {
            throw PersistenceException(PersistenceProblem(ProblemKind.INVALID_DOCUMENT,
                "This library uses a different backup version. Open it with a compatible VB Player."))
        }
        for (name in listOf("videos", "days", "bin")) {
            if (root.has(name) && root.opt(name) !is JSONObject) throw PersistenceException(
                PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "$name must be an object.", path = name),
            )
        }
        for (name in listOf("private", "edits", "playlists")) {
            if (root.has(name) && root.opt(name) !is JSONArray) throw PersistenceException(
                PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "$name must be an array.", path = name),
            )
        }
        StagedDocument(Codec.decode(root), Codec.decodePrivate(root), Codec.decodeEdits(root),
            Codec.decodePlaylists(root), Codec.decodeDays(root), Codec.decodeBin(root))
    } catch (failure: PersistenceException) {
        throw failure
    } catch (_: Exception) {
        throw PersistenceException(PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "The saved document could not be read. No saved data was changed."))
    }

    private fun editProblem(edit: Edit): PersistenceProblem? {
        val result = CaptionAuthoring.validate(edit)
        if (result !is CaptionAuthoring.Result.Invalid) return null
        val first = result.problems.first()
        val part = Regex("^parts\\[(\\d+)]").find(first.path)?.groupValues?.get(1)?.toIntOrNull()
        return PersistenceProblem(ProblemKind.INVALID_EDIT, first.message, edit.id, part, first.path, first.code.name)
    }

    /** Store owns the accepted lists, so callers cannot mutate them after validation. */
    private fun freezeEdit(edit: Edit): Edit = edit.copy(
        parts = immutableList(edit.parts.map { it.copy(clipCaptions = immutableList(it.clipCaptions)) }),
        layers = edit.layers.copy(captions = immutableList(edit.layers.captions)),
    )

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, FILE)
        file = f
        if (f.isFile) {
            val staged = try {
                val text = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(f.readBytes())).toString()
                stage(text)
            } catch (failure: Exception) {
                val problem = (failure as? PersistenceException)?.problem ?: PersistenceProblem(
                    ProblemKind.IO, "Saved data could not be read. Automatic saving is paused to protect the original file.",
                )
                blockedProblem = problem
                lastError = problem
                writeGeneration++
                main.removeCallbacks(saveSoon)
                return
            }
            records.putAll(staged.records)
            privateKeys.addAll(staged.privateKeys)
            staged.edits.forEach { edits[it.id] = it }
            staged.playlists.forEach { playlists[it.id] = it }
            days.putAll(staged.days)
            bin.putAll(staged.bin)
        }
        blockedProblem = null
        lastError = null
        writeGeneration++
    }

    /**
     * Told when a video moves into or out of the private area (or is deleted): the 🧩 widget redraws
     * then. One, set by the app as it starts (set again, not added to, so nothing old is kept).
     */
    @Volatile var privacyHook: (() -> Unit)? = null

    /** ⏭ A video moved or renamed ([relocate]): told on the main thread (the play queue follows it). */
    @Volatile var relocateHook: ((from: VideoRef, to: VideoRef, private: Boolean) -> Unit)? = null
    /** 🗑 Private videos forgotten (deleted, or set aside in the bin), by key: their private mark is gone. */
    @Volatile var forgetHook: ((privateKeys: Set<String>) -> Unit)? = null
    private fun privacyChanged() = main.post { privacyHook?.let { runCatching { it() } } }

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    private fun changed() {
        synchronized(this) { revision++ }
        main.removeCallbacks(saveSoon)
        if (!writeBlocked) main.postDelayed(saveSoon, 600)
        listeners.toList().forEach { it() }
    }

    /** Writes now (background thread). Called when leaving a screen. */
    fun flush() {
        main.removeCallbacks(saveSoon)
        writeNow()
    }

    private fun writeNow() {
        val snapshot = synchronized(this) {
            if (writeBlocked) return
            val target = file ?: return
            // 💾 A timeline whose video now measures shorter than its parts would stop every save: mend it first.
            healEdits()
            val text = try {
                Codec.encode(records, privateKeys, edits.values.toList(), playlists.values.toList(), days, bin)
            } catch (failure: PersistenceException) {
                lastError = failure.problem
                return
            } catch (_: Exception) {
                lastError = PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "Saved data could not be encoded. The original file was kept.")
                return
            }
            Triple(target, text, writeGeneration)
        }
        writer.execute {
            synchronized(this) {
                val (target, text, generation) = snapshot
                if (writeBlocked || generation != writeGeneration || file != target) return@synchronized
                runCatching {
                    val tmp = File(target.parentFile, "$FILE.tmp")
                    tmp.writeText(text)
                    // Never truncate the only valid document if the atomic replacement fails.
                    check(tmp.renameTo(target))
                }.onFailure {
                    lastError = PersistenceProblem(ProblemKind.IO, "Saved data could not be written. Please check available storage.")
                }
            }
        }
    }

    @Synchronized
    fun get(key: String): VideoRecord? = records[key]

    /** The record for a video, created if needed; keeps the newest uri/details. */
    @Synchronized
    fun touch(ref: VideoRef): VideoRecord {
        val r = records.getOrPut(ref.key) { revision++; VideoRecord(ref) }
        if (r.ref != ref) {
            revision++
            // Keep known details when the new reference lacks them (a link has no size or length).
            r.ref = ref.copy(
                durationMs = if (ref.durationMs > 0) ref.durationMs else r.ref.durationMs,
                width = if (ref.width > 0) ref.width else r.ref.width,
                height = if (ref.height > 0) ref.height else r.ref.height,
            )
        }
        return r
    }

    /**
     * After the phone's library loads: a video that was moved or re-imported keeps its name and
     * size (its key) but gets a new address. Point saved records at the new one so My clips,
     * the clip wall and the lists still play it.
     */
    fun syncWithLibrary(videos: List<VideoRef>) {
        val links = LibraryLinks(videos)
        var any = false
        synchronized(this) {
            if (lastLibrary != videos) {
                revision++
                lastLibrary = videos.toList()
            }
            for (r in records.values) {
                val linked = links.link(r.ref)
                if (linked !== r.ref) { r.ref = linked; any = true }
            }
            for (entry in edits.entries) {
                val linked = links.link(entry.value)
                if (linked !== entry.value) { entry.setValue(linked); any = true }
            }
            for (entry in playlists.entries) {
                val linked = links.link(entry.value)
                if (linked !== entry.value) { entry.setValue(linked); any = true }
            }
        }
        if (any) changed()
    }

    /** The library as last read: what a restored backup's videos are matched against (by name and size). */
    @Volatile private var lastLibrary: List<VideoRef>? = null

    fun position(key: String): Long = get(key)?.pos ?: 0

    /** ⚙ Privacy → Don't keep watch history: no resume points, views or play time. */
    private fun keepHistory() = !(Prefs.ready && Prefs.incognito)

    /** VB Player's own practice video (it isn't one of yours, so it leaves no history). */
    private fun builtIn(ref: VideoRef) = ref.uri.startsWith("android.resource:")

    fun savePosition(ref: VideoRef, pos: Long, durationMs: Long) {
        if (!keepHistory() || builtIn(ref)) return
        val r = touch(ref)
        // Near the end counts as finished, so the next play starts at the beginning.
        val finished = durationMs > 0 && pos > durationMs - 10_000
        r.pos = if (finished) 0 else pos
        // Watched to the end: really played up to it (opening a ten-second video and leaving isn't that).
        if (finished && pos > 0 && pos >= durationMs * 9 / 10) r.done = System.currentTimeMillis()
        if (durationMs > 0 && r.ref.durationMs <= 0) r.ref = r.ref.copy(durationMs = durationMs)
        changed()
    }

    fun addView(ref: VideoRef) {
        if (!keepHistory() || builtIn(ref)) return
        val r = touch(ref)
        r.views++
        r.last = System.currentTimeMillis()
        changed()
    }

    fun addPlayTime(ref: VideoRef, ms: Long) {
        if (ms <= 0 || !keepHistory() || builtIn(ref)) return
        synchronized(this) {
            touch(ref).playMs += ms
            // 📊 By day, for the stats: the private area's time is left out.
            if (ref.key !in privateKeys) {
                // Split at midnight: what was watched before it counts for the day before.
                for ((day, part) in StatsMath.split(System.currentTimeMillis(), ms)) days[day] = (days[day] ?: 0L) + part
                while (days.size > StatsMath.DAYS_KEPT) days.remove(days.firstKey())
            }
        }
        changed()
    }

    /** 📊 Time watched each day (ordinary videos), by yyyy-mm-dd. */
    @Synchronized
    fun dayTotals(): Map<String, Long> = HashMap(days)

    fun isFavorite(key: String) = get(key)?.fav == true

    /** ⏱ The speed [ref] plays at next time it opens. */
    fun setSpeed(ref: VideoRef, speed: Float) {
        if (!keepHistory() || builtIn(ref)) return
        val r = touch(ref)
        if (r.speed == speed) return
        r.speed = speed
        changed()
    }
    /** The speed chosen for the video, or null when none was (it starts at the usual speed). */
    fun speed(key: String): Float? = get(key)?.speed?.takeIf { it > 0f }

    /** 🏷 A video's own tags, and every tag videos carry (most used first), for this area. */
    fun tags(key: String): List<String> = get(key)?.tags ?: emptyList()
    fun setTags(ref: VideoRef, tags: Collection<String>) {
        touch(ref).tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        changed()
    }
    fun videoTags(private: Boolean): List<Pair<String, Int>> = synchronized(this) {
        // 🎭 Under the decoy PIN the private area looks empty: no tags of its videos, no counts.
        if (private && Privacy.decoy) return emptyList()
        records.values.filter { (it.ref.key in privateKeys) == private }.flatMap { it.tags }
            .groupingBy { it }.eachCount().toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase() })
    }

    /** 🧾 Notes what was done to [ref]'s file (kept short: the last twenty). */
    fun addLog(ref: VideoRef, what: String, at: Long = System.currentTimeMillis()) {
        synchronized(this) {
            val l = touch(ref).log
            l += "$at|$what"
            while (l.size > 20) l.removeAt(0)
        }
        changed()
    }
    fun log(key: String): List<Pair<Long, String>> = synchronized(this) {
        records[key]?.log?.mapNotNull { s -> val i = s.indexOf('|'); if (i <= 0) null else (s.substring(0, i).toLongOrNull() ?: return@mapNotNull null) to s.substring(i + 1) } ?: emptyList()
    }

    /** ✏ A video's file was renamed or moved: screens showing it follow (besides [relocateHook]). */
    private val relocateListeners = java.util.concurrent.CopyOnWriteArrayList<(VideoRef, VideoRef) -> Unit>()
    fun addRelocateListener(l: (VideoRef, VideoRef) -> Unit) { relocateListeners += l }
    fun removeRelocateListener(l: (VideoRef, VideoRef) -> Unit) { relocateListeners -= l }

    fun setFavorite(ref: VideoRef, fav: Boolean) {
        touch(ref).fav = fav
        changed()
    }

    fun clips(key: String): List<Clip> = synchronized(this) { records[key]?.clips?.toList() ?: emptyList() }

    /** The clips a loop plays: the ones that are on, in time order. */
    fun loopableClips(key: String): List<Clip> = clips(key).filter { it.on }.sortedBy { it.start }

    /** Does this video open playing its clips in a loop? */
    fun loopsClips(key: String): Boolean = synchronized(this) { records[key]?.loopClips == true }

    fun setLoopClips(ref: VideoRef, on: Boolean) {
        synchronized(this) {
            if (!on && records[ref.key] == null) return
            touch(ref).loopClips = on
        }
        changed()
    }

    /** 🖼 How a video's picture is shown. */
    fun look(key: String): Look = synchronized(this) { records[key]?.look ?: Look() }

    fun setLook(ref: VideoRef, look: Look) {
        synchronized(this) {
            if (look.isPlain && records[ref.key] == null) return
            touch(ref).look = look
        }
        changed()
    }

    /** 🔈 The sound track chosen for a video (see [VideoRecord.sound]). */
    fun soundTrack(key: String): Int = synchronized(this) { records[key]?.sound ?: 0 }

    fun setSoundTrack(ref: VideoRef, n: Int) {
        synchronized(this) {
            if (n <= 0 && records[ref.key] == null) return
            touch(ref).sound = n.coerceAtLeast(0)
        }
        changed()
    }

    /** 💬 The subtitles chosen for a video (see [VideoRecord.subs]) and the file's shift. */
    fun subtitles(key: String): Pair<String, Long> = synchronized(this) {
        records[key]?.let { it.subs to it.subsShiftMs } ?: ("" to 0L)
    }

    fun setSubtitles(ref: VideoRef, subs: String, shiftMs: Long = 0) {
        synchronized(this) {
            if (subs.isEmpty() && records[ref.key] == null) return
            val r = touch(ref)
            r.subs = subs
            r.subsShiftMs = shiftMs
        }
        changed()
    }

    fun addClip(ref: VideoRef, start: Long, end: Long, repeat: Int, rating: Int, zoom: Zoom?): Clip {
        val c = Clip(
            id = UUID.randomUUID().toString().substring(0, 8),
            start = minOf(start, end), end = maxOf(start, end),
            repeat = repeat, rating = rating, zoom = zoom?.takeIf { it.isZoomed },
        )
        synchronized(this) { touch(ref).clips += c }
        changed()
        return c
    }

    /** ↩ A clip put back as it was (a delete undone); nothing if the video has one with its id. */
    fun putClip(ref: VideoRef, clip: Clip) {
        synchronized(this) {
            val list = touch(ref).clips
            if (list.any { it.id == clip.id }) return
            list += clip
        }
        changed()
    }

    /* ---------- ✂ parts marked to remove ---------- */

    @Synchronized
    fun removals(key: String): List<LongRange> = records[key]?.removals?.toList().orEmpty()

    /** ✂ The stretches of [ref] marked to remove (kept, like marks, until applied or taken back). */
    fun setRemovals(ref: VideoRef, parts: List<LongRange>) {
        if (builtIn(ref)) return
        synchronized(this) {
            if (parts.isEmpty() && records[ref.key] == null) return
            val r = touch(ref)
            r.removals.clear(); r.removals.addAll(parts.filter { it.last > it.first && it.first >= 0 })
        }
        changed()
    }

    /* ---------- 📍 marks ---------- */

    @Synchronized
    fun marks(key: String): List<Long> = records[key]?.marks?.toList().orEmpty()

    /** 📍 Marks [ms] in [ref] (kept like clips, even with history off). False if one is that close already. */
    fun addMark(ref: VideoRef, ms: Long): Boolean {
        if (builtIn(ref)) return false
        synchronized(this) {
            val r = touch(ref)
            val now = MarkMath.add(r.marks, ms) ?: return false
            r.marks.clear(); r.marks.addAll(now)
        }
        changed()
        return true
    }

    fun removeMark(key: String, ms: Long) {
        synchronized(this) { records[key]?.marks?.remove(ms) ?: return }
        changed()
    }

    fun updateClip(key: String, clip: Clip) {
        synchronized(this) {
            val list = records[key]?.clips ?: return
            val i = list.indexOfFirst { it.id == clip.id }
            if (i >= 0) list[i] = clip
        }
        changed()
    }

    /** Forgets deleted videos completely: history, favorites, clips, private mark, and their parts of edits. */
    fun forget(refs: Collection<VideoRef>) {
        val gone = refs.mapTo(HashSet()) { it.key }
        // 🔎 Which were private: once their mark is gone, what was kept of them elsewhere has to go with it.
        val wasPrivate = synchronized(this) { gone.filterTo(HashSet()) { it in privateKeys } }
        if (wasPrivate.isNotEmpty()) forgetHook?.let { h -> main.post { runCatching { h(wasPrivate) } } }
        synchronized(this) {
            // 📃 Playlists private now stay so once their private videos are gone (their names stay hidden).
            val privateLists = playlists.values.filter { isPrivatePlaylist(it) }.mapTo(HashSet()) { it.id }
            for (k in gone) {
                records.remove(k)
                privateKeys.remove(k)
            }
            for ((id, e) in edits.entries.toList()) {
                if (e.parts.none { it.video.key in gone }) continue
                val left = e.parts.filter { it.video.key !in gone }
                // An edit with nothing left goes too.
                if (left.isEmpty()) edits.remove(id) else edits[id] = e.copy(parts = left)
            }
            // 📃 A playlist keeps its name (and stays where it was) with nothing left in it.
            for ((id, p) in playlists.entries.toList()) {
                if (p.videos.none { it.key in gone }) continue
                playlists[id] = p.copy(videos = p.videos.filter { it.key !in gone }, private = p.private || id in privateLists)
            }
        }
        changed()
        privacyChanged()
    }

    /**
     * 🗜 🔄 ✂ A new file made from [from]: what was saved for it goes with the new one ([to]), its
     * times moved back by [offsetMs] and only what's within [offsetMs]..[endMs] (a trimmed file);
     * [turned]: 🔄 the file itself now has the turn asked for, so the picture's own turn comes off
     * (never an opposite one added); [baked]: the picture was made anew as VB Player shows it
     * (shape, turn and mirror are in the file), so none of them applies again.
     */
    fun carryOver(from: VideoRef, to: VideoRef, offsetMs: Long = 0, endMs: Long = Long.MAX_VALUE, turned: Boolean = false, baked: Boolean = false) =
        carryOverKept(from, to, listOf(offsetMs..endMs), turned, baked)

    /** As [carryOver], for a file made of several [kept] parts of the video (a stretch cut out): times move to where they are now. */
    fun carryOverKept(from: VideoRef, to: VideoRef, kept: List<LongRange>, turned: Boolean = false, baked: Boolean = false) {
        val km = app.videobrowser.player.player.KeptMath
        synchronized(this) {
            val src = records[from.key] ?: return
            val dst = touch(to)
            for (c in src.clips) km.mapSpan(kept, c.start, c.end)?.let { (s, e) ->
                dst.clips += c.copy(id = UUID.randomUUID().toString().substring(0, 8), start = s, end = e)
            }
            for (m in src.marks) km.map(kept, m)?.let { at -> MarkMath.add(dst.marks, at)?.let { dst.marks.clear(); dst.marks.addAll(it) } }
            dst.fav = dst.fav || src.fav
            dst.views = maxOf(dst.views, src.views)
            dst.playMs = maxOf(dst.playMs, src.playMs)
            km.map(kept, src.pos)?.let { dst.pos = it }
            dst.last = maxOf(dst.last, src.last)
            // ✓ Watched to the end stays so for the whole video made anew (shrunk or turned); a cut one is a different video.
            if (kept.size == 1 && kept[0].first <= 0 && kept[0].last == Long.MAX_VALUE) dst.done = maxOf(dst.done, src.done)
            if (isPrivate(to.key)) dst.vaultFolder = src.vaultFolder
            dst.sound = src.sound
            dst.speed = src.speed
            dst.tags = (dst.tags + src.tags).distinctBy { it.lowercase() }
            src.log.filter { it !in dst.log }.let { dst.log.addAll(it) }
            dst.look = when {
                baked -> Look()
                turned -> src.look.copy(turn = 0)
                else -> src.look
            }
        }
        changed()
    }

    /* ---------- 🗑 Recently deleted ---------- */

    /**
     * 🗑 What was saved for videos now in Android's Recently deleted, by key: their clips, marks,
     * history and favorite come back when they're restored. (Edits and playlists let them go, as
     * for any deleted video.)
     */
    private val bin = LinkedHashMap<String, VideoRecord>()
    /** 🗑 When each was set aside (this run only): a library read that started earlier can't tell it was restored. */
    private val binAt = HashMap<String, Long>()

    /** 🗑 [refs] went to Recently deleted: what was saved for them is set aside, and they're forgotten. */
    fun toBin(refs: Collection<VideoRef>) {
        val now = System.currentTimeMillis()
        synchronized(this) { for (r in refs) records[r.key]?.let { bin[r.key] = it; binAt[r.key] = now } }
        forget(refs)
    }

    /** 🗑 [refs] were restored: what was set aside for them comes back (joined with anything saved since). */
    fun fromBin(refs: Collection<VideoRef>) {
        // ⏭ Back from 🗑: Up next may offer them again.
        app.videobrowser.player.player.PlayQueue.restored(refs.mapTo(HashSet()) { it.key })
        synchronized(this) {
            for (r in refs) {
                binAt.remove(r.key)
                val kept = bin.remove(r.key) ?: continue
                kept.ref = r
                val now = records[r.key]
                if (now == null) records[r.key] = kept else absorb(now, kept)
            }
        }
        changed()
    }

    /**
     * 🗑 Videos back in the library (restored from the phone's own trash or gallery) get what was set
     * aside for them, without opening Recently deleted. [readSince]: when the library read started, so a
     * read already under way when a video was deleted doesn't bring its record straight back.
     */
    fun restoredToLibrary(videos: List<VideoRef>, readSince: Long) {
        val back = synchronized(this) { videos.filter { it.key in bin && (binAt[it.key] ?: 0L) < readSince } }
        if (back.isNotEmpty()) fromBin(back)
    }

    /** 🗑 Whether something is set aside for [key] in the bin. */
    @Synchronized
    fun inBin(key: String) = key in bin

    /** 🗑 Deleted for good (or no longer in Recently deleted): what was set aside for these goes too. */
    fun dropFromBin(keys: Collection<String>) {
        synchronized(this) { keys.forEach { bin.remove(it); binAt.remove(it) } }
        changed()
    }

    /**
     * 🗑 Keeps only what's set aside for videos still in Recently deleted ([present]: their keys). Only
     * what was set aside before [binnedBefore] (when the reads began) can go: a video deleted while
     * they ran is in neither, yet still there to restore.
     */
    fun keepInBinOnly(present: Set<String>, binnedBefore: Long = Long.MAX_VALUE) {
        val gone = synchronized(this) { bin.keys.filter { it !in present && (binAt[it] ?: 0L) < binnedBefore } }
        if (gone.isNotEmpty()) dropFromBin(gone)
    }

    fun deleteClip(key: String, id: String) {
        synchronized(this) { records[key]?.clips?.removeAll { it.id == id } }
        changed()
    }

    /* ---------- 📃 playlists ---------- */

    /** Private when made in the private area, or when any of its videos is: it then shows only there. */
    @Synchronized
    fun isPrivatePlaylist(p: Playlist): Boolean = p.private || p.videos.any { it.key in privateKeys }

    /** Playlists of ordinary videos, or (private = true) the private ones; last changed first. */
    @Synchronized
    fun playlists(private: Boolean = false): List<Playlist> = if (private && Privacy.decoy) emptyList() else
        playlists.values.filter { isPrivatePlaylist(it) == private }.sortedWith(compareByDescending<Playlist> { it.updated }.thenByDescending { it.created })

    @Synchronized
    fun playlist(id: String): Playlist? = playlists[id]

    fun newPlaylistId(): String = UUID.randomUUID().toString().substring(0, 8)

    /** A new playlist named [name] (made in the private area if [private]), with [videos] in it. */
    fun newPlaylist(name: String, videos: List<VideoRef>, private: Boolean): Playlist =
        savePlaylist(Playlist(newPlaylistId(), name.trim().ifEmpty { "Playlist" }, videos.distinctBy { it.key }, private = private))

    /** Saves a new or changed playlist (each video once), and returns it as saved. */
    fun savePlaylist(p: Playlist): Playlist {
        val saved: Playlist
        synchronized(this) {
            val stamp = maxOf(System.currentTimeMillis(), lastEditStamp + 1, (playlists.values.maxOfOrNull { it.updated } ?: 0) + 1)
            lastEditStamp = stamp
            // Once private, it stays so (its name isn't shown outside the private area).
            val was = playlists[p.id]
            saved = p.copy(videos = p.videos.distinctBy { it.key }, updated = stamp, private = p.private || (was != null && isPrivatePlaylist(was)))
            playlists[p.id] = saved
        }
        changed()
        return saved
    }

    /** Adds [videos] at the end of the playlist (those already in it stay where they are). How many were added. */
    fun addToPlaylist(id: String, videos: List<VideoRef>): Int {
        val p = playlist(id) ?: return 0
        val have = p.videos.mapTo(HashSet()) { it.key }
        val added = videos.distinctBy { it.key }.filter { it.key !in have }
        if (added.isNotEmpty()) savePlaylist(p.copy(videos = p.videos + added))
        return added.size
    }

    fun removeFromPlaylist(id: String, keys: Set<String>) {
        val p = playlist(id) ?: return
        if (p.videos.none { it.key in keys }) return
        savePlaylist(p.copy(videos = p.videos.filter { it.key !in keys }))
    }

    /** Moves these videos to the top of the playlist (in the order they're in), or to the bottom. */
    fun movePlaylistVideos(id: String, keys: Set<String>, toTop: Boolean) {
        val p = playlist(id) ?: return
        val (moved, rest) = p.videos.partition { it.key in keys }
        if (moved.isEmpty()) return
        savePlaylist(p.copy(videos = if (toTop) moved + rest else rest + moved))
    }

    fun renamePlaylist(id: String, name: String) {
        val p = playlist(id) ?: return
        val n = name.trim()
        if (n.isEmpty() || n == p.name) return
        savePlaylist(p.copy(name = n))
    }

    fun deletePlaylist(id: String) {
        synchronized(this) { playlists.remove(id) }
        changed()
    }

    /* ---------- 🎬 edits ---------- */

    /** An edit is private when any of its videos is: it then shows only in the private area. */
    @Synchronized
    fun isPrivateEdit(e: Edit): Boolean = e.parts.any { it.video.key in privateKeys }

    /** Edits of normal videos, or (private = true) the ones with a private video; last changed first. */
    @Synchronized
    fun edits(private: Boolean = false, sourceUri: String? = null): List<Edit> {
        if (private && Privacy.decoy) return emptyList()
        val visible = edits.values.filter { isPrivateEdit(it) == private }
        var result = visible
        if (sourceUri != null) {
            // If playback renewed a PC link, the edit has followed it to its new address.
            var uri: String = sourceUri
            val visited = mutableSetOf(uri)
            do {
                result = visible.filter { edit -> edit.parts.any { it.video.uri == uri } }
                if (result.isNotEmpty()) break
                uri = movedUris[uri] ?: break
            } while (visited.add(uri))
        }
        return result.sortedWith(compareByDescending<Edit> { it.updated }.thenByDescending { it.created })
    }

    @Synchronized
    fun edit(id: String): Edit? = edits[id]

    fun newEditId(): String = UUID.randomUUID().toString().substring(0, 8)

    /**
     * Saves a valid edit, or throws [PersistenceException] before changing anything. UI callers
     * should use [trySaveEdit] to show a rejected save. One with no parts left is deleted.
     */
    fun saveEdit(e: Edit): Edit = when (val result = trySaveEdit(e)) {
        is SaveEditResult.Saved -> result.edit
        is SaveEditResult.Rejected -> throw PersistenceException(result.problem)
    }

    /** Whole-edit validation and a detached snapshot precede timestamps, history and listeners. */
    fun trySaveEdit(e: Edit): SaveEditResult {
        val saved: Edit
        synchronized(this) {
            blockedProblem?.let { lastError = it; return SaveEditResult.Rejected(it) }
            val snapshot = freezeEdit(e)
            editProblem(snapshot)?.let { lastError = it; return SaveEditResult.Rejected(it) }
            // Later than any change before, even within the same millisecond, so "last changed first" holds.
            val stamp = maxOf(System.currentTimeMillis(), lastEditStamp + 1, (edits.values.maxOfOrNull { it.updated } ?: 0) + 1)
            lastEditStamp = stamp
            saved = snapshot.copy(updated = stamp)
            if (saved.parts.isEmpty()) edits.remove(e.id) else edits[e.id] = saved
            lastError = null
        }
        changed()
        return SaveEditResult.Saved(saved)
    }

    fun deleteEdit(id: String) {
        synchronized(this) { edits.remove(id) }
        changed()
    }

    /** Clips from normal videos, or (private = true) only from private ones. */
    @Synchronized
    fun allClips(private: Boolean = false, withOff: Boolean = false): List<ClipRef> = if (private && Privacy.decoy) emptyList() else
        records.values.filter { (it.ref.key in privateKeys) == private }
            .flatMap { r -> r.clips.filter { withOff || it.on }.map { ClipRef(r.ref, it) } }
            .sortedByDescending { it.clip.created }

    /** 🏷 Every tag on these clips (normal ones, or private ones), with how many clips have it, most used first. */
    @Synchronized
    fun allTags(private: Boolean = false): List<Pair<String, Int>> = if (private && Privacy.decoy) emptyList() else
        records.values.filter { (it.ref.key in privateKeys) == private }
            .flatMap { r -> r.clips.flatMap { it.tags } }
            .groupingBy { it }.eachCount().toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

    /** Records of normal videos, or (private = true) only of private ones. */
    @Synchronized
    fun all(private: Boolean = false): List<VideoRecord> =
        if (private && Privacy.decoy) emptyList() else records.values.filter { (it.ref.key in privateKeys) == private }

    @Synchronized
    fun isPrivate(key: String) = key in privateKeys

    /**
     * The names (lower case) of every hidden video, whatever its size: for lists that know videos
     * only by name (the PC's), so a hidden one is never shown there. The same under the decoy PIN.
     */
    @Synchronized
    fun privateNames(): Set<String> = privateKeys.mapTo(HashSet()) { it.substringBeforeLast('|') }

    /** ✏ Renamed or moved videos, since VB Player started: old key to new key, old address to new address. */
    private val movedKeys = HashMap<String, String>()
    private val movedUris = HashMap<String, String>()

    /**
     * Is [v] private now, even if it has been renamed or moved since it was taken (a save under way
     * holds the video as it was when the save began)? By its key or its address, following where it went.
     */
    @Synchronized
    fun isPrivateNow(v: VideoRef): Boolean {
        var key = v.key
        var uri = v.uri
        repeat(16) {
            if (key in privateKeys || records.values.any { it.ref.uri == uri && it.ref.key in privateKeys }) return true
            val nk = movedKeys[key]
            val nu = movedUris[uri]
            if (nk == null && nu == null) return false
            key = nk ?: key
            uri = nu ?: uri
        }
        return false
    }

    /** Is the video at this address one that's private (whatever name or size it's given)? */
    @Synchronized
    fun isPrivateUri(uri: String): Boolean = records.values.any { it.ref.uri == uri && it.ref.key in privateKeys }

    fun vaultFolders(): List<String> = synchronized(this) {
        if (!Privacy.unlocked || Privacy.decoy) emptyList()
        else privateKeys.mapNotNull { records[it]?.vaultFolder?.takeIf(String::isNotBlank) }.distinct().sortedBy { it.lowercase() }
    }

    fun fileInVaultFolder(refs: Collection<VideoRef>, folder: String) {
        if (!Privacy.unlocked || Privacy.decoy) return
        val name = folder.trim().take(80)
        synchronized(this) { refs.filter { it.key in privateKeys }.forEach { touch(it).vaultFolder = name } }
        changed()
    }

    /** Moves videos into (or out of) the private area. */
    fun setPrivate(refs: Collection<VideoRef>, private: Boolean) {
        var any = false
        synchronized(this) {
            for (r in refs) {
                any = if (private) privateKeys.add(r.key) or any else privateKeys.remove(r.key) or any
                if (private) touch(r) else records[r.key]?.vaultFolder = ""
            }
        }
        if (any) { changed(); privacyChanged() }
    }

    /**
     * 🔒 A video moved into the vault (or back out): its record, clips, edits and private mark
     * follow it to [to], under its new key if it got a new name (Android renames one that's taken).
     */
    fun relocate(from: VideoRef, to: VideoRef, private: Boolean) {
        synchronized(this) {
            // ✏ Remembered, so a check made with the video as it was (a save under way) finds it as it is.
            if (from.key != to.key) movedKeys[from.key] = to.key
            if (from.uri != to.uri) movedUris[from.uri] = to.uri
            val r = records.remove(from.key)
            val old = records[to.key]
            when {
                r != null && old == null -> records[to.key] = r.also { it.ref = to }
                old != null -> { old.ref = to; r?.let { absorb(old, it) } }
                else -> records[to.key] = VideoRecord(to)
            }
            privateKeys.remove(from.key)
            if (private) privateKeys.add(to.key) else {
                privateKeys.remove(to.key)
                records[to.key]?.vaultFolder = ""
            }
            for ((id, e) in edits.entries.toList()) {
                if (e.parts.none { it.video.key == from.key }) continue
                edits[id] = e.copy(parts = e.parts.map { p -> if (p.video.key == from.key) p.copy(video = to) else p })
            }
            for ((id, p) in playlists.entries.toList()) {
                if (p.videos.none { it.key == from.key }) continue
                // Moved into the private area with one of its videos: it stays there.
                playlists[id] = p.copy(videos = p.videos.map { v -> if (v.key == from.key) to else v }.distinctBy { it.key }, private = p.private || private)
            }
        }
        relocateHook?.let { h -> main.post { runCatching { h(from, to, private) } } }
        main.post { relocateListeners.forEach { l -> runCatching { l(from, to) } } }
        changed()
        privacyChanged()
    }

    /**
     * Two records for one video (a copy deleted onto the one kept): [from]'s saved data joins
     * [into]'s, so nothing of either is lost. Clips and marks are added (a mark at the same moment
     * once), views and play time add up, a favorite stays one, the place to carry on from is the
     * one watched last, and a choice [into] never made (subtitles, sound track, picture) comes from [from].
     */
    internal fun absorb(into: VideoRecord, from: VideoRecord) {
        into.clips.addAll(from.clips.filter { c -> into.clips.none { it.id == c.id } })
        for (m in from.marks) MarkMath.add(into.marks, m)?.let { into.marks.clear(); into.marks.addAll(it) }
        into.views += from.views
        into.playMs += from.playMs
        absorbDetails(into, from)
    }

    /** Scalar preferences shared by duplicate-file consolidation and backup merging. */
    internal fun absorbDetails(into: VideoRecord, from: VideoRecord) {
        into.fav = into.fav || from.fav
        if (from.last > into.last) { into.pos = from.pos; into.last = from.last }
        into.loopClips = into.loopClips || from.loopClips
        if (into.subs.isEmpty() && from.subs.isNotEmpty()) { into.subs = from.subs; into.subsShiftMs = from.subsShiftMs }
        if (into.look.isPlain) into.look = from.look
        if (into.sound == 0) into.sound = from.sound
        if (into.speed == 0f) into.speed = from.speed
        if (into.vaultFolder.isEmpty()) into.vaultFolder = from.vaultFolder
        into.tags = (into.tags + from.tags).distinctBy { it.lowercase() }
        from.log.filter { it !in into.log }.let { into.log.addAll(it); into.log.sortBy { s -> s.substringBefore('|').toLongOrNull() ?: 0 } }
    }

    /* ---------- 💾 backup ---------- */

    /** How many videos, edits and playlists a backup or a restore held. */
    class BackupCount(
        val videos: Int, val edits: Int, val playlists: Int,
        val newClips: Int = 0, val newMarks: Int = 0, val newRemovals: Int = 0, val conflicts: Int = 0,
    )

    /**
     * 💾 Everything saved about the videos (clips, marks, favorites, history, edits and timelines,
     * playlists), as text to keep in a file. The private area's only with [withPrivate] (it's
     * unlocked). The videos themselves aren't in it: a backup is matched to them by name and size.
     * Throws [PersistenceException] before producing any backup if initial loading failed or
     * the selected document is invalid. Callers must not create/truncate a destination first.
     */
    @Synchronized
    fun backupText(withPrivate: Boolean): String = backup(withPrivate).text

    /** 💾 A backup and what had to be done to make it: timelines mended, and any that still couldn't go in (by name). */
    class Backup(val text: String, val mended: Int, val leftOut: List<String>)

    /**
     * 💾 The backup, mending first what would stop it: a timeline part (or caption) reaching past
     * the length last recorded for its video means that record is out of date, so the record is
     * raised to cover it. A timeline that still can't be written is left out and named, instead
     * of the whole backup failing.
     */
    @Synchronized
    fun backup(withPrivate: Boolean): Backup {
        blockedProblem?.let { lastError = it; throw PersistenceException(it) }
        val mended = healEdits(withPrivate)
        val recs = records.filter { withPrivate || it.key !in privateKeys }
        val all = edits.values.filter { withPrivate || !isPrivateEdit(it) }
        val left = all.filter { editProblem(it) != null }
        val eds = all - left.toSet()
        val lists = playlists.values.filter { withPrivate || (!it.private && it.videos.none { v -> v.key in privateKeys }) }
        val text = try {
            Codec.encode(recs, if (withPrivate) privateKeys else emptySet(), eds, lists, days)
        } catch (failure: PersistenceException) {
            lastError = failure.problem
            throw failure
        }
        return Backup(text, mended, left.map { it.name })
    }

    /**
     * 💾 Mends timelines whose parts or captions reach past the length recorded for their video
     * (the record is out of date: the part was made on the video itself). Only that recorded
     * length changes, never the parts. How many timelines were mended.
     */
    @Synchronized
    internal fun healEdits(withPrivate: Boolean = true): Int {
        var n = 0
        for ((id, e) in edits.entries.toList()) {
            if (!withPrivate && isPrivateEdit(e)) continue
            var changed = false
            val parts = e.parts.map { p ->
                val known = p.video.durationMs
                val reach = maxOf(p.end, p.clipCaptions.maxOfOrNull { it.sourceEndMs } ?: 0L)
                if (known > 0 && reach > known) { changed = true; p.copy(video = p.video.copy(durationMs = reach)) } else p
            }
            if (changed) { edits[id] = e.copy(parts = parts); n++ }
        }
        if (n > 0) revision++
        return n
    }

    /** 💾 What a backup holds, read back the way a restore reads it (nothing is changed here). Null if it can't be read. */
    fun inspect(text: String, allowEmpty: Boolean = false): BackupContents? = try {
        stage(text).takeIf { allowEmpty || !it.empty }?.contents()
    } catch (_: Exception) { null }

    class BackupContents(val videos: Int, val privateVideos: Int, val clips: Int, val marks: Int, val edits: Int, val playlists: Int)

    @Synchronized
    fun backupCount(withPrivate: Boolean) = BackupCount(
        records.count { withPrivate || it.key !in privateKeys },
        edits.values.count { withPrivate || !isPrivateEdit(it) },
        playlists.values.count { withPrivate || !isPrivatePlaylist(it) },
    )

    /** New counts assume existing versions win. A Keep both restore also adds a copy of each conflict. */
    data class RestorePreview(
        val contents: BackupContents, val newVideos: Int, val newClips: Int,
        val newEdits: Int, val newPlaylists: Int, val newMarks: Int, val newRemovals: Int,
        val conflicts: Int, val matched: Int, val missing: Int, val ambiguous: Int,
        val libraryScanned: Boolean, val hasPrivate: Boolean,
    )

    private fun sourceForRestore(text: String): StagedDocument = stage(text).also {
        if (it.empty) throw PersistenceException(PersistenceProblem(
            ProblemKind.INVALID_DOCUMENT, "This backup contains no videos, edits or playlists.",
        ))
    }

    private class Draft(
        val plan: RestorePlan, val destination: RestoreFile?, val generation: Long, val revision: Long,
        val preserveOriginal: Boolean, val importing: VideoRef?,
    )

    @Synchronized
    private fun draft(importing: VideoRef? = null) = Draft(
        RestorePlan(
            records.mapValuesTo(LinkedHashMap()) { it.value.detached() },
            LinkedHashSet(privateKeys), LinkedHashMap(edits), LinkedHashMap(playlists),
            HashMap(days), bin.mapValues { it.value.detached() }, lastLibrary,
        ),
        file?.let { RestoreFile(it) }, writeGeneration, revision, writeBlocked, importing,
    )

    /** Inspect a backup against this installation, without altering any records or scheduling a save. */
    fun previewRestore(text: String): RestorePreview? = try {
        val source = sourceForRestore(text)
        draft().plan.merge(source, keepBoth = false)
    } catch (failure: PersistenceException) {
        lastError = failure.problem
        null
    }

    private fun prepareRestore(draft: Draft, text: String, keepBoth: Boolean): RestorePreview {
        val source = sourceForRestore(text)
        draft.importing?.let { ref ->
            check(!draft.preserveOriginal && source.records.size == 1 &&
                source.records[ref.key]?.ref == ref && source.privateKeys == setOf(ref.key) &&
                source.edits.isEmpty() && source.playlists.isEmpty() && source.days.isEmpty() && source.bin.isEmpty())
        }
        val plan = draft.plan
        val report = plan.merge(source, keepBoth)
        draft.destination?.let { destination ->
            val serialized = Codec.encode(plan.records, plan.privateKeys, plan.edits.values.toList(),
                plan.playlists.values.toList(), plan.days, plan.bin)
            // Check the complete candidate, including pre-existing edits and Recently deleted.
            stage(serialized)
            destination.prepare(serialized, draft.preserveOriginal)
        }
        return report
    }

    /**
     * Commit on the main thread only if the candidate still describes the current library.
     * No write block is cleared and no record is published until the checked file replaces
     * its predecessor. Older queued writes then become obsolete.
     */
    @Synchronized
    private fun commitRestore(draft: Draft, report: RestorePreview, checkUnlock: Boolean): BackupCount {
        if (draft.generation != writeGeneration || draft.revision != revision) {
            throw PersistenceException(PersistenceProblem(ProblemKind.IO,
                "Your library changed during restore. Review the backup again. Nothing was imported."))
        }
        if (checkUnlock && report.hasPrivate &&
            (Privacy.decoy || (!Privacy.unlocked && (draft.importing != null || (Prefs.ready && Privacy.hasPin()))))) {
            throw PersistenceException(PersistenceProblem(ProblemKind.IO,
                "The private area locked. Unlock it and try again. Nothing was imported."))
        }
        draft.importing?.let { ref ->
            if (writeBlocked || ref.key in records || ref.key in bin || ref.key in privateKeys ||
                lastLibrary?.any { it.key == ref.key } == true) {
                throw PersistenceException(PersistenceProblem(ProblemKind.IO,
                    "A matching video may already be here. No vault item was replaced."))
            }
        }
        draft.destination?.commit()
        val plan = draft.plan
        main.removeCallbacks(saveSoon)
        writeGeneration++
        records.clear(); records.putAll(plan.records)
        privateKeys.clear(); privateKeys.addAll(plan.privateKeys)
        edits.clear(); edits.putAll(plan.edits)
        playlists.clear(); playlists.putAll(plan.playlists)
        days.clear(); days.putAll(plan.days)
        blockedProblem = null
        lastError = null
        listeners.toList().forEach { runCatching { it() } }
        privacyChanged()
        return BackupCount(report.contents.videos, report.newEdits, report.newPlaylists,
            report.newClips, report.newMarks, report.newRemovals, report.conflicts)
    }

    private fun restoreFailed(draft: Draft, error: Throwable) {
        draft.destination?.discard()
        lastError = (error as? PersistenceException)?.problem ?: PersistenceProblem(ProblemKind.IO,
            "The restored library could not be saved and checked. Check free space. Your previous library was kept.")
    }

    /** Synchronous entry for existing callers and in-memory tests. Settings uses [restoreAsync]. */
    fun restore(text: String, keepBoth: Boolean = false): BackupCount? {
        val draft = draft()
        return try {
            commitRestore(draft, prepareRestore(draft, text, keepBoth), checkUnlock = false)
        } catch (failure: Exception) {
            restoreFailed(draft, failure)
            null
        }
    }

    /** File IO and JSON handling stay off the UI thread. Both [active] and [done] run on the main thread. */
    fun restoreAsync(
        text: String, keepBoth: Boolean, importing: VideoRef? = null,
        active: () -> Boolean = { true }, done: (BackupCount?) -> Unit,
    ) {
        val draft = draft(importing)
        writer.execute {
            val result = runCatching {
                checkNotNull(draft.destination)
                prepareRestore(draft, text, keepBoth)
            }
            main.post {
                val saved = try {
                    val report = result.getOrThrow()
                    if (!active()) throw PersistenceException(PersistenceProblem(ProblemKind.IO,
                        "The restore was canceled. Nothing was imported."))
                    commitRestore(draft, report, checkUnlock = true)
                } catch (failure: Throwable) {
                    restoreFailed(draft, failure)
                    null
                }
                done(saved)
            }
        }
    }

    /** Forgets resume points, views and play time; keeps favorites and clips. */
    fun clearHistory() {
        synchronized(this) {
            days.clear()
            val it = records.values.iterator()
            while (it.hasNext()) {
                val r = it.next()
                r.pos = 0; r.last = 0; r.views = 0; r.playMs = 0; r.done = 0
                // 🏷 ⏱ Tags, a chosen speed and the file's history aren't watch history: their records stay.
                if (!r.fav && r.clips.isEmpty() && r.marks.isEmpty() && r.removals.isEmpty() && r.subs.isEmpty() && r.look.isPlain && r.sound == 0 && r.tags.isEmpty() && r.speed == 0f && r.log.isEmpty() && r.ref.key !in privateKeys) it.remove()
            }
            // 🗑 And the videos waiting in Recently deleted: restoring one doesn't bring its history back.
            for (r in bin.values) { r.pos = 0; r.last = 0; r.views = 0; r.playMs = 0; r.done = 0 }
        }
        changed()
    }

    /** For tests: forgets everything in memory (the file stays unless deleted). */
    @Synchronized
    fun resetForTest() {
        main.removeCallbacks(saveSoon)
        writeGeneration++
        records.clear()
        privateKeys.clear()
        edits.clear()
        playlists.clear()
        days.clear()
        bin.clear()
        binAt.clear()
        movedKeys.clear()
        movedUris.clear()
        lastLibrary = null
        lastEditStamp = 0L
        blockedProblem = null
        lastError = null
        file = null
    }

    /** Waits behind pending disk writes without sleeping or advancing Robolectric's main clock. */
    internal fun awaitWritesForTest() { writer.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) }

    /** JSON in and out, kept apart so it can be tested on its own. */
    object Codec {
        private fun invalid(path: String, message: String): Nothing = throw PersistenceException(
            PersistenceProblem(ProblemKind.INVALID_DOCUMENT, message, path = path),
        )

        // Android's optLong silently rounds fractions and accepts strings. Never use a
        // converted value as evidence for repairing a source or as an authored time.
        private fun integer(value: Any?): Long? = when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }

        /** Legacy sections can be absent. Present but unreadable collections must not disappear. */
        private fun JSONObject.arrayOrEmpty(name: String): JSONArray = when {
            !has(name) -> JSONArray()
            else -> optJSONArray(name) ?: invalid(name, "The saved $name must be an array.")
        }

        private fun JSONObject.requiredId(path: String): String =
            (opt("id") as? String)?.takeIf { it.isNotBlank() }
                ?: invalid("$path.id", "A saved item is missing its identifier.")

        private fun JSONArray.strings(path: String): List<String> = List(length()) { i ->
            opt(i) as? String ?: invalid("$path[$i]", "A saved $path entry must be text.")
        }

        private fun savedRef(o: JSONObject): VideoRef {
            if ((o.opt("uri") as? String).isNullOrBlank() || (o.opt("name") as? String).isNullOrBlank()) {
                invalid("video", "A video is missing its name or location.")
            }
            if (o.has("size") && integer(o.opt("size")) == null) invalid("size", "A video size is invalid.")
            if (o.has("dur") && integer(o.opt("dur")) == null) invalid("dur", "A video duration is invalid.")
            return refOf(o)
        }

        internal fun putRef(o: JSONObject, ref: VideoRef): JSONObject {
            o.put("uri", ref.uri)
            o.put("name", ref.name)
            o.put("size", ref.size)
            o.put("dur", ref.durationMs)
            o.put("w", ref.width)
            o.put("h", ref.height)
            o.put("folder", ref.folder)
            o.put("modified", ref.modified)
            o.put("mediaId", ref.mediaId)
            return o
        }

        internal fun refOf(o: JSONObject) = VideoRef(
            uri = o.optString("uri"),
            name = o.optString("name"),
            size = o.optLong("size", -1),
            durationMs = o.optLong("dur"),
            width = o.optInt("w"),
            height = o.optInt("h"),
            folder = o.optString("folder"),
            modified = o.optLong("modified"),
            mediaId = o.optLong("mediaId", -1),
        )

        private fun zoomJson(z: Zoom) = JSONObject().put("s", z.s.toDouble()).put("x", z.x.toDouble()).put("y", z.y.toDouble())

        private fun zoomOf(o: JSONObject?) = o?.let {
            Zoom(it.optDouble("s", 1.0).toFloat(), it.optDouble("x", 0.5).toFloat(), it.optDouble("y", 0.5).toFloat())
        }

        fun encode(
            records: Map<String, VideoRecord>, privateKeys: Set<String> = emptySet(), edits: List<Edit> = emptyList(),
            playlists: List<Playlist> = emptyList(), days: Map<String, Long> = emptyMap(), bin: Map<String, VideoRecord> = emptyMap(),
        ): String {
            // Validate the entire output document before constructing any per-part extension.
            for (edit in edits) editProblem(edit)?.let { throw PersistenceException(it) }
            val vids = videosJson(records)
            val ed = JSONArray()
            for (e in edits) {
                val parts = JSONArray()
                for ((partIndex, p) in e.parts.withIndex()) {
                    val po = JSONObject().put("v", putRef(JSONObject(), p.video)).put("start", p.start).put("end", p.end)
                    if (p.speed != 1f) po.put("speed", p.speed.toDouble())
                    if (p.volume != 1f) po.put("vol", p.volume.toDouble())
                    p.zoom?.let { po.put("zoom", zoomJson(it)) }
                    if (p.clipCaptions.isNotEmpty()) {
                        when (val result = ClipCaptionCodec.encode(p.clipCaptions)) {
                            is ClipCaptionCodec.EncodeResult.Valid -> po.put(ClipCaptionCodec.FIELD, result.extension)
                            is ClipCaptionCodec.EncodeResult.Invalid -> throw PersistenceException(PersistenceProblem(
                                ProblemKind.INVALID_CAPTIONS, result.reason, e.id, partIndex,
                                "parts[$partIndex].${ClipCaptionCodec.FIELD}",
                            ))
                        }
                    }
                    parts.put(po)
                }
                ed.put(
                    JSONObject().put("id", e.id).put("name", e.name).put("loop", e.loop)
                        .put("created", e.created).put("updated", e.updated).put("parts", parts)
                        .apply {
                            if (e.layers.active) put("layers", JSONObject().apply {
                                put("title", e.layers.title)
                                put("music", e.layers.music)
                                put("volume", e.layers.musicVolume.toDouble())
                                put("captions", JSONArray().apply {
                                    e.layers.captions.forEach { c -> put(JSONArray().put(c.startMs).put(c.endMs).put(c.text)) }
                                })
                            })
                        }
                        .apply { if (e.fadeMs > 0) put("fade", e.fadeMs); if (e.blend) put("blend", true) },
                )
            }
            val pl = JSONArray()
            for (p in playlists) {
                val vs = JSONArray()
                for (v in p.videos) vs.put(putRef(JSONObject(), v))
                pl.put(
                    JSONObject().put("id", p.id).put("name", p.name).put("created", p.created).put("updated", p.updated).put("videos", vs)
                        .apply { if (p.private) put("private", true) },
                )
            }
            return JSONObject().put("version", 1).put("videos", vids).put("private", JSONArray(privateKeys.toList()))
                .put("edits", ed).put("playlists", pl).put("days", JSONObject().apply { days.forEach { (d, ms) -> put(d, ms) } })
                .apply { if (bin.isNotEmpty()) put("bin", videosJson(bin)) }.toString()
        }

        internal fun clipsJson(clips: List<Clip>, includeEmptyLabels: Boolean = false): JSONArray =
            JSONArray().apply {
                for (clip in clips) {
                    val item = JSONObject().put("id", clip.id).put("start", clip.start).put("end", clip.end)
                        .put("repeat", clip.repeat).put("rating", clip.rating).put("on", clip.on).put("created", clip.created)
                    if (includeEmptyLabels || clip.name.isNotEmpty()) item.put("name", clip.name)
                    if (includeEmptyLabels || clip.tags.isNotEmpty()) item.put("tags", JSONArray(clip.tags))
                    clip.zoom?.let { item.put("zoom", zoomJson(it)) }
                    put(item)
                }
            }

        /** Each video's saved record, by key. */
        private fun videosJson(records: Map<String, VideoRecord>): JSONObject {
            val vids = JSONObject()
            for ((key, r) in records) {
                val o = putRef(JSONObject(), r.ref)
                o.put("pos", r.pos)
                o.put("last", r.last)
                o.put("views", r.views)
                o.put("fav", r.fav)
                o.put("playMs", r.playMs)
                if (r.done > 0) o.put("done", r.done)
                if (r.speed > 0f) o.put("speed", r.speed.toDouble())
                if (r.tags.isNotEmpty()) o.put("tags", JSONArray(r.tags))
                if (r.vaultFolder.isNotEmpty()) o.put("vaultFolder", r.vaultFolder)
                if (r.log.isNotEmpty()) o.put("log", JSONArray(r.log))
                if (r.loopClips) o.put("loopClips", true)
                if (r.subs.isNotEmpty()) o.put("subs", r.subs).put("subsShift", r.subsShiftMs)
                if (!r.look.isPlain) o.put("look", JSONObject().put("shape", r.look.shape).put("turn", r.look.turn).put("mirror", r.look.mirror))
                if (r.sound > 0) o.put("sound", r.sound)
                if (r.marks.isNotEmpty()) o.put("marks", JSONArray(r.marks))
                if (r.removals.isNotEmpty()) o.put("removals", JSONArray(r.removals.map { JSONArray(listOf(it.first, it.last)) }))
                o.put("clips", clipsJson(r.clips))
                vids.put(key, o)
            }
            return vids
        }

        /** 🗑 What's set aside for videos in Recently deleted, read like the videos themselves. */
        fun decodeBin(text: String): Map<String, VideoRecord> = decodeBin(JSONObject(text))

        internal fun decodeBin(root: JSONObject): Map<String, VideoRecord> = decodeVideos(root.optJSONObject("bin"))

        fun decodeDays(text: String): Map<String, Long> = decodeDays(JSONObject(text))

        internal fun decodeDays(root: JSONObject): Map<String, Long> {
            val o = root.optJSONObject("days") ?: return emptyMap()
            return o.keys().asSequence().associateWith {
                integer(o.opt(it))?.takeIf { ms -> ms >= 0 } ?: invalid("days", "A daily watch time is invalid.")
            }.filterValues { it > 0 }
        }

        fun decodePlaylists(text: String): List<Playlist> = decodePlaylists(JSONObject(text))

        internal fun decodePlaylists(root: JSONObject): List<Playlist> {
            val arr = root.optJSONArray("playlists") ?: return emptyList()
            val ids = HashSet<String>()
            return List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val id = o.requiredId("playlists[$i]")
                if (!ids.add(id)) invalid("playlists[$i].id", "Two playlists have the same identifier.")
                if (o.has("private") && o.opt("private") !is Boolean) {
                    invalid("playlists[$i].private", "A playlist's privacy setting is invalid.")
                }
                val vs = o.arrayOrEmpty("videos")
                Playlist(
                    id = id,
                    name = o.optString("name").ifEmpty { "Playlist" },
                    videos = List(vs.length()) { j -> savedRef(vs.getJSONObject(j)) },
                    private = o.optBoolean("private", false),
                    created = o.optLong("created"),
                    updated = o.optLong("updated"),
                )
            }
        }

        /** Older activity state reused the edit JSON and included one-millisecond reference parts. */
        internal fun decodeLegacyStateParts(text: String, expectedId: String): List<EditPart> {
            val edits = JSONObject(text).getJSONArray("edits")
            require(edits.length() == 1)
            val edit = edits.getJSONObject(0)
            require(edit.getString("id") == expectedId)
            val parts = edit.getJSONArray("parts")
            return List(parts.length()) { i -> partOf(parts.getJSONObject(i), expectedId, i) }
        }

        /**
         * Older edits copied a VideoRef when each part was created. The library record
         * may have gained a better duration later. Repair only a contradicted copy and
         * only from that exact local source in this document. An endpoint, a matching
         * filename, another edit or an unrelated current library is not evidence.
         */
        private fun recoverDuration(part: EditPart, videos: JSONObject?): EditPart {
            val source = part.video
            if (videos == null || source.durationMs <= 0 || source.size <= 0 || source.name.isBlank()) return part
            val reach = maxOf(part.end, part.clipCaptions.maxOfOrNull { it.sourceEndMs } ?: 0L)
            if (reach <= source.durationMs) return part
            if (!source.uri.startsWith("content://") && !source.uri.startsWith("file://")) return part
            val record = videos.optJSONObject(source.key) ?: return part
            if (record.opt("uri") != source.uri || record.opt("name") != source.name ||
                integer(record.opt("size")) != source.size) return part
            val duration = integer(record.opt("dur")) ?: return part
            if (duration < reach || duration > ClipCaptionCodec.MAX_SOURCE_MS) return part
            return part.copy(video = source.copy(durationMs = duration))
        }

        private fun partOf(p: JSONObject, editId: String, index: Int): EditPart {
            // Even an otherwise unusable old part must not conceal a new extension.
            val captions = when (val result = ClipCaptionCodec.readPart(p)) {
                is ClipCaptionCodec.DecodeResult.Valid -> result.captions
                is ClipCaptionCodec.DecodeResult.Unsupported -> throw PersistenceException(PersistenceProblem(
                    ProblemKind.UNSUPPORTED_CAPTIONS, "This edit uses an unsupported clip-caption version or timebase. Use a compatible app version to open it.",
                    editId, index, "parts[$index].${ClipCaptionCodec.FIELD}", "UNSUPPORTED_SCHEMA",
                ))
                is ClipCaptionCodec.DecodeResult.Invalid -> throw PersistenceException(PersistenceProblem(
                    ProblemKind.INVALID_CAPTIONS, result.reason, editId, index, "parts[$index].${ClipCaptionCodec.FIELD}",
                ))
            }
            val v = p.optJSONObject("v") ?: throw PersistenceException(PersistenceProblem(
                ProblemKind.INVALID_EDIT, "A timeline part is missing its video source.", editId, index, "parts[$index].v",
            ))
            val start = integer(p.opt("start"))
            val end = integer(p.opt("end"))
            if (start == null || end == null) throw PersistenceException(PersistenceProblem(
                ProblemKind.INVALID_EDIT, "A timeline part is missing a whole millisecond time.", editId, index, "parts[$index]",
            ))
            return EditPart(
                video = savedRef(v),
                start = start,
                end = end,
                speed = p.optDouble("speed", 1.0).toFloat(),
                volume = p.optDouble("vol", 1.0).toFloat().coerceIn(0f, 2f),
                zoom = zoomOf(p.optJSONObject("zoom")),
                clipCaptions = captions,
            )
        }

        fun decodeEdits(text: String): List<Edit> = decodeEdits(JSONObject(text))

        internal fun decodeEdits(root: JSONObject): List<Edit> {
            val arr = root.optJSONArray("edits") ?: return emptyList()
            val videos = root.optJSONObject("videos")
            val ids = HashSet<String>()
            val out = ArrayList<Edit>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val editId = o.requiredId("edits[$i]")
                if (!ids.add(editId)) invalid("edits[$i].id", "Two timelines have the same identifier.")
                val pa = o.optJSONArray("parts") ?: throw PersistenceException(PersistenceProblem(
                    ProblemKind.INVALID_EDIT, "The edit's parts must be an array.", editId, path = "parts",
                ))
                if (o.has("layers") && o.opt("layers") !is JSONObject) throw PersistenceException(PersistenceProblem(
                    ProblemKind.INVALID_EDIT, "The edit's layers must be an object.", editId, path = "layers",
                ))
                val parts = List(pa.length()) { j -> recoverDuration(partOf(pa.getJSONObject(j), editId, j), videos) }
                if (parts.isEmpty()) continue
                val edit = Edit(
                    id = editId,
                    name = o.optString("name"),
                    parts = parts,
                    loop = o.optBoolean("loop", true),
                    created = o.optLong("created"),
                    updated = o.optLong("updated"),
                    fadeMs = o.optLong("fade").coerceIn(0, EditPlan.MAX_FADE_MS),
                    blend = o.optBoolean("blend"),
                    layers = o.optJSONObject("layers")?.let { layers ->
                        if (layers.has("captions") && layers.opt("captions") !is JSONArray) throw PersistenceException(PersistenceProblem(
                            ProblemKind.INVALID_EDIT, "Fixed captions must be an array.", editId, path = "layers.captions",
                        ))
                        val cues = layers.optJSONArray("captions") ?: JSONArray()
                        TimelineLayers(
                            title = layers.optString("title").take(120),
                            captions = (0 until cues.length()).map { j ->
                                val cue = cues.optJSONArray(j)?.takeIf { it.length() == 3 } ?: throw PersistenceException(PersistenceProblem(
                                    ProblemKind.INVALID_EDIT, "A fixed caption must be a time/text array.", editId,
                                    path = "layers.captions[$j]", code = "FIXED_SHAPE",
                                ))
                                val a = integer(cue.opt(0)) ?: -1L
                                val b = integer(cue.opt(1)) ?: -1L
                                // Keep authored text and all cues; the whole-edit gate rejects
                                // invalid values/limits instead of silently sanitizing a backup.
                                val text = cue.opt(2) as? String ?: ""
                                TimedCaption(a, b, text)
                            },
                            music = layers.optString("music").takeIf { it.startsWith("content://") }.orEmpty(),
                            musicVolume = layers.optDouble("volume", 0.3).toFloat().coerceIn(0f, 1f),
                        )
                    } ?: TimelineLayers(),
                )
                editProblem(edit)?.let { throw PersistenceException(it) }
                out += freezeEdit(edit)
            }
            return out
        }

        fun decodePrivate(text: String): Set<String> = decodePrivate(JSONObject(text))

        internal fun decodePrivate(root: JSONObject): Set<String> {
            val arr = root.optJSONArray("private") ?: return emptySet()
            return arr.strings("private").toSet()
        }

        fun decode(text: String): Map<String, VideoRecord> = decode(JSONObject(text))

        internal fun decode(root: JSONObject): Map<String, VideoRecord> = decodeVideos(root.optJSONObject("videos"))

        private fun decodeRemovals(ranges: JSONArray) = MutableList(ranges.length()) { i ->
            val pair = ranges.optJSONArray(i)
            val start = integer(pair?.opt(0))
            val end = integer(pair?.opt(1))
            if (pair?.length() != 2 || start == null || end == null || start < 0 || end <= start) {
                invalid("removals[$i]", "A saved removal range is invalid.")
            }
            start..end
        }

        private fun decodeVideos(vids: JSONObject?): Map<String, VideoRecord> {
            if (vids == null) return emptyMap()
            val out = LinkedHashMap<String, VideoRecord>()
            for (key in vids.keys()) {
                val o = vids.getJSONObject(key)
                val ref = savedRef(o)
                if (key != ref.key) invalid("videos", "A saved video identifier does not match its name and size.")
                val clips = mutableListOf<Clip>()
                val arr = o.arrayOrEmpty("clips")
                val ids = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    val id = c.requiredId("clips[$i]")
                    if (!ids.add(id)) invalid("clips[$i].id", "Two clips on the same video have the same identifier.")
                    val start = integer(c.opt("start"))
                    val end = integer(c.opt("end"))
                    if (start == null || end == null || start < 0 || end <= start) {
                        invalid("clips[$i]", "A saved clip's start or end time is invalid.")
                    }
                    val z = zoomOf(c.optJSONObject("zoom"))
                    clips += Clip(
                        id = id,
                        start = start,
                        end = end,
                        repeat = c.optInt("repeat", 1),
                        rating = c.optInt("rating"),
                        zoom = z,
                        on = c.optBoolean("on", true),
                        created = c.optLong("created"),
                        name = c.optString("name"),
                        tags = c.arrayOrEmpty("tags").strings("tags").filter { it.isNotBlank() },
                    )
                }
                out[key] = VideoRecord(
                    ref = ref,
                    pos = o.optLong("pos"),
                    last = o.optLong("last"),
                    views = o.optInt("views"),
                    fav = o.optBoolean("fav"),
                    playMs = o.optLong("playMs"),
                    done = o.optLong("done"),
                    speed = o.optDouble("speed", 0.0).toFloat().takeIf { it in 0.1f..8f } ?: 0f,
                    tags = o.arrayOrEmpty("tags").strings("tags").filter { it.isNotBlank() },
                    vaultFolder = o.optString("vaultFolder").take(80),
                    log = o.arrayOrEmpty("log").strings("log").filterTo(mutableListOf()) { it.isNotBlank() },
                    clips = clips,
                    loopClips = o.optBoolean("loopClips"),
                    subs = o.optString("subs"),
                    subsShiftMs = o.optLong("subsShift"),
                    look = o.optJSONObject("look")?.let { l -> Look(l.optString("shape"), l.optInt("turn"), l.optBoolean("mirror")) } ?: Look(),
                    sound = o.optInt("sound"),
                    marks = o.arrayOrEmpty("marks").let { a ->
                        MutableList(a.length()) { i ->
                            integer(a.opt(i))?.takeIf { it >= 0 } ?: invalid("marks[$i]", "A saved mark is invalid.")
                        }.apply { sort() }
                    },
                    removals = decodeRemovals(o.arrayOrEmpty("removals")),
                )
            }
            return out
        }
    }
}
