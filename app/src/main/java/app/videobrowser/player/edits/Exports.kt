package app.videobrowser.player.edits

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.ExportPlan

/**
 * ⬇ Edits being saved as video files: the one being made, the ones waiting, and how the last one
 * went. The work itself runs in [ExportService]. Use from the main thread.
 */
object Exports {
    class Job(
        val editId: String, name: String, private: Boolean, val options: ExportPlan.Options = ExportPlan.Options(),
        /** 🧩 Videos saved side by side as one ([GridMaker]), not an edit; [sound]: which one's sound. */
        grid: List<EditPart>? = null, val sound: Int = 0,
        /** What kind of file: an edit's, or one made from a single video ([original]). */
        val made: Made = Made.EDIT,
        /** 🗜 🔄 ✂ Made from this one video (not an edit): the part of it to make the file from. */
        source: List<EditPart>? = null,
        /** 🗜 🔄 ✂ The video it's made from: "Replace the original" once it's saved. */
        original: VideoRef? = null,
        /** 🔄 Degrees to turn it, clockwise. */
        val turn: Int = 0,
    ) {
        /** What it's made from, followed when a video in it is renamed or moved before it starts. */
        @Volatile var grid: List<EditPart>? = grid
            internal set
        @Volatile var source: List<EditPart>? = source
            internal set
        @Volatile var original: VideoRef? = original
            internal set

        /** ✏ The name its file gets: can be changed while it waits or is being made (read when it's saved). */
        @Volatile var name: String = name
            internal set
        /** Set once its file is being put in place under [name]: no renaming from then on. */
        @Volatile var named = false
            internal set
        /** Saved privately. Once private, it stays so (see [stillPrivate]). */
        var private = private
            internal set
        /** How far it has got, 0–100, or −1 while that isn't known. */
        var progress = -1
        /** When it started being made (elapsed time), for the time left; 0 while it waits. */
        var startedAt = 0L
            internal set
        /** Set on the main thread, read by the thread putting the file in place. */
        @Volatile internal var cancelled = false
        /** What it is made from, once it has started (its edit may be changed or deleted meanwhile). */
        @Volatile internal var parts: List<EditPart> = emptyList()
        /** Frozen before entering the queue; later saved edits cannot replace its content. */
        @Volatile internal var render: AcceptedRender? = null
        /**
         * The file it is made in, its own: a cancelled attempt still being put in place cleans up
         * after itself later, and must never delete a newer attempt's file for the same edit.
         */
        internal val madeName = "export-$editId-${++attempts}." + if (options.gif) "gif" else "mp4"
    }

    /** Export attempts so far (each [Job] is made in a file of its own). */
    private var attempts = 0

    /**
     * A finished export: the new video, or why there isn't one ([CANCELLED] if it was stopped).
     * [gif]: a 🖼 GIF, saved in Pictures/VB Player (or, private, in 📷 Pictures), with no video.
     */
    data class Done(
        val editId: String, val name: String, val private: Boolean, val video: VideoRef?, val error: String?, val at: Long = System.currentTimeMillis(), val gif: Boolean = false,
        /** 🗜 🔄 ✂ Made from this video: it can be replaced by the new one. */
        val original: VideoRef? = null, val made: Made = Made.EDIT,
        /** ✂ The parts of [original] the new file is made of. */
        val source: List<EditPart>? = null,
    )

    /** What a job makes: an edit's video, a grid, or a new file of one video (smaller, turned or trimmed). */
    enum class Made { EDIT, GRID, SHRINK, TURN, TRIM, CUT, SPLIT }

    /**
     * ✂ Jobs whose original is replaced as soon as the new file is saved (asked for when they were
     * started): the first screen to see one done sends the original to 🗑 Recently deleted.
     */
    val autoReplace = HashSet<String>()

    /** Finished replacements wait independently of the limited history until a suitable screen handles them. */
    internal val pendingReplace = java.util.concurrent.CopyOnWriteArrayList<Done>()

    /** ✂ A new file is taking its original's place: every player hears (whichever screen sends the original off). */
    private val swapListeners = java.util.concurrent.CopyOnWriteArrayList<(VideoRef, VideoRef, Done) -> Unit>()
    fun addSwapListener(l: (VideoRef, VideoRef, Done) -> Unit) { swapListeners += l }
    fun removeSwapListener(l: (VideoRef, VideoRef, Done) -> Unit) { swapListeners -= l }
    internal fun announceSwap(old: VideoRef, new: VideoRef, done: Done) = swapListeners.forEach { it(old, new, done) }

    /** ✂ Once an original is gone, the file that replaced it takes its name: by the original's key, the new file and the name. */
    val takeName = HashMap<String, Pair<VideoRef, String>>()

    /** ⬇ Jobs: finished files whose originals were replaced (their button goes). */
    val replaced = HashSet<String>()

    const val CANCELLED = "cancelled"

    private val waiting = ArrayDeque<Job>()
    var current: Job? = null
        internal set(v) {
            field = v
            if (v != null && v.startedAt == 0L) v.startedAt = android.os.SystemClock.elapsedRealtime()
        }
    /** How the last one went; each also goes in [history]. */
    var last: Done? = null
        internal set(v) {
            field = v
            if (v != null) {
                done.addFirst(v); while (done.size > HISTORY) done.removeLast()
                if (v.editId in autoReplace) {
                    pendingReplace.removeAll { it.editId == v.editId }
                    pendingReplace += v
                }
            }
        }
    private val done = ArrayDeque<Done>()
    private const val HISTORY = 30

    /** ⬇ Jobs: the finished ones since VB Player started, newest first. */
    fun history(): List<Done> = done.toList()

    /** ⬇ Jobs: the ones waiting their turn, in order. */
    fun waitingJobs(): List<Job> = waiting.toList()

    /**
     * A video in a job's edit hidden since it was queued: the job is private from then on (it never
     * becomes public again). The accepted source list remains authoritative even if a saved edit
     * is changed or deleted while its export waits.
     */
    fun refreshPrivacy(): Boolean {
        var any = false
        for (j in waiting + listOfNotNull(current)) {
            if (j.private) continue
            if (stillPrivate(j, partsOf(j))) { j.private = true; any = true }
        }
        // Both copies must follow privacy changes; a replacement may have outlived the history.
        fun privateDone(d: Done): Done = if (!d.private &&
            (d.video?.let { Store.isPrivateNow(it) } == true || d.original?.let { Store.isPrivateNow(it) } == true)) {
            any = true
            d.copy(private = true)
        } else d
        for (i in done.indices) {
            done[i] = privateDone(done[i])
        }
        for (i in pendingReplace.indices) pendingReplace[i] = privateDone(pendingReplace[i])
        return any
    }

    /** How many are being made or waiting. */
    fun active(): Int = waiting.size + (if (current != null) 1 else 0)

    /**
     * ✏ 🔒 A saved file renamed or moved (into the private area, or back to the gallery): its row in
     * ⬇ Jobs follows it, under its new name and place.
     */
    fun relocate(from: VideoRef, to: VideoRef, nowPrivate: Boolean) {
        var any = false
        // Waiting ones: made from the video where it is now (and private from now on if it went there).
        fun moved(v: VideoRef) = v.key == from.key || v.uri == from.uri
        // ⏱ The new place's listed length (a vault or gallery header) can be short of what a part
        // reaches, which a save took as the video's length (Store.mendLengths): never below that,
        // as Store.relocate keeps a saved timeline's copies, or the job's check refuses it here.
        fun follow(parts: List<EditPart>?) = parts?.map { p ->
            if (!moved(p.video)) return@map p
            val reach = maxOf(p.end, p.clipCaptions.maxOfOrNull { it.sourceEndMs } ?: 0L)
            p.copy(video = if (to.durationMs in 1 until reach) to.copy(durationMs = reach) else to)
        }
        for (j in waiting) {
            val accepted = j.render
            if (j.grid?.any { moved(it.video) } != true && j.source?.any { moved(it.video) } != true && j.original?.let(::moved) != true && accepted?.edit?.parts?.any { moved(it.video) } != true) continue
            j.grid = follow(j.grid)
            j.source = follow(j.source)
            if (accepted != null) {
                // This callback is the app's explicit byte-preserving rename/move path.
                j.render = accepted.withSourceReferences(follow(accepted.edit.parts)!!)
                j.parts = j.render!!.edit.parts
            }
            if (j.original?.let(::moved) == true) j.original = to
            if (nowPrivate) j.private = true
            any = true
        }
        // The one being made: its inputs are in use as they are, but what was saved for the video it's
        // made from is now under the new reference (its clips and history go with the new file from there).
        current?.let { j -> if (j.original?.let(::moved) == true) { j.original = to; any = true } }
        fun followDone(value: Done): Done {
            var d = value
            // The video it was made from, wherever its own file is: ↩ Replace the original deletes it where it is now.
            if (d.original?.let(::moved) == true) {
                d = d.copy(original = to, private = d.private || nowPrivate)
                any = true
            }
            if (d.video?.let(::moved) == true) {
                d = d.copy(video = to, name = to.name.substringBeforeLast('.'), private = nowPrivate)
                any = true
            }
            return d
        }
        for (i in done.indices) done[i] = followDone(done[i])
        for (i in pendingReplace.indices) pendingReplace[i] = followDone(pendingReplace[i])
        if (any) changed()
    }

    /** ⬇ Jobs → Clear the finished list. */
    fun clearHistory() { done.clear(); changed() }

    /** 🧹 ⬇ Jobs: only the ones that didn't save (cancelled or failed) go; the saved ones stay listed. */
    fun clearUnsaved() { done.removeAll { it.error != null }; changed() }

    /** ⏹ Cancel all: the waiting ones, then the one being made. */
    fun cancelAll(context: Context) {
        val ids = waiting.map { it.editId } + listOfNotNull(current?.editId)
        ids.forEach { cancel(context, it) }
    }
    private val listeners = LinkedHashSet<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    internal fun changed() = listeners.toList().forEach { it() }

    /** The export of this edit, being made or waiting. */
    fun job(editId: String): Job? = current?.takeIf { it.editId == editId } ?: waiting.firstOrNull { it.editId == editId }

    fun isWaiting(editId: String) = waiting.any { it.editId == editId }

    fun saveNext(editId: String, privateScreen: Boolean) {
        val job = waiting.firstOrNull { it.editId == editId } ?: return
        if (job.private && (!privateScreen || !app.videobrowser.player.data.Privacy.unlocked || app.videobrowser.player.data.Privacy.decoy)) return
        waiting.remove(job)
        waiting.addFirst(job)
        changed()
    }

    internal fun next(): Job? = if (paused) null else waiting.removeFirstOrNull()

    /** Pause between files: the current export finishes, and waiting jobs keep their order. */
    @Volatile var paused = false
        private set

    fun pause() { paused = true; changed() }

    fun resume(context: Context) {
        paused = false
        changed()
        if (waiting.isNotEmpty() && current == null)
            ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java).setAction(ExportService.ACTION_START))
    }

    /** One place earlier, with the same private-screen check as Save next. */
    fun moveUp(editId: String, privateScreen: Boolean = false) {
        val i = waiting.indexOfFirst { it.editId == editId }
        if (i <= 0) return
        val job = waiting[i]
        if (job.private && (!privateScreen || !app.videobrowser.player.data.Privacy.unlocked || app.videobrowser.player.data.Privacy.decoy)) return
        waiting.removeAt(i)
        waiting.add(i - 1, job)
        changed()
    }

    /**
     * Whether a job's video must be saved privately: if it was when asked for, or if any video in
     * the [parts] it is made from has been hidden since, even one renamed or moved meanwhile (it
     * never becomes public on its own).
     */
    fun stillPrivate(job: Job, parts: List<EditPart>): Boolean =
        job.private || parts.any { Store.isPrivateNow(it.video) || Store.isPrivateUri(it.video.uri) } ||
            job.render?.edit?.layers?.music?.takeIf { it.isNotBlank() }?.let(Store::isPrivateUri) == true

    /** Freezing editing choices never grants continuing access after a private lock. */
    internal fun authorizationError(job: Job, context: Context): String? {
        val parts = partsOf(job)
        val privateInput = stillPrivate(job, parts) || parts.any { VideoFiles.isPrivateFile(context, it.video.uri) } ||
            job.render?.edit?.layers?.music?.takeIf { it.isNotBlank() }?.let { VideoFiles.isPrivateFile(context, it) } == true
        if (privateInput) job.private = true
        return if (privateInput && (!Privacy.unlocked || Privacy.decoy))
            "Unlock the private area and queue this export again." else onlyOnPc(parts)
    }

    /**
     * 🖥 Why nothing can be saved from [parts]: one of their videos is kept only on the PC
     * (never named: a notification can say this). Null when none is.
     */
    fun onlyOnPc(parts: List<EditPart>): String? =
        if (parts.any { it.video.isStored }) "This uses a video that is only on your PC. Bring it back to the phone, then save." else null

    /** Saves [e] as a video file (or a GIF), after any already waiting, in the background with a notification. */
    fun start(context: Context, e: Edit, options: ExportPlan.Options = ExportPlan.Options()): Boolean {
        if (job(e.id) != null) return false
        // ⏱ A saved edit is already so; one not saved (or saved before 4.20.1) gets its videos' lengths brought up to date.
        val captured = runCatching { AcceptedRender.capture(Store.mendLengths(e)) }.getOrElse {
            android.widget.Toast.makeText(context, "Cannot queue this edit: ${it.message}", android.widget.Toast.LENGTH_LONG).show()
            return false
        }
        val queued = Job(e.id, e.name, Store.isPrivateEdit(e), options).apply {
            render = captured
            parts = captured.edit.parts
        }
        val problem = authorizationError(queued, context) ?: when {
            e.parts.isEmpty() -> "Add a clip before exporting."
            options.gif && e.hasLayers -> "Choose MP4 to include titles, captions and music."
            else -> null
        }
        if (problem != null) {
            android.widget.Toast.makeText(context, problem, android.widget.Toast.LENGTH_LONG).show()
            return false
        }
        waiting.addLast(queued)
        changed()
        ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java).setAction(ExportService.ACTION_START))
        return true
    }

    /** 🧩 Saves 2–4 videos side by side as one ([parts], playing at once), with [sound]'s sound. */
    fun startGrid(context: Context, name: String, parts: List<EditPart>, sound: Int, private: Boolean): Job {
        val job = Job("grid-" + Store.newEditId(), name, private || parts.any { Store.isPrivateNow(it.video) }, ExportPlan.Options(), grid = parts, sound = sound)
        job.parts = parts
        waiting.addLast(job)
        changed()
        ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java).setAction(ExportService.ACTION_START))
        return job
    }

    /**
     * 🗜 🔄 ✂ Makes a new file of [original]: from [part] of it, smaller ([Made.SHRINK], at [options]),
     * turned [turn] degrees ([Made.TURN], copied as it is) or trimmed ([Made.TRIM], copied as it is).
     */
    fun startFile(context: Context, made: Made, name: String, original: VideoRef, part: EditPart, options: ExportPlan.Options = ExportPlan.Options(), turn: Int = 0): Job =
        startFile(context, made, name, original, listOf(part), options, turn)

    /** As above, from several [parts] of [original] one after another ([Made.CUT]: a stretch taken out). [replace]: the original goes once it's saved. */
    fun startFile(context: Context, made: Made, name: String, original: VideoRef, parts: List<EditPart>, options: ExportPlan.Options = ExportPlan.Options(), turn: Int = 0, replace: Boolean = false): Job {
        val job = Job("file-" + Store.newEditId(), name, Store.isPrivateNow(original), options, made = made, source = parts, original = original.takeUnless { made == Made.SPLIT }, turn = turn)
        job.parts = parts
        if (replace) autoReplace += job.editId
        waiting.addLast(job)
        changed()
        ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java).setAction(ExportService.ACTION_START))
        return job
    }

    /** Stops the export of this edit (or takes it off the waiting list). */
    /** ✏ ⬇ Jobs: a new name for the file a waiting (or running) job will save. False if it's done already or the name is blank. */
    fun rename(editId: String, name: String): Boolean {
        val n = name.trim().takeIf { it.isNotEmpty() } ?: return false
        val j = (waiting + listOfNotNull(current)).firstOrNull { it.editId == editId } ?: return false
        // Its file is being copied in under the old name already: it keeps that.
        if (j.named) return false
        j.name = n
        changed()
        return true
    }

    /**
     * 🧩 ⬇ Jobs: what a job will be made from, in order: its grid or video part, the parts it has
     * started with, or its accepted edit snapshot. The Store fallback covers legacy in-memory
     * jobs constructed before snapshot capture; new ordinary jobs always carry [Job.render].
     */
    fun partsOf(j: Job): List<EditPart> = j.grid ?: j.source ?: j.render?.edit?.parts ?: j.parts.takeIf { it.isNotEmpty() } ?: Store.edit(j.editId)?.parts.orEmpty()

    fun cancel(context: Context, editId: String) {
        if (waiting.removeAll { it.editId == editId }) changed()
        // Names the attempt: if it finishes and the next starts before this arrives, the next one goes on.
        current?.takeIf { it.editId == editId }?.let { job ->
            context.startService(Intent(context, ExportService::class.java).setAction(ExportService.ACTION_CANCEL).putExtra(ExportService.EXTRA_JOB, job.madeName))
        }
    }

    /** For tests. */
    fun resetForTest() {
        waiting.clear()
        current = null
        last = null
        done.clear()
        autoReplace.clear()
        takeName.clear()
        pendingReplace.clear()
        paused = false
        swapListeners.clear()
        listeners.clear()
    }
}
