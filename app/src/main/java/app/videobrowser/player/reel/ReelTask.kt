package app.videobrowser.player.reel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.R
import app.videobrowser.player.catalog.Taste
import app.videobrowser.player.catalog.TasteMath
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.jobs.Need
import app.videobrowser.player.jobs.NightState
import app.videobrowser.player.jobs.NightTask
import app.videobrowser.player.player.ClipNames
import app.videobrowser.player.suggest.SuggestMath
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ⚙ 🎵 Weekly reel: on or off, its song and its length. In the app's settings, so ⚙ Reset to defaults can take [KEYS] with the others. */
object ReelSettings {
    private const val ON = "reelOn"
    private const val SONG = "reelSong"
    private const val SONG_NAME = "reelSongName"
    private const val LENGTH = "reelLength"
    /** The Monday of the last week a reel was made for. Not a setting: a reset must not make the same week's again. */
    private const val DONE = "reelWeek"
    val KEYS = listOf(ON, SONG, SONG_NAME, LENGTH)

    /** What there is to choose from, in ms; [WHOLE]: as long as the song. */
    const val WHOLE = Long.MAX_VALUE
    val lengths = listOf("30 s" to 30_000L, "60 s" to 60_000L, "90 s" to 90_000L, "The whole song" to WHOLE)

    private fun prefs(c: Context) = c.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    /** On, and with a song to cut to. */
    fun on(c: Context): Boolean = song(c).isNotEmpty() && prefs(c).getBoolean(ON, false)
    fun setOn(c: Context, on: Boolean) { prefs(c).edit().putBoolean(ON, on && song(c).isNotEmpty()).apply() }
    fun song(c: Context): String = prefs(c).getString(SONG, "").orEmpty()
    fun songName(c: Context): String = prefs(c).getString(SONG_NAME, "").orEmpty()

    /** A song picked: the weekly reel is on from now. */
    fun setSong(c: Context, uri: String, name: String) {
        prefs(c).edit().putString(SONG, uri).putString(SONG_NAME, name.take(80)).putBoolean(ON, true).apply()
        NightState.setStatus(c, ReelTask.id, null)
    }

    fun length(c: Context): Long = prefs(c).getLong(LENGTH, 60_000L).takeIf { l -> lengths.any { it.second == l } } ?: 60_000L
    fun setLength(c: Context, ms: Long) { if (lengths.any { it.second == ms }) prefs(c).edit().putLong(LENGTH, ms).apply() }

    internal fun done(c: Context): String = prefs(c).getString(DONE, "").orEmpty()
    internal fun setDone(c: Context, week: LocalDate) { prefs(c).edit().putString(DONE, week.toString()).apply() }

    /** What Settings says under the row. Never a count of clips, and nothing of the private area. */
    fun hint(c: Context): String = when {
        song(c).isEmpty() -> "On Sunday night, your best clips of the week cut to the beat of a song you pick. Off until you pick one."
        !on(c) -> "Off."
        else -> "On Sunday night while charging: ${lengths.first { it.second == length(c) }.first}, to ${songName(c).ifBlank { "your song" }}."
    } + (NightState.status(c, ReelTask.id)?.takeIf { on(c) }?.let { " Last time: $it." } ?: "")
}

/**
 * 💾 Makes a reel from clips and a listened-to song, and saves it as an ordinary edit. The clips
 * are only read. Everything is looked at again as it is saved, in one go with the Store: a clip
 * deleted, a video hidden, unhidden or gone while the song was being listened to is left out.
 */
object ReelMaker {
    /** A clip chosen earlier: what was known of it then. [private]: its video was in the private area. */
    class Chosen(val key: String, val clipId: String, val private: Boolean, val taste: Double = 0.5, val best: Long? = null)

    sealed interface Outcome {
        class Made(val edit: Edit, val private: Boolean, val steady: Boolean) : Outcome
        /** Too few clips (or none long enough for two beats, or too short a song): nothing saved. */
        data object TooFew : Outcome
        /** An edit with that id is there already: left as it is. */
        data object Taken : Outcome
        /** The private area locked meanwhile: nothing saved, nothing to say. */
        data object Locked : Outcome
        /** The Store refused it; [why] names nothing. */
        class Refused(val why: String) : Outcome
    }

    /** Can the file be read here? One kept only on the PC, a link and one that's gone can't. */
    @Volatile internal var readable: (Context, VideoRef) -> Boolean = ::isReadable
    private fun isReadable(c: Context, v: VideoRef): Boolean =
        v.onPhone && runCatching { c.contentResolver.openFileDescriptor(Uri.parse(v.uri), "r")?.use { true } }.getOrNull() == true

    /** The song's own address must name nothing private, as an edit that everyone sees would hold it. */
    fun songAllowed(c: Context, song: String): Boolean =
        song.startsWith("content://") && !Store.isPrivateUri(song) && runCatching { !VideoFiles.isPrivateFile(c, song) }.getOrDefault(false)

    /**
     * [chosen] without those whose file can't be read here, ending early once [stop] is true. Off the
     * main thread: it opens them. [fetch]: also those another app may have to download first.
     */
    fun onPhone(c: Context, chosen: List<Chosen>, fetch: Boolean = true, stop: () -> Boolean): List<Chosen> {
        val can = HashMap<String, Boolean>()
        return chosen.filter { k ->
            !stop() && can.getOrPut(k.key) {
                val v = Store.get(k.key)?.ref ?: return@getOrPut false
                when {
                    !v.onPhone -> false
                    !Waiting.mayDownload(c, v.uri) -> readable(c, v)
                    !fetch -> false
                    else -> runCatching { Waiting.run(v.uri, stop) { readable(c, v) } }.getOrNull() == true
                }
            }
        }
    }

    /**
     * Saves the reel under [id]. [privateToo]: asked for inside the REAL private area; without it no
     * private clip is ever used. [min]: fewer parts than this is no reel.
     */
    fun save(c: Context, chosen: List<Chosen>, track: BeatMath.Track, limitMs: Long, song: String, id: String, name: String, privateToo: Boolean, min: Int = 1): Outcome {
        if (chosen.any { it.private } && !(privateToo && Privacy.unlocked && !Privacy.decoy)) return Outcome.Locked
        return Store.batch {
            // Looked at in the same go as the save: a backup restored meanwhile may have brought it back.
            if (Store.edit(id) != null) return@batch Outcome.Taken
            val picks = chosen.mapNotNull { k ->
                val r = Store.get(k.key) ?: return@mapNotNull null
                val clip = Store.clips(k.key).firstOrNull { it.id == k.clipId } ?: return@mapNotNull null
                // A public clip whose video was hidden since must not go in a public reel, and one
                // whose video left the private area must not make a private reel public.
                val hidden = Store.isPrivate(k.key) || Store.isPrivateNow(r.ref)
                if (hidden != k.private || Store.inBin(k.key) || !r.ref.onPhone) return@mapNotNull null
                ReelMath.Pick(r.ref, clip, k.taste, k.best)
            }
            val limit = minOf(limitMs, track.durationMs)
            val parts = ReelMath.plan(picks, ReelMath.grid(track), limit)
            if (parts.isEmpty() || parts.size < min) return@batch Outcome.TooFew
            val e = ReelMath.edit(id, name, parts, song)
            if (!Store.isPrivateEdit(e) && !songAllowed(c, song)) return@batch Outcome.Refused(AudioDecode.UNUSABLE)
            when (val r = Store.trySaveEdit(e)) {
                is Store.SaveEditResult.Saved -> Outcome.Made(r.edit, Store.isPrivateEdit(r.edit), track.steady)
                is Store.SaveEditResult.Rejected -> Outcome.Refused(r.problem.reason)
            }
        }
    }

    /** Said of a reel made from a song with no steady beat. */
    const val NO_BEAT = "No clear beat; cut every 2 s"

    internal fun resetForTest() { readable = ::isReadable }
}

/**
 * 🌙 The week's reel (docs/ROADMAP-5.md §11): on Sunday night, the best clips made or played in the
 * last 7 days, cut to the beat of the owner's song, as a new edit in 🧩 Timeline. Public clips only,
 * whatever the private area holds; the notification names nothing.
 */
object ReelTask : NightTask {
    override val id = "reel"
    override val needs = setOf(Need.CHARGING, Need.IDLE)

    /** Fewer clips than this in a week: no reel, and no word of it. */
    const val MIN_CLIPS = 3
    const val STARS = 4
    /** Said when the song comes from an app that may have to download it, and the phone is on mobile data. */
    const val WAITS = "This song may have to be downloaded; waiting for Wi-Fi"
    private const val WEEK_MS = 7 * 24 * 60 * 60_000L
    private const val CHANNEL = "weekly_reel"
    internal const val NOTE = 39431

    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    @Volatile internal var zone: () -> ZoneId = ZoneId::systemDefault

    private fun week(now: Long): LocalDate? = ReelMath.week(Instant.ofEpochMilli(now).atZone(zone()).toLocalDateTime())

    override fun due(c: Context, now: Long): Boolean {
        if (!ReelSettings.on(c) || !Store.loaded) return false
        val w = week(now) ?: return false
        return ReelSettings.done(c) != w.toString()
    }

    override fun run(c: Context, stop: () -> Boolean): Boolean {
        val now = clock()
        if (!due(c, now)) return false
        val week = week(now) ?: return false
        val editId = "reel-$week"
        if (Store.edit(editId) != null) { ReelSettings.setDone(c, week); return false }
        // Nobody is asked at night: nothing is downloaded over mobile data.
        val fetch = !Waiting.metered(c)
        val chosen = ReelMaker.onPhone(c, onMain(stop) { choose(c, now) } ?: return stop(), fetch, stop)
        if (stop()) return true
        if (chosen.size < MIN_CLIPS) return false
        val song = ReelSettings.song(c)
        if (!fetch && Waiting.mayDownload(c, song)) { NightState.setStatus(c, id, WAITS); return false }
        val track = when (val a = if (ReelMaker.songAllowed(c, song)) AudioDecode.track(c, song, keep = true, stop) else AudioDecode.Answer.Unusable) {
            is AudioDecode.Answer.Found -> a.track
            // It waits: the next run tries again, as does next week's.
            AudioDecode.Answer.Unusable -> { NightState.setStatus(c, id, AudioDecode.UNUSABLE); return false }
            AudioDecode.Answer.Stopped -> return true
        }
        if (stop()) return true
        // Turned off, or another song picked, while this one was listened to.
        if (!ReelSettings.on(c) || ReelSettings.song(c) != song) return false
        val made = ReelMaker.save(c, chosen, track, ReelSettings.length(c), song, editId, ReelMath.weekName(week), privateToo = false, min = MIN_CLIPS)
        if (made is ReelMaker.Outcome.Taken) { ReelSettings.setDone(c, week); return false }
        if (made !is ReelMaker.Outcome.Made) return false
        ReelSettings.setDone(c, week)
        NightState.setStatus(c, id, if (made.steady) null else ReelMaker.NO_BEAT)
        tell(c, made.edit.id)
        return false
    }

    /** The week's public clips with 4 stars or more, or in a stretch given 👍, the best first. On the main thread ([Taste] lives there). */
    internal fun choose(c: Context, now: Long): List<ReelMaker.Chosen> {
        val since = now - WEEK_MS
        val hidden = Store.privateIndex()
        val ups = Taste.verdicts().filter { it.up }.groupBy({ it.key }, { it.startMs..it.endMs })
        val taste = Taster(c)
        val picks = Store.all(Store.Viewer(private = false, decoy = false)).filter { r ->
            r.ref.onPhone && !r.ref.uri.startsWith("android.resource:") && !hidden.isPrivate(r.ref.key) && !hidden.isPrivateNow(r.ref) &&
                !hidden.inBin(r.ref.key) && !(r.ref.folder.isNotEmpty() && r.ref.folder in Prefs.hiddenFolders)
        }.flatMap { r ->
            Store.clips(r.ref.key).filter {
                it.on && it.name != ClipNames.MAIN && (it.rating >= STARS || ReelMath.liked(it, ups[r.ref.key].orEmpty())) &&
                    (it.created >= since || r.last >= since)
            }.map { clip -> taste.pick(r.ref, clip) }
        }
        return ReelMath.distinct(ReelMath.ranked(picks)).map { ReelMaker.Chosen(it.video.key, it.clip.id, private = false, it.taste, it.best) }
    }

    /** How much the owner likes what's in a clip, as far as 🔎 looked through its video. Public videos only. Main thread. */
    internal class Taster(private val c: Context) {
        private val evidence = Taste.evidence(c)
        private val choices = Taste.choices()

        fun pick(ref: VideoRef, clip: app.videobrowser.player.data.Clip): ReelMath.Pick {
            val s = if (Store.isPrivate(ref.key)) null else Taste.scenesOf(c, ref)
            s ?: return ReelMath.Pick(ref, clip)
            fun liking(i: Int) = SuggestMath.liking(evidence[TasteMath.SCENES[i]] ?: TasteMath.Evidence(), choices[TasteMath.SCENES[i]] ?: TasteMath.Choice.LEARN)
            val ms = TasteMath.tally(s.looks, s.scenes, s.stepMs, clip.start, clip.end)
            val total = ms.sum()
            val taste = if (total <= 0) 0.5 else ms.indices.sumOf { liking(it) * ms[it] } / total
            return ReelMath.Pick(ref, clip, taste, ReelMath.bestMoment(clip.start, clip.end, s.looks.map { it.atMs }, s.scenes.map { liking(it.ordinal) }))
        }
    }

    /** "Your week's reel is ready": the same words whatever is in it. A tap opens it in 🧩 Timeline. */
    private fun tell(c: Context, editId: String) {
        runCatching {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Weekly reel", NotificationManager.IMPORTANCE_LOW).apply {
                description = "When your week's reel is ready"
            })
            val open = PendingIntent.getActivity(c, NOTE, TimelineActivity.intent(c, private = false, editId = editId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(NOTE, Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_play)
                .setContentTitle("Your week's reel is ready").setContentText("Tap to open it in Timeline.")
                .setContentIntent(open).setAutoCancel(true).build())
        }
    }

    /** [f]'s answer from the main thread; null when stopped before it came, or when it failed. */
    private fun <T : Any> onMain(stop: () -> Boolean, f: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(f).getOrNull()
        val told = CountDownLatch(1)
        var out: T? = null
        Handler(Looper.getMainLooper()).post { out = runCatching(f).getOrNull(); told.countDown() }
        while (!told.await(100, TimeUnit.MILLISECONDS)) if (stop()) return null
        return out
    }

    internal fun resetForTest() { clock = System::currentTimeMillis; zone = ZoneId::systemDefault; AudioDecode.listen = null; Waiting.resetForTest(); ReelMaker.resetForTest() }
}
