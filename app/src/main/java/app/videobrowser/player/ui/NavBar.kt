package app.videobrowser.player.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import app.videobrowser.player.R
import app.videobrowser.player.clips.ClipsActivity
import app.videobrowser.player.edits.EditsActivity
import app.videobrowser.player.edits.Exports
import app.videobrowser.player.edits.JobsActivity
import app.videobrowser.player.edits.TimelineActivity
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/**
 * The tabs along the bottom of the library: Videos, Clips, Wall, Timeline, Edits, Jobs. Each is its own
 * screen with the same bar; Videos is home, so Back from the others returns to it. ⬇ Jobs counts
 * the videos being saved.
 *
 * 🔒 Private mode ([private]): the same tabs, for what's in the private area. Once it's unlocked,
 * moving between them keeps it open; 🔒 Lock (on the bar) closes it and goes back to the main
 * library. Leaving VB Player locks it too.
 */
@SuppressLint("ViewConstructor")
class NavBar(private val activity: Activity, private val current: Tab, private val private: Boolean = false) : LinearLayout(activity) {
    enum class Tab(val glyph: String, val label: String) {
        VIDEOS("🎞", "Videos"), CLIPS("✂", "Clips"), WALL("▦", "Wall"), TIMELINE("🧩", "Timeline"), EDITS("🎬", "Edits"), JOBS("⬇", "Jobs")
    }

    private var jobsLabel: android.widget.TextView? = null
    private val jobsChanged = { paintJobs() }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); Exports.addListener(jobsChanged); paintJobs() }
    override fun onDetachedFromWindow() { Exports.removeListener(jobsChanged); super.onDetachedFromWindow() }

    /** ⬇ Jobs (2) while videos are being saved. */
    private fun paintJobs() {
        val n = Exports.active()
        jobsLabel?.text = if (n > 0) "Jobs ($n)" else "Jobs"
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(activity.color(R.color.surface))
        if (private) {
            addView(LinearLayout(activity).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(2), dp(6), 0)
                addView(activity.text("🔒 Private mode", 12f, R.color.gold, bold = true), lp(0, WRAP, 1f))
                addView(activity.text("Lock", 13f, R.color.gold, bold = true).apply {
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    contentDescription = "Lock the private area and go back to the main library"
                    isClickable = true
                    setOnClickListener { lock() }
                    named("tab:lock")
                })
            }, lp(MATCH, WRAP))
        }
        val tabs = LinearLayout(activity).apply { orientation = HORIZONTAL }
        addView(tabs, lp(MATCH, WRAP))
        for (t in Tab.values()) {
            val on = t == current
            val item = LinearLayout(activity).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
                addView(activity.text(t.glyph, 18f).apply { gravity = Gravity.CENTER; alpha = if (on) 1f else 0.7f })
                addView(activity.text(t.label, 12f, if (on) R.color.accent else R.color.muted).apply {
                    gravity = Gravity.CENTER
                    if (on) setTypeface(typeface, Typeface.BOLD)
                    if (t == Tab.JOBS) jobsLabel = this
                })
                val out = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                setBackgroundResource(out.resourceId)
                contentDescription = t.label + if (on) " (showing)" else ""
                isSelected = on
                isClickable = true
                isFocusable = true
                setOnClickListener { go(t) }
                named("tab:${t.name.lowercase()}")
            }
            tabs.addView(item, lp(0, WRAP, 1f))
        }
    }

    /** 🔒 Lock: the private area closes, every private screen with it, and the main library shows. */
    private fun lock() {
        Privacy.lock(app.videobrowser.player.data.LockCause.MANUAL)
        activity.startActivity(Intent(activity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        activity.finish()
    }

    private fun go(to: Tab) {
        if (to == current) return
        when (to) {
            // Home is underneath: closing this screen shows it (the private area's videos, in private mode).
            Tab.VIDEOS -> if (private) {
                activity.startActivity(Intent(activity, PrivateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                activity.finish()
            } else activity.finish()
            Tab.CLIPS -> activity.startActivity(Intent(activity, ClipsActivity::class.java).apply { if (private) putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
            Tab.WALL -> activity.startActivity(WallActivity.intent(activity, private))
            Tab.TIMELINE -> activity.startActivity(TimelineActivity.intent(activity, private))
            Tab.EDITS -> activity.startActivity(EditsActivity.intent(activity, private))
            Tab.JOBS -> activity.startActivity(JobsActivity.intent(activity, private))
        }
        // One of Clips, Timeline, Edits and Jobs at a time above Videos, so Back always goes home.
        if (current != Tab.VIDEOS && to != Tab.VIDEOS) activity.finish()
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
    }
}
