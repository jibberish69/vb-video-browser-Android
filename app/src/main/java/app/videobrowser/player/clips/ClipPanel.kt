package app.videobrowser.player.clips

import app.videobrowser.player.player.ClipNames
import app.videobrowser.player.player.MainBatch
import app.videobrowser.player.player.NudgeMath
import app.videobrowser.player.player.EditPlan
import app.videobrowser.player.data.Prefs
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.SeekParameters
import app.videobrowser.player.R
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Store
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.util.buzz
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.undoBar
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * ✂ Clip tools for one video: mark A and B, nudge them, preview the loop, save it as a clip
 * (with stars, a repeat count and the current zoom), and play or manage saved clips.
 */
@SuppressLint("ViewConstructor")
@OptIn(UnstableApi::class)
class ClipPanel(context: Context, private val activity: PlayerActivity) : LinearLayout(context), TrimBar.Listener {
    var tile: VideoTile? = null
        private set
    private var videoKey: String? = null
    private var videoUri: String? = null
    private var videoOpen = -1
    private var a = -1L
    private var b = -1L
    private val markHistory = ClipSelection.History()
    private var lockLength = false
    private var dragOriginal: ClipSelection.Range? = null

    private fun selection() = ClipSelection.Range(a, b)

    private data class SelectionSession(val tile: VideoTile, val key: String, val uri: String, val open: Int)

    private fun selectionAllowed(t: VideoTile): Boolean {
        val ref = t.ref ?: return false
        if (t.mode != VideoTile.Mode.NORMAL) return false
        if (activity.privatePlayer()) return app.videobrowser.player.data.Privacy.unlocked && !app.videobrowser.player.data.Privacy.decoy
        val uri = android.net.Uri.parse(ref.uri)
        return uri.authority != "${context.packageName}.files" && !Store.isPrivate(ref.key) &&
            !Store.isPrivateUri(ref.uri) && !Store.isPrivateNow(ref) &&
            !app.videobrowser.player.edits.VideoFiles.isPrivateFile(context, ref.uri)
    }

    private fun selectionSession(): SelectionSession? {
        val t = tile?.takeIf { selectionAllowed(it) } ?: return null
        val ref = t.ref ?: return null
        return SelectionSession(t, ref.key, ref.uri, t.opens)
    }

    private fun current(session: SelectionSession): VideoTile? = tile?.takeIf {
        it === session.tile && it.ref?.key == session.key && it.ref?.uri == session.uri && it.opens == session.open && selectionAllowed(it)
    }

    /** Which of A and B are set. */
    fun marksSet() = (a >= 0) to (b >= 0)
    private var target = 'A'
    private var repeat = 1
    private var rating = 0

    private val header: TextView
    private val aLabel: TimeLabel
    private val bLabel: TimeLabel
    private val targetLabel: TextView
    private val repeatButton: TextView
    private val starsRow = LinearLayout(context)
    private val list = LinearLayout(context)
    /** ✂ Marking a new clip, and ▤ the saved clips (tabs). */
    private val markBox = LinearLayout(context)
    private val mainBox = LinearLayout(context)
    /** ✂ Going through several videos: which one this is. */
    private val mainCount = context.text("", 12f, R.color.muted)
    private lateinit var mainTrim: View
    private lateinit var slowButton: com.google.android.material.button.MaterialButton
    private var slow = 1f
    /** ✂ Stretches marked to remove from this video, until ✂ Apply: kept with the video, so they're there next time. */
    private var removals: List<LongRange> = emptyList()
        set(v) {
            field = v
            if (!loadingRemovals) tile?.ref?.let { Store.setRemovals(it, v) }
        }
    private var loadingRemovals = false
    /** ✂ Marking what goes rather than clips: A–B's main button marks it to remove. */
    private var removeMode = false
    private lateinit var saveButton: com.google.android.material.button.MaterialButton
    private lateinit var removeButton: com.google.android.material.button.MaterialButton
    private lateinit var modeButton: com.google.android.material.button.MaterialButton
    private lateinit var quickButton: com.google.android.material.button.MaterialButton
    private lateinit var loopButton: com.google.android.material.button.MaterialButton
    /** Under A and B: the main button with ⚡ Quick. Under the strip: 🔁 Loop, 🐢 and the other one. */
    private val actionsRow = LinearLayout(context)
    private val loopsRow = LinearLayout(context)

    /** The main button (✓ Save clip, or ✂ Mark A–B to remove) goes big beside ⚡ Quick; the other one under the strip. */
    private fun placeMainButtons() {
        val main = if (removeMode) removeButton else saveButton
        val other = if (removeMode) saveButton else removeButton
        actionsRow.removeAllViews(); loopsRow.removeAllViews()
        actionsRow.addView(main, lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
        actionsRow.addView(quickButton, lp(WRAP, WRAP))
        loopsRow.addView(loopButton, lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
        loopsRow.addView(slowButton, lp(WRAP, WRAP).apply { marginEnd = dp(6) })
        loopsRow.addView(other, lp(WRAP, WRAP))
    }
    private val removeBox = LinearLayout(context)
    private val removeLabel = context.text("", 13f, R.color.text, bold = true)
    /** ✨ Scenes are being found to place A and B by. */
    private var suggesting = false

    /** ✨ A after the intro and B before the credits, from the scene changes (found first if need be). */
    private fun suggestMainPart() {
        val t = tile ?: return
        val ref = t.ref ?: return
        val d = t.duration().takeIf { it > 1_000 } ?: ref.durationMs
        val cuts = SceneFinder.known(ref.uri, d)
        if (cuts != null) { applySuggestion(cuts, d); return }
        suggesting = true
        findScenes()
    }

    private fun applySuggestion(cuts: List<Long>, d: Long) {
        suggesting = false
        val (sa, sb) = app.videobrowser.player.player.MainPartMath.suggest(cuts, d)
        a = sa; b = sb; target = 'A'
        Toast.makeText(context, if (sa == 0L && sb == d) "No clear intro or credits found: drag A and B yourself" else "✨ ${Format.dur(sa)}–${Format.dur(sb)}: check both ends, then ✓ Keep", Toast.LENGTH_LONG).show()
        tile?.player?.seekTo(sa)
        paint()
    }
    private lateinit var categoryButton: TextView
    /** 🗂 Tags given to each clip saved from here on (until changed). */
    internal var nextTags: Set<String> = emptySet()
        private set

    private fun knownTags() = (Store.allTags(private = false) + Store.allTags(private = true)).map { it.first }.distinct()
        .let { all -> if (activity.privatePlayer()) all else Store.allTags(private = false).map { it.first } }

    private fun chooseCategory() {
        app.videobrowser.player.ui.TagDialog.show(context, "🗂 Category for the clips you save next", knownTags(), nextTags) { chosen ->
            nextTags = chosen
            categoryButton.text = if (chosen.isEmpty()) "🗂 Category: none" else "🗂 " + chosen.joinToString(" ") { "#$it" }
        }
    }

    private val justSavedBox = LinearLayout(context)
    private val justSavedChips = com.google.android.material.chip.ChipGroup(context).apply { isSingleLine = true }
    /** The clip the quick chips tag: its video's key and its id. */
    private var justSaved: Pair<String, String>? = null

    /** 🏷 The quick chips for the clip just saved (ticked as it has them); gone for another video. */
    private fun paintJustSaved() {
        val (key, id) = justSaved ?: return run { justSavedBox.visibility = GONE }
        val clip = Store.clips(key).firstOrNull { it.id == id }
        if (clip == null || tile?.ref?.key != key) { justSaved = null; justSavedBox.visibility = GONE; return }
        justSavedBox.visibility = VISIBLE
        justSavedChips.removeAllViews()
        val quick = Prefs.quickTags.map { it.lowercase(java.util.Locale.ROOT) }.distinct()
        (clip.tags.filter { it !in quick } + quick).forEach { t ->
            justSavedChips.addView(com.google.android.material.chip.Chip(context).apply {
                text = t
                isCheckable = true
                isChecked = t in clip.tags
                named("clip:justSaved:$t")
                setOnCheckedChangeListener { _, on ->
                    val now = Store.clips(key).firstOrNull { it.id == id } ?: return@setOnCheckedChangeListener
                    Store.updateClip(key, now.copy(tags = if (on) (now.tags + t).distinct() else now.tags - t))
                }
            })
        }
    }

    /** A clip just saved gets the category chosen. */
    private fun categorize(key: String, c: Clip): Clip =
        if (nextTags.isEmpty()) c else c.copy(tags = (c.tags + nextTags).distinct()).also { Store.updateClip(key, it) }
    private val nudgeButtons = ArrayList<TextView>()

    /** Inside a clip (the strip closed up on part of the video): the finer steps. */
    private fun fine() = trim.zoomed
    private fun steps() = Prefs.nudgeSteps(fine())

    private fun paintNudges() {
        val s = steps()
        nudgeButtons.forEachIndexed { i, b ->
            b.text = NudgeMath.label(i, s[i])
            b.contentDescription = "Move the mark ${NudgeMath.label(i, s[i])}. Hold to change the step"
        }
    }

    /** Hold a nudge button: how far it moves the mark (in seconds), for whole videos or inside a clip. */
    private fun askStep(slot: Int) {
        val fine = fine()
        val now = Prefs.nudgeSteps(fine)
        val field = android.widget.EditText(context).apply {
            setText(java.math.BigDecimal(now[slot]).divide(java.math.BigDecimal(1000)).stripTrailingZeros().toPlainString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            selectAll()
            named("clip:stepField")
        }
        AlertDialog.Builder(context)
            .setTitle((if (slot < 2) "Back" else "On") + " by how many seconds?")
            .setMessage(if (fine) "Inside a clip (the strip closed up on it)." else "On the whole video.")
            .setView(android.widget.FrameLayout(context).apply { setPadding(dp(20), 0, dp(20), 0); addView(field) })
            .setPositiveButton("Set") { _, _ ->
                val v = NudgeMath.parse(field.text.toString())
                if (v == null) { Toast.makeText(context, "Type seconds, like 0.25 or 3", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                Prefs.setNudgeSteps(fine, now.toMutableList().also { it[slot] = v })
                paintNudges()
            }
            .setNeutralButton("Back to the usual") { _, _ -> Prefs.setNudgeSteps(fine, null); paintNudges() }
            .setNegativeButton("Cancel", null)
            .show()
    }
    private lateinit var buildTab: TextView
    private val buildBox = LinearLayout(context)
    private var building = false
    /** ✂ Asking for the video's main part (A and B start at its very start and end). */
    internal var askingMain = false
        private set
    private lateinit var compactRow: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var compactA: TextView
    private lateinit var compactB: TextView
    /** "✂ Clips · name", ⋮, ? and X; in landscape the tabs too (no room for a bar of their own). */
    private val headerRow = LinearLayout(context)
    private var compact = false
    private val savedBox = LinearLayout(context)
    private lateinit var markTab: TextView
    private lateinit var savedTab: TextView
    private var showingSaved = false
    /** Each saved clip's own short timeline (the playing place moves along them). */
    private val rowBars = ArrayList<TrimBar>()
    private val listTitle: TextView
    private val loopAll: TextView
    /** ⬇ All this video's clips as one new video file. */
    private val saveAll: TextView
    /** 🎞 The strip of pictures with A and B to drag. */
    private val trim = TrimBar(context, this).apply { named("clip:trim") }
    private val sceneButton: TextView
    private val sceneLabel: TextView
    private val saveScenes: TextView
    private val sceneChips = LinearLayout(context)
    private val sceneStrip: android.widget.HorizontalScrollView
    /** 🎬 The scenes found in this video (empty: not looked, or none). */
    private var scenes: List<LongRange> = emptyList()
    private var sceneScan: SceneFinder.Scan? = null
    private val zoomButton: TextView
    private var lastSeekAt = 0L
    private val tick = object : Runnable {
        override fun run() {
            val t = tile ?: return
            trim.setVideo(t.ref?.uri, t.duration())
            val at = t.position()
            trim.playhead = at
            for (b in rowBars) b.playhead = at
            postDelayed(this, 200)
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.panel_bg)
        setPadding(dp(12), dp(8), dp(12), dp(10))
        isClickable = true // keep touches from reaching the videos underneath

        // One small row: the player shows the video's name above already, so it's small here (for
        // which tile is being clipped, with several playing); ⋮ holds the compact bar and the rest.
        header = context.text("✂ Clips", 12f, R.color.muted, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            named("clip:title")
        }
        headerRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(header, lp(0, WRAP, 1f))
            addView(smallIcon(R.drawable.ic_more_vert, "More clip tools: compact bar, start and end of the video, selection tools") { moreMenu(it) }.named("clip:more"))
            addView(smallIcon(R.drawable.ic_help, "What the buttons do") { activity.clipTips(force = true) }.named("clip:help"))
            addView(smallIcon(R.drawable.ic_close, "Close the clip tools") { activity.hideClips() }.named("clip:close"))
            named("clip:header")
        }
        addView(headerRow, lp(MATCH, WRAP))
        compactRow = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            compactA = context.pill("A") { setMark('A') }.apply { contentDescription = "Set start at playhead" }
            compactB = context.pill("B") { setMark('B') }.apply { contentDescription = "Set end at playhead" }
            addView(compactA, lp(0, WRAP, 1f))
            addView(compactB, lp(0, WRAP, 1f))
            addView(context.iconButton(R.drawable.ic_repeat, "Preview marked range") { preview() })
            addView(context.pill("Save") { save() })
            // ⤢ Back to the full tools (A–B strip, Mark / Saved / Build), remembered like the compact bar.
            addView(context.barButton("⤢", "Full clip tools") { showTab(false); Prefs.compactClips = false }.named("clip:full"))
        }
        addView(compactRow, lp(MATCH, WRAP))
        // 🏷 The clip just saved: its quick categories, under the compact bar, or in the tools under the strip
        // (scrolling with them, so they never push ★ Save clip out of view): see placeJustSaved.

        // The tabs: ✂ marking a new clip, ▤ the clips saved (each with its own short timeline), 🧩 building a timeline.
        markTab = context.pill("✂ Mark") { showTab(false) }.apply { tabLook(); named("clips:tab:mark") }
        savedTab = context.pill("▤ Saved") { showTab(true) }.apply { tabLook(); named("clips:tab:saved") }
        buildTab = context.pill("🧩 Build") { showBuild() }.apply { tabLook(); named("clips:tab:build") }
        tabs = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(markTab, lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
            addView(savedTab, lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
            addView(buildTab, lp(0, WRAP, 1f))
        }
        // (The tabs go at the bottom, under what they show: added last.)

        markBox.orientation = VERTICAL
        // ✂ Where the video really starts and ends: only when asked for (⋮, or videos picked in the library).
        mainBox.apply {
            orientation = VERTICAL
            visibility = GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(context.color(R.color.surface))
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(context.text("✂ Where does it really start and end?", 15f, R.color.text, bold = true), lp(0, WRAP, 1f))
                addView(context.iconButton(R.drawable.ic_help, "What Trim and Clip only do") { mainPartHelp() }.named("clip:mainHelp"))
            }, lp(MATCH, WRAP))
            // One line here; what ✂ Trim and ✓ Clip only do is behind ?.
            addView(context.text("Drag A past the intro and B to before the credits.", 13f, R.color.muted))
            mainTrim = context.pill("✂ Trim the video", primary = true) { trimMainPart() }.named("clip:mainTrim")
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(mainTrim, lp(0, WRAP, 1f).apply { marginEnd = dp(8) })
                addView(context.pill("✓ Clip only") { keepMainPart() }.named("clip:mainKeep"), lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(context.pill("▶ Preview") { previewCut() }.apply { contentDescription = "Play the first and last seconds of what stays" }.named("clip:mainPreview"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                addView(context.pill("✨ Suggest") { suggestMainPart() }.named("clip:mainSuggest"), lp(WRAP, WRAP).apply { marginEnd = dp(8) })
                addView(context.pill("Skip") { skipMainPart() }.named("clip:mainSkip"), lp(WRAP, WRAP))
            }, lp(MATCH, WRAP).apply { topMargin = dp(2) })
            addView(mainCount, lp(MATCH, WRAP))
            named("clip:main")
        }
        // ✂ The clipping tools first, all in view without scrolling: A and B, the button that saves
        // A–B, and the strip of pictures. The rest is below them.
        aLabel = mark('A')
        bLabel = mark('B')
        val marks = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(aLabel, lp(0, WRAP, 1f))
            addView(context.pill("Set A") { setMark('A') }.named("clip:a"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(bLabel, lp(0, WRAP, 1f))
            addView(context.pill("Set B") { setMark('B') }.named("clip:b"), lp(WRAP, WRAP))
            named("clip:marks")
        }
        markBox.addView(marks, lp(MATCH, WRAP))
        // The big button A–B is for (★ Save clip; ✂ Mark A–B to remove while marking what goes) with ⚡ Quick.
        saveButton = context.pill(if (Prefs.clipStars) "★ Save clip" else "✓ Save clip", primary = true) { save() }.apply {
            contentDescription = "Save A to B as a clip"
        }.named("clip:save")
        // ✂ Or the opposite: A–B is the part that goes.
        removeButton = context.pill("✂ Remove") { removePart() }.apply { contentDescription = "Mark A–B to remove" }.named("clip:remove")
        quickButton = context.pill("⚡ Quick") { quick() }.apply { contentDescription = "A here and B a few seconds on" }.named("clip:quick")
        actionsRow.apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; named("clip:actions") }
        markBox.addView(actionsRow, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        markBox.addView(trim, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        // ✂ Where the video really starts and ends (when asked for): under the strip it asks to drag, so
        // A, B and the strip stay in view above it.
        markBox.addView(mainBox, lp(MATCH, WRAP).apply { topMargin = dp(4); bottomMargin = dp(2) })
        // 🏷 Right after a save, its quick categories: here, under the strip (see placeJustSaved).
        markBox.addView(justSavedBox, lp(MATCH, WRAP).apply { topMargin = dp(2) })
        loopButton = context.pill("🔁 Loop A–B") { preview() }.named("clip:loop")
        // 🐢 The loop in slow motion: tap through ½×, ¼× and back to normal.
        slowButton = context.pill("🐢 1×") { cycleSlow() }.apply { contentDescription = "Slow motion for the loop" }.named("clip:slow")
        loopsRow.apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        markBox.addView(loopsRow, lp(MATCH, WRAP).apply { topMargin = dp(2) })
        placeMainButtons()

        // 🎬 Scene finder: where the picture changes, as ticks on the strip and as scenes to tap.
        sceneButton = context.pill("🎬 Find scenes") { findScenes() }.named("clip:scenes")
        sceneLabel = context.text("", 13f, R.color.muted)
        saveScenes = context.pill("★ All as clips") { saveAllScenes() }.named("clip:savescenes").apply { visibility = GONE }
        markBox.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(sceneButton, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
            addView(sceneLabel, lp(0, WRAP, 1f))
            addView(saveScenes, lp(WRAP, WRAP))
        }, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        sceneChips.orientation = HORIZONTAL
        sceneStrip = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(sceneChips)
            visibility = GONE
            named("clip:scenelist")
        }
        markBox.addView(sceneStrip, lp(MATCH, WRAP).apply { topMargin = dp(2) })

        targetLabel = context.text("", 13f, R.color.muted)
        val nudges = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(targetLabel, lp(0, WRAP, 1f))
            // Four steps back and on: hold one to change it; finer inside a clip (the strip closed up).
            for (slot in 0..3) {
                val b = context.barButton("", "Move the mark") { nudge(NudgeMath.signed(slot, steps()[slot])) }.apply {
                    textSize = 14f
                    setOnLongClickListener { askStep(slot); true }
                    named("clip:nudge$slot")
                }
                nudgeButtons += b
                addView(b)
            }
        }
        zoomButton = context.barButton("🔍", "Close up on the clip in the strip (again: the whole video)") { toggleZoom() }.apply { textSize = 14f; named("clip:zoom") }
        nudges.addView(zoomButton)
        markBox.addView(nudges, lp(MATCH, WRAP).apply { topMargin = dp(2) })

        repeatButton = context.barButton("1×", "How many times the clip plays") { cycleRepeat() }.apply { textSize = 14f }
        // 🎬 / ✂ What A–B marks: clips to keep, or parts to take out (its main button swaps).
        modeButton = context.pill("Marking: 🎬 clips") { setRemoveMode(!removeMode) }.apply {
            contentDescription = "Switch between marking clips and marking parts to remove"
        }.named("clip:mode")
        markBox.addView(modeButton, lp(WRAP, WRAP).apply { topMargin = dp(4) })
        // ✂ What's marked to go: applied together, as one new file.
        removeBox.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
            addView(removeLabel, lp(0, WRAP, 1f))
            addView(context.pill("↩") { removals = removals.dropLast(1); paint() }.apply { contentDescription = "Take back the last part marked to remove" }.named("clip:removeUndo"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(context.pill("✂ Apply…", primary = true) { applyRemovals() }.named("clip:removeApply"))
        }
        markBox.addView(removeBox, lp(MATCH, WRAP).apply { topMargin = dp(2) })
        // 🗂 The category (tags) the next clips saved get, so scenes are sorted as they're marked.
        categoryButton = context.pill("🗂 Category: none") { chooseCategory() }.named("clip:category")
        markBox.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            categoryButton.maxLines = 1
            categoryButton.ellipsize = android.text.TextUtils.TruncateAt.END
            addView(categoryButton, lp(0, WRAP, 1f).apply { marginEnd = dp(6) })
            addView(context.pill("Selection tools") { selectionTools() }.named("clip:selectionTools"))
        }, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        // 🏷 Right after a save: the quick categories, one tap each, for the clip just saved.
        justSavedBox.apply {
            orientation = VERTICAL
            visibility = GONE
            addView(context.text("🏷 Category for the clip just saved", 12f, R.color.muted), lp(MATCH, WRAP))
            addView(android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(justSavedChips)
            }, lp(MATCH, WRAP))
            named("clip:justSaved")
        }
        val extras = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(context.text("Plays", 13f, R.color.muted))
            addView(repeatButton)
            addView(View(context), lp(0, 1, 1f))
            addView(context.text("Stars", 13f, R.color.muted).apply { setPadding(0, 0, dp(4), 0) })
            addView(starsRow)
        }
        markBox.addView(extras, lp(MATCH, WRAP))
        paintStars()
        addView(ScrollView(context).apply { addView(markBox) }, lp(MATCH, 0, 1f))

        // ▤ Saved clips: each with the frames of its own stretch, and A and B to fine-tune.
        savedBox.orientation = VERTICAL
        listTitle = context.text("", 13f, R.color.muted).apply { setPadding(0, dp(2), 0, dp(2)) }
        // All the saved clips of this video, one after another, round and round (remembered for this video).
        loopAll = context.pill("🔁 Loop all") { tile?.let { activity.loopClipsOf(it) } }
        saveAll = context.pill("⬇ Save as a video") { tile?.ref?.let { activity.saveClipsAsVideo(listOf(it)) } }.named("clip:saveall")
        savedBox.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(listTitle, lp(0, WRAP, 1f))
            addView(saveAll, lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            addView(loopAll, lp(WRAP, WRAP))
        }, lp(MATCH, WRAP))
        list.orientation = VERTICAL
        savedBox.addView(ScrollView(context).apply { addView(list) }, lp(MATCH, 0, 1f))
        addView(savedBox, lp(MATCH, 0, 1f))

        // 🧩 Build: the timeline (the 🧩 Timeline tab's) above this video's clips, to add, repeat and order.
        buildBox.orientation = VERTICAL
        buildBox.visibility = GONE
        addView(buildBox, lp(MATCH, 0, 1f))
        // ✂ Mark / ▤ Saved / 🧩 Build at the bottom, a bar under what the chosen one shows (in landscape: in the header).
        tabs.named("clips:tabs")
        placeTabs()
        if (Prefs.compactClips) showCompact() else showTab(false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // At most a little over half the screen, so the video stays in view above (the saved clips, a bit more).
        // In landscape the screen is low: a little more of it, so A, B, ★ Save clip and the strip all fit.
        val cap = (resources.displayMetrics.heightPixels * (if (showingSaved || landscape()) 0.66f else 0.55f)).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }

    private fun landscape() = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    /** The tabs: a bar at the bottom; in landscape (low on height) beside the title in the header. */
    private fun placeTabs() {
        val inHeader = landscape()
        val parent = tabs.parent as? android.view.ViewGroup
        if (parent != null && (parent === headerRow) == inHeader) return
        parent?.removeView(tabs)
        if (inHeader) {
            headerRow.addView(tabs, 1, lp(0, WRAP, 1.6f).apply { marginStart = dp(6); marginEnd = dp(4) })
        } else addView(tabs, lp(MATCH, WRAP).apply { topMargin = dp(4) })
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
        super.onConfigurationChanged(newConfig)
        placeTabs()
        requestLayout()
    }

    /** 🏷 The just-saved chips: under the compact bar while it shows, else in the tools under the strip. */
    private fun placeJustSaved() {
        val want: android.view.ViewGroup = if (compact) this else markBox
        if (justSavedBox.parent === want) return
        (justSavedBox.parent as? android.view.ViewGroup)?.removeView(justSavedBox)
        if (compact) addView(justSavedBox, indexOfChild(compactRow) + 1, lp(MATCH, WRAP).apply { bottomMargin = dp(2) })
        else markBox.addView(justSavedBox, markBox.indexOfChild(mainBox) + 1, lp(MATCH, WRAP).apply { topMargin = dp(2) })
    }

    /** A bottom tab: one line, a little smaller than the tools' buttons. */
    private fun TextView.tabLook() {
        maxLines = 1
        setPadding(dp(4), 0, dp(4), 0)
        // One line: "▤ Saved (12)" shrinks to fit at larger text sizes rather than being cut off.
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
    }

    /** The header's icons: a thin row, but each still 48dp wide to tap (✕ sits next to ⋮ and ?). */
    private fun smallIcon(res: Int, desc: String, onClick: (View) -> Unit) = context.iconButton(res, desc, onClick).apply {
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minimumWidth = dp(48)
        minimumHeight = dp(40)
    }

    /** ⋮ The clip tools' less-used parts: the compact bar, the video's start and end, the selection tools. */
    private fun moreMenu(@Suppress("UNUSED_PARAMETER") anchor: View) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += (if (compact) "Full clip tools" else "Compact bar: A, B, loop and Save in one row") to {
            if (compact) showTab(false) else showCompact()
            Prefs.compactClips = compact
        }
        val t = tile
        if (t != null && t.mode == VideoTile.Mode.NORMAL && t.ref != null) {
            actions += (if (t.ref?.onPhone == false) "Where it really starts and ends (Main part)…" else "Where it really starts and ends: ✂ Trim the video or keep the Main part…") to { askMainPart(keepMarks = true) }
        }
        actions += "Selection tools…" to { selectionTools() }
        app.videobrowser.player.ui.PrivacyDialogs.protect(AlertDialog.Builder(context)
            .setTitle("✂ Clip tools")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton("Close", null).show(), context)
    }

    private fun mark(which: Char) = TimeLabel(context).apply {
        setTextColor(context.color(R.color.text))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(dp(4), dp(8), dp(4), dp(8))
        // ✏ A tap types the times; the one tapped is also the one −1 s … +1 s moves.
        setOnClickListener { target = which; paint(); typeMarks() }
        contentDescription = "Type the clip's start and end times"
        named("clip:time$which")
    }

    /** Extra selection actions stay in one sheet instead of crowding the video. */
    private fun selectionTools() {
        val session = selectionSession() ?: return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += "Play the selection once" to { previewSelectionOnce() }
        actions += "Export selection as a new video…" to { exportSelection(session) }
        actions += "Save clip and select the next range" to { saveAndAdvance(session) }
        actions += "Divide selection into equal clips…" to { divideSelection(session) }
        actions += "Set exact selection length…" to { chooseSelectionLength(session) }
        actions += "Move the whole selection…" to { moveSelection(session) }
        actions += (if (lockLength) "Unlock selection length" else "Lock length while moving A or B") to {
            if (lockLength || ready()) {
                lockLength = !lockLength
                paintMarks()
            }
        }
        actions += "Snap $target to the previous bookmark or scene" to { snapSelection(session, false) }
        actions += "Snap $target to the next bookmark or scene" to { snapSelection(session, true) }
        actions += "Select between bookmarks around the playhead" to { selectBetweenBookmarks(session) }
        if (markHistory.canUndo) actions += "Undo mark change" to { restoreMarks(markHistory.undo()) }
        if (markHistory.canRedo) actions += "Redo mark change" to { restoreMarks(markHistory.redo()) }
        if (a >= 0 || b >= 0) actions += "Clear A and B" to {
            stopPreview(); a = -1; b = -1; lockLength = false; paint()
        }
        val range = selection()
        val title = if (range.valid) "Selection · ${Format.exact(range.length)}" else "Selection tools"
        app.videobrowser.player.ui.PrivacyDialogs.protect(AlertDialog.Builder(context)
            .setTitle(title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                if (current(session) != null) actions[which].second()
            }
            .setNegativeButton("Close", null).show(), context)
    }

    private fun restoreMarks(range: ClipSelection.Range?) {
        range ?: return
        if (selectionSession() == null) return
        stopPreview()
        a = range.start; b = range.end
        paint()
        if (a >= 0) tile?.let { show(it, a, true) }
    }

    private fun useSelection(session: SelectionSession, range: ClipSelection.Range?): Boolean {
        val t = current(session) ?: return false
        if (range == null) return false
        stopPreview()
        a = range.start; b = range.end
        show(t, if (target == 'A') a else b, true)
        paint()
        return true
    }

    private fun selectionNumber(
        session: SelectionSession, title: String, hint: String, initial: String,
        integer: Boolean = false, onApply: (String) -> String?,
    ) {
        val input = android.widget.EditText(context).apply {
            setText(initial); selectAll(); setSingleLine()
            inputType = if (integer) android.text.InputType.TYPE_CLASS_NUMBER else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            named("selection:value")
        }
        val problem = context.text("", 13f, R.color.accent).named("selection:problem")
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(context.text(hint, 13f, R.color.muted), lp(MATCH, WRAP))
            addView(input, lp(MATCH, WRAP))
            addView(problem, lp(MATCH, WRAP))
        }
        val dialog = AlertDialog.Builder(context).setTitle(title).setView(box)
            .setPositiveButton("Apply", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (current(session) == null) { dialog.dismiss(); return@setOnClickListener }
                val error = onApply(input.text.toString().trim())
                if (error == null) dialog.dismiss() else problem.text = error
            }
        }
        dialog.show()
        app.videobrowser.player.ui.PrivacyDialogs.protect(dialog, context)
    }

    private fun chooseSelectionLength(session: SelectionSession) {
        if (!ready()) return
        app.videobrowser.player.ui.PrivacyDialogs.protect(AlertDialog.Builder(context)
            .setTitle("Which end stays fixed?")
            .setItems(arrayOf("Keep A fixed; move B", "Keep B fixed; move A")) { _, which ->
                if (current(session) == null) return@setItems
                selectionNumber(session, "Selection length", "Seconds or a timecode, such as 5.25 or 1:20.500.", Format.exact(b - a)) { typed ->
                    val length = Format.parseTime(typed)
                    val duration = current(session)?.let { lengthOf(it) } ?: 0L
                    val result = length?.let { ClipSelection.resize(selection(), it, which == 0, duration) }
                    if (useSelection(session, result)) null else "Use at least 0.2 seconds and keep both ends inside the video."
                }
            }.setNegativeButton("Cancel", null).show(), context)
    }

    private fun moveSelection(session: SelectionSession) {
        if (!ready()) return
        selectionNumber(session, "Move the selection", "Seconds: positive moves later; a minus sign moves earlier. The selection stops at either video edge.", "1.0") { typed ->
            val negative = typed.startsWith('-')
            val magnitude = Format.parseTime(typed.removePrefix("-").removePrefix("+"))
            val duration = current(session)?.let { lengthOf(it) } ?: 0L
            val result = magnitude?.let { ClipSelection.shift(selection(), if (negative) -it else it, duration) }
            if (useSelection(session, result)) null else "Enter a time such as -0.25 or 2. The video duration must be known."
        }
    }

    private fun snapSelection(session: SelectionSession, forward: Boolean) {
        if (!ready()) return
        val t = current(session) ?: return
        val duration = lengthOf(t)
        val cues = Store.marks(session.key) + SceneFinder.known(session.uri, duration).orEmpty()
        if (!useSelection(session, ClipSelection.snap(selection(), target, forward, cues, duration, lockLength))) {
            Toast.makeText(context, "No cue in that direction can keep a valid selection inside the video.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun selectBetweenBookmarks(session: SelectionSession) {
        val t = current(session) ?: return
        val range = ClipSelection.betweenBookmarks(t.position(), lengthOf(t), Store.marks(session.key))
        if (!useSelection(session, range)) Toast.makeText(context, "Add bookmarks with Mark this moment, then place the playhead between them.", Toast.LENGTH_LONG).show()
    }

    private fun saveAndAdvance(session: SelectionSession) {
        if (!ready()) return
        val t = current(session) ?: return
        val ref = t.ref ?: return
        val range = selection()
        stopPreview()
        val saved = categorize(ref.key, Store.addClip(ref, a, b, repeat, rating, t.currentZoom()))
        justSaved = ref.key to saved.id
        val next = ClipSelection.next(range, lengthOf(t))
        if (next != null) useSelection(session, next) else { a = -1; b = -1; paint() }
        Toast.makeText(context, if (next != null) "Clip saved. The next adjacent range is selected." else "Clip saved. The end of the video has been reached.", Toast.LENGTH_SHORT).show()
    }

    private fun divideSelection(session: SelectionSession) {
        if (!ready()) return
        selectionNumber(session, "Divide into saved clips", "Choose 2–50 equal clips. Each must be at least 0.2 seconds. The video file stays as it is.", "2", integer = true) { typed ->
            val ranges = typed.toIntOrNull()?.let { ClipSelection.divide(selection(), it) }.orEmpty()
            val t = current(session)
            val ref = t?.ref
            if (ranges.isEmpty() || ref == null) "Choose 2–50 clips of at least 0.2 seconds each."
            else {
                val have = Store.clips(ref.key).map { it.start to it.end }.toSet()
                val newRanges = ranges.filter { (it.start to it.end) !in have }
                newRanges.forEach { categorize(ref.key, Store.addClip(ref, it.start, it.end, repeat, rating, t.currentZoom())) }
                paintList()
                Toast.makeText(context, "${newRanges.size} clips saved; ${ranges.size - newRanges.size} existing ranges kept.", Toast.LENGTH_SHORT).show()
                null
            }
        }
    }

    private fun exportSelection(session: SelectionSession) {
        if (!ready()) return
        val t = current(session) ?: return
        val ref = t.ref ?: return
        val taken = Store.edits(private = activity.privatePlayer()).map { it.name }
        val name = EditPlan.uniqueName(ref.name.substringBeforeLast('.') + " selection", taken, "Selection")
        val part = app.videobrowser.player.data.EditPart(ref, a, b, zoom = t.currentZoom())
        val edit = app.videobrowser.player.data.Edit(Store.newEditId(), name,
            List(repeat.coerceIn(1, 100)) { part }, loop = false)
        activity.saveEditAsVideo(edit, unsaved = true)
    }

    private fun previewSelectionOnce() {
        val session = selectionSession() ?: return
        if (!ready()) return
        val t = session.tile
        stopPreview(); t.stopLoop()
        previewTile = t; previewUri = session.uri; previewKey = session.key
        previewOpen = t.opens
        previewA = a; previewB = b; previewStage = 3
        t.player.addListener(previewListener)
        t.player.setSeekParameters(SeekParameters.EXACT)
        t.ownSeekTo(a)
        if (slow != 1f) t.setSpeed(slow)
        t.player.play()
        postDelayed(previewWatch, 50)
    }

    /** ✏ Typing A and B (as 2:48.8); the picture goes to A to show it. */
    private fun typeMarks() {
        val session = selectionSession() ?: return
        val t = session.tile
        val p = t.position()
        val d = t.duration()
        ClipTimes.ask(context, "✏ Clip times", if (a >= 0) a else p, if (b >= 0) b else -1, d) { s, e ->
            if (current(session) == null) return@ask
            stopPreview()
            a = s; b = e
            tile?.player?.seekTo(s)
            paint()
        }
    }

    /** For tests and the walkthrough: A and B (−1: not set). */
    fun marks() = a to b

    fun bind(t: VideoTile) {
        if (tile !== t || videoKey != t.ref?.key || videoUri != t.ref?.uri || videoOpen != t.opens) {
            a = -1; b = -1; target = 'A'
            markHistory.reset()
            lockLength = false
            dragOriginal = null
            trim.zoomTo(null)
        }
        // 🎬 Another video: its scenes if they're known, else none yet.
        val other = tile !== t || videoKey != t.ref?.key || videoUri != t.ref?.uri || videoOpen != t.opens
        if (other) stopPreview()
        // The new video is bound first: its scenes are cut to its own Main part.
        tile = t
        videoKey = t.ref?.key
        videoUri = t.ref?.uri
        videoOpen = t.opens
        if (other) {
            // ✂ What was marked to remove from it before (kept with the video).
            removalsLoad(t.ref?.key)
            scenes = emptyList(); sceneChips.removeAllViews(); sceneStrip.visibility = GONE; saveScenes.visibility = GONE
            sceneLabel.text = ""; sceneButton.text = "🎬 Find scenes"; trim.setScenes(emptyList())
            t.ref?.let { r -> SceneFinder.known(r.uri, t.duration())?.let { showScenes(it, t.duration()) } }
        }
        trim.setVideo(t.ref?.uri, t.duration())
        paint()
        if (building) paintBuild()
        removeCallbacks(tick)
        post(tick)
    }

    fun unbind() {
        stopPreview()
        dragOriginal = null
        if (activity.privatePlayer()) { markHistory.reset(); a = -1; b = -1; lockLength = false }
        // 🐢 Slow motion was for marking: the video plays on at its usual speed.
        if (slow != 1f) { tile?.let { t -> t.setSpeed(t.ref?.let { Store.speed(it.key) } ?: Prefs.defaultSpeed) }; slow = 1f; if (::slowButton.isInitialized) slowButton.text = "🐢 1×" }
        // Closed without an answer: asked again next time this video opens.
        if (askingMain) endMainPart()
        tile = null
        removeCallbacks(tick)
        trim.release()
        rowBars.forEach { it.release() }
        TrimBar.forgetAll()
    }

    /** ✂ Mark a clip, or ▤ the saved clips. */
    private fun showCompact() {
        compact = true
        showingSaved = false
        building = false
        placeJustSaved()
        compactRow.visibility = VISIBLE
        tabs.visibility = GONE
        (markBox.parent as? View)?.visibility = GONE
        savedBox.visibility = GONE
        buildBox.visibility = GONE
        requestLayout()
    }

    fun showTab(saved: Boolean) {
        compact = false
        placeJustSaved()
        compactRow.visibility = GONE
        tabs.visibility = VISIBLE
        showingSaved = saved
        building = false
        (markBox.parent as? View)?.visibility = if (saved) GONE else VISIBLE
        savedBox.visibility = if (saved) VISIBLE else GONE
        buildBox.visibility = GONE
        selectTab(if (saved) savedTab else markTab)
        requestLayout()
    }

    /** The tab showing: full strength and selected (TalkBack says so); the others faded. */
    private fun selectTab(on: TextView) {
        for (t in listOf(markTab, savedTab, buildTab)) {
            t.isSelected = t === on
            t.alpha = if (t === on) 1f else 0.55f
        }
    }

    /* ---------- 🧩 Build: a timeline from the clips ---------- */


    /** The timeline being built: the 🧩 Timeline tab's current one (made on the first ＋). */
    private fun buildEdit(): app.videobrowser.player.data.Edit? {
        val private = activity.privatePlayer()
        val id = if (private) Prefs.privateTimelineEdit else Prefs.timelineEdit
        // One whose videos were hidden since is private now: never shown (or changed) outside the private area.
        return id.takeIf { it.isNotEmpty() }?.let { Store.edit(it) }?.takeIf { Store.isPrivateEdit(it) == private }
    }

    private fun saveBuild(parts: List<app.videobrowser.player.data.EditPart>) {
        val private = activity.privatePlayer()
        val e = buildEdit()?.copy(parts = parts, updated = System.currentTimeMillis()) ?: run {
            val taken = (Store.edits(false) + Store.edits(true)).map { it.name }
            val base = tile?.ref?.name?.substringBeforeLast('.')?.ifBlank { null } ?: "Clips"
            app.videobrowser.player.data.Edit(Store.newEditId(), EditPlan.uniqueName(base, taken, "timeline"), parts, loop = false)
        }
        val saved = app.videobrowser.player.edits.EditSaves.save(context, e) ?: return
        if (private) Prefs.privateTimelineEdit = saved.id else Prefs.timelineEdit = saved.id
    }

    fun showBuild() {
        building = true
        showingSaved = true
        (markBox.parent as? View)?.visibility = GONE
        savedBox.visibility = GONE
        buildBox.visibility = VISIBLE
        selectTab(buildTab)
        paintBuild()
        requestLayout()
    }

    private fun paintBuild() {
        buildBox.removeAllViews()
        val c0 = context
        val e = buildEdit()
        val parts = e?.parts.orEmpty()
        val ref = tile?.ref
        // The timeline: one block per part, in order (repeats and any order allowed).
        buildBox.addView(LinearLayout(c0).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(c0.text(if (e == null) "🧩 A new timeline" else "🧩 ${e.name} · ${parts.size} part${if (parts.size == 1) "" else "s"} · ${Format.dur(EditPlan.totalMs(parts))}", 14f, R.color.text, bold = true).named("build:title"), lp(0, WRAP, 1f))
            if (parts.isNotEmpty()) {
                addView(c0.barButton("▶", "Play the timeline, cuts and all") { e?.let { activity.playTimeline(it.id) } }.named("build:play"))
                addView(c0.barButton("⬇", "Save the timeline as a video file") { e?.let { activity.saveEditAsVideo(it) } }.named("build:save"))
                addView(c0.barButton("🧩", "Open it in the Timeline tab (clips of other videos too)") { e?.let { activity.openTimeline(it.id) } }.named("build:open"))
            }
        }, lp(MATCH, WRAP))
        val strip = LinearLayout(c0).apply { orientation = HORIZONTAL; setPadding(0, dp(4), 0, dp(4)) }
        if (parts.isEmpty()) strip.addView(c0.text("Empty: ＋ a clip below to start. Add a clip more than once to repeat it, in any order.", 13f, R.color.muted).named("build:empty"))
        parts.forEachIndexed { i, p ->
            val name = Store.clips(p.video.key).firstOrNull { it.start == p.start && it.end == p.end }?.let { ClipNames.shown(p.video, it) }
                ?: (ClipNames.resolution(p.video.width, p.video.height) + " " + ClipNames.length(p.length) + " " + ClipNames.short(p.video.name)).trim()
            val marks = (if (p.speed != 1f) " ⏩${p.speed}×" else "") + (if (p.volume == 0f) " 🔇" else if (p.volume != 1f) " 🔊${(p.volume * 100).toInt()}%" else "")
            strip.addView(c0.text("${i + 1}. $name$marks", 13f, R.color.text).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setBackgroundColor(c0.color(if (i % 2 == 0) R.color.surface else R.color.bg))
                setOnClickListener { v -> blockMenu(v, i) }
                contentDescription = "Part ${i + 1}: $name. Tap to duplicate, move or remove it; hold and drag to move it"
                named("build:part$i")
                // ✋ Hold and drag a block onto another to move it there.
                setOnLongClickListener { v ->
                    if (android.os.Build.VERSION.SDK_INT >= 24) v.startDragAndDrop(null, android.view.View.DragShadowBuilder(v), i, 0)
                    else @Suppress("DEPRECATION") v.startDrag(null, android.view.View.DragShadowBuilder(v), i, 0)
                    true
                }
                setOnDragListener { v, ev ->
                    when (ev.action) {
                        android.view.DragEvent.ACTION_DRAG_ENTERED -> v.alpha = 0.5f
                        android.view.DragEvent.ACTION_DRAG_EXITED, android.view.DragEvent.ACTION_DRAG_ENDED -> v.alpha = 1f
                        android.view.DragEvent.ACTION_DROP -> { v.alpha = 1f; (ev.localState as? Int)?.let { from -> moveBuild(from, i) } }
                    }
                    true
                }
            }, lp(WRAP, WRAP).apply { marginEnd = dp(4) })
        }
        buildBox.addView(android.widget.HorizontalScrollView(c0).apply { isHorizontalScrollBarEnabled = false; addView(strip) }, lp(MATCH, WRAP))
        // This video's clips (the ones turned on), each to add at the end.
        val clips = ref?.let { r -> Store.clips(r.key).filter { it.on }.sortedBy { it.start } }.orEmpty()
        buildBox.addView(c0.text(if (clips.isEmpty()) "No clips of this video to add yet: ✂ Mark one first." else "This video's clips: ＋ adds one at the end", 13f, R.color.muted)
            .apply { setPadding(0, dp(6), 0, dp(2)) }, lp(MATCH, WRAP))
        val rows = LinearLayout(c0).apply { orientation = VERTICAL }
        clips.forEachIndexed { k, c ->
            rows.addView(LinearLayout(c0).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(c0.text("${ClipNames.shown(ref!!, c)} · ${Format.dur(c.start)}–${Format.dur(c.end)}", 14f, R.color.text), lp(0, WRAP, 1f))
                addView(c0.pill("＋") {
                    val part = app.videobrowser.player.data.EditPart(ref, c.start, maxOf(c.end, c.start + EditPlan.MIN_PART_MS), zoom = c.zoom)
                    saveBuild(buildEdit()?.parts.orEmpty() + part)
                    paintBuild()
                }.named("build:add$k"))
            }, lp(MATCH, WRAP).apply { topMargin = dp(2) })
        }
        buildBox.addView(ScrollView(c0).apply { addView(rows) }, lp(MATCH, 0, 1f))
    }

    /** ✋ The block at [from] dropped on the one at [to]: it takes that place, the rest shift. */
    internal fun moveBuild(from: Int, to: Int) {
        val parts = buildEdit()?.parts.orEmpty().toMutableList()
        if (from == to || from !in parts.indices || to !in parts.indices) return
        parts.add(to, parts.removeAt(from))
        saveBuild(parts)
        paintBuild()
    }

    /** A block in the timeline: ⧉ again right after it, earlier, later, or out. */
    private fun blockMenu(anchor: View, i: Int) {
        android.widget.PopupMenu(context, anchor).apply {
            menu.add(0, 1, 0, "⧉ Duplicate")
            menu.add(0, 2, 1, "◀ Move earlier")
            menu.add(0, 3, 2, "▶ Move later")
            menu.add(0, 5, 3, "⏩ Speed…")
            menu.add(0, 6, 3, "🔊 Volume…")
            menu.add(0, 4, 4, "✕ Remove")
            setOnMenuItemClickListener {
                val parts = buildEdit()?.parts.orEmpty().toMutableList()
                if (i !in parts.indices) return@setOnMenuItemClickListener true
                when (it.itemId) {
                    5 -> { choosePart("⏩ Speed of part ${i + 1}", SPEEDS.map { v -> "$v×" }, SPEEDS.indexOf(parts[i].speed)) { k -> setPart(i) { p -> p.copy(speed = SPEEDS[k]) } }; return@setOnMenuItemClickListener true }
                    6 -> { choosePart("🔊 Volume of part ${i + 1}", VOLUMES.map { v -> if (v == 0f) "🔇 Silent" else "${(v * 100).toInt()} %" }, VOLUMES.indexOf(parts[i].volume)) { k -> setPart(i) { p -> p.copy(volume = VOLUMES[k]) } }; return@setOnMenuItemClickListener true }
                    1 -> parts.add(i + 1, parts[i])
                    2 -> if (i > 0) parts.add(i - 1, parts.removeAt(i))
                    3 -> if (i < parts.size - 1) parts.add(i + 1, parts.removeAt(i))
                    4 -> {
                        val gone = parts.removeAt(i)
                        undoBar("Part ${i + 1} removed") {
                            val now = buildEdit()?.parts.orEmpty().toMutableList()
                            now.add(i.coerceAtMost(now.size), gone)
                            saveBuild(now); paintBuild()
                        }
                    }
                }
                saveBuild(parts)
                paintBuild()
                true
            }
            show()
        }
    }

    private fun choosePart(title: String, labels: List<String>, checked: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(context).setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, k -> onPick(k); d.dismiss() }
            .show()
    }

    /** ⏩ 🔊 One part of the timeline changed (its speed or how loud it is). */
    internal fun setPart(i: Int, change: (app.videobrowser.player.data.EditPart) -> app.videobrowser.player.data.EditPart) {
        val parts = buildEdit()?.parts.orEmpty().toMutableList()
        if (i !in parts.indices) return
        parts[i] = change(parts[i])
        saveBuild(parts)
        paintBuild()
    }

    /** For tests: the timeline being built. */
    internal fun buildForTest() = buildEdit()

    /** For tests: the saved clips' timelines, top to bottom. */
    internal fun clipBars(): List<TrimBar> = rowBars.toList()

    /** For tests: the strip. */
    internal fun trimBar() = trim

    /* 🎞 The strip: a handle dragged moves A or B; the picture follows, paused, to show the frame. */

    override fun onMark(which: Char, ms: Long, done: Boolean) {
        val t = tile ?: return
        stopPreview()
        if (dragOriginal == null) dragOriginal = selection()
        val before = dragOriginal!!
        val shifted = if (lockLength && before.valid) ClipSelection.shift(before, ms - if (which == 'A') before.start else before.end, lengthOf(t)) else null
        if (shifted != null) { a = shifted.start; b = shifted.end }
        else if (which == 'A') a = ms else b = ms
        target = which
        show(t, if (which == 'A') a else b, done)
        paintMarks(recordHistory = done)
        if (done) dragOriginal = null
    }

    override fun onScrub(ms: Long, done: Boolean) {
        tile?.let { show(it, ms, done) }
    }

    private fun show(t: VideoTile, ms: Long, done: Boolean) {
        t.player.pause()
        val now = android.os.SystemClock.uptimeMillis()
        if (done) {
            t.player.setSeekParameters(SeekParameters.EXACT)
            t.player.seekTo(ms)
        } else if (now - lastSeekAt > 90) {
            // Quick while dragging; the exact frame when let go.
            lastSeekAt = now
            t.player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            t.player.seekTo(ms)
        }
    }

    private fun toggleZoom() {
        val t = tile ?: return
        if (trim.zoomed) trim.zoomTo(null) else trim.zoomTo(app.videobrowser.player.player.TrimMath.zoomWindow(a, b, t.position(), t.duration()))
        zoomButton.setTextColor(if (trim.zoomed) context.color(R.color.gold) else Color.WHITE)
        paintNudges()
    }

    /** The tile may have switched video (＋ replaces the last one). */
    fun onTileChanged() {
        val t = tile ?: return
        // Marks work on a whole video; a tile that became a clips loop (Play next) has clipped media.
        if (t.mode != VideoTile.Mode.NORMAL) { activity.hideClips(); return }
        if (videoKey != t.ref?.key || videoUri != t.ref?.uri || videoOpen != t.opens) bind(t)
    }

    private fun setMark(which: Char) {
        val t = tile ?: return
        stopPreview()
        buzz()
        val p = t.position()
        if (lockLength && selection().valid) {
            ClipSelection.shift(selection(), p - if (which == 'A') a else b, lengthOf(t))?.let {
                a = it.start; b = it.end; target = which; paint(); return
            }
        }
        if (which == 'A') {
            a = p
            if (b in 0..a) b = -1
            target = 'A'
        } else {
            b = p
            if (a >= b) a = -1
            target = 'B'
        }
        paint()
    }

    private fun quick() {
        val t = tile ?: return
        stopPreview()
        a = t.position()
        val d = t.duration()
        val len = app.videobrowser.player.data.Prefs.quickClipSecs * 1000L
        b = if (d > 0) minOf(a + len, d) else a + len
        target = 'B'
        paint()
    }

    private fun nudge(ms: Long) {
        val t = tile ?: return
        stopPreview()
        if (lockLength && selection().valid) {
            ClipSelection.shift(selection(), ms, lengthOf(t))?.let {
                a = it.start; b = it.end
                show(t, if (target == 'A') a else b, true)
                paint(); return
            }
        }
        val d = t.duration().takeIf { it > 0 } ?: Long.MAX_VALUE
        val v: Long
        if (target == 'A') {
            if (a < 0) a = t.position()
            a = (a + ms).coerceIn(0L, d)
            v = a
        } else {
            if (b < 0) b = t.position()
            b = (b + ms).coerceIn(0L, d)
            v = b
        }
        // Show the exact frame at the mark.
        t.player.pause()
        t.player.setSeekParameters(SeekParameters.EXACT)
        t.player.seekTo(v)
        paint()
    }

    private fun ready(): Boolean {
        if (a < 0 || b < 0 || b - a < 200) {
            Toast.makeText(context, "Set A where the clip starts and B where it ends", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun preview() {
        val t = tile ?: return
        if (!ready()) return
        t.startLoop(a, b, -1, "A–B")
        if (slow != 1f) t.setSpeed(slow)
    }

    /** 🐢 1× → ½× → ¼× → 1×, on the video at once (and on the next loop started). */
    private fun cycleSlow() {
        slow = when (slow) { 1f -> 0.5f; 0.5f -> 0.25f; else -> 1f }
        slowButton.text = "🐢 " + when (slow) { 0.5f -> "½×"; 0.25f -> "¼×"; else -> "1×" }
        tile?.setSpeed(slow)
    }

    /**
     * ✂ A at the very start, B at the very end, and the question above them. Only when asked for
     * (⋮ in the clip tools, or videos picked in the library to go through): never by itself.
     * [keepMarks]: A–B already marked stays as the starting point.
     */
    fun askMainPart(keepMarks: Boolean = false) {
        val t = tile ?: return
        // The player's length (the library's while the player doesn't know it yet).
        val d = t.duration().takeIf { it > 1_000 } ?: t.ref?.durationMs?.takeIf { it > 0 } ?: run {
            Toast.makeText(context, "Wait until the video has loaded", Toast.LENGTH_SHORT).show()
            return
        }
        showTab(false)
        // ↩ What was marked before: Skip puts it back.
        if (!askingMain) beforeMain = a to b
        val marked = keepMarks && a >= 0 && b - a >= 200
        if (!marked) { a = 0; b = d }
        target = 'A'
        askingMain = true
        mainCount.text = if (MainBatch.active) "Video ${MainBatch.total - MainBatch.left} of ${MainBatch.total}" else ""
        mainCount.visibility = if (MainBatch.active) VISIBLE else GONE
        mainBox.visibility = VISIBLE
        // A video on the PC can only be clipped, not changed.
        mainTrim.visibility = if (t.ref?.onPhone == false) GONE else VISIBLE
        // ✨ Its scenes are known already: A and B start at the likely intro's end and credits' start.
        if (!marked) t.ref?.let { r -> SceneFinder.known(r.uri, d) }?.let { cuts ->
            val (sa, sb) = app.videobrowser.player.player.MainPartMath.suggest(cuts, d)
            a = sa; b = sb
        }
        trim.zoomTo(null)
        paint()
    }

    /** A and B as they were before the start-and-end card opened (Skip puts them back). */
    private var beforeMain: Pair<Long, Long> = -1L to -1L

    /** ? What ✂ Trim and ✓ Clip only do. */
    private fun mainPartHelp() {
        app.videobrowser.player.ui.PrivacyDialogs.protect(AlertDialog.Builder(context)
            .setTitle("✂ Where does it really start and end?")
            .setMessage("Drag A past the intro and B to before the credits.\n\n✂ Trim the video really cuts the video file down to that and replaces the original.\n\n✓ Clip only keeps the file as it is and saves the clip “${ClipNames.MAIN}”.\n\nSkip goes back to the clip tools, with A and B as they were.")
            .setPositiveButton("OK", null).show(), context)
    }

    private fun endMainPart() {
        askingMain = false
        mainBox.visibility = GONE
    }

    /**
     * ✂ The video file itself is cut down to A–B and takes the original's place (which waits in 🗑
     * Recently deleted where Android has one). Asked about once; always for a video that would be gone for good.
     */
    private fun trimMainPart() {
        val t = tile ?: return
        val ref = t.ref ?: return
        if (!ready()) return
        if (app.videobrowser.player.player.KeptMath.whole(a, b, lengthOf(t))) {
            Toast.makeText(context, "A and B are the whole video: nothing to trim. Drag them in first, or Skip.", Toast.LENGTH_LONG).show()
            return
        }
        val recoverable = app.videobrowser.player.data.Trash.supported() && ref.uri.startsWith("content://media/") && !Store.isPrivate(ref.key)
        if (Prefs.trimExplained && recoverable) { keepMainPart(file = true); return }
        AlertDialog.Builder(context)
            .setTitle("✂ Trim the video to ${Format.dur(a)}–${Format.dur(b)}?")
            .setMessage("A new file of just that part is made (copied as it is: quick, and exactly as good), and it takes the original's place. Clips and marks inside it go with it. " +
                if (recoverable) "The full video waits 30 days in 🗑 Recently deleted (⋮ in the library) in case you want it back. You won't be asked again."
                else "The full video is then deleted for good: it can't be brought back.")
            .setPositiveButton("✂ Trim") { _, _ -> if (recoverable) Prefs.trimExplained = true; keepMainPart(file = true) }
            .setNeutralButton("✓ Clip only") { _, _ -> keepMainPart() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Preview follows playback position, so buffering and speed do not shorten either end. */
    private var previewStage = 0 // 0: off, 1: opening seconds, 2: closing seconds, 3: whole selection once
    private var previewA = 0L
    private var previewB = 0L
    private var previewTile: VideoTile? = null
    private var previewUri: String? = null
    private var previewKey: String? = null
    private var previewOpen = -1

    private fun previewOwner(): VideoTile? = previewTile?.takeIf {
        it === tile && selectionAllowed(it) && it.ref?.key == previewKey && it.ref?.uri == previewUri && it.opens == previewOpen
    }

    private val previewListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (previewStage != 0 && state == Player.STATE_ENDED) finishPreview()
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // At the source end, repeat can wrap to zero between polls without ever exposing B.
            if (previewStage != 0 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) finishPreview()
        }
    }

    private val previewWatch: Runnable = object : Runnable {
        override fun run() {
            if (previewStage == 0) return
            val t = previewOwner() ?: run { stopPreview(); return }
            val p = t.player.currentPosition
            val lead = minOf(PREVIEW_MS, (previewB - previewA) / 2)
            val tail = (previewB - lead).coerceAtLeast(previewA)
            when (previewStage) {
                1 -> if (p >= previewA + lead || p < previewA - 500) {
                    previewStage = 2
                    t.ownSeekTo(tail)
                    t.player.play()
                }
                2 -> if (p >= previewB || p < tail - 500) { finishPreview(); return }
                3 -> if (p >= previewB || p < previewA - 500) { finishPreview(); return }
            }
            postDelayed(this, 50)
        }
    }

    private fun stopPreview() {
        previewStage = 0
        removeCallbacks(previewWatch)
        previewTile?.player?.removeListener(previewListener)
        previewTile = null; previewUri = null; previewKey = null; previewOpen = -1
    }

    private fun finishPreview() {
        val t = previewOwner()
        val end = (previewB - 1).coerceAtLeast(previewA)
        stopPreview()
        // Never seek or pause a different video that the queue opened while the preview ended.
        if (t != null) { t.player.pause(); t.ownSeekTo(end) }
    }

    override fun onDetachedFromWindow() {
        stopPreview()
        super.onDetachedFromWindow()
    }

    private fun previewCut() {
        val t = tile ?: return
        if (!ready()) return
        stopPreview()
        t.stopLoop()
        previewTile = t; previewUri = t.ref?.uri; previewKey = t.ref?.key
        previewOpen = t.opens
        previewA = a; previewB = b; previewStage = 1
        t.player.addListener(previewListener)
        t.player.setSeekParameters(SeekParameters.EXACT)
        t.ownSeekTo(a)
        t.player.play()
        Toast.makeText(context, "▶ The start of what stays, then its end", Toast.LENGTH_SHORT).show()
        postDelayed(previewWatch, 50)
    }

    /** The player's length for a video (the library's while the player doesn't know it yet). */
    private fun lengthOf(t: VideoTile) = t.duration().takeIf { it > 0 } ?: t.ref?.durationMs ?: 0L

    private fun removalsLoad(key: String?) {
        // Straight into the field: loading isn't a change to save back.
        val saved = key?.let { Store.removals(it) }.orEmpty()
        val d = tile?.let { lengthOf(it) } ?: 0L
        removalsField(if (d > 0) saved.filter { it.first < d } else saved)
    }

    private fun removalsField(v: List<LongRange>) {
        loadingRemovals = true
        try { removals = v } finally { loadingRemovals = false }
    }

    /** ✂ On: A–B's main button marks it to remove (✓ Save clip moves aside); off: clips as usual. */
    fun setRemoveMode(on: Boolean) {
        removeMode = on
        modeButton.text = if (on) "Marking: ✂ parts to remove" else "Marking: 🎬 clips"
        removeButton.text = if (on) "✂ Mark A–B to remove" else "✂ Remove"
        saveButton.text = if (on) "✓ Clip" else if (Prefs.clipStars) "★ Save clip" else "✓ Save clip"
        removeButton.backgroundTintList = if (on) android.content.res.ColorStateList.valueOf(context.color(R.color.accent)) else null
        placeMainButtons()
    }

    internal fun removalsForTest() = removals

    /** ✂ A–B is a part that goes: added to the stretches to remove (shaded on the strip); ✂ Apply then takes them all out in one go. */
    private fun removePart() {
        val t = tile ?: return
        if (!ready()) return
        val d = lengthOf(t)
        val next = removals + listOf(a..b)
        if (app.videobrowser.player.player.KeptMath.withoutAll(next, d).isEmpty()) {
            Toast.makeText(context, "That would remove everything", Toast.LENGTH_SHORT).show()
            return
        }
        removals = next
        a = -1; b = -1; target = 'A'
        paint()
    }

    /** ✂ The stretches marked go: out of the file for good (the default), or only left out when playing (an edit). */
    private fun applyRemovals() {
        val t = tile ?: return
        val ref = t.ref ?: return
        val gone = removals
        if (gone.isEmpty()) return
        val d = lengthOf(t)
        val total = app.videobrowser.player.player.KeptMath.removedMs(gone, d)
        val recoverable = app.videobrowser.player.data.Trash.supported() && ref.uri.startsWith("content://media/") && !Store.isPrivate(ref.key)
        val b2 = AlertDialog.Builder(context)
            .setTitle(if (gone.size == 1) "✂ Remove ${Format.dur(gone[0].first)}–${Format.dur(gone[0].last)}?" else "✂ Remove ${gone.size} parts (${Format.dur(total)})?")
            .setNeutralButton("🎬 Only skip") { _, _ -> if (activity.cutAsEdit(t, gone)) removals = emptyList() }
            .setNegativeButton("Cancel", null)
        if (ref.isRemote) b2.setMessage("🎬 Only skip: the video plays on without ${if (gone.size == 1) "that stretch" else "those stretches"}, as an edit. (A video on the PC can't be changed from here.)")
        else if (ref.isStored) b2.setMessage("🎬 Only skip: the video plays on without ${if (gone.size == 1) "that stretch" else "those stretches"}, as an edit. (This video is only on your PC. Bring it back to the phone to change the file.)")
        else b2.setMessage("✂ From the file: one new file without ${if (gone.size == 1) "that stretch" else "those stretches"}, made anew at the video's own size and quality so the cuts are exact (slower than a trim), takes the original's place" +
                (if (recoverable) " (the full video waits 30 days in 🗑 Recently deleted)" else " (the full video is then deleted for good)") +
                ". Clips and marks outside ${if (gone.size == 1) "it" else "them"} go with it.\n\n🎬 Only skip: the file stays as it is, and the video plays on without ${if (gone.size == 1) "it" else "them"}, as an edit.")
            .setPositiveButton("✂ From the file") { _, _ ->
                if (activity.cutAndReplace(ref, gone, d)) { removals = emptyList(); paint() }
            }
        b2.show()
    }

    /** ✓ Kept as the "Main part" clip; the strip closes up on it, for the scenes and clips inside it. [file]: and the file is really cut down to it. */
    private fun keepMainPart(file: Boolean = false) {
        val t = tile ?: return
        val ref = t.ref ?: return
        if (!ready()) return
        if (file) activity.trimAndReplace(ref, a, b)
        // One Main part per video: a new one takes the old one's place.
        Store.clips(ref.key).filter { it.name == ClipNames.MAIN }.forEach { Store.deleteClip(ref.key, it.id) }
        val c = Store.addClip(ref, a, b, 1, 0, null)
        Store.updateClip(ref.key, c.copy(name = ClipNames.MAIN))
        endMainPart()
        if (MainBatch.active) { a = -1; b = -1; target = 'A'; activity.nextInMainBatch(t); return }
        if (!file) Toast.makeText(context, "✓ ${ClipNames.MAIN}: ${Format.dur(c.start)}–${Format.dur(c.end)}. Now mark clips inside it, or 🎬 Find scenes.", Toast.LENGTH_LONG).show()
        trim.zoomTo(c.start..c.end)
        a = -1; b = -1; target = 'A'
        t.player.seekTo(c.start)
        // Scenes found before this: cut again to the part just kept, so none is saved from outside it.
        if (scenes.isNotEmpty()) SceneFinder.known(ref.uri, t.duration())?.let { showScenes(it, t.duration()) }
        paint()
    }

    /** Not for this video: on to the next one picked, or back to the clip tools. */
    private fun skipMainPart() {
        endMainPart()
        target = 'A'
        val t = tile
        if (MainBatch.active && t != null) { a = -1; b = -1; activity.nextInMainBatch(t); return }
        // Back to the clip tools with A and B as they were before the card (nothing marked: nothing).
        stopPreview()
        a = beforeMain.first; b = beforeMain.second
        paint()
    }

    private fun save() {
        val t = tile ?: return
        val ref = t.ref ?: return
        if (!ready()) return
        val saved = categorize(ref.key, Store.addClip(ref, a, b, repeat, rating, t.currentZoom()))
        justSaved = ref.key to saved.id
        Toast.makeText(context, "Clip saved (${Format.precise(a)}–${Format.precise(b)})" + if (nextTags.isEmpty()) "" else " in " + nextTags.joinToString(" ") { "#$it" }, Toast.LENGTH_SHORT).show()
        a = -1; b = -1; target = 'A'
        paint()
    }

    /* ---------- 🎬 scenes ---------- */

    private fun findScenes() {
        val t = tile ?: return
        val ref = t.ref ?: return
        val d = t.duration()
        val scan = sceneScan
        if (scan != null && !scan.done && !scan.cancelled) { SceneFinder.cancel(); sceneLabel.text = "Stopped"; sceneButton.text = "🎬 Find scenes"; return }
        if (ref.isRemote) { Toast.makeText(context, "Scenes are found in videos on the phone", Toast.LENGTH_SHORT).show(); return }
        if (ref.isStored) { sceneLabel.text = STORED_FRAMES; return }
        if (d <= 0) return
        sceneScan = SceneFinder.find(context, ref.uri, d) { paintScenes(it) }
    }

    private fun paintScenes(scan: SceneFinder.Scan) {
        val t = tile ?: return
        if (t.ref?.uri != scan.uri) return
        if (!scan.done) {
            if (scan.cancelled) return
            sceneButton.text = "⏹ Stop"
            sceneLabel.text = "Finding scenes… ${(scan.progress * 100).toInt()} %"
            return
        }
        sceneButton.text = "🎬 Find scenes"
        val cuts = scan.cuts
        if (cuts == null) { sceneLabel.text = "Couldn't look through this video"; suggesting = false; return }
        showScenes(cuts, scan.durationMs)
        if (suggesting && askingMain) applySuggestion(cuts, scan.durationMs)
    }

    private fun showScenes(cuts: List<Long>, durationMs: Long) {
        // ✂ Within the video's Main part, when it has one (no intro or credits).
        val main = tile?.ref?.let { r -> Store.clips(r.key).firstOrNull { it.name == ClipNames.MAIN } }?.let { it.start..it.end }
        scenes = app.videobrowser.player.player.SceneMath.within(app.videobrowser.player.player.SceneMath.scenes(cuts, durationMs), main)
        trim.setScenes(cuts)
        sceneLabel.text = if (scenes.size <= 1) "One scene: no clear changes" else "${scenes.size} scenes · tap one for A–B"
        sceneChips.removeAllViews()
        if (scenes.size > 1) scenes.forEachIndexed { i, r ->
            sceneChips.addView(context.pill("${i + 1} · ${Format.dur(r.first)}–${Format.dur(r.last)}") { pickScene(r) }.named("clip:scene$i"),
                lp(WRAP, WRAP).apply { marginEnd = dp(6) })
        }
        sceneStrip.visibility = if (scenes.size > 1) VISIBLE else GONE
        saveScenes.visibility = sceneStrip.visibility
    }

    /** 🎬 A scene tapped: A and B around it, the picture at its start, the strip close up on it. */
    internal fun pickScene(r: LongRange) {
        stopPreview()
        a = r.first; b = r.last; target = 'A'
        tile?.player?.seekTo(r.first)
        val whole = maxOf(tile?.duration() ?: 0, r.last)
        val pad = maxOf((r.last - r.first) / 10, 500L)
        trim.zoomTo((r.first - pad).coerceAtLeast(0)..(r.last + pad).coerceAtMost(whole))
        paint()
    }

    /** ★ Every scene saved as a clip (one already saved with the same times isn't saved twice). */
    private fun saveAllScenes() {
        val ref = tile?.ref ?: return
        val have = Store.clips(ref.key).map { it.start to it.end }.toSet()
        var n = 0
        for (r in scenes) {
            if (r.last - r.first < app.videobrowser.player.player.ClipPlan.MIN_CLIP_MS || (r.first to r.last) in have) continue
            categorize(ref.key, Store.addClip(ref, r.first, r.last, repeat, rating, null))
            n++
        }
        Toast.makeText(context, if (n == 0) "They're all saved already" else "Saved $n clip${if (n == 1) "" else "s"}: ▤ Saved clips", Toast.LENGTH_SHORT).show()
        paintList()
    }

    /** For tests: the scenes showing. */
    internal fun scenesForTest() = scenes

    /** For tests: A and B as if dragged there. */
    internal fun setMarksForTest(a: Long, b: Long) { this.a = a; this.b = b; paint() }

    private fun cycleRepeat() {
        val opts = intArrayOf(1, 2, 3, 5, 10)
        repeat = opts[(opts.indexOf(repeat) + 1) % opts.size]
        paint()
    }

    private fun paintStars() {
        starsRow.removeAllViews()
        // ★ Only while ratings are on (⚙ Settings → Clips).
        starsRow.visibility = if (Prefs.clipStars) VISIBLE else GONE
        if (!Prefs.clipStars) return
        for (i in 1..5) {
            starsRow.addView(context.barButton(if (i <= rating) "★" else "☆", "$i stars") {
                rating = if (rating == i) 0 else i
                paintStars()
            }.apply {
                minWidth = dp(30)
                setPadding(dp(2), 0, dp(2), 0)
                setTextColor(if (i <= rating) context.color(R.color.gold) else Color.WHITE)
            })
        }
    }

    private fun paint() {
        paintMarks()
        paintStars()
        paintList()
        paintJustSaved()
    }

    /** A, B, which one moves, and the strip. */
    private fun paintMarks(recordHistory: Boolean = true) {
        if (recordHistory) markHistory.record(selection())
        paintNudges()
        val t = tile
        header.text = "✂ Clips · " + (t?.ref?.name ?: "")
        compactA.text = if (a >= 0) "A  ${Format.dur(a)}" else "Set A"
        compactB.text = if (b >= 0) "B  ${Format.dur(b)}" else "Set B"
        (if (a >= 0) Format.exact(a) else "–").let { aLabel.show("A $it", it) }
        (if (b >= 0) Format.exact(b) else "–").let { bLabel.show("B $it", it) }
        val accent = context.color(R.color.accent)
        aLabel.setTextColor(if (target == 'A') accent else context.color(R.color.text))
        bLabel.setTextColor(if (target == 'B') accent else context.color(R.color.text))
        targetLabel.text = (if (lockLength) "Move A+B" else "Move $target") + if (a >= 0 && b > a) String.format(java.util.Locale.US, " · %.3f s", (b - a) / 1000.0) else ""
        repeatButton.text = "${repeat}×"
        trim.moveTogether = lockLength && selection().valid
        trim.setRemoved(removals)
        removeBox.visibility = if (removals.isEmpty()) GONE else VISIBLE
        if (removals.isNotEmpty()) removeLabel.text = "✂ ${removals.size} part${if (removals.size == 1) "" else "s"} to remove · " +
            Format.dur(app.videobrowser.player.player.KeptMath.removedMs(removals, tile?.let { lengthOf(it) } ?: 0L)) + ". Mark more, or apply."
        trim.setMarks(a, b, videoKey?.let { k -> Store.clips(k).filter { it.on }.map { it.start to it.end } } ?: emptyList())
    }

    private fun paintList() {
        list.removeAllViews()
        rowBars.forEach { it.release() }
        rowBars.clear()
        val key = videoKey ?: return
        val clips = Store.clips(key).sortedBy { it.start }
        listTitle.text = if (clips.isEmpty()) "No clips saved for this video yet." else "${clips.size} saved · drag A and B to fine-tune"
        if (::savedTab.isInitialized) savedTab.text = "▤ Saved (${clips.size})"
        if (building) paintBuild()
        loopAll.visibility = if (clips.any { it.on }) VISIBLE else GONE
        saveAll.visibility = loopAll.visibility
        clips.forEachIndexed { i, c -> list.addView(clipRow(i + 1, key, c)) }
        // The saved clips' marks under the strip follow (one deleted, turned off, retimed).
        trim.setMarks(a, b, clips.filter { it.on }.map { it.start to it.end })
    }

    private fun rowText(n: Int, c: Clip, start: Long, end: Long) =
        "$n. " + (tile?.ref?.let { ClipNames.shown(it, c.copy(start = start, end = end)) + " · " } ?: if (c.name.isNotBlank()) "${c.name} · " else "") +
            "${Format.precise(start)}–${Format.precise(end)}" +
            (if (c.tags.isEmpty()) "" else "  " + c.tags.joinToString(" ") { "#$it" }) +
            (if (Prefs.clipStars) "  " + Format.stars(c.rating) else "") + (if (c.repeat > 1) "  ${c.repeat}×" else "") +
            (c.zoom?.let { "  🔍" + String.format(java.util.Locale.US, "%.1f×", it.s) } ?: "") +
            (if (!c.on) "  (off)" else "")

    /** A saved clip: its times, buttons, and a short timeline of its own stretch with A and B to drag. */
    private fun clipRow(n: Int, key: String, c: Clip): View {
        val c0 = context
        var cur = c
        val label = c0.text(rowText(n, c, c.start, c.end), 14f, if (c.on) R.color.text else R.color.muted)
        val label2 = tile?.ref?.let { ClipNames.shown(it, c) } ?: c.name.ifBlank { Format.dur(c.start) + "–" + Format.dur(c.end) }
        val buttons = LinearLayout(c0).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // ☑ In or out of the loops, the wall and videos made from the clips.
            addView(c0.barButton(if (c.on) "☑" else "☐", if (c.on) "In: tap to leave this clip out" else "Out: tap to use this clip") {
                Store.updateClip(key, cur.copy(on = !cur.on)); paintList()
            }.apply { textSize = 18f; named("clip:use$n") })
            addView(label, lp(0, WRAP, 1f))
            addView(c0.iconButton(R.drawable.ic_play, "Play this clip") { playClip(cur, cur.repeat, label2) })
            addView(c0.iconButton(R.drawable.ic_repeat, "Repeat this clip") { playClip(cur, -1, label2) })
            if (Prefs.clipStars) addView(c0.barButton("★", "Change the stars") {
                Store.updateClip(key, cur.copy(rating = (cur.rating + 1) % 6)); paintList()
            }.apply { setTextColor(context.color(R.color.gold)) })
            else {
                // ⚙ Stars off: the tools instead, ⬇ save it as a file and 🎬 edit it.
                addView(c0.barButton("⬇", "Save this clip as a video file") { tile?.ref?.let { activity.saveClipAsVideo(it, cur) } }.named("clip:rowSave$n"))
                addView(c0.barButton("🎬", "Edit this clip: cut, keep or split parts") { tile?.let { activity.editClip(it, cur) } }.named("clip:rowEdit$n"))
            }
            addView(c0.iconButton(R.drawable.ic_more, "More") { v -> rowMenu(v, key, cur) })
        }
        lateinit var bar: TrimBar
        bar = TrimBar(c0, object : TrimBar.Listener {
            override fun onMark(which: Char, ms: Long, done: Boolean) {
                val t = tile ?: return
                label.text = rowText(n, cur, bar.a, bar.b)
                show(t, ms, done)
                if (done && (bar.a != cur.start || bar.b != cur.end)) {
                    cur = cur.copy(start = bar.a, end = bar.b)
                    Store.updateClip(key, cur)
                    trim.setMarks(a, b, Store.clips(key).filter { it.on }.map { it.start to it.end })
                    // The strip follows the clip as it is now, so its pictures are the clip's.
                    bar.zoomTo(rowWindow(cur, maxOf(tile?.duration() ?: 0, cur.end)))
                }
            }
            override fun onScrub(ms: Long, done: Boolean) { tile?.let { show(it, ms, done) } }
        }, stripDp = 40).apply { named("clip:row$n") }
        val d = tile?.duration()?.takeIf { it > 0 } ?: c.end
        bar.setVideo(tile?.ref?.uri, maxOf(d, c.end))
        // Close up on the clip, so its pictures fill the strip, with a little either side to move into.
        bar.zoomTo(rowWindow(c, maxOf(d, c.end)))
        bar.shade = 0x66
        bar.setMarks(c.start, c.end, emptyList())
        rowBars += bar
        return LinearLayout(c0).apply {
            orientation = VERTICAL
            setPadding(0, dp(6), 0, dp(4))
            addView(buttons, lp(MATCH, WRAP))
            addView(bar, lp(MATCH, WRAP))
        }
    }

    /** A saved clip's own strip: the clip, and a tenth of it (at least half a second) either side. */
    private fun rowWindow(c: Clip, whole: Long): LongRange {
        val pad = maxOf((c.end - c.start) / 10, 500L)
        return (c.start - pad).coerceAtLeast(0)..(c.end + pad).coerceAtMost(whole)
    }

    /** Plays a saved clip with its saved framing (or the whole picture if it has none). */
    private fun playClip(c: Clip, times: Int, label: String) {
        val t = tile ?: return
        t.presetZoom(c.zoom ?: app.videobrowser.player.data.Zoom(1f, 0.5f, 0.5f))
        t.startLoop(c.start, c.end, times, label)
    }

    /** ✏ A name for a saved clip (cleared: it shows its times again). */
    fun renameClip(key: String, c: Clip) {
        app.videobrowser.player.ui.Rename.ask(context, "✏ Name this clip", c.name, "${Format.precise(c.start)}–${Format.precise(c.end)}", allowEmpty = true) { name ->
            Store.updateClip(key, c.copy(name = name))
            paintList()
        }
    }

    /** ✏ A saved clip's start and end, typed; saved in place (its stars, zoom and plays stay). */
    fun editTimes(key: String, c: Clip) {
        ClipTimes.ask(context, "✏ Clip times", c.start, c.end, tile?.duration() ?: 0) { s, e ->
            Store.updateClip(key, c.copy(start = s, end = e))
            paintList()
            Toast.makeText(context, "Clip now ${Format.precise(s)}–${Format.precise(e)}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun rowMenu(anchor: View, key: String, c: Clip) {
        android.widget.PopupMenu(context, anchor).apply {
            menu.add(0, 1, 1, "Set A and B from this clip (to trim it)")
            menu.add(0, 2, 2, if (c.on) "Turn off (leave out of loops, the wall and My clips)" else "Turn on")
            menu.add(0, 9, 0, "✏ Rename…")
            menu.add(0, 10, 0, "🗂 Category (tags)…")
            menu.add(0, 5, 1, "✏ Edit start and end times…")
            menu.add(0, 6, 2, "⬇ Save this clip as a video file…")
            menu.add(0, 7, 2, "🎬 Edit this clip: cut, keep or split parts…")
            if (tile?.ref?.onPhone == true) menu.add(0, 8, 2, "✂ Trim the video file to this clip…")
            menu.add(0, 3, 3, "Use the current zoom")
            menu.add(0, 4, 4, "🗑 Delete")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> {
                        a = c.start; b = c.end; repeat = c.repeat; rating = c.rating; target = 'A'
                        // The strip shows that clip close up.
                        trim.zoomTo(rowWindow(c, maxOf(tile?.duration() ?: 0, c.end)))
                        // Trimmed clips are saved as new; delete the old one when you're happy.
                        Toast.makeText(context, "Adjust A and B, then ★ Save clip", Toast.LENGTH_SHORT).show()
                        paint()
                    }
                    2 -> { Store.updateClip(key, c.copy(on = !c.on)); paintList() }
                    9 -> renameClip(key, c)
                    10 -> app.videobrowser.player.ui.TagDialog.show(context, "🗂 Category for this clip", knownTags(), c.tags.toSet()) { chosen ->
                        Store.updateClip(key, c.copy(tags = chosen.toList())); paintList()
                    }
                    5 -> editTimes(key, c)
                    6 -> tile?.ref?.let { activity.saveClipAsVideo(it, c) }
                    7 -> tile?.let { activity.editClip(it, c) }
                    8 -> tile?.ref?.let { activity.trimFile(it, c.start, c.end) }
                    3 -> tile?.let { t -> Store.updateClip(key, c.copy(zoom = t.currentZoom().takeIf { z -> z.isZoomed })); paintList() }
                    4 -> AlertDialog.Builder(context)
                        .setMessage("Delete the clip ${Format.clipTitle(c)}?")
                        .setPositiveButton("Delete") { _, _ ->
                            Store.deleteClip(key, c.id); paintList()
                            tile?.ref?.let { r -> undoBar("Clip deleted") { Store.putClip(r, c); paintList() } }
                        }
                        .setNegativeButton("Keep", null)
                        .show()
                }
                true
            }
            show()
        }
    }

    private companion object {
        const val PREVIEW_MS = 3_000L
        /** 🖥 Its frames can't be read a hundred at a time over the network. */
        const val STORED_FRAMES = "Bring it back to change the clip's frames"
        val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f)
        val VOLUMES = listOf(0f, 0.25f, 0.5f, 0.75f, 1f, 1.5f, 2f)
    }
}

/**
 * ✂ The A or B time beside its Set button: one line, shrinking from 15sp to 9sp to fit. When even
 * 9sp is too wide (an hour-long video's B at the largest text), it drops its "A " / "B " (the Set
 * pills say which is which), and only then goes onto two lines, so the whole time always shows.
 */
internal class TimeLabel(context: Context) : androidx.appcompat.widget.AppCompatTextView(context) {
    private var full = ""
    private var short = ""

    init { setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, MAX_SP); maxLines = 1 }

    fun show(full: String, short: String) {
        if (full == this.full && short == this.short) return
        this.full = full; this.short = short
        text = full
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && avail > 0) fit(avail)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun fit(avail: Int) {
        val dm = resources.displayMetrics
        val p = android.text.TextPaint(paint)
        fun px(sp: Float) = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, sp, dm)
        var pick: Pair<String, Float>? = null
        search@ for (s in listOf(full, short).distinct()) {
            var sp = MAX_SP
            while (sp >= MIN_SP) {
                p.textSize = px(sp)
                if (p.measureText(s) <= avail) { pick = s to sp; break@search }
                sp -= 1f
            }
        }
        val (s, sp) = pick ?: (short to MIN_SP)
        val lines = if (pick == null) 2 else 1
        if (maxLines != lines) maxLines = lines
        if (text.toString() != s) text = s
        if (textSize != px(sp)) setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
    }

    private companion object { const val MAX_SP = 15f; const val MIN_SP = 9f }
}
