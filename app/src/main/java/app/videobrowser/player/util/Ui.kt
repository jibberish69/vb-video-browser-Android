package app.videobrowser.player.util

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import app.videobrowser.player.R
import com.google.android.material.button.MaterialButton

/** Small helpers for building screens in code. */
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun View.dp(v: Int): Int = context.dp(v)
/** One of VB Player's colours, in the 🎨 look this screen has. */
fun Context.color(id: Int): Int = Looks.color(this, id)

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
fun flp(w: Int, h: Int, gravity: Int = Gravity.NO_GRAVITY) = FrameLayout.LayoutParams(w, h, gravity)

fun Context.text(s: CharSequence = "", sizeSp: Float = 14f, colorRes: Int = R.color.text, bold: Boolean = false): TextView =
    TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color(colorRes))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

/** A flat button with a short label: the kind used on the player bars. */
fun Context.barButton(label: String, desc: String, onClick: (View) -> Unit): TextView =
    TextView(this).apply {
        text = label
        contentDescription = desc
        tooltipText = desc
        setTextColor(color(R.color.text))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        gravity = Gravity.CENTER
        minWidth = dp(40)
        minHeight = dp(40)
        setPadding(dp(8), 0, dp(8), 0)
        val out = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
        setBackgroundResource(out.resourceId)
        isClickable = true
        isFocusable = true
        setOnClickListener(onClick)
    }

/** An icon button (white, 44dp touch target) for bars. */
fun Context.iconButton(res: Int, desc: String, onClick: (View) -> Unit): ImageView =
    ImageView(this).apply {
        setImageResource(res)
        contentDescription = desc
        tooltipText = desc
        imageTintList = ColorStateList.valueOf(color(R.color.text))
        scaleType = ImageView.ScaleType.CENTER
        setPadding(dp(10), dp(10), dp(10), dp(10))
        minimumWidth = dp(44)
        minimumHeight = dp(44)
        val out = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
        setBackgroundResource(out.resourceId)
        isClickable = true
        isFocusable = true
        setOnClickListener(onClick)
    }

/** A rounded Material button. */
fun Context.pill(label: String, primary: Boolean = false, onClick: (View) -> Unit): MaterialButton =
    MaterialButton(this, null, if (primary) com.google.android.material.R.attr.materialButtonStyle else com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = label
        isAllCaps = false
        insetTop = 0
        insetBottom = 0
        minHeight = dp(40)
        minimumHeight = dp(40)
        setPadding(dp(14), 0, dp(14), 0)
        if (!primary) {
            setTextColor(color(R.color.text))
            strokeColor = ColorStateList.valueOf(color(R.color.surface2))
        }
        setOnClickListener(onClick)
    }

fun Context.row(vararg views: View, gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
        views.forEach { addView(it) }
    }

fun Context.column(vararg views: View): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        views.forEach { addView(it) }
    }

fun View.spacer(w: Int): View = View(context).apply { layoutParams = lp(w, 1) }

/** Names a view for tips and walkthroughs, which point at it (see Coach.find). */
fun <T : View> T.named(name: String): T = apply { setTag(R.id.guide_tag, name) }

/** The view named [name] under this one (shown ones only), if any. */
fun View.findNamed(name: String): View? {
    if (visibility != View.VISIBLE) return null
    // A name ending in * is the first whose name starts so ("chip:folder:*": the first folder's chip).
    val tag = getTag(R.id.guide_tag) as? String
    if (tag == name || (name.endsWith("*") && tag != null && tag.startsWith(name.dropLast(1)))) return this
    if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findNamed(name)?.let { return it }
    return null
}

/**
 * 📳 A light buzz for a touch that did something: a jump, A or B, a mark, picking a video, a pinch
 * step (⚙ Settings → Gestures → Vibrate on taps). [strong]: a long press's firmer one.
 */
fun View.buzz(strong: Boolean = false) {
    if (!app.videobrowser.player.data.Prefs.ready || !app.videobrowser.player.data.Prefs.haptics) return
    performHapticFeedback(if (strong) android.view.HapticFeedbackConstants.LONG_PRESS else android.view.HapticFeedbackConstants.KEYBOARD_TAP)
}

/**
 * ↩ A bar along the bottom for five seconds after something was removed: [text], and Undo, which
 * runs [onUndo]. Shown on [this] view's screen.
 */
fun android.view.View.undoBar(text: String, onUndo: () -> Unit) {
    runCatching {
        com.google.android.material.snackbar.Snackbar.make(this, text, 5_000)
            .setAction("↩ Undo") { onUndo() }
            .show()
    }
}

/**
 * ✨ Whether the small animations run: not when Android's animations are turned off (accessibility,
 * battery saver), nor in the screen tests on the computer, whose clock they would move on.
 */
object Motion {
    val on: Boolean get() = android.os.Build.FINGERPRINT != "robolectric" &&
        (android.os.Build.VERSION.SDK_INT < 26 || android.animation.ValueAnimator.areAnimatorsEnabled())
}

/** ✨ A tile gives a little under a finger: slightly smaller while pressed, back when let go. */
fun android.view.View.pressScale() {
    if (!Motion.on) return
    val down = android.animation.AnimatorSet().apply {
        playTogether(
            android.animation.ObjectAnimator.ofFloat(this@pressScale, "scaleX", 0.96f),
            android.animation.ObjectAnimator.ofFloat(this@pressScale, "scaleY", 0.96f),
        )
        duration = 90
    }
    val up = android.animation.AnimatorSet().apply {
        playTogether(
            android.animation.ObjectAnimator.ofFloat(this@pressScale, "scaleX", 1f),
            android.animation.ObjectAnimator.ofFloat(this@pressScale, "scaleY", 1f),
        )
        duration = 140
    }
    stateListAnimator = android.animation.StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed), down)
        addState(intArrayOf(), up)
    }
}

/** ✨ Rounded corners: the view's contents are cut to them. */
fun android.view.View.rounded(radiusDp: Int = 10) {
    val r = context.resources.displayMetrics.density * radiusDp
    outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, r)
        }
    }
    clipToOutline = true
}

/** ✨ A panel comes up from the bottom edge instead of popping in. */
fun android.view.View.slideUp() {
    visibility = android.view.View.VISIBLE
    if (!Motion.on) return
    val from = (if (height > 0) height else (resources.displayMetrics.density * 220).toInt()).toFloat()
    translationY = from
    alpha = 0.6f
    animate().translationY(0f).alpha(1f).setDuration(180).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
}
