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
    /** 📂 The private area's folders by name, those with nothing in them (yet, or any more) too. */
    private val folderNames = LinkedHashSet<String>()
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
            // A reason that already names its part says it once.
            if (partIndex != null && !reason.startsWith("Part ${partIndex + 1} ")) append(" (Part ${partIndex + 1}.)")
        }
    }

    class PersistenceException(val problem: PersistenceProblem) : IllegalStateException(problem.message)

    sealed interface SaveEditResult {
        data class Saved(val edit: Edit) : SaveEditResult
        data class Rejected(val problem: PersistenceProblem) : SaveEditResult
    }

    /**
     * ⏱ How far a part may end past a file's header length when a video is made from it and still
     * be played to that point: header lengths are often rounded down, or short of the longest
     * track, while the tracks play on to their end (1:37.000 read, 1:37.290 played). A part ending
     * further past the header than this and every length the player measured ends at the file's
     * end ([app.videobrowser.player.edits.Exporter]). Saving never refuses a part for its length
     * ([mendLengths]).
     */
    const val LENGTH_SLACK_MS = 1_500L

    /**
     * ⏱ Real lengths the player measured this run, by [lengthKey] (also for videos with no record,
     * with watch history off): a record made later starts with it. Only ever raised.
     */
    private val measured = HashMap<String, Long>()

    /**
     * ⏱ Whose length a measure is. A key (name and size) is one file only when its size is known: a
     * link with no size, a DLNA entry without one or a shared file Android gave no size for are all
     * "name|-1", so different videos would share one length. Those go by their address instead.
     */
    private fun lengthKey(ref: VideoRef) = if (ref.size > 0) ref.key else "uri:" + ref.uri

    /** ⏱ [a] and [b] are the same video for its length: the same key with a known size, or the same address. */
    private fun sameLength(a: VideoRef, b: VideoRef) = a.key == b.key && (a.size > 0 || a.uri == b.uri)

    /** Most recent failed load, restore, edit save, backup or disk write; safe for a UI explanation. */
    @Volatile var lastError: PersistenceProblem? = null
        private set
    @Volatile private var blockedProblem: PersistenceProblem? = null
    /** A failed initial load must never be replaced by an empty automatic save or backup. */
    val writeBlocked: Boolean get() = blockedProblem != null
    /** Invalidates queued writes when a document is loaded/restored or the test instance is reset. */
    private var writeGeneration = 0L

    private data class StagedDocument(
        val records: Map<String, VideoRecord>,
        val privateKeys: Set<String>,
        val edits: List<Edit>,
        val playlists: List<Playlist>,
        val days: Map<String, Long>,
        val bin: Map<String, VideoRecord>,
        val storedLater: Map<String, String>,
        val merges: List<StoreMerge.Undo>,
        val folders: List<String> = emptyList(),
    )

    private fun stage(text: String): StagedDocument = try {
        // Optional legacy sections may be absent, but a present section cannot silently
        // become empty because it has the wrong JSON shape.
        val root = JSONObject(text)
        for (name in listOf("videos", "days", "bin")) {
            if (root.has(name) && root.opt(name) !is JSONObject) throw PersistenceException(
                PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "$name must be an object.", path = name),
            )
        }
        for (name in listOf("private", "edits", "playlists", "vaultFolders")) {
            if (root.has(name) && root.opt(name) !is JSONArray) throw PersistenceException(
                PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "$name must be an array.", path = name),
            )
        }
        StagedDocument(Codec.decode(text), Codec.decodePrivate(text), Codec.decodeEdits(text),
            Codec.decodePlaylists(text), Codec.decodeDays(text), Codec.decodeBin(text), Codec.decodeStoredLater(text), Codec.decodeMerges(text), Codec.decodeFolders(text))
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
        return PersistenceProblem(ProblemKind.INVALID_EDIT, plainReason(edit, first, part), edit.id, part, first.path, first.code.name)
    }

    /**
     * ⏱ A part (or caption) past its video's end, said so the owner knows which one and what to do.
     * Times only: an input failure never names the video. The validator's own words otherwise.
     */
    private fun plainReason(edit: Edit, problem: CaptionAuthoring.Problem, partIndex: Int?): String {
        val p = partIndex?.let { edit.parts.getOrNull(it) } ?: return problem.message
        val known = app.videobrowser.player.util.Format.exact(p.video.durationMs)
        val fix = "Play that video once so VB Player can measure its full length, or set the end earlier, then try again."
        return when (problem.code) {
            CaptionAuthoring.Code.PART_SOURCE_BOUNDS ->
                "Part ${partIndex + 1} ends at ${app.videobrowser.player.util.Format.exact(p.end)}, after the end of its video as VB Player knows it ($known). $fix"
            CaptionAuthoring.Code.CUE_SOURCE_BOUNDS ->
                "Part ${partIndex + 1} has a caption ending after the end of its video as VB Player knows it ($known). $fix"
            else -> problem.message
        }
    }

    /** Store owns the accepted lists, so callers cannot mutate them after validation. */
    private fun freezeEdit(edit: Edit): Edit = edit.copy(
        parts = immutableList(edit.parts.map { it.copy(clipCaptions = immutableList(it.clipCaptions)) }),
        layers = edit.layers.copy(captions = immutableList(edit.layers.captions)),
    )

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val app = context.applicationContext ?: context
        seesAll = { runCatching { MediaRepo.access(app) == MediaRepo.Access.ALL }.getOrDefault(false) }
        val f = File(context.filesDir, FILE)
        file = f
        // (Set aside once as damaged, and stopped before the whole one had its name: that is next.)
        if (f.isFile || (setAside(f).isNotEmpty() && File(f.parentFile, "$FILE.tmp").isFile)) {
            val staged = try {
                try { read(f) } catch (failure: Exception) { rescue(f) ?: throw failure }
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
            keepOriginal(f)
            records.putAll(staged.records)
            privateKeys.addAll(staged.privateKeys)
            folderNames.addAll(staged.folders)
            staged.edits.forEach { edits[it.id] = it }
            staged.playlists.forEach { playlists[it.id] = it }
            days.putAll(staged.days)
            bin.putAll(staged.bin)
            merges.addAll(staged.merges)
            storedLater.putAll(staged.storedLater)
        }
        blockedProblem = null
        lastError = null
        writeGeneration++
    }

    private fun read(f: File): StagedDocument = stage(
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(f.readBytes())).toString(),
    )

    /** 💾 Saved data files that couldn't be read, kept as they were (the app's private storage only). */
    private fun setAside(f: File): List<File> = f.parentFile?.listFiles { x -> x.name.startsWith("$FILE.damaged-") }?.toList().orEmpty()

    /**
     * 💾 [f] can't be read: the write that was under way then ([land]) may have left a whole document
     * beside it, always a newer one. That is loaded, once the damaged file has been kept under another
     * name. Null, with nothing changed, when there is none or it isn't whole. Never asked while [f] can be read.
     */
    private fun rescue(f: File): StagedDocument? {
        val tmp = File(f.parentFile, "$FILE.tmp")
        val staged = runCatching { read(tmp) }.getOrNull() ?: return null
        return runCatching {
            if (f.exists()) {
                val aside = File(f.parentFile, "$FILE.damaged-${System.currentTimeMillis()}")
                // Copied, so that there is a file of this name all the time; one that can't even be copied is moved.
                val copied = runCatching { f.copyTo(aside); check(aside.length() == f.length()) }.isSuccess
                if (!copied) { aside.delete(); check(f.renameTo(aside)) }
            }
            check(tmp.renameTo(f))
            staged
        }.getOrNull()
    }

    /** 💾 The untouched copy of the saved data file made once by 4.21.1 (app's private storage only). */
    internal const val KEPT_COPY = "$FILE.before-4.21.1"

    /**
     * 💾 4.21.1 loads files that 4.15 to 4.21.0 refused (a timeline part past its video's recorded
     * length) and heals them at the next write. Before that first write, keep the file exactly as
     * it was, once: if anything about the healing were wrong, nothing saved before is lost. Stays in
     * the app's own storage (excluded from cloud backup); never overwritten, never read back.
     */
    private fun keepOriginal(f: File) {
        runCatching {
            val kept = File(f.parentFile, KEPT_COPY)
            if (!kept.exists()) f.copyTo(kept)
        }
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
        // Inside a [batch] on its own thread: told once, when the batch ends.
        if (batchThread === Thread.currentThread()) { batchChanged = true; return }
        main.removeCallbacks(saveSoon)
        if (!writeBlocked) main.postDelayed(saveSoon, 600)
        listeners.toList().forEach { it() }
    }

    /* ---------- 🧺 several changes as one ---------- */

    /** The thread running the outermost [batch] now (it holds the Store's monitor all along), or null. */
    @Volatile private var batchThread: Thread? = null
    /** How deep [batch]es are nested on [batchThread]. */
    private var batchDepth = 0
    /** Something changed inside the batch running now: listeners are told once it ends. */
    private var batchChanged = false

    /** Saved data has been read (and can be written): false before [init], or when the file couldn't be read. */
    val loaded: Boolean @Synchronized get() = file != null && !writeBlocked

    /**
     * 🧺 Runs [block] as one change (docs/ROADMAP-5.md §1.2, `/v1/ops`): the Store's monitor is held
     * across all of it (it's re-entrant, so the setters' own `synchronized` still works), so readers
     * on other threads (VB Desk's server, the scans, the export worker) see the Store before or
     * after it, never half of it. The setters inside it don't tell the listeners one by one: they
     * are told once, when the outermost batch ends, on the main thread (at once when it ran there),
     * and only if anything changed. Batches nest; an inner one ends with the outer one.
     */
    fun <T> batch(block: () -> T): T {
        var fire = false
        try {
            return synchronized(this) {
                if (batchThread == null) { batchThread = Thread.currentThread(); batchDepth = 0; batchChanged = false }
                batchDepth++
                try {
                    block()
                } finally {
                    batchDepth--
                    if (batchDepth == 0) {
                        fire = batchChanged
                        batchChanged = false
                        batchThread = null
                    }
                }
            }
        } finally {
            // Also when [block] threw: what it changed before is told.
            if (fire) {
                if (Looper.myLooper() == Looper.getMainLooper()) changed() else main.post { changed() }
            }
        }
    }

    /** Writes now (background thread). Called when leaving a screen. */
    fun flush() {
        main.removeCallbacks(saveSoon)
        writeNow()
    }

    /**
     * Writes now and waits for it: true once what's saved is on the phone's disk, safe from the app
     * (or the phone) stopping. For what must be written before a file is deleted. Off the main thread.
     */
    fun saveNow(): Boolean {
        val told = java.util.concurrent.CountDownLatch(1)
        var ok = false
        writeNow(sync = true) { ok = it; told.countDown() }
        return try {
            told.await(20, java.util.concurrent.TimeUnit.SECONDS) && ok
        } catch (_: InterruptedException) {
            // Whoever asked is being stopped: not known to be written, so not said to be.
            Thread.currentThread().interrupt()
            false
        }
    }

    /** For tests: between taking what is saved and handing it to the writer. */
    @Volatile internal var handOver: () -> Unit = {}

    private fun writeNow(sync: Boolean = false, done: (Boolean) -> Unit = {}) {
        // Queued with the Store still held: writes land in the order their snapshots were taken.
        synchronized(this) {
            if (writeBlocked) return done(false)
            val target = file ?: return done(false)
            // 💾 A timeline whose video now measures shorter than its parts would stop every save: mend it first.
            healEdits()
            System.currentTimeMillis().let { now -> dropMerges { !it.live(now) } }
            val text = try {
                Codec.encode(records, privateKeys, edits.values.toList(), playlists.values.toList(), days, bin, storedLater, merges, folderNames)
            } catch (failure: PersistenceException) {
                lastError = failure.problem
                return done(false)
            } catch (_: Exception) {
                lastError = PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "Saved data could not be encoded. The original file was kept.")
                return done(false)
            }
            val generation = writeGeneration
            handOver()
            writer.execute { done(land(target, text, generation, sync)) }
        }
    }

    /**
     * Puts [text] in place of [target]: written whole beside it first and on the disk before it takes
     * its name, so whatever stops the phone, one whole document is there. [sync]: the name too is on
     * the disk before this says true. On the writer's thread; the Store is held only for the rename.
     */
    private fun land(target: File, text: String, generation: Long, sync: Boolean): Boolean {
        // (Asked under the Store's lock: a document loaded or restored since makes this one old.)
        fun current() = !writeBlocked && generation == writeGeneration && file == target
        if (!synchronized(this) { current() }) return false
        val dir = target.parentFile
        val tmp = File(dir, "$FILE.tmp")
        val bytes = text.toByteArray()
        fun put(f: File) = f.outputStream().use { it.write(bytes); it.flush(); it.fd.sync() }
        return runCatching {
            put(tmp)
            val renamed = synchronized(this) {
                if (!current()) { tmp.delete(); return false }
                tmp.renameTo(target).also {
                    // The name couldn't be taken: written in place, and the whole copy beside it goes only after.
                    if (!it) { put(target); tmp.delete() }
                }
            }
            if (sync) {
                if (renamed) java.nio.channels.FileChannel.open(dir!!.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
                check(target.length() == bytes.size.toLong()) { "not all of it was written" }
            }
            true
        }.getOrElse {
            lastError = PersistenceProblem(ProblemKind.IO, "Saved data could not be written. Please check available storage.")
            false
        }
    }

    @Synchronized
    fun get(key: String): VideoRecord? = records[key]

    /** The record for a video, created if needed; keeps the newest uri/details. */
    @Synchronized
    fun touch(ref: VideoRef): VideoRecord {
        val r = records.getOrPut(ref.key) {
            val heard = measured[lengthKey(ref)] ?: 0L
            VideoRecord(ref.copy(durationMs = maxOf(ref.durationMs, heard)), played = heard)
        }
        if (r.ref != ref) {
            // Keep known details when the new reference lacks them (a link has no size or length).
            // ⏱ A length is never lowered: the same key with a known size is the same file (name and
            // size), and a longer one is the player's measure of what the gallery (or vault) lists a
            // little short. With no size the key can be another video of that name: then, as before,
            // the newest length is taken, and what the player measured of the other one goes.
            val same = sameLength(ref, r.ref)
            if (!same) r.played = 0
            // 🖥 Kept only on the PC, or not, and as which file there: that changes when the file really
            // moves ([relocate], or the library finding it here again), never because a screen still
            // holds an old address.
            val at = if (!ref.isStored && !r.ref.isStored) ref
                else ref.copy(uri = r.ref.uri, mediaId = r.ref.mediaId, folder = r.ref.folder, modified = r.ref.modified)
            r.ref = at.copy(
                durationMs = if (same) maxOf(ref.durationMs, r.ref.durationMs) else if (ref.durationMs > 0) ref.durationMs else r.ref.durationMs,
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
     *
     * 🖥 A video kept only on the PC stays so while VB Player knows its copy there
     * ([StoredRepo.index]): a list read just before its phone copy went must not point it back at a
     * file that's gone. Without one (a backup restored on a new phone), its file here is taken.
     */
    fun syncWithLibrary(videos: List<VideoRef>) {
        lastLibrary = videos
        var any = false
        synchronized(this) {
            any = settleStored(videos)
            val byKey = videos.associateBy { it.key }
            for (r in records.values) {
                if (r.ref.isRemote || staysStored(r.ref)) continue
                val now = byKey[r.ref.key] ?: continue
                if (now.uri != r.ref.uri) {
                    r.ref = r.ref.copy(uri = now.uri, mediaId = now.mediaId, folder = now.folder, modified = now.modified)
                    any = true
                }
            }
            // Edits keep their own copy of each video's address: point those at the new one too.
            for ((id, e) in edits.entries.toList()) {
                var moved = false
                val parts = e.parts.map { p ->
                    val now = byKey[p.video.key]
                    if (now == null || p.video.isRemote || keptStored(p.video) || now.uri == p.video.uri) p
                    else { moved = true; p.copy(video = p.video.copy(uri = now.uri, mediaId = now.mediaId, folder = now.folder, modified = now.modified)) }
                }
                if (moved) { edits[id] = e.copy(parts = parts); any = true }
            }
            // 📃 So do playlists.
            for ((id, p) in playlists.entries.toList()) {
                var moved = false
                val vids = p.videos.map { v ->
                    val now = byKey[v.key]
                    if (now == null || v.isRemote || keptStored(v) || now.uri == v.uri) v
                    else { moved = true; v.copy(uri = now.uri, mediaId = now.mediaId, folder = now.folder, modified = now.modified) }
                }
                if (moved) { playlists[id] = p.copy(videos = vids); any = true }
            }
        }
        if (any) changed()
    }

    /** 🖥 A stored video, and whether it's private now. */
    internal class StoredAt(val ref: VideoRef, val private: Boolean)

    /** 🖥 The saved video at this `vbstore:` address, or null when none is (an address made up, or brought back since). */
    @Synchronized
    internal fun storedAt(uri: String): StoredAt? =
        records.values.firstOrNull { it.ref.uri == uri && it.ref.storedId != null }?.let { StoredAt(it.ref, it.ref.key in privateKeys) }

    /** 🖥 Did the file at [uri] go to the PC since VB Player started (a list read before that still has it)? */
    @Synchronized
    fun wentToPc(uri: String): Boolean = movedUris[uri]?.let { to -> to.startsWith(VideoRef.STORED_SCHEME) && records.values.any { it.ref.uri == to } } == true

    /** 🖥 A stored video whose copy on the PC is known: its address is not taken from a library list. */
    private fun staysStored(v: VideoRef) = v.isStored && v.storedId?.let { StoredRepo.index.holds(it) } == true

    /** 🖥 [v] (a timeline's or playlist's copy) belongs to a record that [staysStored]. */
    private fun keptStored(v: VideoRef) = staysStored(records[v.key]?.ref ?: v)

    /**
     * 🖥 [v], a timeline's or playlist's own copy, at the address its record has, when either says it
     * is only on the PC: a copy made on screen (or in a backup) before the file went there, came
     * back, or was sent again names a file that isn't there any more.
     */
    private fun atRecord(v: VideoRef): VideoRef {
        val r = records[v.key]?.ref ?: return v
        return if (v.size > 0 && r.uri != v.uri && (r.isStored || v.isStored)) v.copy(uri = r.uri, mediaId = r.mediaId) else v
    }

    private fun atRecords(e: Edit): Edit =
        if (e.parts.all { atRecord(it.video) == it.video }) e else e.copy(parts = e.parts.map { it.copy(video = atRecord(it.video)) })

    /** 🖥 Every timeline and playlist, as [atRecord]. */
    private fun followStored() {
        for ((id, e) in edits.entries.toList()) atRecords(e).let { if (it !== e) edits[id] = it }
        for ((id, p) in playlists.entries.toList()) if (p.videos.any { atRecord(it) != it }) playlists[id] = p.copy(videos = p.videos.map(::atRecord))
    }

    /**
     * 🖥 Videos a restored backup has only on the PC while their record here names a phone file nobody
     * has looked for yet, by key: their address on the PC, taken once the library is read without
     * them ([settleStored]). Saved, so it's still decided after a restart.
     */
    private val storedLater = LinkedHashMap<String, String>()

    /** Whether Android lists every video on the phone to VB Player (set by [init]). */
    @Volatile private var seesAll: () -> Boolean = { false }

    /** 🖥 Whether [v]'s file is here: null when that can't be told, and then nothing is changed. */
    private fun here(v: VideoRef, library: List<VideoRef>?): Boolean? {
        if (!v.onPhone) return false
        val f = if (v.uri.startsWith("file:")) runCatching { File(android.net.Uri.parse(v.uri).path!!) }.getOrNull() ?: return null else null
        if (f?.isFile == true) return true
        if (library == null) return null
        if (library.any { it.key == v.key }) return true
        when {
            // A file in a folder that isn't there: a card taken out, perhaps.
            f != null -> if (f.parentFile?.isDirectory != true) return null
            // In a folder the owner picked, or handed over by another app: no library list says.
            !v.uri.startsWith("content://media/") -> return null
            // Android shows only the videos the owner picked: one not listed may well be there.
            !seesAll() -> return null
        }
        // An empty list may be one that couldn't be read, and the main library never lists private
        // videos (nor the private area ordinary ones).
        val private = v.key in privateKeys
        return if (library.any { (it.key in privateKeys) == private }) false else null
    }

    /** 🖥 Decides [storedLater] by [library]; true when an address changed. */
    private fun settleStored(library: List<VideoRef>?): Boolean {
        var any = false
        for ((key, uri) in storedLater.entries.toList()) {
            val r = records[key]
            if (r == null || r.ref.isStored) { storedLater.remove(key); continue }
            val here = here(r.ref, library) ?: continue
            storedLater.remove(key)
            if (!here) { r.ref = r.ref.copy(uri = uri, mediaId = -1); any = true }
        }
        if (any) followStored()
        return any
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
        // ⏱ The player's length of it (touch made the record this video's, address and all).
        if (durationMs > r.ref.durationMs) r.ref = r.ref.copy(durationMs = durationMs)
        if (durationMs > r.played) r.played = durationMs
        changed()
    }

    /**
     * ⏱ The player has [ref] ready and plays it [realMs] long (its tracks' end, which a gallery,
     * vault or hidden-file length can fall a little short of). The length recorded for it is raised
     * to that (and kept as [VideoRecord.played], which goes along when it moves), and so are the
     * copies its playlists keep. Its timelines' copies are left as they are, so a timeline open on
     * the Timeline tab is not taken as changed elsewhere: [mendLengths] raises them when a part
     * needs it, at its next save. Never lowered: a player's length can be an estimate while it
     * reads (a stream without an index), a part made on the longer length must stay valid, and a
     * file that really changed has a new key (its size changed). A video whose size is unknown is
     * matched by its address too ([lengthKey]). No record is made for a video without one (watch
     * history off): the length is kept for this run, for [mendLengths] and for a record made later.
     * Call on the main thread.
     */
    fun learnLength(ref: VideoRef, realMs: Long) {
        if (realMs <= 0 || builtIn(ref)) return
        var any = false
        synchronized(this) {
            val lk = lengthKey(ref)
            if (realMs > (measured[lk] ?: 0L)) measured[lk] = realMs
            records[ref.key]?.takeIf { sameLength(ref, it.ref) }?.let { r ->
                if (realMs > r.played) { r.played = realMs; any = true }
                if (realMs > r.ref.durationMs) { r.ref = r.ref.copy(durationMs = realMs); any = true }
            }
            fun short(v: VideoRef) = sameLength(ref, v) && v.durationMs in 1 until realMs
            for ((id, l) in playlists.entries.toList()) {
                if (l.videos.none { short(it) }) continue
                playlists[id] = l.copy(videos = l.videos.map { v -> if (short(v)) v.copy(durationMs = realMs) else v })
                any = true
            }
        }
        if (any) changed()
    }

    /**
     * ⏱ The longest length known for [ref]: its record's (when that record is this video: a known
     * size, or the same address), or what the player measured of it. 0: none.
     */
    @Synchronized
    fun knownLength(ref: VideoRef): Long {
        val r = records[ref.key]?.takeIf { sameLength(ref, it.ref) }
        return maxOf(r?.ref?.durationMs ?: 0L, r?.played ?: 0L, measured[lengthKey(ref)] ?: 0L)
    }

    /**
     * ⏱ [e] with each part's copy of its video's length brought up to date before it is checked:
     * raised to the longest length known for that video (its record, the player's measure, the
     * saved version's copy), and to the part's own end when it reaches further. A part's end was
     * set in the player at a moment it reached, so the video is at least that long: a gallery,
     * vault or hidden-file length (a file header) can be short of that by a fraction of a second
     * or by much more, and a length VB Player has short is never a reason to refuse a clip
     * (4.21.1). Only that recorded length changes, never a part's or caption's times; what the
     * file really holds is settled when a video is made from it ([Exporter] ends a part at the
     * file's end). A caption is placed by hand: one past the part's end and every known length is
     * still refused. Unknown lengths (0) stay unknown (nothing is checked against them).
     */
    @Synchronized
    fun mendLengths(e: Edit): Edit {
        var any = false
        // ⏱ The version of it saved now held lengths once accepted for its videos (mended, or raised
        // by a write): a copy of it on screen, or in its undo history, may still have older ones.
        val before = edits[e.id]?.parts.orEmpty()
        val parts = e.parts.map { p ->
            val have = p.video.durationMs
            if (have <= 0) return@map p
            val held = before.filter { sameLength(p.video, it.video) }.maxOfOrNull { it.video.durationMs } ?: 0L
            // Every part of one video goes by the furthest any of them reaches: one length for it.
            val reach = e.parts.filter { sameLength(p.video, it.video) }.maxOf { it.end }
            val length = maxOf(have, knownLength(p.video), held, reach)
            if (length > have) { any = true; p.copy(video = p.video.copy(durationMs = length)) } else p
        }
        return if (any) e.copy(parts = parts) else e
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
        synchronized(this) {
            touch(ref).tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
            handled(ref.key)
        }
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
        synchronized(this) { touch(ref).fav = fav; handled(ref.key) }
        changed()
    }

    fun clips(key: String): List<Clip> = synchronized(this) { records[key]?.clips?.toList() ?: emptyList() }

    /** The clips a loop plays: the ones that are on, in time order. */
    fun loopableClips(key: String): List<Clip> = clips(key).filter { it.on }.sortedBy { it.start }

    /** ▦ The clips of this video the clip wall may show. */
    fun wallClips(key: String): List<Clip> = loopableClips(key).filter { !it.offWall }

    /** ▦ These clips off the clip wall, or back on it. They stay saved, and still loop with their videos. */
    fun setOffWall(clips: Collection<ClipRef>, off: Boolean) {
        var any = false
        synchronized(this) {
            for (c in clips) {
                val list = records[c.video.key]?.clips ?: continue
                val i = list.indexOfFirst { it.id == c.clip.id }
                if (i >= 0 && list[i].offWall != off) { list[i] = list[i].copy(offWall = off); any = true }
            }
        }
        if (any) changed()
    }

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

    fun addClip(ref: VideoRef, start: Long, end: Long, repeat: Int, rating: Int, zoom: Zoom?): Clip =
        addClip(ref, Clip(id = "", start = start, end = end, repeat = repeat, rating = rating, zoom = zoom))

    /**
     * ✂ Saves [clip] to [ref] whole, in one write (name, tags and on/off too): what VB Desk's
     * `clip.add` makes (docs/ROADMAP-5.md §1.2). It gets a new id when its own is empty or the video
     * has one with that id already; A and B are put in order and a zoom that doesn't zoom is
     * dropped, as [addClip] always did. Returns the clip as saved.
     */
    fun addClip(ref: VideoRef, clip: Clip): Clip {
        val c: Clip
        synchronized(this) {
            val list = touch(ref).clips
            val id = clip.id.takeIf { it.isNotEmpty() && list.none { o -> o.id == it } } ?: newClipId(list)
            c = clip.copy(
                id = id, start = minOf(clip.start, clip.end), end = maxOf(clip.start, clip.end),
                zoom = clip.zoom?.takeIf { it.isZoomed },
            )
            list += c
        }
        changed()
        return c
    }

    /** A new clip id, not one of [taken]'s. */
    private fun newClipId(taken: List<Clip>): String {
        while (true) {
            val id = UUID.randomUUID().toString().substring(0, 8)
            if (taken.none { it.id == id }) return id
        }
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
        synchronized(this) { records[key]?.marks?.remove(ms) ?: return; handled(key) }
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

    /** 🖥 [refs] without those that are only a copy here of a video the PC keeps: what's saved for it stays with it. */
    private fun reallyGone(refs: Collection<VideoRef>): List<VideoRef> = synchronized(this) {
        refs.filter { it.isStored || records[it.key]?.ref?.isStored != true }
    }

    /** Forgets deleted videos completely: history, favorites, clips, private mark, and their parts of edits. */
    fun forget(refs: Collection<VideoRef>) {
        synchronized(this) {
            // 🛩 A copy gone for good can't have its clips back: they stay with the original.
            val gone = reallyGone(refs).mapTo(HashSet()) { it.key }
            dropMerges { it.from.key in gone }
        }
        letGo(refs)
    }

    private fun letGo(refs: Collection<VideoRef>) {
        val gone = reallyGone(refs).mapTo(HashSet()) { it.key }
        // 🔎 Which were private: once their mark is gone, what was kept of them elsewhere has to go with it.
        val wasPrivate = synchronized(this) { gone.filterTo(HashSet()) { it in privateKeys } }
        if (wasPrivate.isNotEmpty()) forgetHook?.let { h -> main.post { runCatching { h(wasPrivate) } } }
        synchronized(this) {
            // 📃 Playlists private now stay so once their private videos are gone (their names stay hidden).
            val privateLists = playlists.values.filter { isPrivatePlaylist(it) }.mapTo(HashSet()) { it.id }
            for (k in gone) {
                records.remove(k)
                privateKeys.remove(k)
                storedLater.remove(k)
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
        synchronized(this) { for (r in reallyGone(refs)) records[r.key]?.let { bin[r.key] = it; binAt[r.key] = now } }
        letGo(refs)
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
                if (now == null) records[r.key] = kept else { owned(r.key, now); absorb(now, kept) }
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
    fun playlists(private: Boolean = false): List<Playlist> = playlists(Viewer(private, Privacy.decoy))

    /** [playlists] for whoever is looking ([v]), never reading the phone's own lock. */
    @Synchronized
    fun playlists(v: Viewer): List<Playlist> = if (v.private && v.decoy) emptyList() else
        playlists.values.filter { isPrivatePlaylist(it) == v.private }.sortedWith(compareByDescending<Playlist> { it.updated }.thenByDescending { it.created })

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
            saved = p.copy(videos = p.videos.map(::atRecord).distinctBy { it.key }, updated = stamp, private = p.private || (was != null && isPrivatePlaylist(was)))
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
    fun edits(private: Boolean = false, sourceUri: String? = null): List<Edit> =
        if (sourceUri == null) edits(Viewer(private, Privacy.decoy)) else editsFrom(private, sourceUri)

    /** [edits] for whoever is looking ([v]), never reading the phone's own lock. */
    @Synchronized
    fun edits(v: Viewer): List<Edit> = if (v.private && v.decoy) emptyList() else
        edits.values.filter { isPrivateEdit(it) == v.private }.sortedWith(compareByDescending<Edit> { it.updated }.thenByDescending { it.created })

    @Synchronized
    private fun editsFrom(private: Boolean, sourceUri: String): List<Edit> {
        if (private && Privacy.decoy) return emptyList()
        val visible = edits.values.filter { isPrivateEdit(it) == private }
        var result = visible
        // If playback renewed a PC link, the edit has followed it to its new address.
        var uri: String = sourceUri
        val visited = mutableSetOf(uri)
        do {
            result = visible.filter { edit -> edit.parts.any { it.video.uri == uri } }
            if (result.isNotEmpty()) break
            uri = movedUris[uri] ?: break
        } while (visited.add(uri))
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
            // ⏱ A recorded length a fraction short of the real one is no reason to refuse a part.
            val snapshot = freezeEdit(mendLengths(atRecords(e)))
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
    fun all(private: Boolean = false): List<VideoRecord> = all(Viewer(private, Privacy.decoy))

    /**
     * 👀 Who is looking: the phone's own screens, or a PC's or TV's private scope (docs/DESK.md
     * §8.12.4). The [Viewer] forms never read or change [Privacy]'s state; under the 🎭 decoy PIN
     * the private area looks empty.
     */
    data class Viewer(val private: Boolean, val decoy: Boolean)

    /** [all] for whoever is looking ([v]), never reading the phone's own lock. */
    @Synchronized
    fun all(v: Viewer): List<VideoRecord> =
        if (v.private && v.decoy) emptyList() else records.values.filter { (it.ref.key in privateKeys) == v.private }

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

    /**
     * 🔒 Who's private at one moment, copied out once, so a long list can be checked against it
     * quickly (VB Desk's library): the same answers as [isPrivate], [isPrivateNow], [isPrivateUri],
     * [privateNames] and [inBin], by set lookups.
     */
    class PrivateIndex internal constructor(
        private val keys: Set<String>, private val uris: Set<String>, private val binned: Set<String>,
        private val movedKeys: Map<String, String>, private val movedUris: Map<String, String>,
    ) {
        val names: Set<String> = keys.mapTo(HashSet()) { it.substringBeforeLast('|') }
        fun isPrivate(key: String) = key in keys
        fun isPrivateUri(uri: String) = uri in uris
        fun inBin(key: String) = key in binned
        fun isPrivateNow(v: VideoRef): Boolean {
            var key = v.key
            var uri = v.uri
            repeat(16) {
                if (key in keys || uri in uris) return true
                val nk = movedKeys[key]
                val nu = movedUris[uri]
                if (nk == null && nu == null) return false
                key = nk ?: key
                uri = nu ?: uri
            }
            return false
        }
    }

    @Synchronized
    fun privateIndex(): PrivateIndex = PrivateIndex(
        HashSet(privateKeys), records.values.filter { it.ref.key in privateKeys }.mapTo(HashSet()) { it.ref.uri },
        HashSet(bin.keys), HashMap(movedKeys), HashMap(movedUris),
    )

    fun vaultFolders(): List<String> = if (!Privacy.unlocked) emptyList() else vaultFolders(Viewer(true, Privacy.decoy))

    /** The private area's folders as [v] sees them, empty ones too. 🎭 The decoy's are those made in that session. */
    fun vaultFolders(v: Viewer): List<String> = when {
        !v.private -> emptyList()
        v.decoy -> DecoyMemory.get(DECOY_FOLDERS).sortedBy { it.lowercase() }
        else -> synchronized(this) {
            (folderNames + privateKeys.mapNotNull { records[it]?.vaultFolder?.takeIf(String::isNotBlank) }).distinct().sortedBy { it.lowercase() }
        }
    }

    /** The real private area, for a viewer already known to have it open. */
    private val REAL_AREA = Viewer(private = true, decoy = false)
    /** A folder's name is at most this long. */
    const val MAX_FOLDER = 80

    private val DECOY_FOLDERS = DecoyMemory.Slot("vaultFolders", { emptyList<String>() })

    /** The folder there already is by this name, whatever its capitals. */
    private fun folderLike(name: String, among: List<String> = vaultFolders()): String? = among.firstOrNull { it.equals(name, ignoreCase = true) }

    /** 📂 A new folder in the private area, empty for now. Returns its name (the one there is, if there is one by that name). */
    fun addVaultFolder(name: String): String? {
        val n = name.trim().take(80)
        if (n.isEmpty() || !Privacy.unlocked) return null
        folderLike(n)?.let { return it }
        if (Privacy.decoy) { DecoyMemory.update(DECOY_FOLDERS) { it + n }; return n }
        synchronized(this) { folderNames += n }
        changed()
        return n
    }

    /** ✏ The folder [from] is called [to]; if there's a folder by that name already, the two become one. */
    fun renameVaultFolder(from: String, to: String): String? {
        val n = to.trim().take(80)
        if (n.isEmpty() || !Privacy.unlocked) return null
        if (Privacy.decoy) {
            val name = folderLike(n)?.takeIf { it != from && !it.equals(from, ignoreCase = true) } ?: n
            DecoyMemory.update(DECOY_FOLDERS) { l -> (l - from + name).distinct() }
            sortFollows(from, name, decoy = true)
            return name
        }
        return renameFolder(from, n)
    }

    /** [renameVaultFolder] whatever the phone's own lock is (a PC with the private area open, [StoreOps]). */
    internal fun renameFolder(from: String, to: String): String {
        val name = folderLike(to, vaultFolders(REAL_AREA))?.takeIf { it != from && !it.equals(from, ignoreCase = true) } ?: to
        synchronized(this) {
            folderNames -= from
            folderNames += name
            records.values.forEach { if (it.vaultFolder == from) it.vaultFolder = name }
        }
        sortFollows(from, name)
        changed()
        return name
    }

    /** 📁 A private folder's own sort order goes with its new name, or goes with it (null). */
    private fun sortFollows(from: String, to: String?, decoy: Boolean = false) {
        if (Prefs.ready) Prefs.folderSorts = app.videobrowser.player.ui.FolderSort.vaultFolderMoved(Prefs.folderSorts, from, to, decoy)
    }

    /** 🗑 The folder goes; its videos stay in the private area, in no folder. */
    fun deleteVaultFolder(name: String) {
        if (!Privacy.unlocked) return
        if (Privacy.decoy) { DecoyMemory.update(DECOY_FOLDERS) { it - name }; sortFollows(name, null, decoy = true); return }
        dropFolder(name)
    }

    internal fun dropFolder(name: String) {
        synchronized(this) {
            folderNames -= name
            records.values.forEach { if (it.vaultFolder == name) it.vaultFolder = "" }
        }
        sortFollows(name, null)
        changed()
    }

    fun fileInVaultFolder(refs: Collection<VideoRef>, folder: String) {
        if (!Privacy.unlocked || Privacy.decoy) return
        fileInFolder(refs, folder)
    }

    internal fun fileInFolder(refs: Collection<VideoRef>, folder: String) {
        val name = folder.trim().take(MAX_FOLDER).let { n -> folderLike(n, vaultFolders(REAL_AREA)) ?: n }
        synchronized(this) {
            if (name.isNotEmpty()) folderNames += name
            refs.filter { it.key in privateKeys }.forEach { touch(it).vaultFolder = name }
        }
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
     *
     * 🖥 A record of a video kept only on the PC moves only when [from] is that very video there. A
     * phone copy left over from it (its delete refused, or copied back) moves on its own: see [leftover].
     */
    fun relocate(from: VideoRef, to: VideoRef, private: Boolean) {
        synchronized(this) {
            val kept = records[from.key]?.takeIf { it.ref.isStored && it.ref.uri != from.uri }
            if (kept != null) { leftover(kept, from, to, private); return@synchronized }
            storedLater.remove(from.key); storedLater.remove(to.key)
            // ✏ Remembered, so a check made with the video as it was (a save under way) finds it as it is.
            if (from.key != to.key) movedKeys[from.key] = to.key
            if (from.uri != to.uri) movedUris[from.uri] = to.uri
            val r = records.remove(from.key)
            val old = records[to.key]
            // ⏱ The same bytes in a new place (renamed, into or out of the vault): what the player
            // measured of them goes along, as the vault's or gallery's own length may be short of it;
            // this run's measure, or the one kept with the record (an earlier run's). Only the
            // player's: a length merely listed for the old place says no more than the new one.
            val sameBytes = from.size > 0 && from.size == to.size
            val heard = if (!sameBytes) 0L else maxOf(measured[lengthKey(from)] ?: 0L, r?.played ?: 0L,
                old?.takeIf { sameLength(to, it.ref) }?.played ?: 0L)
            // 🖥 [to] is itself a phone copy of a video kept on the PC: that one's address stays.
            val there = old?.ref?.takeIf { it.isStored && from.uri != it.uri && from.key != to.key }
            val at = if (there == null) to else to.copy(uri = there.uri, mediaId = there.mediaId, folder = there.folder, modified = there.modified)
            val dest = if (at.durationMs > 0 && heard > at.durationMs) at.copy(durationMs = heard) else at
            if (heard > (measured[lengthKey(to)] ?: 0L)) measured[lengthKey(to)] = heard
            when {
                r != null && old == null -> records[to.key] = r.also { it.ref = dest; it.played = heard }
                old != null -> {
                    val kept = if (sameLength(to, old.ref)) old.played else 0L
                    old.ref = dest
                    // 🛩 (Each side's own things, for a move to either that may still be undone.)
                    owned(from.key, old); r?.let { owned(to.key, it) }
                    r?.let { absorb(old, it) }; old.played = maxOf(kept, heard)
                }
                else -> records[to.key] = VideoRecord(dest, played = heard)
            }
            // 🛩 A move that can be undone follows its videos.
            for (m in merges) {
                if (m.from.key == from.key) m.from = dest
                if (m.to.key == from.key) m.to = dest
            }
            dropMerges { it.from.key == it.to.key }
            privateKeys.remove(from.key)
            if (private) privateKeys.add(to.key) else {
                privateKeys.remove(to.key)
                records[to.key]?.vaultFolder = ""
            }
            for ((id, e) in edits.entries.toList()) {
                if (e.parts.none { it.video.key == from.key }) continue
                // ⏱ The new place's listed length, but never below what the timeline's parts reach:
                // a saved timeline stays valid as it is (a preview or a queued video reads it so).
                edits[id] = reachLengths(e.copy(parts = e.parts.map { p -> if (p.video.key == from.key) p.copy(video = dest) else p }))
            }
            for ((id, p) in playlists.entries.toList()) {
                if (p.videos.none { it.key == from.key }) continue
                // Moved into the private area with one of its videos: it stays there.
                playlists[id] = p.copy(videos = p.videos.map { v -> if (v.key == from.key) dest else v }.distinctBy { it.key }, private = p.private || private)
            }
        }
        relocateHook?.let { h -> main.post { runCatching { h(from, to, private) } } }
        main.post { relocateListeners.forEach { l -> runCatching { l(from, to) } } }
        changed()
        privacyChanged()
    }

    /**
     * 📥 A private video is back in the vault as [to] (from its encrypted file): its record, if a
     * backup brought that already, points there now, and [saved] with it is added to what's here.
     */
    internal fun broughtBack(to: VideoRef, saved: VideoRecord) = batch {
        records[to.key]?.let { relocate(it.ref, to, private = true) } ?: setPrivate(listOf(to), true)
        records[to.key]?.let { absorb(it, saved) }
    }

    /**
     * 🖥 A phone copy ([from] to [to]) of the video [kept] on the PC was renamed, moved into or out of
     * the vault, or deleted as an extra copy of [to]. [kept], its timelines and its playlists stay as
     * they are. Under another name the file is a video of its own, with a copy of what was saved, so
     * deleting it later takes nothing from the one on the PC.
     */
    private fun leftover(kept: VideoRecord, from: VideoRef, to: VideoRef, private: Boolean) {
        val wasPrivate = from.key in privateKeys
        if (from.key != to.key) {
            if (from.uri != to.uri) movedUris[from.uri] = to.uri
            val dst = touch(to)
            // Put back in the gallery under another name while the one on the PC stays private: what was
            // saved stays with that one, and nothing of it is made public.
            if (private || !wasPrivate) {
                val mine = dst.clips.toList()
                val copy = VideoRecord(
                    kept.ref, kept.pos, kept.last, kept.views, kept.fav, kept.playMs, kept.done, kept.played, kept.speed, kept.tags,
                    log = kept.log.toMutableList(),
                    clips = kept.clips.filter { c -> mine.none { it.copy(id = c.id) == c } }
                        .map { it.copy(id = UUID.randomUUID().toString().substring(0, 8)) }.toMutableList(),
                    loopClips = kept.loopClips, subs = kept.subs, subsShiftMs = kept.subsShiftMs, look = kept.look, sound = kept.sound,
                    marks = kept.marks.toMutableList(), vaultFolder = if (private) kept.vaultFolder else "",
                )
                owned(to.key, copy)
                absorb(dst, copy)
                dst.done = maxOf(dst.done, kept.done)
                dst.removals.addAll(kept.removals.filter { it !in dst.removals })
            }
            if (private) privateKeys.add(to.key) else { privateKeys.remove(to.key); dst.vaultFolder = "" }
            // Hidden: the same video on the PC isn't left showing in the main library.
            if (private) privateKeys.add(from.key)
        } else if (private) privateKeys.add(to.key) else {
            privateKeys.remove(to.key)
            kept.vaultFolder = ""
        }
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
        into.removals.addAll(from.removals.filter { it !in into.removals })
        into.fav = into.fav || from.fav
        into.views += from.views
        into.playMs += from.playMs
        if (from.last > into.last) { into.pos = from.pos; into.last = from.last }
        into.loopClips = into.loopClips || from.loopClips
        if (into.subs.isEmpty() && from.subs.isNotEmpty()) { into.subs = from.subs; into.subsShiftMs = from.subsShiftMs }
        if (into.look.isPlain) into.look = from.look
        if (into.sound == 0) into.sound = from.sound
        if (into.speed == 0f) into.speed = from.speed
        if (from.played > into.played && from.ref.size > 0 && from.ref.size == into.ref.size) into.played = from.played
        if (into.vaultFolder.isEmpty()) into.vaultFolder = from.vaultFolder
        into.tags = (into.tags + from.tags).distinctBy { it.lowercase() }
        from.log.filter { it !in into.log }.let { into.log.addAll(it); into.log.sortBy { s -> s.substringBefore('|').toLongOrNull() ?: 0 } }
    }

    /* ---------- 🛩 a smaller copy's data moved to its original (StoreMerge) ---------- */

    /** Moves that can still be undone, oldest first: saved in the same write as what they changed. */
    private val merges = ArrayList<StoreMerge.Undo>()

    /**
     * 🛩 Takes [gone] moves off the list: what they moved stays where it is. Older moves of the same
     * videos go too, as taking one of those back would take away what the later one counted on.
     */
    private fun dropMerges(gone: (StoreMerge.Undo) -> Boolean) {
        val held = HashSet<String>()
        for (i in merges.indices.reversed()) {
            val m = merges[i]
            if (gone(m) || m.from.key in held || m.to.key in held) { held += m.from.key; held += m.to.key; merges.removeAt(i) }
        }
    }

    /** 🛩 The later move that has to be taken back before [m] can be: it may rest on what [m] moved. */
    private fun later(m: StoreMerge.Undo, now: Long): StoreMerge.Undo? = merges.subList(merges.indexOf(m) + 1, merges.size)
        .firstOrNull { it.live(now) && (it.from.key == m.from.key || it.from.key == m.to.key || it.to.key == m.from.key || it.to.key == m.to.key) }

    /**
     * 🛩 [copy]'s file has just gone to 🗑 Recently deleted. [original]: the one its data moved to,
     * [offsetMs] later. Whatever was saved on the copy since goes there too, in the same step as the
     * copy is let go; when it can't (the original is in the bin or not known any more), it stays the
     * copy's. Null: nothing is moved (a public copy of a private video).
     */
    internal fun copyGone(copy: VideoRef, original: VideoRef?, offsetMs: Long) = synchronized(this) {
        if (original != null && original.key in records) mergeHeld(copy, original, offsetMs, System.currentTimeMillis())
        toBin(listOf(copy))
    }

    /** 🛩 [key]'s record is joined with [other], the same video's under another name or from a backup: what that has too isn't the move's to take back. */
    private fun owned(key: String, other: VideoRecord) { for (m in merges) if (m.to.key == key) StoreMerge.owned(m, other) }

    /** 🛩 What the owner has taken off [key]'s record since: put back later, it is their own, and no undo takes it. */
    private fun handled(key: String) { records[key]?.let { r -> for (m in merges) if (m.to.key == key) StoreMerge.handled(m, r) } }

    /**
     * 🛩 What was saved for [from], a smaller copy of [to], moves to it, [offsetMs] later
     * (docs/ROADMAP-5.md §7.3): one change, with one undo kept for a day ([undoMerge]). The copy's
     * record stays, emptied. Null, with nothing changed, when it can't be done: one of them private
     * and the other not (clips never cross that line), the same video, a link, or saved data that
     * couldn't be read.
     */
    internal fun mergeInto(from: VideoRef, to: VideoRef, offsetMs: Long, now: Long = System.currentTimeMillis()): StoreMerge.Result? {
        val result = synchronized(this) { mergeHeld(from, to, offsetMs, now) } ?: return null
        if (result.undoId != null) changed()
        return result
    }

    private fun mergeHeld(from: VideoRef, to: VideoRef, offsetMs: Long, now: Long): StoreMerge.Result? {
        if (writeBlocked || from.key == to.key || from.isRemote || to.isRemote || builtIn(from) || builtIn(to)) return null
        if (offsetMs !in -StoreMerge.MAX_OFFSET_MS..StoreMerge.MAX_OFFSET_MS) return null
        if ((from.key in privateKeys) != (to.key in privateKeys)) return null
        // Either in Recently deleted: what was saved for it is set aside, and nothing is to be added to it.
        if (from.key in bin || to.key in bin) return null
        val dst = touch(to)
        // (Nothing saved for the copy itself: timelines and playlists may still use it.)
        val src = records[from.key] ?: VideoRecord(from)
        val (r, undo) = StoreMerge.move(UUID.randomUUID().toString(), now, src, dst, offsetMs, knownLength(dst.ref), edits, playlists, ::storable, ::newClipId) { from.key !in privateKeys && isPrivateEdit(it) }
        if (undo == null) return r
        dropMerges { !it.live(now) }
        merges += undo
        return r
    }

    /** [e] as it may be saved, or null when it isn't valid. */
    private fun storable(e: Edit): Edit? = freezeEdit(reachLengths(e)).takeIf { editProblem(it) == null }

    /**
     * 🛩 A move that can be undone: [clips] went from [from] to [to]. [after]: the video moved later that
     * has to be moved back first, as far as whoever asked may know of it: null too when that one is on
     * the other side of the private area, and [waits] alone says that this can't be undone now.
     * [originalBinned]: [to] is in Recently deleted, and has to be restored first.
     */
    internal class Merge(val id: String, val at: Long, val from: VideoRef, val to: VideoRef, val clips: Int, val waits: Boolean = false, val after: VideoRef? = null, val originalBinned: Boolean = false)

    /** 🛩 The moves [v] may see and undo, newest first: of two videos that are both private, or both not. */
    @Synchronized
    internal fun merges(v: Viewer, now: Long = System.currentTimeMillis()): List<Merge> {
        if (v.private && v.decoy) return emptyList()
        fun seen(m: StoreMerge.Undo) = (m.from.key in privateKeys) == v.private && (m.to.key in privateKeys) == v.private
        return merges.filter { it.live(now) && seen(it) }.map { m ->
            val next = later(m, now)
            Merge(m.id, m.at, records[m.from.key]?.ref ?: m.from, records[m.to.key]?.ref ?: m.to, m.clips.size, next != null, next?.takeIf(::seen)?.from, m.to.key in bin)
        }.reversed()
    }

    /**
     * 🛩 Takes a move back: the copy has its clips, marks, timelines and playlists again. False,
     * with nothing changed, when it can't be: too long ago, one of the two is in Recently deleted (it
     * has to be restored first) or has become private since, or either was in a later move, which has
     * to be taken back first: that one may rest on what this one moved.
     */
    fun undoMerge(id: String, now: Long = System.currentTimeMillis()): Boolean {
        synchronized(this) {
            val u = merges.firstOrNull { it.id == id && it.live(now) } ?: return false
            if (writeBlocked || u.from.key in bin || u.to.key in bin || later(u, now) != null || (u.from.key in privateKeys) != (u.to.key in privateKeys)) return false
            StoreMerge.undo(u, records[u.from.key] ?: touch(u.from), records[u.to.key], edits, playlists, ::storable, ::newClipId)
            merges.remove(u)
        }
        changed()
        return true
    }

    /** ✏ The key [key]'s video has now, when it was renamed since VB Player started and is still known. */
    @Synchronized
    internal fun renamedTo(key: String): String? = movedKeys[key]?.takeIf { it in records && key !in records }

    /* ---------- 💾 backup ---------- */

    /** How many videos, edits and playlists a backup or a restore held. */
    class BackupCount(val videos: Int, val edits: Int, val playlists: Int)

    /**
     * 💾 Everything saved about the videos (clips, marks, favorites, history, edits and timelines,
     * playlists), as text to keep in a file. The private area's only with [withPrivate] (it's
     * unlocked). The videos themselves aren't in it: a backup is matched to them by name and size.
     * Throws [PersistenceException] before producing any backup if initial loading failed or
     * the selected document is invalid. Callers must not create/truncate a destination first.
     */
    @Synchronized
    fun backupText(withPrivate: Boolean): String = backup(withPrivate).text

    /**
     * 🔒 The private area's own part of a PC backup (docs/ROADMAP-5.md §3.2), in the form [restore]
     * reads: the records of its videos (with their clips, marks and folders), which videos are
     * private, its edits with their captions, and its playlists. Nothing public, no PIN, no
     * break-in log and no key: those aren't kept here. Only ever sealed with the PC-vault key
     * before it leaves the phone. Reads nobody's PIN state.
     */
    @Synchronized
    fun privateBackupText(): String {
        blockedProblem?.let { lastError = it; throw PersistenceException(it) }
        healEdits()
        return Codec.encode(
            records.filterKeys { it in privateKeys }, privateKeys,
            edits.values.filter { isPrivateEdit(it) && editProblem(it) == null }, playlists.values.filter { isPrivatePlaylist(it) },
            folders = folderNames,
        )
    }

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
        val mended = healEdits()
        val recs = records.filter { withPrivate || it.key !in privateKeys }
        val all = edits.values.filter { withPrivate || !isPrivateEdit(it) }
        val left = all.filter { editProblem(it) != null }
        val eds = all - left.toSet()
        val lists = playlists.values.filter { withPrivate || (!it.private && it.videos.none { v -> v.key in privateKeys }) }
        val text = try {
            Codec.encode(recs, if (withPrivate) privateKeys else emptySet(), eds, lists, days, folders = if (withPrivate) folderNames else emptySet())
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
    internal fun healEdits(): Int {
        var n = 0
        for ((id, e) in edits.entries.toList()) {
            val healed = reachLengths(e)
            if (healed !== e) { edits[id] = healed; n++ }
        }
        return n
    }

    /**
     * 💾 [e] with each part's copy of its video's length raised to what the part and its captions
     * reach, or [e] itself when none falls short. A saved timeline is read back like this: one
     * written before VB Player checked lengths (4.14 and earlier) can hold a part a little past its
     * video's recorded length, and that alone must never stop it loading, or pause saving for
     * the whole app (4.21.1: every save was then refused in that old part's words).
     */
    internal fun reachLengths(e: Edit): Edit {
        var changed = false
        val parts = e.parts.map { p ->
            val known = p.video.durationMs
            val reach = maxOf(p.end, p.clipCaptions.maxOfOrNull { it.sourceEndMs } ?: 0L)
            if (known > 0 && reach > known) { changed = true; p.copy(video = p.video.copy(durationMs = reach)) } else p
        }
        return if (changed) e.copy(parts = parts) else e
    }

    /** 💾 What a backup holds, read back the way a restore reads it (nothing is changed here). Null if it can't be read. */
    fun inspect(text: String): BackupContents? = try {
        val st = stage(text)
        BackupContents(
            videos = st.records.size, privateVideos = st.records.keys.count { it in st.privateKeys },
            clips = st.records.values.sumOf { it.clips.size }, marks = st.records.values.sumOf { it.marks.size },
            edits = st.edits.size, playlists = st.playlists.size,
        )
    } catch (_: Exception) { null }

    class BackupContents(val videos: Int, val privateVideos: Int, val clips: Int, val marks: Int, val edits: Int, val playlists: Int)

    @Synchronized
    fun backupCount(withPrivate: Boolean) = BackupCount(
        records.count { withPrivate || it.key !in privateKeys },
        edits.values.count { withPrivate || !isPrivateEdit(it) },
        playlists.values.count { withPrivate || !it.private },
    )

    /**
     * 💾 A backup read back in. Nothing here is taken away: clips and marks are added to what a
     * video has, the higher views and play time are kept, edits and playlists not here yet are
     * added, and what was private in the backup is private here. Null on failure, with [lastError].
     * All sections and all edits are staged first; a rejected import changes no live collections
     * and never writes the source backup. A successful restore clears an initial-load write block.
     */
    fun restore(text: String): BackupCount? = mergeIn(text, emptyList(), keepPlace = false)

    /** 💾 Some videos' clip info, as [clipInfo] writes it: [text] for a file, and how much is in it. */
    class ClipInfo(val text: String, val videos: Int, val clips: Int)

    /**
     * 💾 What was made of [refs], to keep in a file: their clips (with stars, names, tags and zooms),
     * marks, tags, favorites, picture and sound choices, and the timelines made only of them. Not
     * when or how much they were watched. In the form [restore] and [bringBackClipInfo] read. Only
     * [private] ones, or only ones that aren't. Null: nothing is saved for any of them.
     */
    @Synchronized
    fun clipInfo(refs: Collection<VideoRef>, private: Boolean): ClipInfo? {
        blockedProblem?.let { lastError = it; throw PersistenceException(it) }
        healEdits()
        val keys = refs.mapTo(HashSet()) { it.key }.filterTo(HashSet()) { (it in privateKeys) == private }
        val eds = edits.values.filter { e -> e.parts.isNotEmpty() && e.parts.all { it.video.key in keys } && editProblem(e) == null }
        val inEdits = eds.flatMapTo(HashSet()) { e -> e.parts.map { it.video.key } }
        val recs = records.filter { (key, r) ->
            key in keys && (key in inEdits || r.clips.isNotEmpty() || r.marks.isNotEmpty() || r.tags.isNotEmpty() || r.fav ||
                r.removals.isNotEmpty() || r.vaultFolder.isNotEmpty() || r.speed > 0f || !r.look.isPlain || r.sound > 0)
        }
        if (recs.isEmpty()) return null
        val root = JSONObject(Codec.encode(recs, recs.keys.filterTo(HashSet()) { it in privateKeys }, eds))
        val vids = root.getJSONObject("videos")
        for (key in vids.keys()) for (watched in listOf("pos", "last", "views", "playMs", "done", "log")) vids.getJSONObject(key).remove(watched)
        root.put("what", CLIP_INFO)
        return ClipInfo(root.toString(), recs.size, recs.values.sumOf { it.clips.size })
    }

    /** Marks a file of [clipInfo]'s (a whole backup has no such mark, and is read just the same). */
    const val CLIP_INFO = "clip info"

    /**
     * 📥 Clip info from a file of [clipInfo]'s, or a whole backup, added to what's here. Whether a
     * video is private stays as it is for the ones among [here] (the videos the screen has); one that
     * isn't here yet gets its clips when it is. Null on failure, with [lastError].
     */
    fun bringBackClipInfo(text: String, here: List<VideoRef>): BackupCount? = mergeIn(text, here, keepPlace = true)

    /** What's in a backup or a clip info file, changing nothing; null when it's neither. */
    fun videosIn(text: String): List<VideoRef>? = runCatching { stage(text).records.values.map { it.ref } }.getOrNull()

    /**
     * 📥 The videos of [saved] that are here under another name: moved between apps, Android adds
     * " (1)" to a name that's taken. The same number of bytes (and length), one such video there and
     * one here, and neither under its own name on the other side: nothing less is taken for the same.
     */
    internal fun renamedSince(saved: Collection<VideoRef>, here: Collection<VideoRef>): List<Pair<VideoRef, VideoRef>> {
        val hereKeys = here.mapTo(HashSet()) { it.key }
        val savedKeys = saved.mapTo(HashSet()) { it.key }
        val lost = saved.filter { it.size > 0 && it.key !in hereKeys }.distinctBy { it.key }.groupBy { it.size }
        val spare = here.filter { it.size > 0 && it.onPhone && it.key !in savedKeys }.distinctBy { it.key }.groupBy { it.size }
        return lost.mapNotNull { (size, l) ->
            val from = l.singleOrNull() ?: return@mapNotNull null
            val to = spare[size]?.singleOrNull() ?: return@mapNotNull null
            if (from.durationMs > 0 && to.durationMs > 0 && kotlin.math.abs(from.durationMs - to.durationMs) > LENGTH_SLACK_MS) null else from to to
        }
    }

    private fun mergeIn(text: String, screen: List<VideoRef>, keepPlace: Boolean): BackupCount? {
        val staged = try {
            stage(text)
        } catch (failure: PersistenceException) {
            lastError = failure.problem
            return null
        }
        val (recs, saidPrivate, eds, lists, dayMs) = staged
        if (recs.isEmpty() && eds.isEmpty() && lists.isEmpty()) {
            lastError = PersistenceProblem(ProblemKind.INVALID_DOCUMENT, "This backup contains no videos, edits or playlists.")
            return null
        }
        var e = 0
        var p = 0
        // What is here now: the screen's videos, the phone's, and the vault's (by their own files).
        val here = synchronized(this) {
            (screen + lastLibrary.orEmpty() + records.values.map { it.ref }.filter { it.key in privateKeys && it.uri.startsWith("file:") }).distinctBy { it.key }
        }
        val renamed = renamedSince(recs.values.map { it.ref }, here)
        val hereKeys = here.mapTo(HashSet()) { it.key }
        val priv = if (!keepPlace) saidPrivate else synchronized(this) { saidPrivate.filterTo(HashSet()) { it !in hereKeys || it in privateKeys } }
        synchronized(this) {
            for ((key, r) in recs) {
                val have = records[key]
                if (have == null) { records[key] = r; continue }
                if (r.ref.isStored && !have.ref.isStored) storedLater[key] = r.ref.uri
                val views = maxOf(have.views, r.views)
                val play = maxOf(have.playMs, r.playMs)
                owned(key, r)
                absorb(have, r)
                have.views = views
                have.playMs = play
            }
            privateKeys.addAll(priv)
            folderNames.addAll(staged.folders)
            records.filterKeys { it !in privateKeys }.values.forEach { it.vaultFolder = "" }
            for (x in eds) if (x.id !in edits) { edits[x.id] = x; e++ }
            for (x in lists) if (x.id !in playlists) { playlists[x.id] = x; p++ }
            for ((d, ms) in dayMs) days[d] = maxOf(days[d] ?: 0L, ms)
            blockedProblem = null
            lastError = null
            writeGeneration++
        }
        // 📥 Here under another name: what was saved goes to that one, which stays where it is.
        for ((from, to) in renamed) {
            val hidden = synchronized(this) { to.key in privateKeys } || (!keepPlace && from.key in saidPrivate)
            relocate(from, to, private = hidden)
        }
        // From another phone or install: the same videos have other addresses here.
        lastLibrary?.let { syncWithLibrary(it) }
        synchronized(this) { settleStored(lastLibrary); followStored() }
        changed()
        privacyChanged()
        return BackupCount(recs.size, e, p)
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
                if (!r.fav && r.clips.isEmpty() && r.marks.isEmpty() && r.removals.isEmpty() && r.subs.isEmpty() && r.look.isPlain && r.sound == 0 && r.tags.isEmpty() && r.speed == 0f && r.log.isEmpty() && r.ref.key !in privateKeys &&
                    // 🖥 Only on the PC: its record is all that says the video exists.
                    !r.ref.isStored) it.remove()
            }
            // 🗑 And the videos waiting in Recently deleted: restoring one doesn't bring its history back.
            for (r in bin.values) { r.pos = 0; r.last = 0; r.views = 0; r.playMs = 0; r.done = 0 }
            // 🛩 Nor does undoing a move.
            merges.forEach { it.history = null }
        }
        // 🔍 Recent searches are history too.
        if (Prefs.ready) Prefs.searchHistory = ""
        changed()
    }

    /** For tests: forgets everything in memory (the file stays unless deleted). */
    @Synchronized
    fun resetForTest() {
        main.removeCallbacks(saveSoon)
        writeGeneration++
        records.clear()
        privateKeys.clear()
        folderNames.clear()
        edits.clear()
        playlists.clear()
        days.clear()
        bin.clear()
        binAt.clear()
        merges.clear()
        seesAll = { false }
        handOver = {}
        movedKeys.clear()
        movedUris.clear()
        measured.clear()
        lastLibrary = null
        storedLater.clear()
        lastEditStamp = 0L
        blockedProblem = null
        lastError = null
        file = null
        batchChanged = false
    }

    /** Waits behind pending disk writes without sleeping or advancing Robolectric's main clock. */
    internal fun awaitWritesForTest() { writer.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) }

    /** JSON in and out, kept apart so it can be tested on its own. */
    object Codec {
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

        internal fun encode(
            records: Map<String, VideoRecord>, privateKeys: Set<String> = emptySet(), edits: List<Edit> = emptyList(),
            playlists: List<Playlist> = emptyList(), days: Map<String, Long> = emptyMap(), bin: Map<String, VideoRecord> = emptyMap(),
            storedLater: Map<String, String> = emptyMap(),
            merges: List<StoreMerge.Undo> = emptyList(), folders: Collection<String> = emptyList(),
        ): String {
            // Validate the entire output document before constructing any per-part extension.
            for (edit in edits) editProblem(edit)?.let { throw PersistenceException(it) }
            val vids = videosJson(records)
            val ed = JSONArray()
            for (e in edits) {
                val parts = JSONArray()
                for ((partIndex, p) in e.parts.withIndex()) {
                    parts.put(partJson(p, e.id, partIndex))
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
                .apply { if (folders.isNotEmpty()) put("vaultFolders", JSONArray(folders)) }
                .apply { if (bin.isNotEmpty()) put("bin", videosJson(bin)) }
                .apply { if (storedLater.isNotEmpty()) put("storedLater", JSONObject(storedLater)) }
                .apply {
                    // One that can't be written is left out, and those before it, which it may rest on: it never stops a save.
                    val kept = merges.map { runCatching { StoreMerge.encode(it) }.getOrNull() }.let { l -> l.drop(l.lastIndexOf(null) + 1) }
                    if (kept.isNotEmpty()) put("merges", JSONArray(kept))
                }.toString()
        }

        /** 🛩 Moves that can be undone. One that can't be read is left out with those before it, never a reason to refuse the document. */
        internal fun decodeMerges(text: String): List<StoreMerge.Undo> {
            val a = JSONObject(text).optJSONArray("merges") ?: return emptyList()
            return (0 until a.length()).map { i -> runCatching { StoreMerge.decode(a.getJSONObject(i)) }.getOrNull() }.let { l -> l.drop(l.lastIndexOf(null) + 1) }.filterNotNull()
        }

        internal fun partJson(p: EditPart, editId: String, partIndex: Int): JSONObject {
            val po = JSONObject().put("v", putRef(JSONObject(), p.video)).put("start", p.start).put("end", p.end)
            if (p.speed != 1f) po.put("speed", p.speed.toDouble())
            if (p.volume != 1f) po.put("vol", p.volume.toDouble())
            p.zoom?.let { po.put("zoom", zoomJson(it)) }
            if (p.clipCaptions.isNotEmpty()) {
                when (val result = ClipCaptionCodec.encode(p.clipCaptions)) {
                    is ClipCaptionCodec.EncodeResult.Valid -> po.put(ClipCaptionCodec.FIELD, result.extension)
                    is ClipCaptionCodec.EncodeResult.Invalid -> throw PersistenceException(PersistenceProblem(
                        ProblemKind.INVALID_CAPTIONS, result.reason, editId, partIndex,
                        "parts[$partIndex].${ClipCaptionCodec.FIELD}",
                    ))
                }
            }
            return po
        }

        /** 🖥 See [Store.storedLater]. What can't be read is left out, never a reason to refuse the document. */
        internal fun decodeStoredLater(text: String): Map<String, String> {
            val o = JSONObject(text).optJSONObject("storedLater") ?: return emptyMap()
            return o.keys().asSequence().associateWith { o.optString(it) }.filterValues { it.startsWith(VideoRef.STORED_SCHEME) }
        }

        internal fun clipsJson(clips: List<Clip>, includeEmptyLabels: Boolean = false): JSONArray =
            JSONArray().apply {
                for (clip in clips) {
                    val item = JSONObject().put("id", clip.id).put("start", clip.start).put("end", clip.end)
                        .put("repeat", clip.repeat).put("rating", clip.rating).put("on", clip.on).put("created", clip.created)
                    if (includeEmptyLabels || clip.name.isNotEmpty()) item.put("name", clip.name)
                    if (includeEmptyLabels || clip.tags.isNotEmpty()) item.put("tags", JSONArray(clip.tags))
                    clip.zoom?.let { item.put("zoom", zoomJson(it)) }
                    if (clip.offWall) item.put("offWall", true)
                    put(item)
                }
            }

        internal fun clipsOf(a: JSONArray?): List<Clip> = if (a == null) emptyList() else (0 until a.length()).map { i ->
            val c = a.getJSONObject(i)
            Clip(
                id = c.optString("id"),
                start = c.optLong("start"),
                end = c.optLong("end"),
                repeat = c.optInt("repeat", 1),
                rating = c.optInt("rating"),
                zoom = zoomOf(c.optJSONObject("zoom")),
                on = c.optBoolean("on", true),
                created = c.optLong("created"),
                name = c.optString("name"),
                tags = c.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.optString(it) }.filter { it.isNotBlank() } } ?: emptyList(),
                offWall = c.optBoolean("offWall", false),
            )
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
                if (r.played > 0) o.put("played", r.played)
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
        fun decodeBin(text: String): Map<String, VideoRecord> {
            val o = JSONObject(text).optJSONObject("bin") ?: return emptyMap()
            return decode(JSONObject().put("videos", o).toString())
        }

        fun decodeDays(text: String): Map<String, Long> {
            val o = JSONObject(text).optJSONObject("days") ?: return emptyMap()
            return o.keys().asSequence().associateWith { o.optLong(it) }.filterValues { it > 0 }
        }

        fun decodePlaylists(text: String): List<Playlist> {
            val arr = JSONObject(text).optJSONArray("playlists") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val vs = o.optJSONArray("videos") ?: JSONArray()
                Playlist(
                    id = id,
                    name = o.optString("name").ifEmpty { "Playlist" },
                    videos = (0 until vs.length()).mapNotNull { j -> vs.optJSONObject(j)?.let { refOf(it) } },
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
            return List(parts.length()) { i -> requireNotNull(partOf(parts.getJSONObject(i), expectedId, i)) }
        }

        internal fun partOf(p: JSONObject, editId: String, index: Int): EditPart? {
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
            val v = p.optJSONObject("v") ?: if (p.has(ClipCaptionCodec.FIELD)) {
                throw PersistenceException(PersistenceProblem(
                    ProblemKind.INVALID_EDIT, "A part with clip captions is missing its video source.", editId, index, "parts[$index].v",
                ))
            } else return null
            return EditPart(
                video = refOf(v),
                start = p.optLong("start"),
                end = p.optLong("end"),
                speed = p.optDouble("speed", 1.0).toFloat(),
                volume = p.optDouble("vol", 1.0).toFloat().coerceIn(0f, 2f),
                zoom = zoomOf(p.optJSONObject("zoom")),
                clipCaptions = captions,
            )
        }

        fun decodeEdits(text: String): List<Edit> {
            val arr = JSONObject(text).optJSONArray("edits") ?: return emptyList()
            val out = ArrayList<Edit>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val editId = o.optString("id")
                if (o.has("parts") && o.opt("parts") !is JSONArray) throw PersistenceException(PersistenceProblem(
                    ProblemKind.INVALID_EDIT, "The edit's parts must be an array.", editId, path = "parts",
                ))
                if (o.has("layers") && o.opt("layers") !is JSONObject) throw PersistenceException(PersistenceProblem(
                    ProblemKind.INVALID_EDIT, "The edit's layers must be an object.", editId, path = "layers",
                ))
                val pa = o.optJSONArray("parts") ?: JSONArray()
                val parts = (0 until pa.length()).mapNotNull { j -> partOf(pa.getJSONObject(j), editId, j) }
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
                                val cue = cues.optJSONArray(j) ?: throw PersistenceException(PersistenceProblem(
                                    ProblemKind.INVALID_EDIT, "A fixed caption must be a time/text array.", editId,
                                    path = "layers.captions[$j]", code = "FIXED_SHAPE",
                                ))
                                val a = cue.optLong(0, -1)
                                val b = cue.optLong(1, -1)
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
                // ⏱ A length recorded short of what a part reaches is mended, not a reason to refuse the document.
                val healed = reachLengths(edit)
                editProblem(healed)?.let { throw PersistenceException(it) }
                out += freezeEdit(healed)
            }
            return out
        }

        fun decodePrivate(text: String): Set<String> {
            val arr = JSONObject(text).optJSONArray("private") ?: return emptySet()
            return (0 until arr.length()).map { arr.getString(it) }.toSet()
        }

        /** 📂 The private area's folders (those with videos in them are named by the videos too). */
        internal fun decodeFolders(text: String): List<String> {
            val arr = JSONObject(text).optJSONArray("vaultFolders") ?: return emptyList()
            return (0 until arr.length()).map { arr.optString(it).trim().take(80) }.filter { it.isNotEmpty() }
        }

        fun decode(text: String): Map<String, VideoRecord> {
            val out = LinkedHashMap<String, VideoRecord>()
            val vids = JSONObject(text).optJSONObject("videos") ?: return out
            for (key in vids.keys()) {
                val o = vids.getJSONObject(key)
                val ref = refOf(o)
                val clips = clipsOf(o.optJSONArray("clips")).toMutableList()
                out[key] = VideoRecord(
                    ref = ref,
                    pos = o.optLong("pos"),
                    last = o.optLong("last"),
                    views = o.optInt("views"),
                    fav = o.optBoolean("fav"),
                    playMs = o.optLong("playMs"),
                    done = o.optLong("done"),
                    played = o.optLong("played").coerceAtLeast(0),
                    speed = o.optDouble("speed", 0.0).toFloat().takeIf { it in 0.1f..8f } ?: 0f,
                    tags = o.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList(),
                    vaultFolder = o.optString("vaultFolder").take(80),
                    log = o.optJSONArray("log")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.toMutableList() } ?: mutableListOf(),
                    clips = clips,
                    loopClips = o.optBoolean("loopClips"),
                    subs = o.optString("subs"),
                    subsShiftMs = o.optLong("subsShift"),
                    look = o.optJSONObject("look")?.let { l -> Look(l.optString("shape"), l.optInt("turn"), l.optBoolean("mirror")) } ?: Look(),
                    sound = o.optInt("sound"),
                    marks = o.optJSONArray("marks")?.let { a -> (0 until a.length()).map { a.optLong(it) }.filter { it >= 0 }.sorted().toMutableList() } ?: mutableListOf(),
                    removals = o.optJSONArray("removals")?.let { a -> (0 until a.length()).mapNotNull { i ->
                        a.optJSONArray(i)?.let { p -> p.optLong(0, -1)..p.optLong(1, -1) }?.takeIf { it.first >= 0 && it.last > it.first }
                    }.toMutableList() } ?: mutableListOf(),
                )
            }
            return out
        }
    }
}
