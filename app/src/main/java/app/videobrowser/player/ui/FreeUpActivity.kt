package app.videobrowser.player.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.offload.OffloadDelete
import app.videobrowser.player.offload.OffloadFiles
import app.videobrowser.player.offload.OffloadHub
import app.videobrowser.player.offload.OffloadIndex
import app.videobrowser.player.offload.OffloadIndex.Entry
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.offload.OffloadInventory
import app.videobrowser.player.offload.OffloadNotice
import app.videobrowser.player.offload.OffloadNow
import app.videobrowser.player.offload.OffloadPlan
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 📦 Free up space (docs/ROADMAP-5.md §13.1): videos the owner has finished with are kept only on the PC,
 * and come back from there. Nothing goes without two taps of the owner's: one to copy, one to delete
 * what was copied and checked, each saying where the only copy will be.
 *
 * In the private area it offers nothing of the kind: private videos aren't kept only on the PC (§16,
 * Q2). It says the same there under the 🎭 decoy PIN as in a real area. Only a private video that
 * is on the PC all the same (saved data restored from a backup, say) can be brought back from it.
 */
class FreeUpActivity : VBActivity() {
    private val private by lazy { intent.getBooleanExtra(EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-freeup-ui").apply { isDaemon = true } }
    private val hub by lazy { OffloadHub.get(this) }
    private val picked = HashSet<String>()
    /** What Android is asking about, or was when this screen was closed under it. */
    private var asked = ArrayList<String>()
    /** Android 10 asks about one video at a time: the ones it still has to be asked about, and all of them. */
    private var ask10 = ArrayList<String>(); private var all10 = ArrayList<String>()
    /** Being checked, to be deleted next. */
    private var confirming = ArrayList<String>()
    private var notes: List<String> = emptyList()
    private val again = AtomicBoolean()
    private val changed: () -> Unit = { load() }

    private class Page(val entries: List<Entry>, val gone: Set<String>, val candidates: List<VideoRef>, val strangers: Int, val readable: Boolean, val stranded: List<VideoRef>,
                       val drops: List<OffloadIndex.Drop> = emptyList())

    private val askTrash = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        // Whatever it says was answered: what Android's own list says afterwards counts.
        val ids = asked; asked = ArrayList()
        io.execute { hub.delete.answered(ids); runOnUiThread { after(ids) } }
    }
    private val askLeave = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val id = ask10.removeFirstOrNull()
        if (r.resultCode != RESULT_OK) all10.remove(id)
        next10()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (private) guard.create() else Secure.apply(this)
        savedInstanceState?.let { s ->
            asked = s.getStringArrayList("asked") ?: ArrayList(); ask10 = s.getStringArrayList("ask10") ?: ArrayList(); all10 = s.getStringArrayList("all10") ?: ArrayList()
            confirming = s.getStringArrayList("confirming") ?: ArrayList()
            s.getStringArrayList("picked")?.let { picked += it }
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
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        list.addView(text("Looking…", 15f, R.color.muted).apply { setPadding(0, dp(30), 0, 0) }.named("freeup:looking"))
        // (No question of this screen's own is open: one left by another that is gone is over.)
        val open = asked.isNotEmpty()
        if (!private) io.execute { if (open) hub.delete.settle() else hub.delete.answered(); hub.tidy(); load() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // (Ids of the index: nothing of the private area is ever in them.)
        outState.putStringArrayList("asked", asked); outState.putStringArrayList("ask10", ask10); outState.putStringArrayList("all10", all10)
        outState.putStringArrayList("confirming", confirming)
        if (!private) outState.putStringArrayList("picked", ArrayList(picked))
    }

    override fun onStart() {
        super.onStart()
        if (private && !guard.start()) return
        OffloadNow.listeners += changed
        hub.listeners += changed
        load()
    }
    override fun onStop() {
        super.onStop()
        if (private) guard.stop()
        OffloadNow.listeners -= changed
        hub.listeners -= changed
    }
    override fun onDestroy() { io.shutdown(); super.onDestroy() }

    /** Reads everything off the main thread and shows it. Called again meanwhile, it runs once more after. */
    private fun load() {
        if (!again.compareAndSet(false, true) || io.isShutdown) return
        runCatching {
            io.execute {
                again.set(false)
                val p = read()
                runOnUiThread { if (!isFinishing && !isDestroyed) paint(p) }
            }
        }
    }

    private fun read(): Page {
        if (private) return Page(emptyList(), emptySet(), emptyList(), 0, true,
            Store.all(Store.Viewer(private = true, decoy = Privacy.decoy)).map { it.ref }.filter { it.isStored })
        return try {
            val entries = hub.shown().sortedBy { it.ref.name.lowercase() }
            val gone = entries.filter { it.state == State.CHECKED || it.state == State.BACK }
                .filterTo(HashSet<Entry>()) { OffloadFiles.row(this, it.ref.uri).where.let { w -> w == OffloadFiles.Where.GONE || w == OffloadFiles.Where.TRASHED } }.mapTo(HashSet()) { it.id }
            val have = entries.mapTo(HashSet()) { it.ref.key }
            val inEdits = Store.edits(private = false).flatMapTo(HashSet()) { e -> e.parts.map { it.video.key } }
            val videos = MediaRepo.load(this).filter { it.key !in have && hub.isPublic(it) }.map { v ->
                val r = Store.get(v.key)
                OffloadPlan.Video(v, r?.last ?: 0, r?.clips?.isNotEmpty() == true || v.key in inEdits)
            }
            Page(entries, gone, OffloadPlan.candidates(videos, System.currentTimeMillis()), hub.index.strangers(), true, emptyList(), hub.shownDrops())
        } catch (_: Exception) { Page(emptyList(), emptySet(), emptyList(), 0, false, emptyList()) }
    }

    /* ---------- the page ---------- */

    private fun head(s: String) = list.addView(text(s, 15f, R.color.text, bold = true).apply { setPadding(0, dp(18), 0, dp(4)) })
    private fun note(s: String, tag: String? = null) = list.addView(text(s, 13f, R.color.muted).apply { if (tag != null) named(tag) }, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
    private fun button(label: String, tag: String, primary: Boolean = false, go: () -> Unit) =
        list.addView(pill(label, primary) { go() }.named(tag), lp(WRAP, WRAP).apply { topMargin = dp(4); bottomMargin = dp(4) })

    /** One video: its picture, its name and [what] about it. */
    private fun video(ref: VideoRef, what: String, check: String? = null) {
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(4))
            if (check != null) addView(CheckBox(context).apply {
                isChecked = ref.key in picked
                contentDescription = ref.name
                setOnCheckedChangeListener { _, on -> if (on) picked += ref.key else picked -= ref.key; load() }
            }.named(check))
            addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; ThumbLoader.load(this, ref) }, lp(dp(96), dp(54)).apply { marginEnd = dp(10) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(ref.name, 14f, R.color.text).apply { maxLines = 2 })
                addView(text(what, 12f, R.color.muted))
            }, lp(0, WRAP, 1f))
        }, lp(MATCH, WRAP))
    }

    private fun paint(p: Page) {
        // (What came of something asked in the real area is never told under the 🎭 decoy PIN.)
        if (!private || !Privacy.decoy) for ((_, o) in OffloadNow.take { (it is OffloadNow.Ask.Back && it.private) == private && it !is OffloadNow.Ask.Confirm }) if (o.text.isNotEmpty()) notes = (notes + o.text).takeLast(3)
        list.removeAllViews()
        notes.forEach { note(it, "freeup:said") }
        if (private) { paintPrivate(p); return }
        for ((a, o) in OffloadNow.take { it is OffloadNow.Ask.Confirm }) confirmed(a as OffloadNow.Ask.Confirm, o)
        if (!p.readable) { note("The list of videos on your PC can't be read now. Nothing was changed. Restart the phone and try again."); return }
        val pc = hub.pc()
        if (pc == null) {
            note("Videos you have finished with can be kept only on your PC, and played from there. First pick the PC that keeps them.")
            button("🖥 Pick your PC", "freeup:pc", primary = true) { startActivity(BackupActivity.intent(this)) }
        }
        val e = p.entries.groupBy { it.state }
        fun of(vararg s: State) = s.flatMap { e[it].orEmpty() }

        val wrong = OffloadNotice.wrong(hub.index)
        val foreign = p.drops.filter { it.foreign }
        if (wrong.isNotEmpty() || foreign.isNotEmpty()) {
            head("⚠ Needs a look")
            for (x in wrong) when {
                x.problem == OffloadDelete.RESTORE -> {
                    video(x.ref, "The copy on the PC isn't good. The video is still in Recently deleted: take it out again before the 30 days are over.")
                    if (Build.VERSION.SDK_INT >= 30) button("↩ Take it out of Recently deleted", "freeup:restore:${x.id}", primary = true) { hub.delete.restore()?.let { ask(it, listOf(x.id)) } }
                }
                x.foreign -> {
                    video(x.ref, "${x.pc} has another file in the place of this video. Nothing was deleted. Its clips and edits are still saved here.")
                    button("Take it out of the library…", "freeup:foreign:${x.id}") {
                        dialog("Take it out of the library?", "Its clips and what is in edits of it go from the phone. Nothing is deleted on ${x.pc}: look in VB Desk, 📦 Only here, for what is there.", "Take it out") {
                            io.execute { if (!hub.dropForeign(x.id)) say("It wasn't taken out."); load() }
                        }
                    }
                }
                x.said == OffloadInventory.DAMAGED -> { video(x.ref, "The copy on ${x.pc} is damaged. Nothing was deleted. Its clips and edits are still saved here."); bad(x) }
                else -> { video(x.ref, "${x.pc} can't find this video. Nothing was deleted. Is it on a drive that isn't connected?"); bad(x) }
            }
        }
        for (x in foreign) {
            note("A copy of ${Format.size(x.size)} was to be deleted from your PC, but another file is in its place there. Nothing was deleted, and VB Player asks no more.")
            button("Take it off this list", "freeup:foreign:${x.id}") { io.execute { hub.dropForeign(x.id); load() } }
        }
        if (hub.adrift()) {
            note("Your PC let go of a video on a drive that wasn't connected. A copy may still be on that drive.", "freeup:adrift")
            button("OK", "freeup:adrift:ok") { hub.seenAdrift(); load() }
        }

        val leaving = of(State.LEAVING).filter { it.problem == null }
        if (leaving.isNotEmpty()) {
            head("Waiting for your PC to confirm")
            leaving.forEach { video(it.ref, "In Recently deleted on the phone") }
            note("Don't empty Recently deleted until this is done.")
            button("Check again", "freeup:settle") { start(OffloadNow.Ask.Copy) }
        }

        val ready = of(State.CHECKED).filter { it.problem == null && it.id !in p.gone }
        if (ready.isNotEmpty()) {
            head("On your PC and checked")
            ready.forEach { video(it.ref, "${Format.size(it.ref.size)} · on ${it.pc} and on the phone"); keep(it) }
            val busy = OffloadNow.busy(OffloadNow.Ask.Confirm(confirming.toSet())) || asked.isNotEmpty() || ask10.isNotEmpty()
            if (busy) note("Checking the copies once more…")
            else button("🗑 Delete ${if (ready.size == 1) "it" else "${ready.size}"} from the phone…", "freeup:delete", primary = true) { sure(ready) }
        }

        val coming = of(State.WAITING, State.OFFERED).filter { it.problem != "changed" }
        if (coming.isNotEmpty()) {
            head("On the way to your PC")
            coming.forEach { x ->
                video(x.ref, when (x.problem) {
                    "pc_full" -> "Your PC is out of space"
                    "failed" -> "It didn't arrive whole, three times"
                    "unreadable" -> "The phone can't read this video"
                    else -> if (x.state == State.WAITING) "Waiting" else "Being copied and checked"
                } + ". It stays on the phone.")
                if (x.problem == "failed" || x.problem == "unreadable") button("Try again", "freeup:again:${x.id}") { io.execute { hub.again(x.id, false); start(OffloadNow.Ask.Copy) } }
                keep(x)
            }
            if (OffloadNow.busy(OffloadNow.Ask.Copy)) note("Copying…", "freeup:copying")
            else { note("Tonight, while the phone charges on your home Wi-Fi with your PC on, or now:"); button("Copy now", "freeup:copy") { start(OffloadNow.Ask.Copy) } }
        }

        for (x in p.entries.filter { it.problem == "changed" && it.id !in p.gone }) {
            head("Changed on the phone")
            video(x.ref, "This video was changed after it was copied. The PC has it as it was before.")
            button("Copy it again", "freeup:renew:${x.id}") {
                dialog("Copy it again?", "The older version on ${x.pc} is deleted. The one on the phone is copied.", "Copy") { io.execute { hub.again(x.id, true); start(OffloadNow.Ask.Copy) } }
            }
            button("Delete the older one from the PC", "freeup:old:${x.id}") {
                dialog("Delete the older version?", "It is deleted from ${x.pc} for good. The video on the phone stays as it is now.", "Delete") { io.execute { hub.deleteForGood(x.id); load() } }
            }
        }

        for (x in p.entries.filter { it.id in p.gone }) {
            head("Not on the phone any more")
            video(x.ref, "It was deleted from the phone's gallery. ${x.pc} still has a copy.")
            button("Keep it only on my PC", "freeup:adopt:${x.id}", primary = true) { io.execute { if (!hub.delete.keepOnPc(x.id)) say("Take it out of Recently deleted first."); load() } }
            forGood(x, "Delete the PC copy too")
        }

        val back = of(State.BACK).filter { it.id !in p.gone && it.problem == null }
        if (back.isNotEmpty()) {
            head("Back on the phone, and still on your PC")
            back.forEach { x ->
                video(x.ref, "${Format.size(x.ref.size)} · on ${x.pc} too")
                button("Delete the PC copy", "freeup:pccopy:${x.id}") {
                    dialog("Delete the copy on ${x.pc}?", "After that the video is only on the phone.", "Delete") { io.execute { if (hub.back.deletePcCopy(x.id)) start(OffloadNow.Ask.Copy) else say("The PC copy stays: the video on the phone couldn't be checked."); load() } }
                }
            }
        }

        val moved = of(State.MOVED).filter { x -> wrong.none { it.id == x.id } }
        if (moved.isNotEmpty()) {
            head("🖥 Only on your PC (${Format.size(moved.sumOf { it.ref.size })})")
            val busy = OffloadNow.busyBack()
            moved.forEach { x ->
                video(x.ref, "${Format.size(x.ref.size)} · on ${x.pc}" + when {
                    x.givenUp -> ". You gave it up: it goes when your PC has heard that."
                    x.said == OffloadInventory.AWAY || x.said == OffloadInventory.UNKNOWN -> ". Its drive isn't connected now."
                    x.said == OffloadInventory.ELSEWHERE -> ". It is in another phone's folder there now."
                    else -> ""
                })
                when {
                    x.givenUp -> button("Keep it after all", "freeup:ungive:${x.id}") { io.execute { hub.dontGiveUp(x.id); load() } }
                    x.id in busy -> note("Coming back: " + (OffloadNow.came?.takeIf { it.first == x.id }?.let { "${Format.size(it.second)} of ${Format.size(x.ref.size)}" } ?: "waiting for your PC…"))
                    else -> {
                        button("📲 Bring back to the phone", "freeup:back:${x.id}") { start(OffloadNow.Ask.Back(x.id)) }
                        // Its drive may be dead: then nobody could ever confirm that it was deleted.
                        if (x.said in setOf(OffloadInventory.AWAY, OffloadInventory.ELSEWHERE, OffloadInventory.UNKNOWN)) giveUp(x) else forGood(x, "Delete for good")
                    }
                }
            }
        }
        val waiting = p.drops.filter { !it.foreign && it.said in OffloadHub.NOT_HERE }
        if (waiting.isNotEmpty()) {
            head("Still to be deleted on your PC")
            for (x in waiting) {
                note("A copy of ${Format.size(x.size)}. " + if (x.quit) "Your PC is told to let go of it." else "Your PC can't get at it now, maybe because its drive isn't connected. VB Player asks again whenever the PC is there.")
                if (!x.quit) button("Stop waiting…", "freeup:quit:${x.id}") {
                    dialog("Stop waiting for this?", "VB Player no longer asks your PC to delete it. A copy may stay on that drive.", "Stop waiting") { io.execute { hub.stopWaiting(x.id); start(OffloadNow.Ask.Copy) } }
                }
            }
        }
        if (p.strangers > 0) note("Your PC keeps ${if (p.strangers == 1) "1 more video" else "${p.strangers} more videos"} from this phone that VB Player no longer knows. See them in VB Desk, 📦 Only here.", "freeup:strangers")

        if (p.candidates.isNotEmpty()) {
            head("Videos you may have finished with")
            note("They have clips or are in an edit, weren't opened for 30 days and are 200 MB or bigger.")
            p.candidates.forEach { video(it, Format.size(it.size), check = "freeup:pick:${it.name}") }
            val chosen = p.candidates.filter { it.key in picked }
            if (pc != null) button(if (chosen.isEmpty()) "Keep only on my PC" else "Keep only on my PC (${chosen.size}, ${Format.size(chosen.sumOf { it.size })})", "freeup:choose", primary = true) {
                if (chosen.isNotEmpty()) choose(chosen, pc.name)
            }
        } else if (p.entries.isEmpty()) note(NOTHING, "freeup:nothing")
    }

    private fun paintPrivate(p: Page) {
        note(NOTHING, "freeup:nothing")
        val busy = OffloadNow.busyBack()
        for (r in p.stranded) {
            video(r, "This private video is only on your PC, and not locked there. Bring it back to the private area.")
            val id = r.storedId ?: continue
            if (id in busy) note("Coming back…") else button("📲 Bring back to the phone", "freeup:back:$id") { start(OffloadNow.Ask.Back(id, private = true)) }
        }
    }

    private fun keep(x: Entry) = button("Keep it on the phone", "freeup:keep:${x.id}") { io.execute { hub.keepOnPhone(x.id); load() } }

    private fun bad(x: Entry) {
        if (x.said == OffloadInventory.MISSING) giveUp(x)
        else button("Try to bring it back", "freeup:back:${x.id}") { start(OffloadNow.Ask.Back(x.id)) }
    }

    private fun giveUp(x: Entry) {
        button("Give up on it…", "freeup:giveup:${x.id}") {
            dialog("Give up on this video?", "It leaves your library, with its clips and what is in edits of it. If ${x.pc} finds the file later, it stays there and VB Desk shows it.", "Give up") { io.execute { hub.giveUp(x.id); start(OffloadNow.Ask.Copy) } }
        }
    }

    private fun forGood(x: Entry, label: String) = button(label, "freeup:forgood:${x.id}") {
        dialog("Delete “${x.ref.name}” for good?", "The copy on ${x.pc} is the only one. It is deleted there, and its clips and what is in edits of it go from the phone. This can't be undone.", "Delete for good") {
            io.execute { if (!hub.deleteForGood(x.id)) say("It wasn't deleted.") else runCatching { runOnUiThread { start(OffloadNow.Ask.Copy) } }; load() }
        }
    }

    /* ---------- what the owner says ---------- */

    private fun dialog(title: String, message: String, yes: String, go: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton(yes) { _, _ -> go() }.setNegativeButton("Cancel", null).show()
    }

    private fun choose(chosen: List<VideoRef>, pc: String) = dialog("Keep ${if (chosen.size == 1) "this video" else "these ${chosen.size} videos"} only on $pc?",
        "First they are copied there and checked. They stay on the phone until you delete them here.\n\n" +
            "After that the only copy is on $pc. If that PC or its drive is lost or breaks, the videos are gone. Their clips, edits and playlists stay on the phone, and you can bring the videos back while $pc has them.\n\n" +
            "They play only while VB Desk runs there and the phone is on your home Wi-Fi. They keep the place they were filmed, as on the phone.",
        "Copy to my PC") {
        io.execute { val n = hub.choose(chosen); runOnUiThread { picked.clear(); if (n > 0) start(OffloadNow.Ask.Copy) else say("They couldn't be chosen now.") } }
    }

    private fun sure(ready: List<Entry>) {
        // A few at a time: Android's question about them is soon answered.
        val some = ready.sortedByDescending { it.ref.size }.take(OffloadDelete.AT_ONCE)
        val pc = some[0].pc
        val rest = if (some.size < ready.size) " The other ${ready.size - some.size} come after." else ""
        dialog("Delete ${if (some.size == 1) "this video" else "${some.size} videos"} from the phone?",
            "The only copy is then on $pc. If that PC or its drive is lost or breaks, ${if (some.size == 1) "it is" else "they are"} gone.$rest\n\n" +
                (if (Build.VERSION.SDK_INT >= 30) "On the phone they stay in Recently deleted for 30 days. Their ${Format.size(some.sumOf { it.ref.size })} are free after that, or when you empty it."
                else "They are deleted from the phone at once.") + "\n\n" + some.joinToString("\n") { "• ${it.ref.name}" }, "Delete from the phone") {
            if (Build.VERSION.SDK_INT >= 30) { confirming = some.mapTo(ArrayList()) { it.id }; start(OffloadNow.Ask.Confirm(confirming.toSet())) }
            else { all10 = some.mapTo(ArrayList()) { it.id }; ask10 = ArrayList(all10); next10() }
        }
    }

    /** The copies were checked again (or not): Android 11 and later may now be asked. */
    private fun confirmed(a: OffloadNow.Ask.Confirm, o: OffloadNow.Outcome) {
        // Only what this screen's own dialog was about.
        if (Build.VERSION.SDK_INT < 30 || a.ids != confirming.toSet()) return
        val ids = confirming; confirming = ArrayList()
        if (!o.ok) { say(o.text); return }
        io.execute {
            val r = hub.delete.trash(ids)
            runOnUiThread {
                r.left.firstOrNull()?.let { (e, why) -> say("“${e.ref.name}” stays on the phone: $why.") }
                if (r.ask != null && (isFinishing || isDestroyed)) io.runCatching { execute { hub.delete.answered(r.asked.map { it.id }) } }.onFailure { hub.later { hub.delete.answered(r.asked.map { it.id }) } }
                else if (r.ask != null) ask(r.ask, r.asked.map { it.id }) else after(r.gone.map { it.id })
            }
        }
    }

    private fun ask(sender: android.content.IntentSender, ids: List<String>) {
        asked = ArrayList(ids)
        runCatching { askTrash.launch(IntentSenderRequest.Builder(sender).build()) }.onFailure { asked = ArrayList(); io.execute { hub.delete.answered(ids); load() } }
    }

    /** Some went to Recently deleted: if the PC has to say something more, it is asked now. */
    private fun after(ids: List<String>) {
        if (isFinishing || isDestroyed) return
        if (ids.any { runCatching { hub.index.get(it)?.state }.getOrNull() == State.LEAVING }) start(OffloadNow.Ask.Copy)
        load()
    }

    /** Android 10: its leave for one video after another, then all of them at once, with the PC there. */
    private fun next10() {
        val id = ask10.firstOrNull()
        if (id == null) { if (all10.isNotEmpty()) start(OffloadNow.Ask.Delete(all10.toList())); all10 = ArrayList(); load(); return }
        io.execute {
            val s = hub.index.get(id)?.let { hub.delete.leave10(it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (s == null) { ask10.remove(id); next10() }
                else runCatching { askLeave.launch(IntentSenderRequest.Builder(s).build()) }.onFailure { ask10.remove(id); all10.remove(id); next10() }
            }
        }
    }

    private fun say(s: String) = runOnUiThread { if (!isFinishing && !isDestroyed && s.isNotEmpty()) Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun start(a: OffloadNow.Ask) = runOnUiThread {
        notes = emptyList()
        if (!OffloadNow.ask(this, a)) say("Android didn't start it. Try again with VB Player open.")
        load()
    }

    companion object {
        const val TITLE = "📦 Free up space"
        const val NOTHING = "Nothing to free."
        private const val EXTRA_PRIVATE = "private"
        fun intent(c: Context, private: Boolean = false) = Intent(c, FreeUpActivity::class.java).putExtra(EXTRA_PRIVATE, private)
    }
}
