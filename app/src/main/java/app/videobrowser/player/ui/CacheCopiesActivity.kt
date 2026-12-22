package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.CopiesTask
import app.videobrowser.player.dedupe.CopyList
import app.videobrowser.player.dedupe.CopyPairs
import app.videobrowser.player.dedupe.KeepCheck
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
    private val actions = VideoActions(this, beforeSystemPrompt = { if (private) guard.expectReturn() }, onVaultChanged = { load() }) { gone -> deleted(gone); load() }

    /** Where a moved copy's file is, so its move can be undone: here, or in 🗑 Recently deleted (as that has it). */
    private class Back(val move: Store.Merge, val inTrash: VideoRef?)
    private var cards: List<CopyList.Card>? = null
    private var moves: List<Back> = emptyList()
    private var reading = 0
    private var working = false
    /** 🛟 Copies this screen is deleting, by key, and the file that stays: looked at once more when they're gone. True: the copy waits in Recently deleted. */
    private val keeping = HashMap<String, Pair<VideoRef, Boolean>>()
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
    }

    override fun onStart() {
        super.onStart()
        if (private && !guard.start()) return
        if (!private) Secure.apply(this)
        Store.addListener(changed)
        load()
    }

    override fun onStop() {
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
                    else note("Only hiding is offered: the public file may be the better one, or VB Player couldn't read the private one all the way through.", "copies:why$i")
                } else {
                    if (c.canDelete) button("✂ Move clips to the original and delete the copy", "copies:moveDelete", main = true) { askMoveAndDelete(c) }
                    button("✂ Move clips only", "copies:move", main = !c.canDelete) { move(c, delete = false) }
                    if (!c.canDelete) note("Deleting the copy isn't offered: VB Player couldn't read the original all the way through, or its file is smaller. Keep both.", "copies:why$i")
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
                        first != null -> "This can't be undone any more: “${first.name}” was moved after it, with one of the same videos, and that move can't be undone."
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
        val app = applicationContext
        fun say(s: CopyPairs.State) = CopyPairs.put(app, CopyPairs.Entry(c.copy.key, c.original.key, s, c.offsetMs))
        say(CopyPairs.State.APART)
        // (Android's own question answered with no before this: the copy is still there, and is another video.)
        Store.copyStays(c.copy); Store.copyStays(c.original)
        cards = cards?.minus(c)
        paint()
        load()
    }

    private fun askMoveAndDelete(c: CopyList.Card) {
        val trash = !private && Trash.supported() && c.copy.uri.startsWith("content://media/")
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
            if (r.editsLeft > 0) (if (r.editsLeft == 1) "1 timeline still uses" else "${r.editsLeft} timelines still use") + " the copy" else null,
        ).joinToString(", and ")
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
        // (Saved too: until its file is gone, whatever is added to the copy follows.)
        Store.copyGoes(c.copy, c.original, c.offsetMs)
        off({ if (!Store.saveNow()) "the moved clips couldn't be written to the phone's storage" else KeepCheck.problem(app, c.original, c.copy, c.offsetMs) { isDestroyed }?.let { "about the original, $it" } }) { why ->
            if (why != null) { Store.copyStays(c.copy); tell("The clips were moved, but the copy wasn't deleted: $why"); load(); return@off }
            if (!here(c)) { Store.copyStays(c.copy); tell("The clips were moved. The copy wasn't deleted, as the screen was left"); load(); return@off }
            // Saved on the copy while all that was looked at: that goes to the original as well, and is written, before anything is deleted.
            val more = Store.mergeInto(c.copy, c.original, c.offsetMs)
            if (more == null || more.copyNeeded || (more.undoId != null && turn >= 3)) Store.copyStays(c.copy)
            when {
                more == null -> tell("The clips were moved, but the copy wasn't deleted: something about the two changed")
                more.copyNeeded -> tell(said(more, delete = true))
                more.undoId != null && turn < 3 -> { checkThenDelete(c, first, turn + 1); return@off }
                more.undoId != null -> tell("The clips were moved, but the copy wasn't deleted: it is still being worked on")
                else -> {
                    if (first.mainKept) tell("✂ Moved" + main(first))
                    delete(c)
                }
            }
            load()
        }
    }

    private fun delete(c: CopyList.Card) {
        keeping[c.copy.key] = c.original to (Trash.supported() && c.copy.uri.startsWith("content://media/") && !Store.isPrivate(c.copy.key))
        actions.deleteNow(listOf(c.copy))
    }

    /** Android may have asked first, for as long as the owner liked: is the file that stays still there? */
    private fun deleted(gone: List<VideoRef>) {
        val app = applicationContext
        for (g in gone) {
            val (stays, trash) = keeping.remove(g.key) ?: continue
            if (isDestroyed) return
            io.execute {
                val why = KeepCheck.fileProblem(app, stays) ?: return@execute
                runOnUiThread {
                    if (isDestroyed || !open()) return@runOnUiThread
                    AlertDialog.Builder(this).setTitle("Check the original")
                        .setMessage("“${g.name}” was deleted, but about “${stays.name}”, which was to stay: $why." +
                            if (!trash) "" else "\n\nThe copy waits in 🗑 Recently deleted: bring it back from there if you need it.")
                        .setPositiveButton("OK", null).show()
                }
            }
        }
    }

    /** 🔒 The public copy of a private video: its own clips can't cross into the private area, so what goes with it is said. */
    private fun askDeleteLeak(c: CopyList.Card) {
        val own = listOfNotNull(
            Store.clips(c.copy.key).size.takeIf { it > 0 }?.let { if (it == 1) "1 clip" else "$it clips" },
            Store.marks(c.copy.key).size.takeIf { it > 0 }?.let { if (it == 1) "1 mark" else "$it marks" },
            Store.edits().count { e -> e.parts.any { it.video.key == c.copy.key } }.takeIf { it > 0 }?.let { if (it == 1) "parts in 1 timeline" else "parts in $it timelines" },
        )
        val trash = Trash.supported() && c.copy.uri.startsWith("content://media/")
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
        off({ KeepCheck.problem(app, c.original, c.copy, c.offsetMs) { isDestroyed } }) { why ->
            when {
                why != null -> tell("The copy wasn't deleted. About the private one: $why")
                !here(c) -> Unit
                saved(c.copy.key) != before -> tell("The copy wasn't deleted: something was saved for it just now")
                else -> delete(c)
            }
            load()
        }
    }

    private fun undo(b: Back) {
        val t = b.inTrash
        // (Said why not, before the copy's file is brought back for nothing.)
        val able = Store.merges(viewer()).any { it.id == b.move.id && it.after == null && !it.originalBinned }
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
        if (m == null || !Store.undoMerge(id)) { tell("Not undone: " + when {
            m?.after != null -> "“${m.after.name}” was moved after it. Undo that move first"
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

    companion object {
        const val TITLE = "🛩 Smaller copies of the same video"
        private const val EXTRA_PRIVATE = "private"

        /** From Settings → Clean up, or ([private]) from the private area, under either PIN. */
        fun intent(context: Context, private: Boolean = false): Intent = Intent(context, CacheCopiesActivity::class.java).putExtra(EXTRA_PRIVATE, private)
    }
}
