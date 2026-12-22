package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoreMerge
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.CopiesTask
import app.videobrowser.player.dedupe.CopyList
import app.videobrowser.player.dedupe.CopyPairs
import app.videobrowser.player.dedupe.KeepCheck
import app.videobrowser.player.player.PlayQueue
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.rounded
import app.videobrowser.player.util.text
import java.io.File
import java.util.concurrent.Executors

/**
 * 🛩 Smaller copies of the same video (docs/ROADMAP-5.md §7): from Settings, pairs of public
 * videos; from the private area, pairs of private ones, and public copies of private videos. Moves
 * a copy's clips to its original only when the owner taps it, and can take that back for a day.
 */
class CacheCopiesActivity : VBActivity() {
    private val private by lazy { intent.getBooleanExtra(EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-copies-ui").apply { isDaemon = true } }
    private val actions = VideoActions(this, beforeSystemPrompt = { if (private) guard.expectReturn() }, onVaultChanged = { load() }) { load() }

    /** Where a moved copy's file is, so its move can be undone: here, or in 🗑 Recently deleted (as that has it). */
    private class Back(val move: Store.Merge, val inTrash: VideoRef?)
    private var cards: List<CopyList.Card>? = null
    private var moves: List<Back> = emptyList()
    private var reading = 0
    private var working = false
    private var warned: AlertDialog? = null

    private val askTrash = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val g = going?.takeIf { it.private == private } ?: return@registerForActivityResult
        going = null
        if (result.resultCode == RESULT_OK) gone(g.copy, g.original, if (private) null else g.offsetMs, trashed = true, g.stamp) else tell("The copy wasn't deleted")
        load()
    }
    /** ↩ Waiting for Android's OK to bring the copy back from Recently deleted. */
    private var undoing: Pair<String, VideoRef>? = null

    private val askRestore = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val (id, ref) = undoing ?: return@registerForActivityResult
        undoing = null
        if (result.resultCode == RESULT_OK) restored(id, ref) else Toast.makeText(this, "Not undone: the copy is still in Recently deleted", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (private) guard.create() else Secure.apply(this)
        savedInstanceState?.let { s ->
            val ref = BundleCompat.getParcelable(s, "undoRef", VideoRef::class.java)
            val id = s.getString("undoId")
            if (ref != null && id != null) undoing = id to ref
            val copy = BundleCompat.getParcelable(s, "goingCopy", VideoRef::class.java)
            val original = BundleCompat.getParcelable(s, "goingOriginal", VideoRef::class.java)
            if (copy != null && original != null && going == null) going = Going(false, copy, original, s.getLong("goingOffset"), s.getString("goingStamp"))
            val was = BundleCompat.getParcelable(s, "warnCopy", VideoRef::class.java)
            val stays = BundleCompat.getParcelable(s, "warnOriginal", VideoRef::class.java)
            if (was != null && stays != null && warning == null) warning = Warning(false, was, stays, s.getString("warnWhy").orEmpty(), true)
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(8), dp(2))
                addView(iconButton(R.drawable.ic_back, "Back") { finish() })
                addView(text(TITLE, 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP))
            addView(ScrollView(context).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        list.addView(text("Looking…", 15f, R.color.muted).apply { setPadding(0, dp(30), 0, 0) }.named("copies:looking"))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        undoing?.let { (id, ref) -> outState.putString("undoId", id); outState.putParcelable("undoRef", ref) }
        // (Only a public copy goes to Recently deleted; nothing of the private area is handed to Android.)
        going?.takeIf { !private && !it.private }?.let { g ->
            outState.putParcelable("goingCopy", g.copy); outState.putParcelable("goingOriginal", g.original)
            outState.putLong("goingOffset", g.offsetMs); outState.putString("goingStamp", g.stamp)
        }
        warning?.takeIf { !private && !it.private }?.let { w -> outState.putParcelable("warnCopy", w.copy); outState.putParcelable("warnOriginal", w.stays); outState.putString("warnWhy", w.why) }
    }

    override fun onStart() {
        super.onStart()
        if (private && !guard.start()) return
        if (!private) Secure.apply(this)
        Store.addListener(changed)
        load()
    }

    override fun onResume() {
        super.onResume()
        warn()
    }

    override fun onStop() {
        // (Shown again when this screen is, on the side it belongs to.)
        warned?.dismiss(); warned = null
        Store.removeListener(changed)
        if (private) guard.stop()
        super.onStop()
    }

    override fun onDestroy() {
        // What is under way ends by itself (each step sees that the screen is gone); nothing is cut off mid-write.
        io.shutdown()
        super.onDestroy()
    }

    /** Hidden, unhidden or changed elsewhere: read again, once for changes that come together. */
    private val again = Runnable { load() }
    private val changed: () -> Unit = { runOnUiThread { if (!isDestroyed) { list.removeCallbacks(again); list.postDelayed(again, 150) } } }

    private fun viewer() = Store.Viewer(private, private && Privacy.decoy)
    /** The private side needs the private area open: with the decoy PIN it is, and shows nothing. */
    private fun open() = !private || Privacy.unlocked

    private fun load() {
        if (isDestroyed || !open()) return
        val v = viewer()
        val n = ++reading
        val app = applicationContext
        runCatching {
            io.execute {
                val library = runCatching { if (MediaRepo.access(app) != MediaRepo.Access.NONE) MediaRepo.load(app) else emptyList() }.getOrDefault(emptyList())
                val found = runCatching { CopyList.of(app, if (private) library else library.filter { it.folder.isEmpty() || it.folder !in Prefs.hiddenFolders }, v) }.getOrDefault(emptyList())
                val back = runCatching { undoable(app, library, v) }.getOrDefault(emptyList())
                runOnUiThread { if (!isDestroyed && n == reading) { cards = found; moves = back; paint() } }
            }
        }
    }

    /** Moves whose copy still has a file to give the clips back to. */
    private fun undoable(app: Context, library: List<VideoRef>, v: Store.Viewer): List<Back> {
        val l = Store.merges(v)
        if (l.isEmpty()) return emptyList()
        val gallery = library.mapTo(HashSet()) { it.uri }
        val keys = library.mapTo(HashSet()) { it.key }
        val trash by lazy { if (Build.VERSION.SDK_INT >= 30 && !v.private) Trash.list(app).associate { it.ref.key to it.ref } else emptyMap() }
        return l.mapNotNull { m ->
            when {
                m.from.isStored || CopiesTask.here(m.from, gallery) || m.from.key in keys -> Back(m, null)
                else -> trash[m.from.key]?.let { Back(m, it) }
            }
        }
    }

    private fun line(v: VideoRef) = listOf(
        if (v.height > 0) "${minOf(v.width, v.height)}p" else "", Format.size(v.size), Format.dur(v.durationMs), v.folder,
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    private fun side(label: String, v: VideoRef, name: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(color(R.color.bg))
            rounded(8)
            contentDescription = "$label: ${v.name}"
            ThumbLoader.load(this, v)
        }, lp(MATCH, dp(90)))
        addView(text(label, 12f, R.color.muted, bold = true).apply { setPadding(0, dp(6), 0, 0) })
        addView(text(v.name, 14f, R.color.text).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }.named(name))
        addView(text(line(v), 12f, R.color.muted))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setBackgroundColor(color(R.color.surface))
        rounded(12)
    }

    /** What is still true of [c]: neither has changed sides since the list was made. */
    private fun holds(c: CopyList.Card): Boolean {
        val copy = Store.isPrivateNow(c.copy)
        val original = Store.isPrivateNow(c.original)
        return when (c.kind) {
            CopyList.Kind.PUBLIC -> !private && !copy && !original
            CopyList.Kind.PRIVATE -> private && !Privacy.decoy && copy && original
            CopyList.Kind.LEAK -> private && !Privacy.decoy && !copy && original
        }
    }

    private fun paint() {
        if (!open()) return
        val shown = (cards ?: return).filter(::holds)
        val back = moves.filter { m -> (Store.isPrivate(m.move.from.key) == private) && (Store.isPrivate(m.move.to.key) == private) && !viewer().decoy }
        list.removeAllViews()
        if (shown.isEmpty() && back.isEmpty()) {
            list.addView(text("No smaller copies found.\n\nVB Player compares the videos on the phone while it charges and isn't in use.", 15f, R.color.muted)
                .apply { setPadding(0, dp(30), 0, 0) }.named("copies:none"))
            return
        }
        if (shown.any { it.kind != CopyList.Kind.LEAK }) list.addView(text(
            "The same video twice, once with a smaller picture. Clips, marks, timelines and playlists of the copy can move to the original.", 13f, R.color.muted,
        ), lp(MATCH, WRAP).apply { bottomMargin = dp(4) })
        shown.forEachIndexed { i, c ->
            list.addView(card().apply {
                named("copies:card$i")
                if (c.kind == CopyList.Kind.LEAK) addView(text("A public copy of this private video is still in your gallery", 15f, R.color.text, bold = true).named("copies:leak$i"),
                    lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val leak = c.kind == CopyList.Kind.LEAK
                    addView(side(if (leak) "Private" else "Original", c.original, "copies:original$i"), lp(0, WRAP, 1f).apply { marginEnd = dp(10) })
                    addView(side(if (leak) "In your gallery" else "Copy", c.copy, "copies:copy$i"), lp(0, WRAP, 1f))
                }, lp(MATCH, WRAP))
                fun button(label: String, name: String, main: Boolean = false, f: () -> Unit) =
                    addView(pill(label, primary = main) { if (!working) { if (holds(c)) f() else load() } }.named("$name$i"), lp(WRAP, WRAP).apply { topMargin = dp(8) })
                fun note(s: String, name: String) = addView(text(s, 12f, R.color.muted).named(name), lp(MATCH, WRAP).apply { topMargin = dp(8) })
                if (c.kind == CopyList.Kind.LEAK) {
                    button("🔒 Hide the copy too", "copies:hide", main = true) { actions.confirmHide(listOf(c.copy)) { load() } }
                    if (c.canDelete) button("🗑 Delete the copy", "copies:delete") { askDeleteLeak(c) }
                    else note("Deleting it isn't offered: ${c.why.replace("the original", "the private one")}. Hiding keeps both.", "copies:why$i")
                } else {
                    if (c.canDelete) button("✂ Move clips to the original and delete the copy", "copies:moveDelete", main = true) { askMoveAndDelete(c) }
                    button("✂ Move clips only", "copies:move", main = !c.canDelete) { move(c, delete = false) }
                    if (!c.canDelete) note("Deleting the copy isn't offered: ${c.why}.", "copies:why$i")
                }
                button("✕ Not the same", "copies:apart") { apart(c) }
            }, lp(MATCH, WRAP).apply { topMargin = dp(10) })
        }
        if (back.isNotEmpty()) {
            list.addView(text("MOVED IN THE LAST DAY", 13f, R.color.muted, bold = true).apply { setPadding(0, dp(18), 0, dp(2)) })
            back.forEachIndexed { i, b ->
                list.addView(card().apply {
                    val n = b.move.clips
                    addView(text("${if (n == 0) "What was saved" else if (n == 1) "1 clip" else "$n clips"} moved from “${b.move.from.name}” to “${b.move.to.name}”", 14f, R.color.text).named("copies:moved$i"))
                    val first = b.move.after
                    val why = when {
                        first != null && back.any { it.move.from.key == first.key } -> "“${first.name}” was moved after this, with one of the same videos. Undo that move first."
                        b.move.waits -> LATER
                        b.move.originalBinned -> "The original is in Recently deleted. Bring it back first, then this can be undone."
                        else -> null
                    }
                    if (why != null) addView(text(why, 12f, R.color.muted).named("copies:wait$i"))
                    else {
                        if (b.inTrash != null) addView(text("The copy is in Recently deleted. Undo brings it back too.", 12f, R.color.muted))
                        addView(pill("↩ Undo") { if (!working) undo(b) }.named("copies:undo$i"), lp(WRAP, WRAP).apply { topMargin = dp(8) })
                    }
                }, lp(MATCH, WRAP).apply { topMargin = dp(8) })
            }
        }
    }

    private fun apart(c: CopyList.Card) {
        CopyPairs.put(applicationContext, CopyPairs.Entry(c.copy.key, c.original.key, CopyPairs.State.APART, c.offsetMs))
        cards = cards?.minus(c)
        paint()
        load()
    }

    private fun askMoveAndDelete(c: CopyList.Card) {
        val trash = CopyList.way(c.copy) == CopyList.Way.TRASH
        AlertDialog.Builder(this)
            .setTitle("Move the clips and delete the copy?")
            .setMessage(
                "Everything saved for “${c.copy.name}” moves to “${c.original.name}”. Then the copy (${Format.size(c.copy.size)}) " +
                    if (trash) "goes to 🗑 Recently deleted for 30 days. For a day, Undo here brings back both."
                    else "is deleted for good. That can't be undone; the clips stay with the original.",
            )
            .setPositiveButton("Move and delete") { _, _ -> if (!working && holds(c)) move(c, delete = true) else load() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** [f] with what [work] found, back on this screen; not at all when it's gone. */
    private fun <T> off(work: () -> T, f: (T) -> Unit) {
        if (isDestroyed) return
        working = true
        io.execute {
            val r = work()
            runOnUiThread {
                working = false
                if (!isDestroyed) f(r)
            }
        }
    }

    /** The owner is still looking at this screen, and [c] is still what it was: nothing is deleted behind their back. */
    private fun here(c: CopyList.Card) = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && open() && holds(c)

    /**
     * Moves the clips, and with [delete] the copy goes, in this order: the original is there; the
     * clips move; that is written to the phone's storage; the original is looked at again, all the way
     * through ([KeepCheck]); only then is the copy's file deleted. Stopped anywhere on the way, or
     * unsure of anything, both files are there.
     */
    private fun move(c: CopyList.Card, delete: Boolean) {
        val app = applicationContext
        off({ KeepCheck.fileProblem(app, c.original) }) { why ->
            if (why != null) { tell("Nothing was moved. About the original: $why"); load(); return@off }
            // Hidden, or the private area locked, while it was being looked at.
            if (!open() || !holds(c)) { load(); return@off }
            val r = Store.mergeInto(c.copy, c.original, c.offsetMs)
            if (r == null) { tell("Nothing was moved"); load(); return@off }
            if (delete && !r.copyNeeded) {
                Toast.makeText(this, "Checking the original before the copy is deleted…", Toast.LENGTH_LONG).show()
                checkThenDelete(c, r)
            } else {
                if (!r.copyNeeded) CopyPairs.put(app, (CopyPairs.find(app, c.copy.key, c.original.key) ?: entry(c)).copy(state = CopyPairs.State.MOVED))
                tell(said(r, delete))
                load()
            }
        }
    }

    private fun entry(c: CopyList.Card) = CopyPairs.Entry(c.copy.key, c.original.key, CopyPairs.State.SAME, c.offsetMs, whole = c.canDelete)

    private fun said(r: StoreMerge.Result, delete: Boolean): String {
        val left = listOfNotNull(
            if (r.clipsLeft > 0) (if (r.clipsLeft == 1) "1 part" else "${r.clipsLeft} parts") + " of the copy ${if (r.clipsLeft == 1) "isn't" else "aren't"} in the original" else null,
            (r.editsLeft - r.editsHidden).takeIf { it > 0 }?.let { (if (it == 1) "1 timeline still uses" else "$it timelines still use") + " the copy" },
        ).joinToString(", and ").ifEmpty { if (r.copyNeeded) "VB Player can't tell that nothing would be lost" else "" }
        return when {
            left.isNotEmpty() -> (if (delete) "The copy wasn't deleted: " else "Moved what fits: ") + left
            r.undoId == null -> "The copy had nothing saved to move"
            r.clips > 0 -> "✂ ${if (r.clips == 1) "1 clip" else "${r.clips} clips"} moved to the original"
            else -> "Moved to the original"
        } + main(r)
    }

    private fun main(r: StoreMerge.Result) = if (r.mainKept) ". The original has its own Main part, so the copy's is now a clip there: “${StoreMerge.COPY_MAIN}”" else ""

    private fun checkThenDelete(c: CopyList.Card, first: StoreMerge.Result, turn: Int = 0) {
        val app = applicationContext
        off({ if (!Store.saveNow()) KeepCheck.Answer(NOT_WRITTEN) else KeepCheck.look(app, c.original, c.copy, c.offsetMs) { isDestroyed } }) { ok ->
            if (ok.why != null) {
                // The same another time too: the card says so from now on, and doesn't offer it again.
                if (ok.lasting) CopyPairs.put(app, (CopyPairs.find(app, c.copy.key, c.original.key) ?: entry(c)).copy(whole = false, why = ok.why))
                tell("The clips were moved, but the copy wasn't deleted: " + if (ok.why == NOT_WRITTEN) ok.why else "about the original, ${ok.why}"); load(); return@off
            }
            if (!here(c)) { tell("The clips were moved. The copy wasn't deleted, as the screen was left"); load(); return@off }
            // Saved on the copy while all that was looked at: that goes to the original as well, and is written, before anything is deleted.
            val more = Store.mergeInto(c.copy, c.original, c.offsetMs)
            when {
                more == null -> tell("The clips were moved, but the copy wasn't deleted: something about the two changed")
                more.copyNeeded -> tell(said(more, delete = true))
                more.undoId != null && turn < 3 -> { checkThenDelete(c, first, turn + 1); return@off }
                more.undoId != null -> tell("The clips were moved, but the copy wasn't deleted: it is still being worked on")
                else -> { delete(c, ok, main(first)) { Store.mergeInto(c.copy, c.original, c.offsetMs).let { it != null && it.undoId == null && !it.copyNeeded } }; return@off }
            }
            load()
        }
    }

    private enum class Went { YES, NO, ASK }

    /**
     * 🗑 The copy's file goes, now that [ok] was said of the original. The last look at both files, and
     * [nothingNew] (nothing was saved on the copy since), come right before it, on the same thread. A
     * public gallery video goes to Recently deleted, after Android's question if it asks one. Whatever is
     * deleted for good VB Player deletes itself here: it never leaves that to a question that can stay
     * open while the original changes.
     */
    private fun delete(c: CopyList.Card, ok: KeepCheck.Answer, more: String, nothingNew: () -> Boolean) {
        val app = applicationContext
        val way = CopyList.way(c.copy)
        off({
            val why = when {
                way == CopyList.Way.NOT_HERE || !holds(c) -> "something about the two changed"
                !nothingNew() -> "something was saved for it just now"
                else -> KeepCheck.still(app, c.original, c.copy, ok)
            }
            val went = if (why != null) Went.NO else remove(app, c.copy, way)
            // Its file is gone: that is kept track of whatever has become of this screen.
            if (went == Went.YES) gone(c.copy, c.original, if (c.kind == CopyList.Kind.LEAK) null else c.offsetMs, way == CopyList.Way.TRASH, ok.keep)
            went to why
        }) { (went, why) ->
            when (went) {
                Went.YES -> tell((if (way == CopyList.Way.TRASH) "🗑 The copy is in Recently deleted for 30 days" else "🗑 The copy was deleted") + more)
                Went.NO -> tell("The copy wasn't deleted" + if (why != null) ": $why" else "")
                Went.ASK -> askAndroid(c, ok)
            }
            load()
        }
    }

    /** [Went.ASK]: only for one that goes to Recently deleted. */
    private fun remove(app: Context, copy: VideoRef, way: CopyList.Way): Went {
        val uri = Uri.parse(copy.uri)
        return try {
            val done = when {
                way == CopyList.Way.TRASH -> Build.VERSION.SDK_INT >= 30 && Trash.setDirect(app, uri, true)
                uri.scheme == "file" -> Vault.delete(app, copy) || File(uri.path!!).delete()
                copy.uri.startsWith("content://media/") -> app.contentResolver.delete(uri, null, null) > 0
                else -> DocumentsContract.deleteDocument(app.contentResolver, uri)
            }
            if (done) Went.YES else if (way == CopyList.Way.TRASH) Went.ASK else Went.NO
        } catch (_: SecurityException) {
            if (way == CopyList.Way.TRASH) Went.ASK else Went.NO
        } catch (_: Exception) {
            Went.NO
        }
    }

    private fun askAndroid(c: CopyList.Card, ok: KeepCheck.Answer) {
        val sender = if (Build.VERSION.SDK_INT < 30 || !here(c)) null else runCatching { Trash.request(this, listOf(Uri.parse(c.copy.uri)), true) }.getOrNull()
        if (sender == null) { tell("The copy wasn't deleted"); return }
        going = Going(private, c.copy, c.original, c.offsetMs, ok.keep)
        if (private) guard.expectReturn()
        askTrash.launch(IntentSenderRequest.Builder(sender).build())
    }

    /** [copy]'s file is gone. What was saved on it since goes to [stays], [offsetMs] later (null: that is a private video, so nowhere). Then [stays] is looked at once more. Any thread. */
    private fun gone(copy: VideoRef, stays: VideoRef, offsetMs: Long?, trashed: Boolean, stamp: String?) {
        val app = applicationContext
        Store.copyGone(copy, if (offsetMs == null) null else stays, offsetMs ?: 0, trashed)
        PlayQueue.drop(setOf(copy.key))
        val side = private
        fun look() {
            val why = KeepCheck.fileProblem(app, stays) ?: if (stamp != null && KeepCheck.stamp(app, stays) != stamp) "its file has changed" else return
            warning = Warning(side, copy, stays, why, trashed)
            runOnUiThread { warn() }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) look() else runCatching { io.execute(::look) }
    }

    /** 🛟 Android may have asked first, for as long as the owner liked, and the file that was to stay isn't as it was. Said until it's answered. */
    private fun warn() {
        val w = warning ?: return
        if (isDestroyed || warned?.isShowing == true || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) || w.private != private || !open() || viewer().decoy) return
        // Hidden since: that is why it isn't where it was, and nobody is told here.
        if (Store.isPrivateNow(w.stays) != (private) || (!private && Store.isPrivateNow(w.copy))) { warning = null; return }
        warned = AlertDialog.Builder(this).setTitle("Check the original")
            .setMessage("“${w.copy.name}” was deleted, but about “${w.stays.name}”, which was to stay: ${w.why}." +
                if (!w.trash) "" else "\n\nThe copy waits in 🗑 Recently deleted: bring it back from there if you need it.")
            .setPositiveButton("OK") { _, _ -> if (warning === w) warning = null }
            .setCancelable(false).show()
    }

    /** 🔒 The public copy of a private video: its own clips can't cross into the private area, so what goes with it is said. */
    private fun askDeleteLeak(c: CopyList.Card) {
        val own = listOfNotNull(
            Store.clips(c.copy.key).size.takeIf { it > 0 }?.let { if (it == 1) "1 clip" else "$it clips" },
            Store.marks(c.copy.key).size.takeIf { it > 0 }?.let { if (it == 1) "1 mark" else "$it marks" },
            Store.edits().count { e -> e.parts.any { it.video.key == c.copy.key } }.takeIf { it > 0 }?.let { if (it == 1) "parts in 1 timeline" else "parts in $it timelines" },
        )
        val trash = CopyList.way(c.copy) == CopyList.Way.TRASH
        AlertDialog.Builder(this)
            .setTitle("Delete the public copy?")
            .setMessage(
                "“${c.copy.name}” (${Format.size(c.copy.size)}) goes from your gallery; the private “${c.original.name}” stays. " +
                    (if (own.isEmpty()) "" else "⚠ The public one has ${own.joinToString(", ")} of its own, which go with it: they can't move to a private video. To keep them, hide the copy instead. ") +
                    if (trash) "It waits in 🗑 Recently deleted for 30 days." else "That can't be undone.",
            )
            .setPositiveButton("Delete") { _, _ -> if (!working && holds(c)) deleteLeak(c) else load() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saved(key: String) = listOf(Store.clips(key), Store.marks(key), Store.removals(key), Store.edits().filter { e -> e.parts.any { it.video.key == key } }, Store.playlists().filter { p -> p.videos.any { it.key == key } })

    private fun deleteLeak(c: CopyList.Card) {
        val app = applicationContext
        val before = saved(c.copy.key)
        Toast.makeText(this, "Checking the private one before the copy is deleted…", Toast.LENGTH_LONG).show()
        off({ KeepCheck.look(app, c.original, c.copy, c.offsetMs) { isDestroyed } }) { ok ->
            if (ok.why == null && here(c)) { delete(c, ok, "") { saved(c.copy.key) == before }; return@off }
            if (ok.why != null) {
                if (ok.lasting) CopyPairs.find(app, c.copy.key, c.original.key)?.let { CopyPairs.put(app, it.copy(whole = false, why = ok.why)) }
                tell("The copy wasn't deleted: about the private one, ${ok.why}")
            }
            load()
        }
    }

    private fun undo(b: Back) {
        val t = b.inTrash
        // (Said why not, before the copy's file is brought back for nothing.)
        val able = Store.merges(viewer()).any { it.id == b.move.id && !it.waits && !it.originalBinned }
        if (t == null || !able) { undone(b.move.id); return }
        if (Build.VERSION.SDK_INT < 30) return
        if (runCatching { Trash.setDirect(this, Uri.parse(t.uri), false) }.getOrDefault(false)) { restored(b.move.id, t); return }
        val s = runCatching { Trash.request(this, listOf(Uri.parse(t.uri)), false) }.getOrNull() ?: run { tell("Not undone: Android didn't bring the copy back"); return }
        undoing = b.move.id to t
        askRestore.launch(IntentSenderRequest.Builder(s).build())
    }

    private fun restored(id: String, ref: VideoRef) {
        Store.fromBin(listOf(ref))
        undone(id)
    }

    private fun undone(id: String) {
        val m = Store.merges(viewer()).firstOrNull { it.id == id }
        val listed = m?.after?.let { a -> moves.any { it.move.from.key == a.key } } == true
        if (m == null || !Store.undoMerge(id)) { tell("Not undone: " + when {
            listed -> "“${m!!.after!!.name}” was moved after it. Undo that move first"
            m?.waits == true -> "one of the two videos was changed again after it"
            m?.originalBinned == true -> "the original is in Recently deleted. Bring it back first"
            else -> "it is too long ago, or one of the videos has changed"
        }); load(); return }
        // Offered again, as before.
        val app = applicationContext
        CopyPairs.find(app, m.from.key, m.to.key)?.takeIf { it.state == CopyPairs.State.MOVED }?.let { CopyPairs.put(app, it.copy(state = CopyPairs.State.SAME)) }
        tell("↩ Undone: the copy has its clips again")
        load()
    }

    private fun tell(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** For tests: what is shown (null: still looking). */
    internal fun cardsForTest(): List<CopyList.Card>? = cards?.filter(::holds)
    internal fun workingForTest() = working
    internal fun reloadForTest() = load()
    internal fun undoneForTest(id: String) = undone(id)

    companion object {
        const val TITLE = "🛩 Smaller copies of the same video"
        private const val EXTRA_PRIVATE = "private"
        /** Said when a move can't be undone for a later one that isn't on this screen: never which, or why it isn't. */
        private const val NOT_WRITTEN = "the moved clips couldn't be written to the phone's storage"
        private const val LATER = "This can't be undone now: one of the two videos was changed again after it."
        /** 🛟 Not shown yet, or not answered: kept when the screen is turned or made anew. [private]: for the private side only. */
        private class Warning(val private: Boolean, val copy: VideoRef, val stays: VideoRef, val why: String, val trash: Boolean)
        @Volatile private var warning: Warning? = null
        /**
         * 🗑 [copy] waiting for Android's OK to go to Recently deleted, and what [KeepCheck] said of
         * [original]'s file. Not the screen's own: that may be made anew before Android is answered.
         */
        private class Going(val private: Boolean, val copy: VideoRef, val original: VideoRef, val offsetMs: Long, val stamp: String?)
        @Volatile private var going: Going? = null
        internal fun resetForTest() { warning = null; going = null }

        /** From Settings → Clean up, or ([private]) from the private area, under either PIN. */
        fun intent(context: Context, private: Boolean = false): Intent = Intent(context, CacheCopiesActivity::class.java).putExtra(EXTRA_PRIVATE, private)
    }
}
