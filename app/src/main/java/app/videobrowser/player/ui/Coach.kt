package app.videobrowser.player.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import app.videobrowser.player.R
import app.videobrowser.player.clips.ClipsActivity
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.findNamed
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * The layer over a screen that points at one of its buttons (found by the name given it with
 * [named]) with a ring and says something about it in a bubble.
 *
 * [blocking]: a tip. The rest of the screen is dimmed and a tap anywhere moves on.
 * Otherwise a walkthrough step: touches pass through, so the button it points at can be pressed.
 */
@SuppressLint("ViewConstructor")
class Coach(private val activity: Activity, val blocking: Boolean) : FrameLayout(activity) {
    private val bubble = LinearLayout(activity)
    private val label = activity.text("", 15f)
    private val counter = activity.text("", 12f, R.color.muted)
    private val buttons = LinearLayout(activity)
    private var targetName: String? = null
    private val hole = RectF()
    private var hasHole = false
    private val dim = Paint().apply { color = 0xB3000000.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = activity.dp(3).toFloat()
        color = activity.color(R.color.gold)
    }
    private val path = Path()

    /** Called a few times a second while it shows (a walkthrough checks whether its step is done). */
    var onPoll: (() -> Unit)? = null
    /** A tap outside the bubble (tips only). */
    var onTap: (() -> Unit)? = null

    private val poll = object : Runnable {
        override fun run() {
            if (parent == null) return
            place()
            onPoll?.invoke()
            if (parent != null) postDelayed(this, POLL_MS)
        }
    }

    init {
        setWillNotDraw(false)
        bubble.orientation = LinearLayout.VERTICAL
        // Solid, so what's underneath doesn't show through the words.
        bubble.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(activity.color(R.color.surface2))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), activity.color(R.color.gold))
        }
        bubble.setPadding(dp(14), dp(10), dp(14), dp(8))
        bubble.isClickable = true
        bubble.elevation = dp(6).toFloat()
        label.setLineSpacing(0f, 1.1f)
        buttons.orientation = LinearLayout.HORIZONTAL
        buttons.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        bubble.addView(label, lp(MATCH, WRAP))
        bubble.addView(counter, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        bubble.addView(buttons, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        addView(bubble, flp(MATCH, WRAP, Gravity.CENTER).apply { marginStart = dp(16); marginEnd = dp(16) })
        if (blocking) {
            isClickable = true
            setOnClickListener { onTap?.invoke() }
        }
        named("coach")
    }

    /** What it says and points at now. [actions]: the bubble's buttons, the main one last. */
    fun set(text: String, target: String?, count: String, actions: List<Pair<String, () -> Unit>>) {
        label.text = text
        counter.text = count
        targetName = target
        buttons.removeAllViews()
        actions.forEachIndexed { i, (name, act) ->
            buttons.addView(activity.pill(name, primary = i == actions.lastIndex) { act() }.named("coach:$i"), lp(WRAP, WRAP).apply { marginStart = dp(6) })
        }
        contentDescription = text
        place()
    }

    fun text(): String = label.text.toString()
    fun target(): String? = targetName?.takeIf { hasHole }
    /** For tests: presses the bubble's button with this name. */
    fun press(name: String): Boolean {
        for (i in 0 until buttons.childCount) {
            val b = buttons.getChildAt(i) as? android.widget.TextView ?: continue
            if (b.text.toString() == name) { b.performClick(); return true }
        }
        return false
    }

    fun attach() {
        if (parent != null) return
        activity.findViewById<ViewGroup>(android.R.id.content).addView(this, flp(MATCH, MATCH))
        removeCallbacks(poll)
        postDelayed(poll, POLL_MS)
    }

    fun dismiss() {
        removeCallbacks(poll)
        (parent as? ViewGroup)?.removeView(this)
    }

    /** Finds the button it points at (it may have moved, or gone) and puts the bubble clear of it. */
    private fun place() {
        val t = targetName?.let { activity.window.decorView.findNamed(it) }?.takeIf { it.width > 0 && it.isShown }
        val old = RectF(hole)
        val had = hasHole
        if (t != null) {
            val at = IntArray(2); val me = IntArray(2)
            t.getLocationInWindow(at); getLocationInWindow(me)
            val pad = dp(4).toFloat()
            hole.set(at[0] - me[0] - pad, at[1] - me[1] - pad, at[0] - me[0] + t.width + pad, at[1] - me[1] + t.height + pad)
            hasHole = true
        } else {
            hasHole = false
        }
        val lpB = bubble.layoutParams as LayoutParams
        val gap = dp(12)
        val (gravity, top, bottom) = when {
            !hasHole || height == 0 -> Triple(Gravity.CENTER, 0, 0)
            // The button is in the top half: the bubble goes under it. Else over it.
            hole.centerY() < height / 2f -> Triple(Gravity.TOP, (hole.bottom + gap).toInt(), 0)
            else -> Triple(Gravity.BOTTOM, 0, (height - hole.top + gap).toInt())
        }
        if (lpB.gravity != gravity || lpB.topMargin != top || lpB.bottomMargin != bottom) {
            lpB.gravity = gravity; lpB.topMargin = top; lpB.bottomMargin = bottom
            bubble.layoutParams = lpB
        }
        if (had != hasHole || old != hole) invalidate()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (changed) post { place() }
    }

    override fun onDraw(canvas: Canvas) {
        val r = dp(10).toFloat()
        if (blocking) {
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            if (hasHole) path.addRoundRect(hole, r, r, Path.Direction.CW)
            canvas.drawPath(path, dim)
        }
        if (hasHole) canvas.drawRoundRect(hole, r, r, ring)
    }

    companion object {
        const val POLL_MS = 300L

        /** The tip or walkthrough step showing on this screen, if any. */
        fun of(activity: Activity): Coach? = activity.findViewById<ViewGroup>(android.R.id.content)?.findNamed("coach") as? Coach
    }
}

/**
 * 💡 What a screen's buttons do: a highlight on each with a sentence about it. Shown when the
 * screen's ? is tapped, and (only if ⚙ Settings → Help and tips → Show tips is on) once on each
 * screen the first time it's used. Off unless turned on.
 */
object Tips {
    class Step(val target: String?, val text: String)

    /**
     * Shows the tips called [key]. Steps whose button isn't on screen are left out.
     * [force]: the person tapped ?, so they show even if tips are off or were seen.
     * [helpTopic]: the last tip offers that ❓ Help page. False if nothing was shown.
     */
    fun show(activity: Activity, key: String, steps: List<Step>, force: Boolean = false, helpTopic: String? = null): Boolean {
        if (!Prefs.ready || activity.isFinishing) return false
        if (!force && (!Prefs.tips || key in Prefs.tipsSeen)) return false
        if (Coach.of(activity)?.blocking == true) return false
        if (Walkthroughs.active != null) { if (force) Walkthroughs.stop(activity) else return false }
        val root = activity.window.decorView
        val usable = steps.filter { it.target == null || root.findNamed(it.target)?.isShown == true }
        if (usable.isEmpty()) {
            if (force && helpTopic != null) { Help.show(activity, helpTopic); return true }
            return false
        }
        Prefs.tipsSeen = Prefs.tipsSeen + key
        val coach = Coach(activity, blocking = true)
        var i = 0
        fun showStep() {
            val last = i == usable.lastIndex
            val next = { if (last) coach.dismiss() else { i++; showStep() } }
            coach.onTap = next
            val actions = buildList<Pair<String, () -> Unit>> {
                // Shown by themselves: a way to stop them. Asked for with ?: no need.
                if (!force) add("No more tips" to {
                    Prefs.tips = false; coach.dismiss()
                    Toast.makeText(activity, "No more tips. Tap ? on any screen to see what its buttons do.", Toast.LENGTH_LONG).show()
                })
                if (last && helpTopic != null) add("❓ More help" to { coach.dismiss(); Help.show(activity, helpTopic) })
                add((if (last) "Got it" else "Next") to next)
            }
            coach.set("💡 " + usable[i].text, usable[i].target, if (usable.size > 1) "${i + 1} of ${usable.size}" else "", actions)
        }
        showStep()
        coach.attach()
        return true
    }

    /** A tip is up on this screen (the player keeps its controls showing meanwhile). */
    fun showing(activity: Activity) = Coach.of(activity)?.blocking == true
}

/**
 * 👣 "Show me how": a job done step by step. Each step says what to do and rings the button to
 * press; it moves on by itself when that has been done, across screens (library, player, …).
 */
object Walkthroughs {
    /** One step: what to do, the button to ring, and how it knows it's done (null: read it, then Next). */
    class Step(val text: String, val target: String? = null, val done: ((Activity) -> Boolean)? = null)
    /** [group]: where it's listed in 🎓 How do I…? */
    class Guide(val id: String, val title: String, val steps: List<Step>, val group: String = WATCHING)
    class Running(val guide: Guide, var index: Int, val clipsAtStart: Int, val privateAtStart: Int, val base: Map<String, Int> = emptyMap())

    const val WATCHING = "▶ Watching"
    const val LIBRARY = "📚 Your library"
    const val HOME = "🏠 Your home screen"

    var active: Running? = null
        private set

    private fun clipCount() = Store.all().sumOf { it.clips.size }
    private fun privateCount() = Store.all().count { Store.isPrivate(it.ref.key) }
    /** What a guide compares with to know it's done: how many of each there were when it started. */
    private fun counts() = mapOf(
        "playlists" to Store.playlists(private = false).size,
        "marks" to Store.all().sumOf { it.marks.size },
        "hidden" to Prefs.hiddenFolders.size,
    )
    private fun more(what: String) = (counts()[what] ?: 0) > (active?.base?.get(what) ?: Int.MAX_VALUE)
    private fun player(a: Activity) = a as? PlayerActivity
    private fun tile(a: Activity): VideoTile? = player(a)?.tiles?.firstOrNull()

    private val playOne = Step("Tap a video to play it.", "lib:first") { it is PlayerActivity }

    val guides = listOf(
        Guide("clip", "Save a clip", listOf(
            playOne,
            Step("Tap ✂ to open the clip tools.", "tile:clips") { player(it)?.clipToolsShowing() == true },
            Step("Play, or drag the bar, to where the clip should start. Then tap Set A.", "clip:a") { player(it)?.let { p -> p.clipToolsShowing() && p.marksSet().first } == true },
            Step("Now go to where it should end and tap Set B.", "clip:b") { player(it)?.let { p -> p.clipToolsShowing() && p.marksSet().second } == true },
            Step("Tap ★ Save clip.", "clip:save") { clipCount() > (active?.clipsAtStart ?: Int.MAX_VALUE) },
            Step("Saved. Your clips are in the Clips tab of the library, where the clip wall plays them. This clip plays again and again until you tap ✕ on it."),
        )),
        Guide("cut", "Cut out a boring part", listOf(
            playOne,
            Step("Tap ⋯ for everything else you can do with this video.", "tile:more") { p -> player(p)?.let { it.moreShowing() || tile(it)?.mode == VideoTile.Mode.EDIT } == true },
            Step("Tap 🎬 Cut out boring parts.", "more:29") { tile(it)?.mode == VideoTile.Mode.EDIT },
            Step("Go to where a boring stretch starts and tap Set A.", "edit:a") { player(it)?.let { p -> p.editToolsShowing() && p.marksSet().first } == true },
            Step("Go to where it ends and tap Set B.", "edit:b") { player(it)?.let { p -> p.editToolsShowing() && p.marksSet().second } == true },
            Step("Tap ✂ Cut A–B. The video plays on without that stretch.", "edit:cut") { tile(it)?.let { t -> t.mode == VideoTile.Mode.EDIT && !t.editDraft } == true },
            Step("Done. The edit is saved in the Edits tab; your video itself is untouched. To make a real video file of it: ⋯ → ⬇ Save the edit as a video file."),
        )),
        Guide("wall", "Start a clip wall", listOf(
            Step("Tap the Clips tab.", "tab:clips") { it is ClipsActivity || player(it)?.isWall() == true },
            Step("Tap ▦ Clip wall.", "clips:wall") { player(it)?.isWall() == true },
            Step("Each tile repeats its clip. On a tile, ⏭ shows another clip and ⏮ goes back. The strip at the bottom does it for all tiles; the button at its end sets when tiles move on by themselves."),
        )),
        Guide("hide", "Hide a video", listOf(
            Step("Long-press a video to pick it.", "lib:first") { (it as? MainActivity)?.picking() == true || privateCount() > (active?.privateAtStart ?: Int.MAX_VALUE) },
            Step("Tap 🔒 Hide, then Move into the vault: it leaves the phone's gallery, so other apps can't see it. The first time, you choose a PIN.", "lib:hide") { privateCount() > (active?.privateAtStart ?: Int.MAX_VALUE) },
            Step("It's hidden. Tap 🔒 Private and give your PIN to see it.", "chip:private") { it is PrivateActivity },
            Step("Here are your hidden videos. Long-press one, then 🔓 Unhide to put it back in the gallery and the library."),
        )),
        Guide("subs", "Add subtitles from a file", listOf(
            playOne,
            Step("Tap ⋯.", "tile:more") { p -> player(p)?.let { it.moreShowing() || tile(it)?.subtitleFile() != null } == true },
            Step("Tap 💬 Subtitles, then “A subtitle file…”, and pick your .srt file.", "more:32") { tile(it)?.subtitleFile() != null },
            Step("They show over the picture. Out of step? ⋯ → Subtitles → ⏱ Timing moves them earlier or later. They are remembered for this video."),
        )),
        Guide("mark", "Mark a moment to come back to", listOf(
            playOne,
            Step("Play, or drag the bar, to the moment. Then tap ⋯.", "tile:more") { p -> player(p)?.moreShowing() == true || more("marks") },
            Step("Tap 📍 Mark this moment.", "more:47") { more("marks") },
            Step("A yellow tick on the bar shows the mark. ⋯ → 📍 Marks lists them: tap one to go there, ✕ to delete it, ⏮ ⏭ for the one before or after."),
        )),
        Guide("playlist", "Make a playlist", listOf(
            Step("Long-press a video to pick it. Tap more to add them too.", "lib:first") { (it as? MainActivity)?.picking() == true || more("playlists") },
            Step("Tap ⋯ on the bar below, then 📃 Add to a playlist… → ＋ New playlist, and give it a name.", "lib:pickmore") { more("playlists") },
            Step("Your playlist has its own chip above the videos, next to Favorites. Tap it.", "chip:list:*") { (it as? MainActivity)?.showingList() == true || tile(it)?.listName != null },
            Step("Its videos, in its order. Tap ▶ Play: one tile plays them whole, one after another (🔀 Shuffle mixes them).", "lib:listplay") { tile(it)?.listName != null },
            Step("Playing your playlist. The chip on the video says which one is on. To change the order, long-press videos in the playlist, then ⋯ → Move to the top."),
        ), group = LIBRARY),
        Guide("filter", "Show only some videos", listOf(
            Step("Tap 🔎 next to sort. Pick a length, a shape, a quality or how far watched, then Show.", "lib:filter") { Prefs.libraryFilters.any },
            Step("Only those show now, and the 🔎 chip says which. Tap ✕ on it to see all your videos again.", "chip:filters") { !Prefs.libraryFilters.any },
            Step("All of them again. Filters are remembered until you clear them."),
        ), group = LIBRARY),
        Guide("folder", "Leave a folder out of the library", listOf(
            Step("Hold a folder's chip (📁) above the videos, then tap Leave out.", "chip:folder:*") { more("hidden") },
            Step("Its videos are left out here; they stay on the phone. To bring the folder back: ⋮ → ⚙ Settings → 📚 Library → Show again."),
        ), group = LIBRARY),
        Guide("dupes", "Find videos kept twice", listOf(
            Step("Tap ⋮, then 🧹 Find videos kept twice.", "lib:menu") { it is DuplicatesActivity },
            Step("Each group is one video kept more than once. The oldest is kept; tap another copy to keep that one instead. 🗑 deletes the extra copies, and their clips and marks move to the one kept."),
        ), group = LIBRARY),
        Guide("stats", "See how much you watch", listOf(
            Step("Tap ⋮, then 📊 Watch stats.", "lib:menu") { it is StatsActivity },
            Step("Today, a bar for each of the last seven days, and the videos you watch most (tap one to play it). Private videos are never counted here."),
        ), group = LIBRARY),
        Guide("widget", "Put Continue watching on the home screen", listOf(
            Step("Go to your phone's home screen and hold an empty spot until a menu shows."),
            Step("Tap Widgets, find VB Player, and drag Continue watching onto the home screen."),
            Step("It shows the last videos you stopped part way; tap one to carry on. Private videos never show there."),
        ), group = HOME),
        Guide("shortcuts", "Use the shortcuts on VB Player's icon", listOf(
            Step("Go to your phone's home screen (or the list of apps) and hold VB Player's icon."),
            Step("Tap ▶ Continue to carry on with your last video, ▦ Clip wall, or ✂ Clips. To keep one on the home screen, drag it out of the list."),
        ), group = HOME),
    )

    /** The guides in [group], in order. */
    fun inGroup(group: String) = guides.filter { it.group == group }

    /**
     * 🎓 How do I…?: every guide, by where you'd use it, and the gesture practice. Tap one and it
     * shows you each tap, moving on by itself once you've done it.
     */
    fun chooser(activity: Activity): androidx.appcompat.app.AlertDialog {
        lateinit var d: androidx.appcompat.app.AlertDialog
        val box = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(activity.dp(18), activity.dp(4), activity.dp(18), activity.dp(8))
        }
        fun row(glyph: String, label: String, name: String, go: () -> Unit) = box.addView(activity.text("$glyph  $label", 15f, R.color.text).apply {
            setPadding(0, activity.dp(10), 0, activity.dp(10))
            setOnClickListener { d.dismiss(); go() }
            named(name)
        })
        for (g in listOf(WATCHING, LIBRARY, HOME)) {
            box.addView(activity.text(g.uppercase(), 12f, R.color.muted, bold = true).apply { setPadding(0, activity.dp(12), 0, activity.dp(2)) })
            for (guide in inGroup(g)) row("👣", guide.title, "howto:${guide.id}") { start(activity, guide.id) }
        }
        box.addView(activity.text("MORE", 12f, R.color.muted, bold = true).apply { setPadding(0, activity.dp(12), 0, activity.dp(2)) })
        row("👆", "Practice the gestures", "howto:practice") { Tutorials.practice(activity) }
        row("❓", "Every help page", "howto:help") { Help.show(activity) }
        d = androidx.appcompat.app.AlertDialog.Builder(activity)
            .setTitle("🎓 How do I…?")
            .setView(android.widget.ScrollView(activity).apply { addView(box) })
            .setNegativeButton("Close", null)
            .show()
        return d
    }

    fun start(activity: Activity, id: String) {
        val g = guides.firstOrNull { it.id == id } ?: return
        if (g.id == "wall" && clipCount() == 0) {
            Toast.makeText(activity, "The clip wall plays your saved clips, so first: save a clip.", Toast.LENGTH_LONG).show()
            return start(activity, "clip")
        }
        stop(activity)
        active = Running(g, 0, clipCount(), privateCount(), counts())
        attach(activity)
    }

    /** A screen has come to the front: the step showing continues here. */
    fun attach(activity: Activity) {
        val r = active ?: return
        if (activity.isFinishing) return
        Coach.of(activity)?.dismiss()
        val coach = Coach(activity, blocking = false)
        fun show() {
            val steps = r.guide.steps
            val s = steps[r.index]
            val last = r.index == steps.lastIndex
            val next = { r.index++; show() }
            val done = s.done
            coach.set(
                s.text, s.target, "👣 ${r.guide.title}: step ${r.index + 1} of ${steps.size}",
                when {
                    last -> listOf("Done" to { stop(activity) })
                    // Something to read (or do outside VB Player): Next when ready.
                    done == null -> listOf("Stop" to { stop(activity) }, "Next" to next)
                    else -> listOf("Stop" to { stop(activity) }, "Skip this step" to next)
                },
            )
            coach.onPoll = if (last || done == null) null else {
                { if (active === r && r.guide.steps[r.index] === s && runCatching { done(activity) }.getOrDefault(false)) next() }
            }
        }
        show()
        coach.attach()
    }

    /** The screen is going away (another is coming to the front and takes over). */
    fun detach(activity: Activity) {
        Coach.of(activity)?.takeIf { !it.blocking }?.dismiss()
    }

    fun stop(activity: Activity? = null) {
        active = null
        activity?.let { a -> Coach.of(a)?.takeIf { !it.blocking }?.dismiss() }
    }
}
