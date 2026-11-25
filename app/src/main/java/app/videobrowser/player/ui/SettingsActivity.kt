package app.videobrowser.player.ui

import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch

/** ⚙ Settings for this phone. */
class SettingsActivity : AppCompatActivity() {
    private lateinit var body: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(32))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(6))
            addView(iconButton(R.drawable.ic_back, "Back") { finish() })
            addView(text("⚙ Settings", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
        }
        val rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(ScrollView(this@SettingsActivity).apply { addView(body) }, lp(MATCH, 0, 1f))
        }
        setContentView(rootView)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        build()
    }

    private fun build() {
        body.removeAllViews()
        choice(
            "Double-tap the sides of a video to jump",
            Prefs.skipChoices.map { if (it == 0) "Off" else if (it == 60) "1 min" else "$it s" },
            Prefs.skipChoices.indexOf(Prefs.skipSecs).coerceAtLeast(0),
        ) { Prefs.skipSecs = Prefs.skipChoices[it] }
        choice(
            "Hide the controls after",
            Prefs.hideChoices.map { "${it / 1000} s" },
            Prefs.hideChoices.indexOf(Prefs.hideMs).coerceAtLeast(0),
        ) { Prefs.hideMs = Prefs.hideChoices[it] }
        toggle("Videos grow when the controls drop away", "Fills the tiles, cropping a little off the edges; they shrink back when you touch", Prefs.enlargeIdle) { Prefs.enlargeIdle = it }
        toggle("Four videos on an upright screen: 2×2 grid", "Off: four rows, each the full width (also in the player's ⋯ menu)", Prefs.gridUpright) { Prefs.gridUpright = it }
        toggle("Fill the tiles", "Crops the edges so there are no black bars", Prefs.fill) { Prefs.fill = it }
        toggle("Pick up where you left off", "Videos start where you stopped them", Prefs.resume) { Prefs.resume = it }
        toggle("Start videos muted", null, Prefs.startMuted) { Prefs.startMuted = it }
        toggle("Clip wall: repeat each clip until ⏭", "Off: each tile moves on by itself when its clip ends", Prefs.wallRepeat) { Prefs.wallRepeat = it }

        body.addView(text("🔒 Private area", 13f, R.color.muted).apply { setPadding(0, dp(24), 0, dp(6)) })
        body.addView(text(
            if (app.videobrowser.player.data.Privacy.hasPin())
                "Type your PIN in the library's search box to open it. It shows videos other apps have hidden, and videos you hide here (long-press in the library, then the lock)."
            else "A PIN-locked place for hidden videos: ones other apps have hidden, and ones you hide in VB Player.",
            13f, R.color.muted,
        ))
        if (app.videobrowser.player.data.Privacy.hasPin()) {
            body.addView(pill("Open the private area") {
                Unlock.open(this) { startActivity(android.content.Intent(this, PrivateActivity::class.java)) }
            }, lp(WRAP, WRAP).apply { topMargin = dp(8) })
            toggle("Show 🔒 Private next to Favorites", "Off: no button, only your PIN typed in Search opens it", Prefs.showPrivateButton) { Prefs.showPrivateButton = it }
            if (Unlock.fingerprintReady(this)) {
                toggle("Unlock with fingerprint", "Long-press the empty search box, then touch the sensor. The PIN still works.", Prefs.fingerprint) { on ->
                    if (on) { turnOnFingerprint(); build() } else Prefs.fingerprint = false
                }
            }
            body.addView(pill("Change the PIN") { PinDialogs.changePin(this) { build() } }, lp(WRAP, WRAP).apply { topMargin = dp(8) })
        } else {
            body.addView(pill("Set a PIN") { PinDialogs.setPin(this) { build() } }, lp(WRAP, WRAP).apply { topMargin = dp(8) })
        }

        body.addView(text("History", 13f, R.color.muted).apply { setPadding(0, dp(24), 0, dp(6)) })
        body.addView(pill("Clear watch history") {
            AlertDialog.Builder(this)
                .setMessage("Forget where you stopped, views and play time? Favorites and clips stay.")
                .setPositiveButton("Clear") { _, _ -> Store.clearHistory() }
                .setNegativeButton("Cancel", null)
                .show()
        }, lp(WRAP, WRAP))
        body.addView(pill("❓ How to") { Help.show(this) }, lp(WRAP, WRAP).apply { topMargin = dp(8) })

        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        body.addView(text("VB Player $version", 12f, R.color.muted).apply { setPadding(0, dp(28), 0, 0) })
    }

    /**
     * Settings is open to anyone holding the phone, and any finger set up on it passes Android's
     * check: so the private area's PIN comes first, then a finger to make sure it works.
     */
    private fun turnOnFingerprint() {
        PinDialogs.confirmPin(
            this, "Turn on fingerprint unlock",
            "Enter the private area's PIN first. Then anyone whose fingerprint is set up on this phone can open the private area.",
        ) {
            Unlock.fingerprint(this, "Turn on fingerprint unlock", onOk = { Prefs.fingerprint = true; build() }, onPin = { build() })
        }
    }

    private fun choice(label: String, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
        body.addView(text(label, 15f, R.color.text).apply { setPadding(0, dp(18), 0, dp(6)) })
        val group = ChipGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
        options.forEachIndexed { i, o ->
            group.addView(Chip(this).apply {
                text = o
                isCheckable = true
                isChecked = i == selected
                setOnClickListener { onPick(i) }
            })
        }
        body.addView(group, lp(MATCH, WRAP))
    }

    private fun toggle(label: String, hint: String?, value: Boolean, onChange: (Boolean) -> Unit) {
        val sw = MaterialSwitch(this).apply {
            isChecked = value
            setOnCheckedChangeListener { _, v -> onChange(v) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(label, 15f, R.color.text))
            if (hint != null) addView(text(hint, 12f, R.color.muted))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
            addView(texts, lp(0, WRAP, 1f))
            addView(sw)
            setOnClickListener { sw.toggle() }
        }
        body.addView(row, lp(MATCH, WRAP))
    }
}
