package app.videobrowser.tv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import androidx.core.content.ContextCompat

/**
 * 🔢 The PIN as typed on the TV: digits in a [CharArray], never a String, at most [MAX] of them.
 * [take] hands them over and clears this one; [clear] zeroes it.
 */
class PinBuffer {
    private val digits = CharArray(MAX)
    var length = 0
        private set

    fun add(c: Char): Boolean {
        if (c !in '0'..'9' || length >= MAX) return false
        digits[length++] = c
        return true
    }

    fun back() {
        if (length == 0) return
        digits[--length] = '\u0000'
    }

    val ready: Boolean get() = length >= MIN

    /** The digits typed, in a new array the caller zeroes once sent; this buffer is cleared. */
    fun take(): CharArray {
        val out = digits.copyOf(length)
        clear()
        return out
    }

    fun clear() {
        digits.fill('\u0000')
        length = 0
    }

    /** For tests: every place in the buffer is zero. */
    internal fun isZeroed(): Boolean = digits.all { it == '\u0000' }

    companion object {
        const val MIN = 4
        const val MAX = 8
    }
}

/**
 * ⬤ How many digits are typed, as dots: never the digits. It draws itself, so there is no text
 * to read back from it.
 */
class PinDots(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.text) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.dim); style = Paint.Style.STROKE; strokeWidth = 2 * dp
    }
    var count = 0
        set(v) { field = v; invalidate() }

    init {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((PinBuffer.MAX * 28 * dp).toInt(), widthMeasureSpec), resolveSize((32 * dp).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val slots = maxOf(PinBuffer.MIN, count)
        val step = 28 * dp
        val r = 8 * dp
        val x0 = (width - step * (slots - 1)) / 2f
        val y = height / 2f
        for (i in 0 until slots) canvas.drawCircle(x0 + i * step, y, r, if (i < count) fill else ring)
    }
}

/**
 * 🔲 One key of the pad, focusable for the D-pad and drawn by itself: a plain View, not a text
 * field, so no keyboard (IME), autofill, spell-check or clipboard ever sees what is typed.
 */
@SuppressLint("ViewConstructor")
class PadKey(context: Context, val label: String) : View(context) {
    private val dp = resources.displayMetrics.density
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 28f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }

    init {
        id = generateViewId()
        isFocusable = true
        isClickable = true
        background = ContextCompat.getDrawable(context, R.drawable.focus_frame)
        contentDescription = when (label) { BACK -> "Delete"; OK -> "OK"; else -> null }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((96 * dp).toInt(), widthMeasureSpec), resolveSize((64 * dp).toInt(), heightMeasureSpec))
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        text.color = ContextCompat.getColor(context, if (isEnabled) R.color.text else R.color.dim)
        val y = height / 2f - (text.descent() + text.ascent()) / 2f
        canvas.drawText(label, width / 2f, y, text)
    }

    companion object {
        const val BACK = "⌫"
        const val OK = "OK"
    }
}

/**
 * 🔢 The digit pad (docs/DESK.md §8.13): a 3 × 4 grid of [PadKey]s, 1 to 9, then ⌫ 0 OK, moved
 * through with the remote's arrows. The remote's number keys type too ([onKey]). [onDigit],
 * [onBack] and [onOk] are told what was pressed; the pad itself keeps nothing.
 */
class PinPad(context: Context) : LinearLayout(context) {
    var onDigit: (Char) -> Unit = {}
    var onBack: () -> Unit = {}
    var onOk: () -> Unit = {}

    val keys: List<List<PadKey>> = listOf(
        listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf(PadKey.BACK, "0", PadKey.OK),
    ).map { row -> row.map { PadKey(context, it) } }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val m = (6 * resources.displayMetrics.density).toInt()
        for (row in keys) {
            val line = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (k in row) {
                k.setOnClickListener { press(k.label) }
                line.addView(k, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { setMargins(m, m, m, m) })
            }
            addView(line)
        }
        // The arrows go round the grid's edges, the same on every TV whatever its layout.
        for (r in keys.indices) for (c in keys[r].indices) {
            val k = keys[r][c]
            k.nextFocusLeftId = keys[r][(c + 2) % 3].id
            k.nextFocusRightId = keys[r][(c + 1) % 3].id
            k.nextFocusUpId = keys[(r + 3) % 4][c].id
            k.nextFocusDownId = keys[(r + 1) % 4][c].id
        }
    }

    fun key(label: String): PadKey = keys.flatten().first { it.label == label }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        keys.flatten().forEach { it.isEnabled = enabled }
    }

    private fun press(label: String) {
        if (!isEnabled) return
        when (label) {
            PadKey.BACK -> onBack()
            PadKey.OK -> onOk()
            else -> onDigit(label[0])
        }
    }

    /** The remote's own keys: 0 to 9 (and the number pad's) type, DEL deletes. True when used. */
    fun onKey(keyCode: Int): Boolean {
        val digit = when (keyCode) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> '0' + (keyCode - KeyEvent.KEYCODE_0)
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> '0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)
            else -> null
        }
        if (digit != null) { if (isEnabled) onDigit(digit); return true }
        if (keyCode == KeyEvent.KEYCODE_DEL) { if (isEnabled) onBack(); return true }
        return false
    }
}
