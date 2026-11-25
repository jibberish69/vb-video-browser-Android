package app.videobrowser.player.player

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.flp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.text

/**
 * 🧒 Kids' lock: the videos keep playing, but every touch and the Back button are ignored.
 * A touch shows the 🔒 button at the top; holding it for [HOLD_MS] unlocks. ⚙ It can also pin
 * the screen with Android's screen pinning, so Home and Recents stay closed too.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class KidsLock(private val activity: Activity, private val onUnlocked: () -> Unit) : FrameLayout(activity) {
    var locked = false
        private set
    private var pinned = false
    private val label: TextView
    private val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
    private val hint = LinearLayout(activity)
    private var holdStart = 0L

    private val hideHint = Runnable { if (!holding()) hint.visibility = GONE }

    private val holdTick = object : Runnable {
        override fun run() {
            val held = SystemClock.uptimeMillis() - holdStart
            bar.progress = (held * 100 / HOLD_MS).toInt().coerceIn(0, 100)
            if (held >= HOLD_MS) unlock() else postDelayed(this, 30)
        }
    }

    init {
        visibility = GONE
        isClickable = true // every touch stops here: nothing underneath sees it
        hint.orientation = LinearLayout.VERTICAL
        hint.gravity = Gravity.CENTER
        hint.setBackgroundResource(R.drawable.bubble_bg)
        hint.setPadding(dp(18), dp(10), dp(18), dp(10))
        label = activity.text("🔒 Hold to unlock", 16f, R.color.text, bold = true).apply { gravity = Gravity.CENTER }
        hint.addView(label, lp(WRAP, WRAP))
        bar.max = 100
        hint.addView(bar, lp(dp(160), dp(6)).apply { topMargin = dp(6) })
        hint.contentDescription = "Hold for a moment to unlock the screen"
        addView(hint, flp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(28) })
        setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) showHint()
            true
        }
        hint.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> startHold()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopHold()
            }
            true
        }
    }

    private fun holding() = holdStart > 0

    fun lock() {
        if (locked) return
        locked = true
        visibility = VISIBLE
        showHint()
        // ⚙ Android's screen pinning (it asks the first time, and says how to unpin).
        if (Prefs.kidsPin && !isPinned()) pinned = runCatching { activity.startLockTask() }.isSuccess
    }

    fun unlock() {
        if (!locked) return
        locked = false
        stopHold()
        visibility = GONE
        if (pinned || isPinned()) runCatching { activity.stopLockTask() }
        pinned = false
        onUnlocked()
    }

    fun showHint() {
        hint.visibility = VISIBLE
        removeCallbacks(hideHint)
        postDelayed(hideHint, 2500)
    }

    private fun startHold() {
        holdStart = SystemClock.uptimeMillis()
        bar.progress = 0
        label.text = "Keep holding…"
        removeCallbacks(holdTick)
        post(holdTick)
    }

    private fun stopHold() {
        holdStart = 0
        removeCallbacks(holdTick)
        bar.progress = 0
        label.text = "🔒 Hold to unlock"
        showHint()
    }

    private fun isPinned(): Boolean {
        val am = activity.getSystemService(ActivityManager::class.java) ?: return false
        return am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    companion object {
        const val HOLD_MS = 1500L
    }
}
