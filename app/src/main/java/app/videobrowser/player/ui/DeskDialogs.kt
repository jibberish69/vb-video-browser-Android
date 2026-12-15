package app.videobrowser.player.ui

import android.app.Activity
import android.app.KeyguardManager
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskService
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.text

/**
 * 🖥 Desktop access's dialogs: pairing a PC (the address, a one-time code with its countdown, and
 * this phone's fingerprint to compare), and forgetting PCs.
 */
object DeskDialogs {
    /** Turning it on needs the phone itself unlocked (not just showing over the lock screen). */
    fun phoneUnlocked(a: Activity): Boolean = a.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true

    /** 🤝 Pair a PC: shows a fresh code until it's used, runs out, or the dialog closes. */
    fun pair(a: Activity) {
        if (!phoneUnlocked(a)) { Toast.makeText(a, "Unlock the phone first", Toast.LENGTH_SHORT).show(); return }
        val main = Handler(Looper.getMainLooper())
        // The key is made the first time (slow on some phones): off the main thread.
        Thread {
            val id = runCatching { DeskIdentity.get(a) }.getOrNull()
            main.post {
                if (a.isFinishing || a.isDestroyed) return@post
                if (id == null) { Toast.makeText(a, "This phone's key store couldn't make a key", Toast.LENGTH_LONG).show(); return@post }
                show(a, id, main)
            }
        }.start()
    }

    private fun show(a: Activity, id: DeskIdentity, main: Handler) {
        val pairing = DeskPairing.get(a)
        var code = pairing.newCode()
        val body = a.text("", 15f, R.color.text).apply { setPadding(a.dp(22), a.dp(12), a.dp(22), 0); setTextIsSelectable(false) }
        val fp = a.text("This phone's fingerprint (VB Desk shows it too):\n" + DeskMath.showFingerprint(id.fingerprint), 12f, R.color.muted).apply {
            typeface = Typeface.MONOSPACE
            setPadding(a.dp(22), a.dp(12), a.dp(22), a.dp(8))
        }
        val box = android.widget.LinearLayout(a).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(body); addView(fp)
        }
        val dialog = AlertDialog.Builder(a).setTitle("🤝 Pair a PC").setView(box)
            .setPositiveButton("Done", null)
            .setNeutralButton("New code", null)
            .create()
        lateinit var tick: Runnable
        fun draw() {
            val where = DeskService.address
            val paired = pairing.lastPaired
            val neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            body.text = when {
                where == null -> "Desktop access isn't listening yet (${DeskService.status.ifEmpty { "off" }}). Connect the phone to your home Wi-Fi."
                paired != null -> "Paired with ${paired.name}.\n\nIts fingerprint:\n" + DeskMath.showFingerprint(DeskMath.unhex(paired.fp) ?: ByteArray(0))
                else -> when (pairing.codeState()) {
                    DeskPairing.CodeState.LIVE -> {
                        val left = pairing.codeLeftMs() / 1000
                        "In VB Desk on the PC, type:\n\nPhone  $where\nCode   ${DeskMath.showCode(code)}\n\nThe code works once, for ${left / 60}:${"%02d".format(left % 60)} more."
                    }
                    DeskPairing.CodeState.STOPPED -> "Pairing stopped after 3 wrong tries. Tap New code to try again."
                    else -> "The code ran out. Tap New code for another."
                }
            }
            neutral?.text = if (paired != null) "Undo" else "New code"
        }
        val changed: () -> Unit = { main.post { if (dialog.isShowing) draw() } }
        tick = Runnable { if (dialog.isShowing) { draw(); main.postDelayed(tick, 1000) } }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val p = pairing.lastPaired
                if (p != null) { pairing.forget(p.id); Toast.makeText(a, "${p.name} is forgotten", Toast.LENGTH_SHORT).show() }
                code = pairing.newCode()
                draw()
            }
            draw()
            main.postDelayed(tick, 1000)
        }
        pairing.listeners += changed
        DeskService.listeners += changed
        dialog.setOnDismissListener {
            pairing.listeners -= changed
            DeskService.listeners -= changed
            main.removeCallbacks(tick)
            pairing.closeCode()
        }
        dialog.show()
    }

    /** Forget one PC: it can't connect any more until it pairs again. */
    fun forget(a: Activity, d: DeskPairing.Device, after: () -> Unit) {
        AlertDialog.Builder(a).setTitle("Forget ${d.name}?")
            .setMessage("It's disconnected now and can't reach this phone until it pairs again.")
            .setPositiveButton("Forget") { _, _ -> DeskPairing.get(a).forget(d.id); after() }
            .setNegativeButton("Cancel", null).show()
    }

    /** Forget every PC and make a new key: every PC has to pair again, and sees a new fingerprint. */
    fun forgetAll(a: Activity, after: () -> Unit) {
        AlertDialog.Builder(a).setTitle("Forget all PCs and make a new key?")
            .setMessage("Every PC is disconnected and has to pair again. This phone gets a new fingerprint.")
            .setPositiveButton("Forget all") { _, _ ->
                DeskService.stop(a)
                DeskPairing.get(a).forgetAll()
                DeskIdentity.forget(a)
                after()
            }
            .setNegativeButton("Cancel", null).show()
    }
}
