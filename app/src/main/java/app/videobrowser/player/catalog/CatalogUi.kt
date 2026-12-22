package app.videobrowser.player.catalog

import android.app.Activity
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.ui.PrivacyDialogs

/**
 * 🔎 The scene catalog's screens, shared by the player (one video) and the library (several):
 * fetching the detector once, looking through videos one after another, and saving close-ups.
 */
object CatalogUi {
    /** For tests: the detector is a stand-in, nothing to fetch. */
    @Volatile internal var needsModel = true

    private fun <D : android.app.Dialog> shown(a: Activity, d: D): D { PrivacyDialogs.protect(d, a); d.show(); return d }

    /** Runs [then] once the detector is here: asked about and fetched the first time (12 MB, once). */
    fun withModel(a: Activity, then: () -> Unit) {
        if (!needsModel || CatalogModel.ready(a)) { then(); return }
        shown(a, AlertDialog.Builder(a)
            .setTitle("🔎 Find the action and close-ups")
            .setMessage("VB Player looks at a picture every second or so and finds bodies in it, to mark the action, the breaks between, and close-ups of the hips or groin.\n\n" +
                "It first fetches the detector it uses (12 MB, once). Everything is looked at on this phone; no picture leaves it.")
            .setPositiveButton("Fetch and look") { _, _ -> fetch(a, then) }
            .setNegativeButton("Cancel", null)
            .create())
    }

    private fun fetch(a: Activity, then: () -> Unit) {
        val d = shown(a, AlertDialog.Builder(a).setTitle("🔎 Fetching the detector").setMessage("0 %").setCancelable(false)
            .setNegativeButton("Stop", null).create())
        var stop = false
        d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setOnClickListener { stop = true; d.dismiss() }
        Thread {
            val r = runCatching {
                var told = 0
                CatalogModel.download(a, { p ->
                    val pc = (p * 100).toInt()
                    if (pc != told) { told = pc; a.runOnUiThread { d.setMessage("$pc %") } }
                }, { stop })
            }
            a.runOnUiThread {
                if (d.isShowing) d.dismiss()
                if (a.isDestroyed || stop) return@runOnUiThread
                r.onSuccess { then() }.onFailure { Toast.makeText(a, "Couldn't fetch the detector: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    /** 🏷 Each close-up of [ref] as a clip in the categories close-up and groin or hips (none twice, none turned down with 👎). */
    fun saveCloseUps(ref: VideoRef, s: List<CatalogMath.Stretch>): Int {
        val existing = Store.clips(ref.key).map { it.start..it.end }
        val down = if (Store.isPrivate(ref.key)) emptyList() else FoundMath.turnedDown(Taste.verdicts(), ref.key, s)
        val made = CatalogMath.closeUpClips(s.filterNot { it in down }, existing)
        made.forEach { c ->
            val clip = Store.addClip(ref, c.startMs, c.endMs, 1, 0, null)
            Store.updateClip(ref.key, clip.copy(tags = c.tags))
        }
        return made.size
    }

    fun closeUpsSaved(a: Activity, n: Int) = Toast.makeText(a,
        if (n == 0) "Those close-ups are saved already" else "🏷 $n close-up${if (n == 1) "" else "s"} saved as clips: Clips → #close-up, or show them on the wall",
        Toast.LENGTH_LONG).show()

    /**
     * 🔎 Several videos looked through, one after another (those looked through before are kept as
     * they are), then what was found in all of them, with their close-ups to save as clips.
     */
    fun scanAll(a: Activity, refs: List<VideoRef>, onDone: () -> Unit = {}) {
        // 🖥 Only on the PC: not looked through, but what was found before is still listed.
        val videos = refs.filter { it.durationMs > 0 && (!it.isStored || Catalog.looks(a, it.key) != null) }.distinctBy { it.key }
        if (videos.isEmpty() && refs.isNotEmpty() && refs.all { it.isStored }) {
            Toast.makeText(a, "These videos are only on your PC. Bring them back to the phone to look through them.", Toast.LENGTH_LONG).show(); return
        }
        if (videos.isEmpty()) { Toast.makeText(a, "Play them for a moment first, so VB Player knows how long they are", Toast.LENGTH_LONG).show(); return }
        val todo = videos.filter { Catalog.looks(a, it.key) == null }
        if (todo.isEmpty()) { summary(a, videos, 0); onDone(); return }
        withModel(a) {
            var stopped = false
            var failed = 0
            var interrupted = 0
            val d = shown(a, AlertDialog.Builder(a).setTitle("🔎 Looking through ${todo.size} video${if (todo.size == 1) "" else "s"}")
                .setMessage("Starting…").setPositiveButton("Hide", null)
                .setNegativeButton("Stop") { _, _ -> stopped = true; Catalog.cancel() }.create())
            fun next(i: Int) {
                if (stopped || a.isDestroyed) return
                if (i >= todo.size) {
                    if (d.isShowing) d.dismiss()
                    summary(a, videos, failed, interrupted)
                    onDone()
                    return
                }
                Catalog.scan(a, todo[i]) { scan ->
                    if (a.isDestroyed || stopped) return@scan
                    if (!scan.done) {
                        if (d.isShowing) d.setMessage("Video ${i + 1} of ${todo.size} · ${(scan.progress * 100).toInt()} %\nIt goes on if you hide this.")
                        return@scan
                    }
                    // A scan stopped for another video (one started in the player meanwhile) counts as not looked through.
                    if (scan.cancelled) interrupted++ else if (scan.failed != null) failed++
                    next(i + 1)
                }
            }
            next(0)
        }
    }

    /** What was found in [videos]: how many have action, and their close-ups (saved as clips with one tap). */
    internal fun summary(a: Activity, videos: List<VideoRef>, failed: Int, interrupted: Int = 0): AlertDialog {
        val found = videos.mapNotNull { r -> Catalog.stretches(a, r)?.let { r to it } }
        val withAction = found.count { (_, s) -> s.any { it.kind == CatalogMath.Kind.ACTION } }
        val closeUps = found.sumOf { (_, s) -> s.count { it.kind == CatalogMath.Kind.CLOSE_GENITALS || it.kind == CatalogMath.Kind.CLOSE_HIPS } }
        val msg = buildString {
            append("${found.size} video${if (found.size == 1) "" else "s"} looked through: the action found in $withAction, $closeUps close-up${if (closeUps == 1) "" else "s"}.")
            if (failed > 0) append("\n\n$failed couldn't be read.")
            if (interrupted > 0) append("\n\n$interrupted ${if (interrupted == 1) "was" else "were"} stopped to look at another video first: ask again to look ${if (interrupted == 1) "at it" else "at them"} too.")
            append("\n\nIn the player, ⋯ → What's in this video shows each one, and ✂ Keep the action takes out its breaks.")
        }
        val b = AlertDialog.Builder(a).setTitle("🔎 Done").setMessage(msg)
        if (closeUps > 0) b.setPositiveButton("🏷 Save all close-ups as clips") { _, _ ->
            closeUpsSaved(a, found.sumOf { (r, s) -> saveCloseUps(r, s) })
        }
        // 🔎 Everything found, in every video looked through, in one list.
        if (found.isNotEmpty()) b.setNeutralButton("🔎 See them") { _, _ ->
            a.startActivity(FoundActivity.intent(a, private = videos.any { Store.isPrivate(it.key) }))
        }
        b.setNegativeButton("Close", null)
        return shown(a, b.create())
    }

    /** 🧠 What a scene's evidence says, in a few words. */
    internal fun tasteLine(e: TasteMath.Evidence, choice: TasteMath.Choice): String {
        val fmt = app.videobrowser.player.util.Format::dur
        val pc = (e.skipShare * 100).toInt()
        val learned = when (TasteMath.verdict(e)) {
            TasteMath.Verdict.UNSURE -> "not enough seen yet (${fmt(e.totalMs)} of ${fmt(TasteMath.MIN_EVIDENCE_MS)})"
            TasteMath.Verdict.SKIPPED -> "you usually skip it ($pc % of ${fmt(e.totalMs)})"
            TasteMath.Verdict.WATCHED -> "you usually watch it (skipped $pc % of ${fmt(e.totalMs)})"
            TasteMath.Verdict.MIXED -> "sometimes skipped ($pc % of ${fmt(e.totalMs)})"
        }
        return when (choice) {
            TasteMath.Choice.ALWAYS -> "Always skipped (your choice). Learned: $learned"
            TasteMath.Choice.NEVER -> "Never skipped (your choice). Learned: $learned"
            TasteMath.Choice.LEARN -> learned.replaceFirstChar { it.uppercase() }
        }
    }

    /**
     * 🧠 What VB Player learned from your skips and star ratings: each kind of scene, whether you
     * usually skip it, and your own say over it; skipping them while watching; forgetting.
     */
    fun showTaste(a: Activity): AlertDialog {
        val ev = Taste.evidence(a, fresh = true)
        val ch = Taste.choices()
        val skip = TasteMath.toSkip(ev, ch)
        val rows = ArrayList<Pair<String, () -> Unit>>()
        for (s in TasteMath.SCENES) {
            val c = ch[s] ?: TasteMath.Choice.LEARN
            rows += ((if (s in skip) "⏭ " else "▶ ") + s.label + "\n" + tasteLine(ev[s] ?: TasteMath.Evidence(), c)) to { chooseFor(a, s) }
        }
        rows += "🧠 Skip these while watching: ${if (Prefs.skipLearned) "on" else "off"}" to {
            Prefs.skipLearned = !Prefs.skipLearned
            Toast.makeText(a, if (Prefs.skipLearned) "⏭ Scenes marked ⏭ are jumped over as videos play (where they were looked through)" else "Scenes play as they are", Toast.LENGTH_SHORT).show()
            showTaste(a)
        }
        rows += "🗑 Forget what watching taught" to {
            shown(a, AlertDialog.Builder(a).setTitle("Forget what watching taught?")
                .setMessage("The time watched and skipped is cleared. Star ratings stay on their clips and still count, and so do 👍 and 👎 in 🔎 Found; your own choices stay.")
                .setPositiveButton("Forget") { _, _ -> Taste.forget(); showTaste(a) }
                .setNegativeButton("Cancel", null).create())
        }
        val head = android.widget.TextView(a).apply {
            text = "🧠 What you usually skip\n\nLearned on this phone from videos looked through with 🔎: the time you watch or jump over each kind of scene, clips you rate (4–5 ★ for, 1–2 ★ against), and 👍 or 👎 in 🔎 Found. " +
                "A scene is judged after ${app.videobrowser.player.util.Format.dur(TasteMath.MIN_EVIDENCE_MS)} of it; skipped ${(TasteMath.SKIP_SHARE * 100).toInt()} % of the time or more counts as usually skipped. " +
                "Not the private area's, and nothing while watch history is off. Tap a scene to decide yourself."
            textSize = 14f
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p / 2)
        }
        return shown(a, AlertDialog.Builder(a).setCustomTitle(head)
            .setItems(rows.map { it.first }.toTypedArray()) { _, i -> rows[i].second() }
            .setNegativeButton("Close", null).create())
    }

    private fun chooseFor(a: Activity, s: TasteMath.Scene) {
        val options = listOf(
            TasteMath.Choice.LEARN to "🧠 Learn from what I do",
            TasteMath.Choice.ALWAYS to "⏭ Always skip it",
            TasteMath.Choice.NEVER to "▶ Never skip it",
        )
        val now = Taste.choices()[s] ?: TasteMath.Choice.LEARN
        shown(a, AlertDialog.Builder(a).setTitle(s.label)
            .setSingleChoiceItems(options.map { it.second }.toTypedArray(), options.indexOfFirst { it.first == now }) { d, i ->
                Taste.choose(s, options[i].first); d.dismiss(); showTaste(a)
            }
            .setNegativeButton("Cancel") { _, _ -> showTaste(a) }.create())
    }
}
