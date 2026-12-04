package app.videobrowser.player.clips

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.ClipRef
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.ClipPreview
import app.videobrowser.player.pc.PcBrowser
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.ui.Secure
import app.videobrowser.player.ui.TagDialog
import app.videobrowser.player.ui.VBActivity
import app.videobrowser.player.util.*

/**
 * 🏷 Fast sorting: the clips without a category play one at a time, with a big button for each
 * quick category. One tap gives the clip that category and the next clip plays; ⏭ leaves it for
 * later, ↩ takes the last one back, ➕ gives it several or a new one.
 */
class SortActivity : VBActivity() {
    private val isPrivate by lazy { intent.getBooleanExtra(PlayerActivity.EXTRA_PRIVATE, false) }
    private val guard = Privacy.Guard(this)
    private lateinit var preview: ClipPreview
    private lateinit var title: TextView
    private lateinit var info: TextView
    private lateinit var buttons: LinearLayout
    private lateinit var tools: LinearLayout
    private lateinit var doneBox: TextView

    /** The clips to sort, in turn ("video key|clip id"), fixed when the screen opens. */
    private var queue: List<String> = emptyList()
    private var at = 0
    /** ↩ What each tap changed: the clip's place in [queue] and its tags before. */
    private val undo = ArrayList<Pair<Int, List<String>>>()
    /** Counts each clip shown, so a PC link renewed late doesn't play over a newer clip. */
    private var shows = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        if (isPrivate) guard.create() else Secure.apply(this)
        queue = savedInstanceState?.getStringArrayList(STATE_QUEUE)
            ?: Store.allClips(private = isPrivate, withOff = true).filter { it.clip.tags.isEmpty() }.map { keyOf(it) }
        at = savedInstanceState?.getInt(STATE_AT) ?: 0
        title = text("", 18f, R.color.text, bold = true)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(2))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(title, lp(0, WRAP, 1f))
        }
        preview = ClipPreview(this).apply { named("sort:preview") }
        info = text("", 13f, R.color.muted).apply { setPadding(dp(16), dp(6), dp(16), 0) }
        buttons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(2), dp(12), dp(6))
            fun add(b: View, i: Int) = addView(b, lp(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(6) })
            add(pill("↩ Undo") { undoLast() }.named("sort:undo"), 0)
            add(pill("⏭ Skip") { next() }.named("sort:skip"), 1)
            add(pill("➕ Several") { several() }.named("sort:several"), 2)
            add(pill("✎ Buttons") { TagDialog.editQuick(this@SortActivity) { paintButtons() } }.named("sort:edit"), 3)
        }
        doneBox = text("", 16f, R.color.text).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(48), dp(24), dp(24))
            named("sort:done")
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(preview, lp(MATCH, 0, 1f))
            addView(info, lp(MATCH, WRAP))
            addView(ScrollView(this@SortActivity).apply { addView(buttons) }, lp(MATCH, WRAP))
            addView(tools, lp(MATCH, WRAP))
            addView(doneBox, lp(MATCH, WRAP))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        paintButtons()
    }

    /** The clip on show was hidden or deleted meanwhile: on to the next at once. */
    private val storeChanged: () -> Unit = { runOnUiThread { if (!isDestroyed && at < queue.size && clipAt(at) == null) show() } }

    override fun onStart() {
        super.onStart()
        if (isPrivate && !guard.start()) return
        Store.addListener(storeChanged)
        show()
    }

    override fun onStop() {
        super.onStop()
        shows++ // a link still being renewed doesn't start the preview behind another app
        Store.removeListener(storeChanged)
        preview.pause()
        if (isPrivate) guard.stop()
    }

    override fun onDestroy() {
        preview.release()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_QUEUE, ArrayList(queue))
        outState.putInt(STATE_AT, at)
    }

    private fun keyOf(c: ClipRef) = "${c.video.key}|${c.clip.id}"

    /** The clip at [i] in the queue as it is now (null when it was deleted meanwhile). */
    private fun clipAt(i: Int): ClipRef? {
        val k = queue.getOrNull(i) ?: return null
        val video = k.substringBeforeLast('|')
        val id = k.substringAfterLast('|')
        // Hidden since the queue was made: never shown or played outside the private area.
        if (!isPrivate && Store.isPrivate(video)) return null
        val ref = Store.get(video)?.ref ?: return null
        val clip = Store.clips(video).firstOrNull { it.id == id } ?: return null
        return ClipRef(ref, clip)
    }

    /** The big buttons: the quick list, three to a row. */
    private fun paintButtons() {
        buttons.removeAllViews()
        Prefs.quickTags.chunked(3).forEach { row ->
            buttons.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                row.forEachIndexed { i, t ->
                    addView(pill(t, primary = true) { tag(setOf(t)) }.apply {
                        minHeight = dp(52)
                        textSize = 15f
                        named("sort:tag:$t")
                    }, lp(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(6) })
                }
                repeat(3 - row.size) { addView(View(this@SortActivity), lp(0, WRAP, 1f).apply { marginStart = dp(6) }) }
            }, lp(MATCH, WRAP))
        }
    }

    /** Skips clips deleted or tagged elsewhere meanwhile, then plays the one at [at]. */
    private fun show() {
        while (at < queue.size && clipAt(at).let { it == null || it.clip.tags.isNotEmpty() }) at++
        val c = clipAt(at)
        val left = (at until queue.size).count { clipAt(it)?.clip?.tags?.isEmpty() == true }
        title.text = if (isPrivate) "🔒 Sort clips · $left left" else "🏷 Sort clips · $left left"
        val sorting = c != null
        listOf<View>(preview, info, buttons.parent as View, tools).forEach { it.visibility = if (sorting) View.VISIBLE else View.GONE }
        tools.findNamed("sort:undo")?.isEnabled = undo.isNotEmpty()
        doneBox.visibility = if (sorting) View.GONE else View.VISIBLE
        if (c == null) {
            shows++ // a link still being renewed for the last clip doesn't start the preview here
            preview.pause()
            doneBox.text = if (queue.isEmpty()) "Every clip has a category already. 🎉\n\nClips you save without one show up here."
                else "All sorted. 🎉\n\nThe chips on the Clips tab show each category's clips."
            if (undo.isNotEmpty()) doneBox.append("\n\n↩ Undo takes the last one back.")
            doneBox.setOnClickListener { if (undo.isNotEmpty()) undoLast() }
            return
        }
        info.text = listOf(c.video.name, Format.clipTitle(c.clip), Format.dur(c.clip.length)).joinToString(" · ")
        play(c)
    }

    private fun play(c: ClipRef) {
        val asked = ++shows
        val ref = c.video
        if (!ref.isRemote || !PcBrowser.stale(this, ref)) { preview.play(ref, c.clip.start, c.clip.end); return }
        // A PC video's link runs out: a new one first (off the main thread), then it plays.
        Thread {
            val got = runCatching { PcBrowser.fresh(this, ref, andFollow = false) }
            runOnUiThread {
                got.onSuccess { PcBrowser.follow(it) }
                if (isDestroyed || asked != shows || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return@runOnUiThread
                got.onFailure { Toast.makeText(this, it.message ?: "Couldn't reach the PC", Toast.LENGTH_LONG).show() }
                preview.play(got.getOrDefault(ref), c.clip.start, c.clip.end)
            }
        }.start()
    }

    /** Gives the clip on show [tags] and moves on. */
    private fun tag(tags: Set<String>) {
        val c = clipAt(at) ?: return show()
        if (tags.isEmpty()) return
        undo += at to c.clip.tags
        Store.updateClip(c.video.key, c.clip.copy(tags = tags.toList()))
        at++
        show()
    }

    private fun next() {
        if (clipAt(at) == null) return show()
        at++
        show()
    }

    private fun undoLast() {
        val (i, before) = undo.removeLastOrNull() ?: return
        clipAt(i)?.let { Store.updateClip(it.video.key, it.clip.copy(tags = before)) }
        at = i
        show()
    }

    /** ➕ Several categories, or a new one, for the clip on show. */
    private fun several() {
        if (clipAt(at) == null) return show()
        val known = Store.allTags(private = isPrivate).map { it.first }
        TagDialog.show(this, "🏷 Categories for this clip", known, emptySet()) { chosen -> tag(chosen) }
    }

    /** For tests: the clip on show. */
    internal fun onShowForTest(): ClipRef? = clipAt(at)

    companion object {
        private const val STATE_QUEUE = "sortQueue"
        private const val STATE_AT = "sortAt"

        fun intent(context: Context, private: Boolean = false): Intent =
            Intent(context, SortActivity::class.java).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) }

        /** How many clips have no category yet. */
        fun untagged(private: Boolean) = Store.allClips(private = private, withOff = true).count { it.clip.tags.isEmpty() }
    }
}
