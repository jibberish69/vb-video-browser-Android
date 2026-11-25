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
        Secure.apply(this)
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
        fun secs(v: Int) = when { v == 0 -> "Off"; v % 60 == 0 -> "${v / 60} min"; v > 60 -> "${v / 60} min ${v % 60} s"; else -> "$v s" }
        fun speeds(a: FloatArray) = a.map { if (it == 0f) "Off" else app.videobrowser.player.util.Format.speed(it) }

        section("👆 Gestures")
        choice("Double-tap the left side: jump back", Prefs.jumpChoices.map(::secs), Prefs.jumpChoices.indexOf(Prefs.skipBackSecs).coerceAtLeast(0)) {
            Prefs.skipBackSecs = Prefs.jumpChoices[it]
        }
        choice("Double-tap the right side: jump ahead", Prefs.jumpChoices.map(::secs), Prefs.jumpChoices.indexOf(Prefs.skipFwdSecs).coerceAtLeast(0)) {
            Prefs.skipFwdSecs = Prefs.jumpChoices[it]
        }
        note("Keep tapping to jump further. The −/+ and ⏪ ⏩ buttons use the same amounts.")
        val middle = listOf("zoom" to "Zoom in / out", "play" to "Play / pause", "none" to "Nothing")
        choice("Double-tap the middle", middle.map { it.second }, middle.indexOfFirst { it.first == Prefs.middleDoubleTap }.coerceAtLeast(0)) {
            Prefs.middleDoubleTap = middle[it].first
        }
        choice("Touch and hold: play fast until you let go", speeds(Prefs.holdChoices), Prefs.holdChoices.indexOfFirst { it == Prefs.holdSpeed }.coerceAtLeast(0)) {
            Prefs.holdSpeed = Prefs.holdChoices[it]
        }
        toggle("Swipe up/down on the left: brightness", "For the player only; the phone's own brightness stays as it is", Prefs.swipeBrightness) { Prefs.swipeBrightness = it }
        toggle("Swipe up/down on the right: volume", null, Prefs.swipeVolume) { Prefs.swipeVolume = it }
        toggle("Swiping the volume past the top boosts it", "Up to 200 %, for quiet videos (also ⋯ → 🔊 Volume boost in the player)", Prefs.swipeBoost) { Prefs.swipeBoost = it }
        toggle("Swipe left/right: move back or ahead", "Across the whole video moves up to 2 minutes; it lands where you let go", Prefs.swipeSeek) { Prefs.swipeSeek = it }
        note("When a video is zoomed in, swiping moves the picture instead.")
        choice("Pinch zoom goes up to", Prefs.zoomChoices.map { "${it.toInt()}×" }, Prefs.zoomChoices.indexOfFirst { it == Prefs.maxZoom }.coerceAtLeast(1)) {
            Prefs.maxZoom = Prefs.zoomChoices[it]
        }

        section("▶ Playback")
        toggle("Pick up where you left off", "Videos start where you stopped them", Prefs.resume) { Prefs.resume = it }
        toggle("Start videos muted", null, Prefs.startMuted) { Prefs.startMuted = it }
        choice("Start at speed", speeds(Prefs.speedChoices), Prefs.speedChoices.indexOfFirst { it == Prefs.defaultSpeed }.coerceAtLeast(3)) {
            Prefs.defaultSpeed = Prefs.speedChoices[it]
        }
        val ends = listOf("stop" to "Stop", "repeat" to "Play it again")
        choice("When a video ends", ends.map { it.second }, ends.indexOfFirst { it.first == Prefs.atEnd }.coerceAtLeast(0)) { Prefs.atEnd = ends[it].first }
        toggle("Precise jumps", "On: jumps land on the exact frame. Off: on the nearest key frame, which is quicker on long or large files", Prefs.exactJumps) { Prefs.exactJumps = it }
        toggle("Keep playing in a small window when you leave", "Picture-in-picture, when you go home or switch apps (never for the private area)", Prefs.pipOnLeave) { Prefs.pipOnLeave = it }
        toggle("Keep playing the sound when you leave", "The video with sound plays on, sound only, with play, pause and skip in the notification, on the lock screen and on headphones (never for the private area)", Prefs.backgroundSound) { Prefs.backgroundSound = it }
        val dec = listOf(
            app.videobrowser.player.player.DecoderOrder.AUTO to "Automatic",
            app.videobrowser.player.player.DecoderOrder.HARDWARE to "Hardware",
            app.videobrowser.player.player.DecoderOrder.SOFTWARE to "Software",
        )
        choice("Video decoding", dec.map { it.second }, dec.indexOfFirst { it.first == Prefs.decoder }.coerceAtLeast(0)) { Prefs.decoder = dec[it].first }
        note("Automatic: the phone's video chip first, software if it can't. Hardware: the chip only (fastest and coolest; a few files may not play). Software: the processor first (can play some files the chip can't; uses more battery, and very large videos may stutter). Applies to videos opened after the change. ⋯ → 📊 Playback stats shows which decoder is playing.")

        section("💬 Subtitles and sound")
        val sizes = listOf("Small", "Normal", "Large", "Huge")
        choice("Subtitle size", sizes, Prefs.subsSizes.indexOfFirst { it == Prefs.subsSize }.coerceAtLeast(1)) { Prefs.subsSize = Prefs.subsSizes[it] }
        val looks = listOf(
            "outline" to "White with an outline", "box" to "White on a dark box",
            "yellow" to "Yellow with an outline", "system" to "As in Android's caption settings",
        )
        choice("Subtitle look", looks.map { it.second }, looks.indexOfFirst { it.first == Prefs.subsStyle }.coerceAtLeast(0)) { Prefs.subsStyle = looks[it].first }
        toggle("Turn on subtitles in my language", "When a video has them in the phone's language. ⋯ → 💬 Subtitles in the player chooses any, or loads a subtitle file", Prefs.subsMyLanguage) { Prefs.subsMyLanguage = it }
        toggle("Sound in my language", "When a video has several sound tracks. ⋯ → 🔈 Sound track chooses any", Prefs.soundMyLanguage) { Prefs.soundMyLanguage = it }

        section("📱 Screen")
        choice("Hide the controls after", Prefs.hideChoices.map { "${it / 1000} s" }, Prefs.hideChoices.indexOf(Prefs.hideMs).coerceAtLeast(0)) {
            Prefs.hideMs = Prefs.hideChoices[it]
        }
        val turns = listOf("auto" to "Turns with the phone", "video" to "Follows the video", "landscape" to "Always sideways", "portrait" to "Always upright")
        choice("The player's screen", turns.map { it.second }, turns.indexOfFirst { it.first == Prefs.orientation }.coerceAtLeast(0)) { Prefs.orientation = turns[it].first }
        toggle("Show the time left", "Instead of the length (or tap the time in the player)", Prefs.showRemaining) { Prefs.showRemaining = it }
        toggle("Kids' lock also pins the screen", "⋯ → 🧒 Lock the screen in the player. With this on, Android's screen pinning keeps Home and Recents closed too (Android asks the first time, and shows how to unpin)", Prefs.kidsPin) { Prefs.kidsPin = it }
        toggle("Videos grow when the controls drop away", "Fills the tiles, cropping a little off the edges; they shrink back when you touch", Prefs.enlargeIdle) { Prefs.enlargeIdle = it }
        toggle("Fill the tiles", "Crops the edges so there are no black bars", Prefs.fill) { Prefs.fill = it }
        toggle("Four videos on an upright screen: 2×2 grid", "Off: four rows, each the full width (also in the player's ⋯ menu)", Prefs.gridUpright) { Prefs.gridUpright = it }

        section("✂ Clips")
        choice("⟦⟧ Quick clip length", Prefs.quickChoices.map(::secs), Prefs.quickChoices.indexOf(Prefs.quickClipSecs).coerceAtLeast(1)) {
            Prefs.quickClipSecs = Prefs.quickChoices[it]
        }
        toggle("Clip wall: repeat each clip until ⏭", "Off: each tile moves on by itself when its clip ends", Prefs.wallRepeat) { Prefs.wallRepeat = it }

        section("🛡 Privacy")
        toggle("Don't keep watch history", "No resume points, views, play time or Recently watched while this is on. Favorites and clips are still kept.", Prefs.incognito) { Prefs.incognito = it }
        toggle("Block screenshots everywhere", "Also hides VB Player in the recent-apps view. Always on in the private area.", Prefs.secureEverywhere) {
            Prefs.secureEverywhere = it
            Secure.apply(this)
        }

        body.addView(text("🔒 Private area", 15f, R.color.text, bold = true).apply { setPadding(0, dp(18), 0, dp(6)) })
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

        section("🕘 History")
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

    private fun section(title: String) {
        body.addView(text(title, 16f, R.color.accent, bold = true).apply { setPadding(0, dp(26), 0, dp(2)) })
    }

    private fun note(t: String) {
        body.addView(text(t, 12f, R.color.muted).apply { setPadding(0, dp(4), 0, 0) })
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
