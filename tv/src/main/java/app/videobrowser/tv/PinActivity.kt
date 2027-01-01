package app.videobrowser.tv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 🔢 Opening the private area from the TV (docs/DESK.md §8.8): the PIN typed on the remote's pad,
 * then "Tap Allow on your phone" until the owner answers there. The pad is drawn by VB TV itself
 * (no text field, so no keyboard learns the PIN); the digits sit in a [PinBuffer] and are zeroed
 * once sent, on Back and when this screen stops or loses focus.
 *
 * Every right PIN looks the same here: the TV can't tell the real PIN from the decoy.
 */
class PinActivity : SecureActivity() {
    internal val pin = PinBuffer()
    internal lateinit var pad: PinPad
        private set
    internal lateinit var dots: PinDots
        private set
    internal lateinit var status: TextView
        private set
    private val main = Handler(Looper.getMainLooper())
    /** Counts the tries: an answer to an older one (cancelled meanwhile) is not acted on. */
    private var attempt = 0
    /** True while a try waits for the tap on the phone. */
    internal var waiting = false
        private set
    private var waitEndsAt = 0L
    private var blockedUntil = 0L
    private var blockText = 0
    private val tick = Runnable { onTick() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (TvSession.link == null) { finish(); return }
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((48 * dp).toInt(), (24 * dp).toInt(), (48 * dp).toInt(), (24 * dp).toInt())
        }
        root.addView(TextView(this).apply {
            setText(R.string.pin_title); textSize = 24f; setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            setText(R.string.pin_steps); textSize = 16f
            setTextColor(ContextCompat.getColor(this@PinActivity, R.color.dim))
            gravity = Gravity.CENTER_HORIZONTAL
        })
        dots = PinDots(this)
        root.addView(dots, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (16 * dp).toInt(); bottomMargin = (8 * dp).toInt()
        })
        pad = PinPad(this).apply {
            onDigit = { if (pin.add(it)) dots.count = pin.length }
            onBack = { pin.back(); dots.count = pin.length }
            onOk = { send() }
        }
        root.addView(pad)
        status = TextView(this).apply { textSize = 18f; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, (12 * dp).toInt(), 0, 0) }
        root.addView(status)
        setContentView(root)
        pad.key("1").requestFocus()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!waiting && blockedUntil == 0L && pad.onKey(keyCode)) return true
        if (keyCode == KeyEvent.KEYCODE_BACK && waiting) {
            cancel(PrivateArea.CANCEL)
            status.setText(R.string.pin_cancelled)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) clearPin()
    }

    override fun onStop() {
        // Leaving this screen: the digits go, and a waiting request is called off on the phone.
        clearPin()
        if (waiting) cancel(PrivateArea.STOPPED)
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        clearPin()
        super.onDestroy()
    }

    private fun clearPin() {
        pin.clear()
        if (::dots.isInitialized) dots.count = 0
    }

    private fun send() {
        if (waiting || blockedUntil > 0) return
        if (!pin.ready) { status.setText(R.string.pin_short); return }
        val link = TvSession.link ?: run { finish(); return }
        // Cleared on send: from here the digits live only in this copy, zeroed once written.
        val typed = pin.take()
        dots.count = 0
        val mine = ++attempt
        waiting = true
        pad.isEnabled = false
        waitEndsAt = TvSession.clock() + WAIT_MS
        onTick()
        Thread({
            val answer = link.unlock(typed)
            main.post { answered(mine, link, answer) }
        }, "vbtv-unlock").apply { isDaemon = true }.start()
    }

    private fun answered(mine: Int, link: PhoneLink, answer: PhoneLink.Unlock) {
        if (mine != attempt || isFinishing || isDestroyed) {
            // Called off meanwhile: if the phone allowed it anyway, close it again there.
            if (answer is PhoneLink.Unlock.Open) Thread({ runCatching { link.lock(PrivateArea.CANCEL) } }, "vbtv-lock").start()
            return
        }
        waiting = false
        main.removeCallbacks(tick)
        pad.isEnabled = true
        when (answer) {
            is PhoneLink.Unlock.Open -> {
                TvSession.openPrivate(this, link, answer)
                startActivity(inApp(Intent(this, HomeActivity::class.java).putExtra(HomeActivity.PRIVATE, true)))
                finish()
            }
            is PhoneLink.Unlock.WrongPin ->
                if (answer.waitS > 0) block(R.string.pin_wrong_wait, answer.waitS) else status.setText(R.string.pin_wrong)
            PhoneLink.Unlock.NotConfirmed -> status.setText(R.string.pin_not_allowed)
            PhoneLink.Unlock.Pending -> status.setText(R.string.pin_pending)
            is PhoneLink.Unlock.Limited -> block(R.string.pin_limited, answer.waitS)
            PhoneLink.Unlock.Update -> status.setText(R.string.pin_update)
            PhoneLink.Unlock.TryAgain -> status.setText(R.string.pin_try_again)
            PhoneLink.Unlock.NoAnswer -> {
                status.setText(R.string.pin_no_answer)
                // Call it off on the phone once it can be reached again (a few tries, then give up).
                Thread({
                    repeat(3) {
                        if (runCatching { link.lock(PrivateArea.CANCEL) }.isSuccess) return@Thread
                        Thread.sleep(5000)
                    }
                }, "vbtv-lock").apply { isDaemon = true }.start()
            }
        }
    }

    /** Calls off the waiting try: `POST /v1/lock` on another connection makes it answer `not_confirmed`. */
    private fun cancel(reason: String) {
        if (!waiting) return
        attempt++
        waiting = false
        main.removeCallbacks(tick)
        pad.isEnabled = true
        TvSession.link?.let { l -> Thread({ runCatching { l.lock(reason) } }, "vbtv-lock").apply { isDaemon = true }.start() }
    }

    /** The pad stays off for [seconds], with the wait counting down in [text] (`%d` for the seconds). */
    private fun block(text: Int, seconds: Long) {
        blockText = text
        blockedUntil = TvSession.clock() + seconds * 1000
        pad.isEnabled = false
        onTick()
    }

    private fun onTick() {
        main.removeCallbacks(tick)
        val now = TvSession.clock()
        when {
            waiting -> {
                val left = ((waitEndsAt - now + 999) / 1000).coerceAtLeast(0)
                status.text = getString(R.string.pin_wait, left)
                main.postDelayed(tick, 1000)
            }
            blockedUntil > 0 && now < blockedUntil -> {
                status.text = getString(blockText, (blockedUntil - now + 999) / 1000)
                main.postDelayed(tick, 1000)
            }
            blockedUntil > 0 -> {
                blockedUntil = 0
                pad.isEnabled = true
                status.text = ""
            }
        }
    }

    companion object {
        /** The phone waits 60 s for the tap (§8.8). */
        const val WAIT_MS = 60_000L
    }
}
