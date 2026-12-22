package app.videobrowser.player.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.reel.AudioDecode
import app.videobrowser.player.reel.ReelMaker
import app.videobrowser.player.reel.ReelMath
import app.videobrowser.player.reel.ReelSettings
import app.videobrowser.player.reel.ReelTask
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🎵 **Beat reel from these** (docs/ROADMAP-5.md §11.1): asks for a length and a song, listens to
 * the song, and makes a reel of the picked clips, opened in 🧩 Timeline. Make one while the screen
 * is being created (it registers for the song picker's answer). [beforeSystemPrompt]: called just
 * before Android's picker covers the screen.
 *
 * With a hidden clip among them (only while the REAL private area is open) it makes a private edit:
 * the song is then remembered nowhere but in that edit, and nothing is done or said once the area is
 * locked. Clips everyone may see make a public one wherever they are picked, so 🎭 under the decoy PIN
 * all goes as in an empty area.
 */
class ReelDialog(private val activity: AppCompatActivity, private val beforeSystemPrompt: () -> Unit = {}) {
    /** [private]: a hidden clip is among them. */
    private class Request(val clips: List<ReelMaker.Chosen>, val lengthMs: Long, val private: Boolean) {
        /** The private area was locked (or opened with the decoy PIN) since. */
        val shut: Boolean get() = private && !isOpen()
    }
    /** Waiting for a song. */
    private var asked: Request? = null
    private var working: AtomicBoolean? = null
    /** Being made now, and its song: carried on when the screen is made again (turned, say). */
    private var making: Pair<Request, String>? = null
    private var back: Bundle? = null
    private var progress: AlertDialog? = null

    private val pick = activity.registerForActivityResult(SongFile()) { uri ->
        val r = asked ?: back?.let(::request)
        asked = null; back = null
        if (uri != null && r != null && !r.shut) take(activity, uri)?.let { make(r, it) }
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE) {
            making?.let { (r, song) -> bundle(r).apply { putString("song", song) } } ?: asked?.let(::bundle) ?: back ?: Bundle()
        }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                back = runCatching { activity.savedStateRegistry.consumeRestoredStateForKey(STATE) }.getOrNull()
            }
            override fun onStart(owner: LifecycleOwner) {
                val b = back ?: return
                val song = b.getString("song") ?: return
                back = null
                request(b)?.let { make(it, song) }
            }
            override fun onDestroy(owner: LifecycleOwner) { working?.set(true); progress?.dismiss(); progress = null }
        })
    }

    /** Starts with the picked [clips]. [private]: the screen shows the private area's clips (all of them, or with the others); without it no hidden clip is taken. */
    fun start(clips: List<ClipRef>, private: Boolean): AlertDialog? {
        if (working?.get() == false) return null
        val open = private && isOpen()
        val chosen = clips.mapNotNull { r ->
            val hidden = Store.isPrivateNow(r.video) || Store.isPrivate(r.video.key)
            if (hidden && !open) null else r to hidden
        }
        if (chosen.isEmpty()) { say(EMPTY); return null }
        // 🖥 A clip of a video kept only on the PC (or behind a link) has no file here to save from.
        val here = chosen.filter { it.first.video.onPhone }
        if (here.isEmpty()) { say("These videos aren't on this phone."); return null }
        val left = chosen.size - here.size
        // The best scene goes by what was learned from public videos, and only for them.
        val taste = if (here.all { it.second }) null else ReelTask.Taster(activity)
        val picks = here.map { (r, hidden) ->
            val p = if (hidden || taste == null) null else taste.pick(r.video, r.clip)
            ReelMaker.Chosen(r.video.key, r.clip.id, hidden, p?.taste ?: 0.5, p?.best)
        }
        val names = ReelSettings.lengths.map { it.first }.toTypedArray()
        var length = 1
        return shown(AlertDialog.Builder(activity)
            .setTitle("🎵 Beat reel from ${here.size} ${if (here.size == 1) "clip" else "clips"}" + if (left > 0) " ($left not on this phone)" else "")
            .setSingleChoiceItems(names, length) { _, i -> length = i }
            .setPositiveButton("Choose a song") { _, _ ->
                asked = Request(picks, ReelSettings.lengths[length].second, private = picks.any { it.private })
                beforeSystemPrompt()
                pickSong(activity) { pick.launch(it) }.also { if (!it) asked = null }
            }
            .setNegativeButton("Cancel", null))
    }

    private fun make(r: Request, song: String) {
        if (r.shut) return
        val stop = AtomicBoolean(false)
        working = stop
        making = r to song
        progress = shown(AlertDialog.Builder(activity).setMessage("🎵 Finding the beat…").setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> stop.set(true); working = null; making = null })
        val app = activity.applicationContext
        Thread({
            val over = { stop.get() || r.shut }
            val clips = ReelMaker.onPhone(app, r.clips, stop = over)
            val answer = if (over()) AudioDecode.Answer.Stopped else if (clips.isEmpty()) null else AudioDecode.track(app, song, keep = !r.private, over)
            activity.runOnUiThread { if (!stop.get()) { working = null; making = null; finish(r, clips, song, answer) } }
        }, "vb-reel").apply { isDaemon = true; start() }
    }

    private fun finish(r: Request, clips: List<ReelMaker.Chosen>, song: String, answer: AudioDecode.Answer?) {
        progress?.dismiss(); progress = null
        if (activity.isFinishing || activity.isDestroyed) return
        // Locked (or opened with the decoy PIN) meanwhile: nothing is made and nothing is said.
        if (r.shut) return
        val track = when (answer) {
            null -> { say("These videos aren't on this phone."); return }
            is AudioDecode.Answer.Found -> answer.track
            AudioDecode.Answer.Unusable -> { say(AudioDecode.UNUSABLE); return }
            AudioDecode.Answer.Stopped -> return
        }
        when (val o = ReelMaker.save(activity, clips, track, r.lengthMs, song, Store.newEditId(), ReelMath.handName(LocalDate.now()), privateToo = r.private)) {
            is ReelMaker.Outcome.Made -> {
                if (!o.steady) say(ReelMaker.NO_BEAT)
                activity.startActivity(TimelineActivity.intent(activity, o.private, o.edit.id))
            }
            ReelMaker.Outcome.TooFew -> say("These clips or this song are too short for a reel.")
            is ReelMaker.Outcome.Refused -> say("Not saved: ${o.why}")
            ReelMaker.Outcome.Taken -> say("Not saved. Try again.")
            ReelMaker.Outcome.Locked -> Unit
        }
    }

    private fun shown(b: AlertDialog.Builder): AlertDialog = PrivacyDialogs.protect(b.create(), activity).also { it.show() }
    private fun say(s: String) = Toast.makeText(activity, s, Toast.LENGTH_LONG).show()

    /* ---------- the screen made again meanwhile ---------- */

    private fun bundle(r: Request) = Bundle().apply {
        putStringArray("keys", Array(r.clips.size) { r.clips[it].key })
        putStringArray("clips", Array(r.clips.size) { r.clips[it].clipId })
        putBooleanArray("hidden", BooleanArray(r.clips.size) { r.clips[it].private })
        putDoubleArray("taste", DoubleArray(r.clips.size) { r.clips[it].taste })
        putLongArray("best", LongArray(r.clips.size) { r.clips[it].best ?: -1 })
        putLong("length", r.lengthMs)
        putBoolean("private", r.private)
    }

    private fun request(b: Bundle): Request? = runCatching {
        val keys = b.getStringArray("keys") ?: return null
        val ids = b.getStringArray("clips")!!; val hidden = b.getBooleanArray("hidden")!!
        val taste = b.getDoubleArray("taste")!!; val best = b.getLongArray("best")!!
        Request(keys.indices.map { ReelMaker.Chosen(keys[it], ids[it], hidden[it], taste[it], best[it].takeIf { m -> m >= 0 }) },
            b.getLong("length"), b.getBoolean("private"))
    }.getOrNull()

    companion object {
        private const val STATE = "vbplayer.beatReel"
        const val EMPTY = "No clips here yet"

        private fun isOpen() = Privacy.unlocked && !Privacy.decoy

        /** Opens Android's picker for a song. False when this phone has none. */
        internal fun pickSong(activity: Activity, launch: (Array<String>) -> Unit): Boolean =
            runCatching { launch(arrayOf("audio/*")) }.isSuccess.also {
                if (!it) Toast.makeText(activity, "This phone has no file picker.", Toast.LENGTH_LONG).show()
            }

        /** Keeps the picked song readable, or says it can't be used. */
        internal fun take(activity: Activity, uri: Uri): String? {
            val ok = ReelMaker.songAllowed(activity, uri.toString()) && runCatching {
                activity.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isSuccess
            if (!ok) Toast.makeText(activity, AudioDecode.UNUSABLE, Toast.LENGTH_LONG).show()
            return uri.toString().takeIf { ok }
        }
    }
}

/** Android's picker, showing only what is kept on this phone: a cloud song would have to be downloaded, at night too. */
private class SongFile : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent = super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** ⚙ Settings → 🎵 Weekly reel: its song, its length, on or off. Make one while the screen is being created. [changed]: the row's words are to be painted again. */
class WeeklyReelSettings(private val activity: AppCompatActivity, private val changed: () -> Unit = {}) {
    private val pick = activity.registerForActivityResult(SongFile()) { uri ->
        val song = uri?.let { ReelDialog.take(activity, it) } ?: return@registerForActivityResult
        ReelSettings.setSong(activity, song, nameOf(uri))
        askNotifications()
        changed()
    }
    private val notify = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* Without it the reel is still made, only not announced. */ }

    fun show(): AlertDialog {
        val c = activity
        val song = ReelSettings.song(c)
        val items = buildList {
            add((if (song.isEmpty()) "Choose a song" else "Song: ${ReelSettings.songName(c).ifBlank { "chosen" }}") to { ReelDialog.pickSong(c) { pick.launch(it) }; Unit })
            add("Length: ${ReelSettings.lengths.first { it.second == ReelSettings.length(c) }.first}" to { lengths() })
            // Nothing to turn on before there is a song.
            if (song.isNotEmpty()) add((if (ReelSettings.on(c)) "Turn off" else "Turn on") to {
                ReelSettings.setOn(c, !ReelSettings.on(c))
                if (ReelSettings.on(c)) askNotifications()
                changed()
            })
        }
        return AlertDialog.Builder(c).setTitle("🎵 Weekly reel").setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Close", null).show()
    }

    private fun lengths() {
        val now = ReelSettings.lengths.indexOfFirst { it.second == ReelSettings.length(activity) }
        AlertDialog.Builder(activity).setTitle("How long the reel is")
            .setSingleChoiceItems(ReelSettings.lengths.map { it.first }.toTypedArray(), now) { d, i ->
                ReelSettings.setLength(activity, ReelSettings.lengths[i].second); d.dismiss(); changed()
            }.show()
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            runCatching { notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    private fun nameOf(uri: Uri): String = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()?.substringBeforeLast('.').orEmpty()
}
