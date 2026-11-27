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
    class Step(val text: String, val target: String? = null, val done: (Activity) -> Boolean = { false })
    class Guide(val id: String, val title: String, val steps: List<Step>)
    class Running(val guide: Guide, var index: Int, val clipsAtStart: Int, val privateAtStart: Int)

    var active: Running? = null
        private set

    private fun clipCount() = Store.all().sumOf { it.clips.size }
    private fun privateCount() = Store.all().count { Store.isPrivate(it.ref.key) }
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
            Step("Each tile repeats its clip. Tap ⏭ on a tile for another clip. ⋯ → Repeat each clip, turned off, lets the tiles move on by themselves."),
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
    )

    fun start(activity: Activity, id: String) {
        val g = guides.firstOrNull { it.id == id } ?: return
        if (g.id == "wall" && clipCount() == 0) {
            Toast.makeText(activity, "The clip wall plays your saved clips, so first: save a clip.", Toast.LENGTH_LONG).show()
            return start(activity, "clip")
        }
        stop(activity)
        active = Running(g, 0, clipCount(), privateCount())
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
            coach.set(
                s.text, s.target, "👣 ${r.guide.title}: step ${r.index + 1} of ${steps.size}",
                if (last) listOf("Done" to { stop(activity) })
                else listOf("Stop" to { stop(activity) }, "Skip this step" to next),
            )
            coach.onPoll = if (last) null else {
                { if (active === r && r.guide.steps[r.index] === s && runCatching { s.done(activity) }.getOrDefault(false)) next() }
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
