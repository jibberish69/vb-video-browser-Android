package app.videobrowser.player.edits

import app.videobrowser.player.pc.PcLinks
import app.videobrowser.player.util.Format
import app.videobrowser.player.player.ClipNames
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportResult
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.PrivatePictures
import app.videobrowser.player.player.ExportPlan
import app.videobrowser.player.player.Frames
import app.videobrowser.player.player.LookMath
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.PrivateActivity
import app.videobrowser.player.util.CrashLog
import java.io.File

/**
 * ⬇ Saves edits as video files, one at a time, in the foreground: a notification shows how far
 * it has got (with Cancel), and it carries on while you use other apps. A private edit's
 * notification doesn't name it, and isn't shown on the lock screen.
 */
@OptIn(UnstableApi::class)
class ExportService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var exporter: Maker? = null
    private var wake: PowerManager.WakeLock? = null
    /** A job is being prepared, made or saved. */
    private var working = false

    private val tick = object : Runnable {
        override fun run() {
            val job = Exports.current ?: return
            val p = exporter?.progress() ?: -1
            // A video in it hidden meanwhile: the notification stops naming it at once.
            if (Exports.refreshPrivacy()) post(NOTE_PROGRESS, progressNote(job))
            Exports.authorizationError(job, this@ExportService)?.let { rejectAccess(job, it); return }
            if (p != job.progress) {
                job.progress = p
                Exports.changed()
                post(NOTE_PROGRESS, progressNote(job))
            }
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Store.init(this)
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Saving edits as videos", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress and results of ⬇ Save as a video file"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }
        // Files of attempts that never finished (VB Player was closed while making them).
        if (Exports.current == null) madeFiles(this).forEach { it.delete() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // In the foreground at once: Android requires it within seconds of being asked to start.
        val type = when {
            Build.VERSION.SDK_INT >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        // Straight to Android: AndroidX's helper (core 1.13) drops the types newer than Android 14, so
        // "media processing" reached Android 15 and later as no type at all, which they refuse.
        val note = progressNote(Exports.current)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_PROGRESS, note, type) else startForeground(NOTE_PROGRESS, note)
        if (intent?.action == ACTION_CANCEL) cancelCurrent(intent.getStringExtra(EXTRA_JOB))
        if (!working) startNext()
        return START_NOT_STICKY
    }

    private fun startNext() {
        val job = Exports.next()
        if (job == null) {
            stopAll()
            return
        }
        // 🧩 A grid isn't an edit: what it's made of came with it. ✂ Nor is a file made from the clip
        // tools (Keep the Main part for good, Trim the file to a clip, a cut From the file, Split, a
        // batch trim): its parts carry the tile's or library's own copy of the video, whose listed
        // length can be a little short of what the player plays. Brought up to date as a save would
        // (Store.mendLengths) before the check, so B at the player's end is no reason to refuse it.
        val saved = (job.grid ?: job.source)?.let { Store.mendLengths(app.videobrowser.player.data.Edit(job.editId, job.name, it, loop = false)) }
            ?: job.render?.edit ?: Store.edit(job.editId)
        if (saved == null) {
            finish(job, null, "the edit was deleted")
            return
        }
        // 🔄 Turned for good copies the whole original file: no timeline to check (a very short video, or one
        // whose length isn't known yet, turns as well as any).
        val wholeFile = job.made == Exports.Made.TURN && job.original != null
        val accepted = if (wholeFile) null else runCatching { job.render ?: AcceptedRender.capture(saved) }.getOrElse {
            finish(job, null, "the edit could not be prepared: ${it.message}")
            return
        }
        if (saved.parts.isEmpty()) { finish(job, null, "the timeline has no clips"); return }
        if (job.grid == null && job.source == null && accepted != null) job.render = accepted
        // A video in it may have been hidden while it waited: then it's saved privately. What it's
        // made from stays with it, for that check while it's made (the edit may be deleted meanwhile).
        job.parts = saved.parts
        job.private = Exports.stillPrivate(job, saved.parts)
        Exports.authorizationError(job, this)?.let { finish(job, null, it); return }
        working = true
        Exports.current = job
        Exports.changed()
        holdWake()
        post(NOTE_PROGRESS, progressNote(job))
        val app = applicationContext
        if (accepted == null) {
            val c = Copier(app)
            exporter = c
            val out = madeFile(job)
            c.startTurned(job.original!!, job.turn, out, object : Exporter.Listener {
                override fun onDone(result: ExportResult) = save(job, saved.parts, out, result)
                override fun onError(message: String) = finish(job, null, message)
            })
            // Its progress, and the privacy and access checks while it copies, as for any other job.
            main.removeCallbacks(tick)
            main.post(tick)
            return
        }
        // The first part's picture decides the file's size. Reading it can take a moment (a link to the PC).
        Thread {
            val prepared = runCatching {
            // 🖥 A PC video's link may have run out while the job waited: renewed first.
            val renewed = accepted.withSourceReferences(PcLinks.renewParts(app, accepted.edit.parts))
            val edit = renewed.edit
            val first = edit.parts.first().video
            val filmed = Exporter.shownSize(app, first.uri).takeIf { it.first > 0 } ?: (first.width to first.height)
            // 🖼 As VB Player shows it (its shape forced, turned).
            val shown = LookMath.shownSize(filmed.first, filmed.second, renewed.looks[first.key] ?: Look())
            val o = job.options
            val size = ExportPlan.outputSize(shown.first, shown.second, o)
            // ⬇ Same as source: copied as it is if it can be (the files are read for that here, off the main thread).
            // ✂ Not a stretch cut out for good: joined copies start at keyframes, which would put some of what
            // was removed back (and the original is replaced). That one is made anew, exact to the cut.
            val copy = if (!edit.hasLayers && job.grid == null && !o.gif && o.quality == ExportPlan.SOURCE && job.made != Exports.Made.CUT) Copier.plan(app, edit.parts, edit.fadeMs, renewed.looks) else null
            Triple(renewed, size, copy)
            }
            main.post {
                if (Exports.current !== job) return@post // cancelled meanwhile
                val (renewed, size, copy) = prepared.getOrElse {
                    finish(job, null, "the sources could not be prepared: ${it.message ?: "unreadable source"}")
                    return@post
                }
                val edit = renewed.edit
                if (job.grid == null && job.source == null) job.render = renewed
                job.parts = edit.parts
                Exports.authorizationError(job, this)?.let { rejectAccess(job, it); return@post }
                val o = job.options
                val out = madeFile(job)
                when {
                    job.grid != null -> {
                        val g = GridMaker(app)
                        exporter = g
                        g.start(edit.parts, job.sound, out, object : Exporter.Listener {
                            override fun onDone(result: ExportResult) = save(job, edit.parts, out, result)
                            override fun onError(message: String) = finish(job, null, message)
                        })
                    }
                    o.gif && edit.hasLayers -> finish(job, null, "Choose MP4 to include titles, captions and music")
                    o.gif -> {
                        val g = GifMaker(app)
                        exporter = g
                        g.start(edit, size, o.quality, out, object : GifMaker.Listener {
                            override fun onDone() = saveGif(job, edit.parts, out)
                            override fun onError(message: String) = finish(job, null, message)
                        })
                    }
                    copy?.ok == true -> {
                        val c = Copier(app)
                        exporter = c
                        c.start(copy, out, object : Exporter.Listener {
                            override fun onDone(result: ExportResult) = save(job, edit.parts, out, result)
                            override fun onError(message: String) {
                                // This phone couldn't join them as they are: made anew at the videos' own size and quality.
                                if (Exports.current !== job || exporter !== c) return
                                CrashLog.note("export: copy failed ($message), making it anew")
                                make(job, renewed, size, out)
                            }
                        })
                    }
                    else -> make(job, renewed, size, out)
                }
                main.removeCallbacks(tick)
                main.post(tick)
            }
        }.start()
    }

    /** Makes the picture and sound anew ([Exporter]): at the chosen quality, or the videos' own ([ExportPlan.SOURCE]). */
    private fun make(job: Exports.Job, accepted: AcceptedRender, size: Pair<Int, Int>, out: File) {
        val e = accepted.edit
        val o = job.options
        val bitrate = if (o.quality == ExportPlan.SOURCE) ExportPlan.sourceBitrate(e.parts.map { it.video }.distinctBy { it.uri }, size.first, size.second)
        else ExportPlan.videoBitrate(size.first, size.second, o.quality)
        val ex = Exporter(applicationContext)
        exporter = ex
        runCatching { ex.start(accepted, size, out, object : Exporter.Listener {
            // ⏱ The parts as the file was made: one that ran past its file's real end ends there,
            // so the new file's clips, marks and "Cut down to" go by what it holds.
            override fun onDone(result: ExportResult) = save(job, ex.made?.edit?.parts ?: e.parts, out, result)
            override fun onError(message: String) = finish(job, null, message)
        }, bitrate = bitrate) }.onFailure {
            ex.cancel()
            out.delete()
            finish(job, null, "the video could not be prepared: ${it.message}")
        }
    }

    private fun madeFile(job: Exports.Job) = File(cacheDir, job.madeName)

    /** Puts the made file in its place: Movies/VB Player, or (private) VB Player's own storage. */
    private fun save(job: Exports.Job, parts: List<app.videobrowser.player.data.EditPart>, made: File, r: ExportResult) {
        if (job.cancelled) { made.delete(); return }
        Exports.authorizationError(job, this)?.let { rejectAccess(job, it); return }
        main.removeCallbacks(tick)
        exporter = null
        // Or hidden while it was being made: still saved privately, never published.
        job.private = Exports.stillPrivate(job, parts)
        val app = applicationContext
        // ✏ Its name is fixed from here (Jobs stops offering to rename it).
        job.named = true
        main.post { Exports.changed() }
        Thread {
            // A copied file's result may not carry its size: read from the file then.
            val (w, h) = if (r.width > 0 && r.height > 0) r.width to r.height else Exporter.shownSize(app, android.net.Uri.fromFile(made).toString())
            val saved = runCatching {
                val name = ExportPlan.fileName(job.name)
                if (job.private) VideoFiles.keepPrivate(app, made, name, r.durationMs, w, h)
                else try {
                    VideoFiles.publish(
                        app, made, name, r.durationMs, w, h,
                        staysPrivate = { Exports.stillPrivate(job, parts) }, cancelled = { job.cancelled },
                    )
                } catch (_: VideoFiles.BecamePrivate) {
                    // A video in it was hidden while the file was being copied out: it stays in VB Player.
                    job.private = true
                    VideoFiles.keepPrivate(app, made, name, r.durationMs, w, h)
                }
            }
            main.post {
                val accessError = Exports.authorizationError(job, this)
                if (job.cancelled || accessError != null) {
                    // Cancelled while it was being put in place: take it back out again.
                    made.delete()
                    saved.getOrNull()?.let { ref -> Thread { VideoFiles.remove(app, ref) }.start() }
                    if (!job.cancelled && accessError != null) rejectAccess(job, accessError)
                    return@post
                }
                saved.onSuccess { ref ->
                    // A private one belongs to the private area, so it never shows anywhere else.
                    if (job.private) Store.setPrivate(listOf(ref), true)
                    // 🗜 🔄 ✂ Its clips, marks and history go with the new file (a trimmed one's moved to its new start).
                    job.original?.takeUnless { job.made == Exports.Made.SPLIT }?.let { o ->
                        val part = parts.firstOrNull()
                        val f = Format
                        val what = when (job.made) {
                            Exports.Made.TRIM -> part?.let { "✂ Trimmed to ${f.dur(it.start)}–${f.dur(it.end)} of “${o.name}”" }
                            Exports.Made.CUT -> "✂ Cut down from ${f.dur(o.durationMs)} to ${f.dur(parts.sumOf { it.end - it.start })} (${parts.size} part${if (parts.size == 1) "" else "s"} kept)"
                            Exports.Made.TURN -> "🔄 Turned ${job.turn}°"
                            Exports.Made.SHRINK -> "🗜 Made smaller: ${f.size(o.size)} → ${f.size(ref.size)}"
                            else -> null
                        }
                        // Made anew (not copied): the shape, turn and mirror VB Player showed are in the picture now.
                        val baked = r.videoConversionProcess == ExportResult.CONVERSION_PROCESS_TRANSCODED
                        if ((job.made == Exports.Made.TRIM || job.made == Exports.Made.CUT) && part != null) {
                            Store.carryOverKept(o, ref, parts.map { it.start..it.end }, baked = baked)
                            // ✂ It is its own main part now: no "Main part" clip.
                            Store.clips(ref.key).filter { it.name == ClipNames.MAIN }.forEach { Store.deleteClip(ref.key, it.id) }
                        } else Store.carryOver(o, ref, turned = job.made == Exports.Made.TURN, baked = baked && job.made != Exports.Made.TURN)
                        what?.let { Store.addLog(ref, it) }
                    }
                    finish(job, ref, null)
                }.onFailure {
                    made.delete()
                    finish(job, null, "the file couldn't be saved (${it.message ?: it.javaClass.simpleName})")
                }
            }
        }.start()
    }

    /**
     * 🖼 Puts a made GIF in its place: Pictures/VB Player, or (private) 📷 Pictures in the private
     * area. Like a video, it never shows in the gallery once a video in it is hidden.
     */
    private fun saveGif(job: Exports.Job, parts: List<app.videobrowser.player.data.EditPart>, made: File) {
        if (job.cancelled) { made.delete(); return }
        Exports.authorizationError(job, this)?.let { rejectAccess(job, it); return }
        main.removeCallbacks(tick)
        exporter = null
        job.private = Exports.stillPrivate(job, parts)
        val app = applicationContext
        // ✏ Its name is fixed from here, as a video's is (Jobs stops offering to rename it).
        job.named = true
        main.post { Exports.changed() }
        Thread {
            val name = ExportPlan.fileName(job.name).removeSuffix(".mp4") + ".gif"
            val saved: Result<Any> = runCatching {
                if (job.private) PrivatePictures.keep(app, made, name)
                else try {
                    Frames.saveFile(app, made, name, "image/gif", staysPrivate = { Exports.stillPrivate(job, parts) })
                } catch (_: Frames.BecamePrivate) {
                    job.private = true
                    PrivatePictures.keep(app, made, name)
                }
            }
            made.delete()
            main.post {
                val accessError = Exports.authorizationError(job, this)
                if (job.cancelled || accessError != null) {
                    // Cancelled while it was being put in place: take it back out again.
                    when (val v = saved.getOrNull()) {
                        is android.net.Uri -> Thread { Frames.remove(app, v) }.start()
                        is File -> v.delete()
                    }
                    if (!job.cancelled && accessError != null) rejectAccess(job, accessError)
                    return@post
                }
                saved.onSuccess { finish(job, null, null, gif = true) }
                    .onFailure { finish(job, null, "the GIF couldn't be saved (${it.message ?: it.javaClass.simpleName})") }
            }
        }.start()
    }

    private fun finish(job: Exports.Job, video: VideoRef?, error: String?, gif: Boolean = false) {
        // Cancelled while it was being put in place: the cancel already moved on to the next one.
        if (job.cancelled) return
        if (error != null) madeFile(job).delete()
        main.removeCallbacks(tick)
        exporter = null
        working = false
        if (Exports.current === job) Exports.current = null
        Exports.last = Exports.Done(job.editId, job.name, job.private, video, error, gif = gif, original = job.original, made = job.made, source = job.source)
        Exports.changed()
        done(job, video, error, gif)
        startNext()
    }

    private fun rejectAccess(job: Exports.Job, error: String) {
        if (job.cancelled) return
        job.cancelled = true
        exporter?.cancel()
        exporter = null
        main.removeCallbacks(tick)
        madeFile(job).delete()
        working = false
        if (Exports.current === job) Exports.current = null
        Exports.last = Exports.Done(job.editId, job.name, job.private, null, error)
        Exports.changed()
        done(job, null, error)
        startNext()
    }

    /** [attempt]: the job the cancel was meant for (another may have started since); null: whichever is being made. */
    private fun cancelCurrent(attempt: String?) {
        val job = Exports.current ?: return
        if (attempt != null && attempt != job.madeName) return
        job.cancelled = true
        exporter?.cancel()
        exporter = null
        main.removeCallbacks(tick)
        madeFile(job).delete()
        working = false
        Exports.current = null
        Exports.last = Exports.Done(job.editId, job.name, job.private, null, Exports.CANCELLED)
        Exports.changed()
    }

    private fun stopAll() {
        main.removeCallbacks(tick)
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Keeps the processor awake while making the file, even with the screen off. */
    private fun holdWake() {
        if (wake?.isHeld == true) return
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VBPlayer:export")
            .apply { acquire(3 * 60 * 60 * 1000L) }
    }

    /** Android 15 limits how long this kind of work may run each day: stop cleanly when told. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelCurrent(null)
        while (Exports.next() != null) Unit
        Exports.changed()
        stopAll()
    }

    override fun onTimeout(startId: Int) = onTimeout(startId, 0)

    override fun onDestroy() {
        main.removeCallbacks(tick)
        exporter?.cancel()
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    /* ---------- notifications ---------- */

    private fun post(id: Int, n: Notification) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        try {
            NotificationManagerCompat.from(this).notify(id, n)
        } catch (_: SecurityException) {
            // Notifications not allowed: the export still runs, and My edits shows how it's going.
        }
    }

    private fun pending(i: Intent, code: Int) =
        PendingIntent.getActivity(this, code, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Where tapping a notification goes: the edits list, or (private) the locked private area. */
    private fun openList(private: Boolean): Intent =
        if (private) Intent(this, PrivateActivity::class.java) else EditsActivity.intent(this)

    private fun progressNote(job: Exports.Job?): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, ExportService::class.java).setAction(ACTION_CANCEL).apply { job?.let { putExtra(EXTRA_JOB, it.madeName) } },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val p = job?.progress ?: -1
        val secret = job?.private == true && job.openThere == null
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cut)
            .setContentTitle(
                when {
                    // 🖥 From a PC's private area: nothing on the phone says so, whichever PIN it is under.
                    job == null || job.openThere != null -> "Saving edits as videos"
                    job.private -> "Saving a private video"
                    else -> "Saving “${job.name}” as a video"
                },
            )
            .setContentText(if (p >= 0) "$p %" else "Getting ready…")
            .setProgress(100, p.coerceAtLeast(0), p < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(if (secret) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pending(openList(secret), 2))
            .apply { if (job != null) addAction(0, "Cancel", cancel) }
            .build()
    }

    /** How it went, unless a PC's private area asked for it: that PC is told, and the phone says nothing. */
    private fun done(job: Exports.Job, video: VideoRef?, error: String?, gif: Boolean = false) {
        if (job.openThere == null) post(NOTE_DONE, doneNote(job, video, error, gif))
    }

    private fun doneNote(job: Exports.Job, video: VideoRef?, error: String?, gif: Boolean = false): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cut)
            .setAutoCancel(true)
            .setVisibility(if (job.private) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE)
        when {
            gif && error == null && job.private -> b.setContentTitle("Private GIF saved")
                .setContentText("It's in the private area, under 📷 Pictures")
                .setContentIntent(pending(openList(true), 3))
            gif && error == null -> b.setContentTitle("GIF saved: ${ExportPlan.fileName(job.name).removeSuffix(".mp4")}.gif")
                .setContentText("In Pictures/${Frames.FOLDER}, where the gallery and other apps see it")
                .setContentIntent(pending(JobsActivity.intent(this), 3))
            video == null -> b.setContentTitle(if (job.private) "A private video couldn't be saved" else "“${job.name}” couldn't be saved")
                .setContentText(error ?: "Something went wrong")
                .setStyle(NotificationCompat.BigTextStyle().bigText(error ?: "Something went wrong"))
                .setContentIntent(pending(openList(job.private), 3))
            job.private -> b.setContentTitle("Private video saved")
                .setContentText("It's in the private area, under Made in VB Player")
                .setContentIntent(pending(openList(true), 3))
            else -> b.setContentTitle("Saved: ${video.name}")
                .setContentText("In Movies/${VideoFiles.FOLDER}. Tap to play it.")
                .setContentIntent(pending(PlayerActivity.intent(this, listOf(video)), 3))
        }
        return b.build()
    }

    companion object {
        const val ACTION_START = "app.videobrowser.player.export.START"
        const val ACTION_CANCEL = "app.videobrowser.player.export.CANCEL"
        /** Which attempt a cancel is for ([Exports.Job.madeName]). */
        const val EXTRA_JOB = "job"
        private const val CHANNEL = "exports"
        private const val NOTE_PROGRESS = 41
        private const val NOTE_DONE = 42

        /** Files edits are being made in (see [Exports.Job.madeName]), or were left in. */
        internal fun madeFiles(context: android.content.Context): List<File> =
            context.cacheDir.listFiles { f -> f.name.startsWith("export-") && (f.name.endsWith(".mp4") || f.name.endsWith(".gif")) }?.toList().orEmpty()
    }
}
