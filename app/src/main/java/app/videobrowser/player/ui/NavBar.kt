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
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/**
 * The tabs along the bottom of the library: Videos, Clips, Edits. Each is its own screen with
 * the same bar; Videos is home, so Back from Clips or Edits returns to it.
 */
@SuppressLint("ViewConstructor")
class NavBar(private val activity: Activity, private val current: Tab) : LinearLayout(activity) {
    enum class Tab(val glyph: String, val label: String) {
        VIDEOS("🎞", "Videos"), CLIPS("✂", "Clips"), EDITS("🎬", "Edits")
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
        }
        // One of Clips and Edits at a time above Videos, so Back always goes home.
        if (current != Tab.VIDEOS && to != Tab.VIDEOS) activity.finish()
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
    }
}
