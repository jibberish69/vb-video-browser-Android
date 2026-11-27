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
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/**
 * The tabs along the bottom of the library: Videos, Clips, Edits, Jobs. Each is its own screen
 * with the same bar; Videos is home, so Back from the others returns to it. ⬇ Jobs counts the
 * videos being saved.
 */
@SuppressLint("ViewConstructor")
class NavBar(private val activity: Activity, private val current: Tab) : LinearLayout(activity) {
    enum class Tab(val glyph: String, val label: String) {
        VIDEOS("🎞", "Videos"), CLIPS("✂", "Clips"), EDITS("🎬", "Edits"), JOBS("⬇", "Jobs")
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
        orientation = HORIZONTAL
        setBackgroundColor(activity.color(R.color.surface))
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
            addView(item, lp(0, WRAP, 1f))
        }
    }

    private fun go(to: Tab) {
        if (to == current) return
        when (to) {
            // Home is underneath: closing this screen shows it.
            Tab.VIDEOS -> activity.finish()
            Tab.CLIPS -> activity.startActivity(Intent(activity, ClipsActivity::class.java))
            Tab.EDITS -> activity.startActivity(EditsActivity.intent(activity))
            Tab.JOBS -> activity.startActivity(JobsActivity.intent(activity))
        }
        // One of Clips, Edits and Jobs at a time above Videos, so Back always goes home.
        if (current != Tab.VIDEOS && to != Tab.VIDEOS) activity.finish()
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
    }
}
