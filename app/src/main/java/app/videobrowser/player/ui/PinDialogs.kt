package app.videobrowser.player.ui

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.util.dp

/** Setting and asking for the private area's PIN. */
object PinDialogs {
    private fun pinField(context: Context, hint: String) = EditText(context).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        setSingleLine()
    }

    private fun box(context: Context, vararg fields: EditText) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(22), context.dp(8), context.dp(22), 0)
        fields.forEach { addView(it) }
    }

    /** Choose a new PIN (typed twice). [onDone] runs once it is set. */
    fun setPin(context: Context, onDone: () -> Unit = {}) {
        val a = pinField(context, "New PIN (4 to 8 digits)")
        val b = pinField(context, "The same PIN again")
        AlertDialog.Builder(context)
            .setTitle(if (Privacy.hasPin()) "Change the PIN" else "Set a PIN for the private area")
            .setMessage("To open the private area, type this PIN in the library's search box. If you forget it, the only way back in is to clear VB Player's storage in Android settings, which also forgets your clips and history.")
            .setView(box(context, a, b))
            .setPositiveButton("Save") { _, _ ->
                val p = a.text.toString()
                when {
                    !Privacy.isValidPin(p) -> Toast.makeText(context, "Use 4 to 8 digits", Toast.LENGTH_LONG).show()
                    p != b.text.toString() -> Toast.makeText(context, "The two PINs were different", Toast.LENGTH_LONG).show()
                    Privacy.checkDecoy(p) -> Toast.makeText(context, "That's the decoy PIN: choose another", Toast.LENGTH_LONG).show()
                    else -> {
                        Privacy.setPin(p)
                        Toast.makeText(context, "PIN saved. Type it in the library's search box to open the private area.", Toast.LENGTH_LONG).show()
                        onDone()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * 🎭 The decoy PIN: set, changed or removed, after the real PIN (so someone who only knows the
     * decoy can't change it).
     */
    fun decoyPin(context: Context, onDone: () -> Unit = {}) {
        if (!Privacy.hasPin()) { Toast.makeText(context, "Set the private area's PIN first", Toast.LENGTH_LONG).show(); return }
        confirmPin(context, "🎭 Decoy PIN", "Your real PIN first.") {
            val a = pinField(context, "Decoy PIN (4 to 8 digits)")
            val b = pinField(context, "The same PIN again")
            AlertDialog.Builder(context)
                .setTitle(if (Privacy.hasDecoy()) "🎭 Change the decoy PIN" else "🎭 Set a decoy PIN")
                .setMessage("If someone makes you open the private area, type this one instead: it opens it looking empty. Your hidden videos, clips, edits and pictures stay as they are, out of sight. Your real PIN and your fingerprint open it as usual.")
                .setView(box(context, a, b))
                .setPositiveButton("Save") { _, _ ->
                    val p = a.text.toString()
                    when {
                        !Privacy.isValidPin(p) -> Toast.makeText(context, "Use 4 to 8 digits", Toast.LENGTH_LONG).show()
                        p != b.text.toString() -> Toast.makeText(context, "The two PINs were different", Toast.LENGTH_LONG).show()
                        Privacy.check(p) -> Toast.makeText(context, "That's your real PIN: choose another", Toast.LENGTH_LONG).show()
                        else -> { Privacy.setDecoyPin(p); Toast.makeText(context, "🎭 Decoy PIN saved", Toast.LENGTH_SHORT).show(); onDone() }
                    }
                }
                .apply { if (Privacy.hasDecoy()) setNeutralButton("Remove it") { _, _ -> Privacy.clearDecoy(); onDone() } }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /**
     * Changing an existing PIN from outside the private area: the current PIN first, so nobody
     * holding the phone can set their own PIN and get in.
     */
    fun changePin(context: Context, onDone: () -> Unit = {}) {
        if (!Privacy.hasPin()) { setPin(context, onDone); return }
        confirmPin(context, "Change the PIN") { setPin(context, onDone) }
    }

    /**
     * Checks the current PIN before changing how the private area opens. Unlike [askPin], it
     * doesn't open (unlock) anything.
     */
    fun confirmPin(context: Context, title: String, message: String? = null, onOk: () -> Unit) {
        val a = pinField(context, "Current PIN")
        AlertDialog.Builder(context)
            .setTitle(title)
            .apply { if (message != null) setMessage(message) }
            .setView(box(context, a))
            .setPositiveButton("Next") { _, _ ->
                if (Privacy.check(a.text.toString())) onOk()
                else Toast.makeText(context, "Wrong PIN", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Asks for the PIN, then unlocks and runs [onOk]. */
    fun askPin(context: Context, onOk: () -> Unit) {
        if (!Privacy.hasPin()) { setPin(context) { Privacy.unlock(); onOk() }; return }
        val a = pinField(context, "PIN")
        AlertDialog.Builder(context)
            .setTitle("Private area")
            .setView(box(context, a))
            .setPositiveButton("Open") { _, _ ->
                if (Privacy.open(a.text.toString())) { app.videobrowser.player.data.PinAttempts.succeeded(); onOk() }
                else {
                    // 🚨 Noted, for the owner to see next time the private area really opens; and counted, so PCs and TVs wait.
                    if (a.text.isNotEmpty()) app.videobrowser.player.data.PinAttempts.failed(android.os.SystemClock.elapsedRealtime())
                    if (a.text.isNotEmpty() && app.videobrowser.player.data.Prefs.ready) app.videobrowser.player.data.Prefs.wrongPinTimes = app.videobrowser.player.data.Prefs.wrongPinTimes + System.currentTimeMillis()
                    Toast.makeText(context, "Wrong PIN", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
