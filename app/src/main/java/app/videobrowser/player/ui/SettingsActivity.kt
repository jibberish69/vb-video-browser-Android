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
import app.videobrowser.player.data.ScheduledBackup
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.barButton
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch

/** ⚙ Settings for this phone. */
class SettingsActivity : VBActivity() {
    private val weeklyReel = WeeklyReelSettings(this) { build() }
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var jumps: LinearLayout
    private lateinit var nothing: android.widget.TextView
    private var query = ""
    private var backupInterval = 1
    private val backupTree = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val ok = runCatching {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                ScheduledBackup.configure(this, uri, backupInterval)
            }.getOrDefault(false)
            android.widget.Toast.makeText(this, if (ok) "Backup scheduled" else "Could not schedule a backup in that folder", android.widget.Toast.LENGTH_LONG).show()
            build()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("backupInterval", backupInterval)
        outState.putBoolean("backupPrivate", backupPrivate)
        // Recreated with the picker open (turned sideways): it still knows the unlock is its own to close.
        outState.putBoolean("unlockedForBackup", unlockedForBackup)
        outState.putBoolean("inPicker", inPicker)
        outState.putLong("pickerSince", pickerSince)
    }

    /** 💾 Whether the backup being saved takes in the private area (decided when 💾 was tapped, after unlocking). */
    private var backupPrivate = false

    /**
     * 💾 Writes the backup to the file picked, then reads it back and says what it holds. The
     * private area's records go in when it was unlocked for this (asked before the file is picked).
     */
    /** 🔒 Asked when Desktop access goes on: without notifications no PC's or TV's request can be answered. */
    private val askDeskNotes = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { build() }
    /** The same, from the hint's button: still refused, Android's own notification settings open. */
    private val fixDeskNotes = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok || !app.videobrowser.player.desk.DeskConfirm.canAsk(this)) openDeskNoteSettings()
        build()
    }

    private fun needsNotePermission() = android.os.Build.VERSION.SDK_INT >= 33 &&
        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Android's settings for VB Player's notifications, or for just its requests' channel when the rest are on. */
    private fun openDeskNoteSettings() {
        val appOn = androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()
        app.videobrowser.player.desk.DeskConfirm.channel(this)
        val i = if (appOn) android.content.Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, app.videobrowser.player.desk.DeskConfirm.CHANNEL)
        else android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        runCatching { startActivity(i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)) }
    }

    private val saveBackup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        inPicker = false
        pickerTookTooLong()
        if (uri == null) { endBackupUnlock(); return@registerForActivityResult }
        // Asked for the private area, but it locked meanwhile (the screen went off): unlocked again first, or left out.
        if (backupPrivate && (!Privacy.unlocked || Privacy.decoy)) {
            val d = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("🔒 The private area locked")
                .setMessage("Unlock it again to include its records, or save the backup without them.")
                .setPositiveButton("🔒 Unlock") { _, _ -> Unlock.open(this) { unlockedForBackup = true; writeBackup(uri, true) } }
                .setNegativeButton("Without it") { _, _ -> writeBackup(uri, false) }
                .setCancelable(false).create()
            PrivacyDialogs.protect(d, this); d.show()
            return@registerForActivityResult
        }
        writeBackup(uri, backupPrivate)
    }

    /** Opened for this backup only: closed again once it's done (Settings isn't a private screen that would lock it). */
    private var unlockedForBackup = false
    private var inPicker = false

    private fun endBackupUnlock() {
        if (unlockedForBackup) { unlockedForBackup = false; Privacy.lock() }
    }

    /** When the file picker was opened with the area unlocked for the backup (0: not now). */
    private var pickerSince = 0L

    override fun onStop() {
        super.onStop()
        app.videobrowser.player.desk.DeskService.listeners -= deskChanged
        // Left while it was open for a backup (not for the file picker): locked, as leaving a private screen would.
        if (!inPicker && !isChangingConfigurations) endBackupUnlock()
        else if (inPicker && unlockedForBackup && pickerSince == 0L) pickerSince = android.os.SystemClock.elapsedRealtime()
    }

    /** Away in the picker longer than a system screen is allowed (as Privacy.Guard allows): locked, asked again. */
    private fun pickerTookTooLong(): Boolean {
        val since = pickerSince
        pickerSince = 0L
        if (!unlockedForBackup || since == 0L) return false
        if (android.os.SystemClock.elapsedRealtime() - since < maxOf(Prefs.lockAfterMs, Privacy.SYSTEM_SCREEN_MS)) return false
        endBackupUnlock()
        return true
    }

    private fun writeBackup(uri: android.net.Uri, wantPrivate: Boolean) {
        val withPrivate = wantPrivate && Privacy.unlocked && !Privacy.decoy
        val result = runCatching {
            val b = Store.backup(withPrivate)
            val bytes = b.text.toByteArray()
            contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes); it.flush() }
            // Read back what was written: the same bytes, and a backup a restore can read.
            val back = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            check(back.contentEquals(bytes)) { "The file read back isn't what was written (${back.size} of ${bytes.size} bytes)" }
            val got = Store.inspect(String(back, Charsets.UTF_8)) ?: error("The file written can't be read back as a backup")
            b to got
        }
        endBackupUnlock()
        result.onSuccess { (b, got) -> backupSaved(b, got, withPrivate) }.onFailure { e ->
            // Nothing usable there: the empty file Android made is taken away again where it allows.
            runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
            val why = (e as? Store.PersistenceException)?.problem?.message ?: e.message ?: "unknown"
            app.videobrowser.player.util.CrashLog.note("backup failed: $why")
            val d = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("💾 The backup wasn't saved")
                .setMessage("$why\n\nNothing on the phone was changed.").setPositiveButton("OK", null).create()
            PrivacyDialogs.protect(d, this); d.show()
        }
    }

    private fun backupSaved(b: Store.Backup, got: Store.BackupContents, withPrivate: Boolean) {
        val msg = buildString {
            append("Checked: the file reads back whole.\n\n")
            append("${got.videos} videos (${got.privateVideos} private), ${got.clips} clips, ${got.marks} marks, ${got.edits} edits and timelines, ${got.playlists} playlists.")
            if (!withPrivate && Privacy.hasPin()) append("\n\n🔒 The private area's records are NOT in it (it was locked).")
            if (b.mended > 0) append("\n\n🛠 ${b.mended} timeline${if (b.mended == 1) "" else "s"} had a video recorded as shorter than its parts; the recorded length was corrected, the parts are unchanged.")
            if (b.leftOut.isNotEmpty()) append("\n\n⚠ Left out (couldn't be written): " + b.leftOut.joinToString(", "))
            append("\n\nNot in any backup: the video files themselves, the vault's encrypted copies, saved pictures, waiting or finished save jobs and the files they made, scene-finder results and 👍/👎, settings, the PIN and the PC vault key.")
        }
        val d = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("💾 Backup saved").setMessage(msg).setPositiveButton("OK", null).create()
        PrivacyDialogs.protect(d, this); d.show()
    }

    /** 💾 Saves a backup: the private area is unlocked first if there is one, so its records go in too. */
    private fun startBackup() {
        val name = "VB Player backup ${java.time.LocalDate.now()}.json"
        fun pick() { inPicker = true; saveBackup.launch(name) }
        if (!Privacy.hasPin() || (Privacy.unlocked && !Privacy.decoy)) { backupPrivate = Privacy.unlocked && !Privacy.decoy; pick(); return }
        val d = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("💾 Include the private area?")
            .setMessage("Its clips, marks, playlists and timelines go in only after unlocking it.")
            .setPositiveButton("🔒 Unlock and include it") { _, _ -> Unlock.open(this) { unlockedForBackup = true; backupPrivate = !Privacy.decoy; pick() } }
            .setNegativeButton("Without it") { _, _ -> backupPrivate = false; pick() }
            .create()
        PrivacyDialogs.protect(d, this); d.show()
    }

    private val openBackup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        // Off the main thread, and no more than a backup can sensibly be (a video picked by mistake is refused, not read whole).
        Thread {
            val text = runCatching {
                contentResolver.openInputStream(uri)!!.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BACKUP_BYTES) return@use null
                    }
                    out.toString("UTF-8")
                }
            }.getOrNull()
            runOnUiThread { if (!isDestroyed) restoreFrom(text) }
        }.start()
    }

    /** 📂 Adds a backup's contents to what's here (nothing is taken away). */
    internal fun restoreFrom(text: String?) {
        val got = text?.let { Store.restore(it) }
        android.widget.Toast.makeText(
            this,
            if (got == null) "That file isn't a VB Player backup"
            else "📂 Restored: ${got.videos} videos' clips and history, ${got.edits} new edits, ${got.playlists} new playlists",
            android.widget.Toast.LENGTH_LONG,
        ).show()
        if (got != null) { Store.flush(); build() }
    }

    /** One setting on the screen: its view, its words (to search), and the heading it's under. */
    private class Block(val view: android.view.View, val words: String, val header: android.view.View?)
    private val blocks = ArrayList<Block>()
    private val headers = ArrayList<android.view.View>()
    private var header: android.view.View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        backupInterval = savedInstanceState?.getInt("backupInterval", 1) ?: 1
        backupPrivate = savedInstanceState?.getBoolean("backupPrivate") ?: false
        unlockedForBackup = savedInstanceState?.getBoolean("unlockedForBackup") ?: false
        inPicker = savedInstanceState?.getBoolean("inPicker") ?: false
        pickerSince = savedInstanceState?.getLong("pickerSince") ?: 0L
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
        val search = android.widget.EditText(this).apply {
            hint = "Search settings"
            setSingleLine()
            textSize = 15f
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.muted))
            setBackgroundColor(color(R.color.surface))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { query = s?.toString()?.trim()?.lowercase() ?: ""; filter() }
            })
        }
        // The headings, to jump to.
        jumps = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(10), 0, dp(10), dp(2)) }
        nothing = text("No setting has those words.", 14f, R.color.muted).apply { setPadding(dp(16), dp(24), dp(16), 0); visibility = android.view.View.GONE }
        scroll = ScrollView(this).apply { addView(body) }
        val rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(top, lp(MATCH, WRAP))
            addView(search, lp(MATCH, WRAP).apply { setMargins(dp(12), dp(2), dp(12), dp(6)) })
            addView(android.widget.HorizontalScrollView(this@SettingsActivity).apply { isHorizontalScrollBarEnabled = false; addView(jumps) }, lp(MATCH, WRAP))
            addView(nothing, lp(MATCH, WRAP))
            addView(scroll, lp(MATCH, 0, 1f))
        }
        setContentView(rootView)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        build()
    }

    /** With words in the search box: only the settings that have them, under their headings. */
    private fun filter() {
        val words = query.split(Regex("\\s+")).filter { it.isNotEmpty() }
        var any = false
        for (b in blocks) {
            val show = words.all { it in b.words }
            b.view.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
            any = any || show
        }
        for (h in headers) h.visibility = if (blocks.any { it.header === h && it.view.visibility == android.view.View.VISIBLE }) android.view.View.VISIBLE else android.view.View.GONE
        nothing.visibility = if (any) android.view.View.GONE else android.view.View.VISIBLE
    }

    /** Adds one setting (or a button, or a line of explanation) under the current heading. */
    private fun add(view: android.view.View, words: String, params: LinearLayout.LayoutParams = lp(MATCH, WRAP)) {
        body.addView(view, params)
        blocks += Block(view, words.lowercase(), header)
    }

    /** For tests: the settings showing (their words), and the headings. */
    internal fun shownSettings(): List<String> = blocks.filter { it.view.visibility == android.view.View.VISIBLE }.map { it.words }
    internal fun shownHeadings(): Int = headers.count { it.visibility == android.view.View.VISIBLE }

    private fun build() {
        body.removeAllViews()
        jumps.removeAllViews()
        blocks.clear(); headers.clear(); header = null
        fun secs(v: Int) = when { v == 0 -> "Off"; v % 60 == 0 -> "${v / 60} min"; v > 60 -> "${v / 60} min ${v % 60} s"; else -> "$v s" }
        fun speeds(a: FloatArray) = a.map { if (it == 0f) "Off" else app.videobrowser.player.util.Format.speed(it) }

        section("👆 Gestures")
        for (right in listOf(true, false)) {
            val choices = Prefs.libraryActions
            choice("Swipe ${if (right) "right" else "left"} on a video name", choices.map { it.second },
                choices.indexOfFirst { it.first == Prefs.swipeAction(right) }.coerceAtLeast(0)) {
                Prefs.setSwipeAction(right, choices[it].first)
            }
        }
        toggle("Three-finger panic lock", "Touch a private screen with three fingers to lock the vault immediately and go Home.", Prefs.panicTouch) { Prefs.panicTouch = it }
        toggle("Vibrate on taps", "A light buzz for double-tap jumps, A and B, marks, picking videos and pinching the library.", Prefs.haptics) { Prefs.haptics = it }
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
        toggle("📱 Side by side on wide screens", "On a tablet, or the phone held sideways, a video picked in the library plays on the right with the list still on the left (from the next video you open)", Prefs.sideBySide) {
            Prefs.sideBySide = it
            SideBySide.apply(this)
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) toggle("🌙 Night sound", "Evens the sound out: quiet talking louder, loud bangs softer, for late at night or the phone's speaker (also ⋯ in the player)", Prefs.nightSound) { Prefs.nightSound = it }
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
        val ends = listOf("repeat" to "Play it again", "stop" to "Stop", "next" to "Play the next video")
        choice("When a video or clip ends", ends.map { it.second }, ends.indexOfFirst { it.first == Prefs.atEnd }.coerceAtLeast(0)) { Prefs.atEnd = ends[it].first }
        note("Play the next video: a video you open from the library is followed by the one after it there, after a 5-second ⏭ Up next countdown (▶ Play now or ✕ Cancel). A clip stops at its end. The queue (⏭ Up next in ⋯) still plays first.")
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

        val struggle = listOf("ask" to "Ask me", "pause" to "Pause the ones I'm not watching", "off" to "Do nothing")
        choice("📉 When the phone can't keep up with several videos", struggle.map { it.second }, struggle.indexOfFirst { it.first == Prefs.smartMulti }.coerceAtLeast(0)) {
            Prefs.smartMulti = struggle[it].first
        }
        note("VB Player notices when the videos stutter (their decoders drop pictures). The one being watched is the one with sound, or the one you touched last.")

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

        section("🎨 Look")
        val lk = app.videobrowser.player.util.Looks
        choice("Theme", lk.themes.map { it.second }, lk.themes.indexOfFirst { it.first == lk.theme(this) }.coerceAtLeast(0)) {
            lk.set(this, theme = lk.themes[it].first); recreate()
        }
        choice("Accent colour", lk.accents.map { it.second }, lk.accents.indexOfFirst { it.first == lk.accent(this) }.coerceAtLeast(0)) {
            lk.set(this, accent = lk.accents[it].first); recreate()
        }
        choice("Text size", lk.textScales.map { it.second }, lk.textScales.indexOfFirst { it.first == lk.textScale(this) }.coerceAtLeast(0)) {
            lk.set(this, textScale = lk.textScales[it].first); recreate()
        }
        note("The player stays dark whatever the theme, so its controls show over the video. Text size adds to the phone's own.")

        section("📚 Library")
        toggle("🆕 NEW on videos you haven't watched yet", "Videos added to the phone in the last 7 days and not opened yet", Prefs.newBadge) { Prefs.newBadge = it }
        val hidden = Prefs.hiddenFolders.sortedBy { it.lowercase() }
        add(text("🙈 Folders left out of the library", 15f, R.color.text), "hidden folders hide leave out library whatsapp downloads")
        if (hidden.isEmpty()) note("None. To leave one out (WhatsApp, screen recordings…), hold its chip above your videos.")
        for (f in hidden) add(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(text("📁 $f", 14f, R.color.text), lp(0, WRAP, 1f))
            addView(pill("Show again") { Prefs.hiddenFolders = Prefs.hiddenFolders - f; build() }.named("settings:unhide:$f"))
        }, "hidden folders show again $f".lowercase(), lp(MATCH, WRAP).apply { topMargin = dp(4) })

        section("📱 Screen")
        choice("Hide the controls after", Prefs.hideChoices.map { "${it / 1000} s" }, Prefs.hideChoices.indexOf(Prefs.hideMs).coerceAtLeast(0)) {
            Prefs.hideMs = Prefs.hideChoices[it]
        }
        val turns = listOf("auto" to "Turns with the phone", "video" to "Follows the video", "landscape" to "Always sideways", "portrait" to "Always upright")
        choice("The player's screen", turns.map { it.second }, turns.indexOfFirst { it.first == Prefs.orientation }.coerceAtLeast(0)) { Prefs.orientation = turns[it].first }
        toggle("🖐 One-hand mode", "The library's search and tools move to the bottom, and the player's bottom row gains ← Back and ♥, all in thumb's reach", Prefs.oneHand) {
            Prefs.oneHand = it
            // Open screens are laid out again.
            app.videobrowser.player.util.Looks.layoutChanged()
        }
        toggle("⏱ Remember each video's speed", "A video opens at the speed you last played it at", Prefs.rememberSpeed) { Prefs.rememberSpeed = it }
        toggle("Show the time left", "Instead of the length (or tap the time in the player)", Prefs.showRemaining) { Prefs.showRemaining = it }
        toggle("Kids' lock also pins the screen", "⋯ → 🧒 Lock the screen in the player. With this on, Android's screen pinning keeps Home and Recents closed too (Android asks the first time, and shows how to unpin)", Prefs.kidsPin) { Prefs.kidsPin = it }
        toggle("Videos grow when the controls drop away", "Fills the tiles, cropping a little off the edges; they shrink back when you touch", Prefs.enlargeIdle) { Prefs.enlargeIdle = it }
        toggle("Fill the tiles", "Crops the edges so there are no black bars", Prefs.fill) { Prefs.fill = it }
        toggle("📱📱 Two upright videos share a place", "Upright (phone) videos pair up side by side in one place of the grid instead of each sitting in a wide box with black sides. A new upright one moves next to one that's on its own.", Prefs.pairUpright) { Prefs.pairUpright = it }
        toggle("👉 Swipe a wall tile to change its clip", "On the clip wall, swipe a tile left for its next clip, right for the one before. Off: a sideways swipe moves within the clip, as on any video.", Prefs.wallSwipeSkip) { Prefs.wallSwipeSkip = it }
        toggle("Four videos on an upright screen: 2×2 grid", "Off: four rows, each the full width (also in the player's ⋯ menu). Five or more always make a grid.", Prefs.gridUpright) { Prefs.gridUpright = it }

        section("✂ Clips")
        toggle("⏭ Skip the breaks", "Videos looked through with 🔎 Find the action play straight through it, jumping over the breaks between (4 seconds or more). A break you seek into plays.", Prefs.skipBreaks) { Prefs.skipBreaks = it }
        toggle("🔎 Look through new videos while charging", "New videos on this phone are looked through for the action and close-ups on their own, a few at a time, while it charges. Uses the detector once it's been fetched (⋯ → Find the action and close-ups). Nothing leaves the phone.", Prefs.autoScan) {
            Prefs.autoScan = it
            app.videobrowser.player.catalog.AutoScan.apply(this)
            if (it && !app.videobrowser.player.catalog.CatalogModel.ready(this))
                android.widget.Toast.makeText(this, "It starts once the detector is fetched: in the player, ⋯ → 🔎 Find the action and close-ups", android.widget.Toast.LENGTH_LONG).show()
        }
        val gate = app.videobrowser.player.suggest.SuggestGate
        val suggest = toggle("✨ Suggest clips from new videos", gate.hint(), gate.on(this)) { gate.set(this, it) }
        // Nothing to turn on before a few clips are rated.
        if (!gate.open()) { suggest.isEnabled = false; (suggest.parent as android.view.View).setOnClickListener(null) }
        add(pill("🎵 Weekly reel") { weeklyReel.show() }, "weekly reel music song beat best clips", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        add(text(app.videobrowser.player.reel.ReelSettings.hint(this), 13f, R.color.muted), "weekly reel music song beat best clips")
        toggle("🧠 Skip what you usually skip", "Learned from what you jump over and how you rate clips, in videos looked through with 🔎: scenes you usually skip are jumped over as they play. A scene you seek into plays.", Prefs.skipLearned) { Prefs.skipLearned = it }
        add(pill("🧠 What you usually skip") { app.videobrowser.player.catalog.CatalogUi.showTaste(this) }, "learned skip dislike taste scenes ratings", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        toggle("★ Star ratings for clips", "Off: each clip shows ⬇ Save as a video and 🎬 edit buttons instead of stars", Prefs.clipStars) { Prefs.clipStars = it; Shortcuts.update(this) }
        choice("⚡ Quick clip length", Prefs.quickChoices.map(::secs), Prefs.quickChoices.indexOf(Prefs.quickClipSecs).coerceAtLeast(1)) {
            Prefs.quickClipSecs = Prefs.quickChoices[it]
        }
        val advance = app.videobrowser.player.player.WallAdvance.choices
        choice("⏱ Clip wall: a tile moves on to another clip", advance.map { it.label() }, advance.indexOf(Prefs.wallAdvance).coerceAtLeast(0)) { Prefs.wallAdvance = advance[it] }
        val wallSizes = listOf(1, 2, 4, 6, 9, 12)
        choice("▦ Clip wall: videos at once", wallSizes.map { "$it" }, wallSizes.indexOf(Prefs.wallTiles).coerceAtLeast(2)) { Prefs.wallTiles = wallSizes[it] }
        add(text("How many really play together depends on the phone's video decoders: a tile that can't start says so. ＋ on the wall adds more, up to ${app.videobrowser.player.player.TileMath.MAX_TILES}.", 13f, R.color.muted), "clip wall videos at once tiles decoders")

        section("🛡 Privacy")
        toggle("Don't keep watch history", "No resume points, views, play time or Recently watched while this is on. Favorites and clips are still kept.", Prefs.incognito) { Prefs.incognito = it }
        toggle("Block screenshots everywhere", "Also hides VB Player in the recent-apps view. In the private area they're blocked unless allowed under Private area.", Prefs.secureEverywhere) {
            Prefs.secureEverywhere = it
            Secure.apply(this)
        }

        add(text("🔒 Private area", 15f, R.color.text, bold = true).apply { setPadding(0, dp(18), 0, dp(6)) }, "private area pin hidden")
        add(text(
            if (app.videobrowser.player.data.Privacy.hasPin())
                "Type your PIN in the library's search box to open it. It shows videos other apps have hidden, and videos you hide here (long-press in the library, then the lock)."
            else "A PIN-locked place for hidden videos: ones other apps have hidden, and ones you hide in VB Player.",
            13f, R.color.muted,
        ), "private area pin hidden")
        if (app.videobrowser.player.data.Privacy.hasPin()) {
            add(pill("Open the private area") {
                Unlock.open(this) { startActivity(android.content.Intent(this, PrivateActivity::class.java)) }
            }, "open the private area", lp(WRAP, WRAP).apply { topMargin = dp(8) })
            toggle("Show 🔒 Private next to Favorites", "Off: no button, only your PIN typed in Search opens it", Prefs.showPrivateButton) { Prefs.showPrivateButton = it }
            if (Unlock.fingerprintReady(this)) {
                toggle("Unlock with face or fingerprint", "On: your face first (or a fingerprint), the PIN only if that fails. Long-press the empty search box to unlock straight away.", Prefs.fingerprint) { on ->
                    if (on) { turnOnFingerprint(); build() } else Prefs.fingerprint = false
                }
            }
            add(pill("Change the PIN") { PinDialogs.changePin(this) { build() } }, "change the pin private area", lp(WRAP, WRAP).apply { topMargin = dp(8) })
            add(pill(if (app.videobrowser.player.data.Privacy.hasDecoy()) "🎭 Decoy PIN: change or remove" else "🎭 Set a decoy PIN") { PinDialogs.decoyPin(this) { build() } },
                "decoy pin second pin empty private area forced", lp(WRAP, WRAP).apply { topMargin = dp(8) })
            add(text("A decoy PIN opens the private area looking empty, for when someone makes you open it.", 13f, R.color.muted), "decoy pin empty")
            val ql = app.videobrowser.player.data.QuickLock.choices
            choice("📴 Quick lock: lock and leave at once when you…", ql.map { it.second }, ql.indexOfFirst { it.first == Prefs.quickLock }.coerceAtLeast(0)) { Prefs.quickLock = ql[it].first }
            add(text("While the private area shows, it locks, closes and goes to the phone's home screen.", 13f, R.color.muted), "quick lock flip face down shake")
            val times = app.videobrowser.player.data.Privacy.lockTimes
            choice("⏱ Lock after leaving VB Player", listOf("At once", "1 min", "5 min", "15 min"),
                times.indexOf(Prefs.lockAfterMs).coerceAtLeast(0)) { Prefs.lockAfterMs = times[it] }
            add(text("Coming back to VB Player sooner, the private area is still open. Turning the screen off locks it at once, and so does 🔒 Lock.", 13f, R.color.muted), "lock timer after leaving private area minutes")
            toggle("📷 Allow screenshots in the private area",
                "On: screenshots and screen recording work there too, and its screens show in the recent-apps view. Screenshots go to the phone's gallery, where other apps can see them.",
                Prefs.privateScreenshots) { Prefs.privateScreenshots = it }
            // 🔐 Private videos opened in Astra VB Player or Clip Cutter: each link lasts 12 hours.
            val links = app.videobrowser.player.data.VaultLinks.count(this)
            add(text(
                "🔐 Private videos open in ${app.videobrowser.player.data.TrustedApps.known.joinToString(" and ") { it.label }} only (⋯ → Open in, in the private area). " +
                    "Each gets a link to that one video for ${app.videobrowser.player.data.VaultLinks.HOURS} hours. " +
                    if (links == 0) "None are open now." else "Open now: $links.",
                13f, R.color.muted,
            ).apply { setPadding(0, dp(10), 0, 0) }, "share open in astra clip cutter trusted apps stop sharing links")
            if (links > 0) add(pill("⏹ Stop sharing now") {
                app.videobrowser.player.data.VaultLinks.revokeAll(this)
                android.widget.Toast.makeText(this, "Those apps can't read the private videos any more.", android.widget.Toast.LENGTH_LONG).show()
                build()
            }, "stop sharing links astra clip cutter", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        } else {
            add(pill("Set a PIN") { PinDialogs.setPin(this) { build() } }, "set a pin private area", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        }

        section("🖥 Desktop access")
        deskSwitch = toggle("🖥 Desktop access", "VB TV on a Fire TV or Android TV, or VB Desk on a Windows PC, on the same Wi-Fi sees this phone's public videos, clips, edits and playlists, as the library shows them. The private area opens on it only with your PIN typed there and a tap on Allow on this phone. Nothing is deleted or moved from a PC until you say yes here. It works on any Wi-Fi this phone and the device share, so turn it off on Wi-Fi that isn't your own. Shows a notification with Stop while on.", app.videobrowser.player.desk.DeskService.running) { on ->
            if (deskSyncing) return@toggle
            if (on && !DeskDialogs.phoneUnlocked(this)) {
                android.widget.Toast.makeText(this, "Unlock the phone first", android.widget.Toast.LENGTH_SHORT).show()
                build(); return@toggle
            }
            if (on) app.videobrowser.player.desk.DeskService.start(this) else app.videobrowser.player.desk.DeskService.stop(this)
            if (on && needsNotePermission()) askDeskNotes.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        deskStatus = text("", 12f, R.color.muted).apply { setPadding(0, dp(4), 0, 0) }
        add(deskStatus!!, "desktop access pc windows vb desk address")
        showDeskStatus()
        add(pill("🤝 Pair a PC") {
            if (!app.videobrowser.player.desk.DeskService.running) android.widget.Toast.makeText(this, "Turn on Desktop access first", android.widget.Toast.LENGTH_SHORT).show()
            else DeskDialogs.pair(this)
        }.named("settings:deskPair"), "pair a pc desktop vb desk code", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        val pcs = runCatching { app.videobrowser.player.desk.DeskPairing.get(this).devices() }.getOrDefault(emptyList())
        for (d in pcs) {
            add(pill("🖥 ${d.name} · Forget") { DeskDialogs.forget(this, d) { build() } }, "paired pc forget desktop " + d.name, lp(WRAP, WRAP).apply { topMargin = dp(8) })
        }
        if (pcs.isNotEmpty()) add(pill("Forget all PCs and make a new key") { DeskDialogs.forgetAll(this) { build() } },
            "forget all pcs new key desktop", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        toggle("🔒 Lock PCs and TVs when the phone's screen turns off", "A PC or TV opens the private area with your PIN and a tap on Allow here. It closes again after a while unused, when you lock the private area on the phone, and (with this on) when the phone's screen turns off.", Prefs.deskLockOnScreenOff) {
            Prefs.deskLockOnScreenOff = it
        }
        if (app.videobrowser.player.desk.DeskService.running) add(pill("🔒 Lock PCs and TVs now") {
            runCatching { startService(android.content.Intent(this, app.videobrowser.player.desk.DeskService::class.java).setAction(app.videobrowser.player.desk.DeskService.ACTION_LOCK)) }
            android.widget.Toast.makeText(this, "Every PC and TV is locked", android.widget.Toast.LENGTH_SHORT).show()
        }.named("settings:deskLockNow"), "lock pcs tvs now private area close", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        if (!app.videobrowser.player.desk.DeskConfirm.canAsk(this))
            add(pill("🔔 Allow notifications to answer your PCs and TVs") {
                if (needsNotePermission()) fixDeskNotes.launch(android.Manifest.permission.POST_NOTIFICATIONS) else openDeskNoteSettings()
            }.named("settings:deskNotes"), "notifications pc tv private allow", lp(WRAP, WRAP).apply { topMargin = dp(8) })

        section("💾 Backups to your PC")
        add(text(app.videobrowser.player.backup.BackupStatus.line(this), 13f, R.color.muted), "backup pc status last")
        add(pill("💾 Backups to your PC") { startActivity(BackupActivity.intent(this)) }.named("settings:pcBackups"),
            "backups to your pc vb desk restore keep nightly", lp(WRAP, WRAP).apply { topMargin = dp(8) })

        section("🛩 Drone videos")
        add(pill("🛩 Drone videos") { startActivity(DroneSettingsActivity.intent(this)) }.named("settings:drone"),
            "drone videos dji flight srt takeoff landing gps folder", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        add(pill("🗺 Map background") { startActivity(FlightMapActivity.backgroundIntent(this)) }.named("settings:mapBackground"),
            "map background mbtiles offline flights openstreetmap", lp(WRAP, WRAP).apply { topMargin = dp(8) })

        section("💡 Help and tips")
        add(text("Any time: tap ? on a screen to see what its buttons do. In the player it's next to ♡ on the first video, and in ⋯ → 💡 What the buttons do.", 13f, R.color.muted), "help tips question mark buttons")
        toggle("🎓 Tutorial mode", "A 🎓 button on the library opens How do I…?: step-by-step guides that ring each button to tap and move on as you do it. (Also in the player's ⋯ → Help.)", Prefs.tutorialMode) {
            Prefs.tutorialMode = it
            if (it) android.widget.Toast.makeText(this, "🎓 Tap 🎓 at the top of the library for the guides", android.widget.Toast.LENGTH_LONG).show()
        }
        toggle("Show tips by themselves", "Off: tips show only when you tap ?. On: once on each screen, the first time you use it.", Prefs.tips) { Prefs.tips = it }
        add(pill("Show the tips again") {
            Prefs.tipsSeen = emptySet()
            Prefs.tips = true
            android.widget.Toast.makeText(this, "Tips will show again, once on each screen", android.widget.Toast.LENGTH_SHORT).show()
            build()
        }, "show the tips again", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        add(pill("✨ What's new") { WhatsNew.show(this) {} }, "whats new update version", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        add(pill("⬆ Update from an APK file") { startActivity(UpdateActivity.intent(this)) }.named("settings:update"),
            "update from an apk file install new version auto blocker samsung", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        add(pill("❓ Help and tutorials") { Help.show(this) }, "help how to tutorials practice welcome", lp(WRAP, WRAP).apply { topMargin = dp(8) })

        section("💾 Backup")
        val interval = ScheduledBackup.days(this)
        add(pill("Scheduled backup · " + when (interval) { 1 -> "Daily"; 7 -> "Weekly"; else -> "Off" }) {
            AlertDialog.Builder(this).setTitle("Back up the public library")
                .setItems(arrayOf("Daily · choose folder", "Weekly · choose folder", "Off")) { _, index ->
                    if (index == 2) { ScheduledBackup.disable(this); build() }
                    else { backupInterval = if (index == 0) 1 else 7; backupTree.launch(null) }
                }.show()
        }.named("settings:scheduledBackup"), "scheduled backup daily weekly folder")
        note("Each dated JSON contains public clips, edits, playlists and watch history. Private records and video files are excluded. Android chooses the time within each interval. " + ScheduledBackup.last(this).orEmpty())
        val withPrivate = Privacy.unlocked && !Privacy.decoy
        val n = Store.backupCount(withPrivate)
        add(text("Your clips, marks, categories, timelines, edits, playlists, favorites and history, in one file you keep (Drive, the PC, anywhere). " +
            "Not the videos themselves: after a new phone or a reinstall, copy the videos over and Restore finds them by name and size. " +
            (if (withPrivate) "The private area is unlocked, so its clips and names are included: keep the file somewhere safe."
            else "The private area's aren't included unless it's unlocked first."), 13f, R.color.muted), "backup restore save file", lp(MATCH, WRAP))
        add(pill("💾 Save a backup (${n.videos} videos, ${n.edits} edits)") {
            startBackup()
        }.named("settings:backup"), "backup save file", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        add(pill("📂 Restore a backup…") { openBackup.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }.named("settings:restore"),
            "backup restore file", lp(WRAP, WRAP).apply { topMargin = dp(8) })

        section("🕘 History and reset")
        add(pill("Clear watch history") {
            AlertDialog.Builder(this)
                .setMessage("Forget where you stopped, views and play time? Favorites and clips stay.")
                .setPositiveButton("Clear") { _, _ -> Store.clearHistory() }
                .setNegativeButton("Cancel", null)
                .show()
        }, "clear watch history", lp(WRAP, WRAP).apply { topMargin = dp(8) })
        add(pill("Reset settings to defaults") {
            AlertDialog.Builder(this)
                .setTitle("Reset settings to defaults?")
                .setMessage("Gestures, playback, subtitles, screen and clip settings go back to how VB Player came. Your videos, clips, edits, favorites and history stay, and so do the private area, its PIN and the privacy settings.")
                .setPositiveButton("Reset") { _, _ ->
                    Prefs.resetSettings()
                    app.videobrowser.player.backup.BackupStatus.resetToDefaults(this)
                    app.videobrowser.player.catalog.AutoScan.apply(this)
                    // What those settings switch on outside this screen follows at once.
                    SideBySide.apply(this)
                    app.videobrowser.player.util.Looks.layoutChanged()
                    build()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }, "reset settings to defaults", lp(WRAP, WRAP).apply { topMargin = dp(8) })

        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        body.addView(text("VB Player $version", 20f, R.color.text, bold = true).apply { setPadding(0, dp(28), 0, 0) })
        filter()
    }

    /**
     * Settings is open to anyone holding the phone, and any finger set up on it passes Android's
     * check: so the private area's PIN comes first, then a finger to make sure it works.
     */
    private fun turnOnFingerprint() {
        PinDialogs.confirmPin(
            this, "Turn on face or fingerprint unlock",
            "Enter the private area's PIN first. Then anyone whose face or fingerprint is set up on this phone can open the private area.",
        ) {
            Unlock.fingerprint(this, "Turn on face or fingerprint unlock", onOk = { Prefs.fingerprint = true; build() }, onPin = { build() })
        }
    }

    /** 🖥 Where desktop access listens, kept current while Settings is open. */
    private var deskStatus: android.widget.TextView? = null
    private val deskChanged: () -> Unit = { runOnUiThread { showDeskStatus() } }

    /** 🖥 The switch, kept to the service's own state (it can stop itself: port taken, ⏹ Stop in the notification). */
    private var deskSwitch: MaterialSwitch? = null
    private var deskSyncing = false

    private fun showDeskStatus() {
        val s = app.videobrowser.player.desk.DeskService
        deskSwitch?.let { sw -> if (sw.isChecked != s.running) { deskSyncing = true; sw.isChecked = s.running; deskSyncing = false } }
        deskStatus?.text = when {
            !s.running -> s.status.ifEmpty { "Off" }
            s.address != null -> "On at ${s.address}"
            else -> s.status
        }
    }

    override fun onStart() {
        super.onStart()
        app.videobrowser.player.desk.DeskService.listeners += deskChanged
        showDeskStatus()
    }

    private fun section(title: String) {
        val h = text(title, 16f, R.color.accent, bold = true).apply { setPadding(0, dp(26), 0, dp(2)) }
        body.addView(h)
        headers += h
        header = h
        jumps.addView(pill(title) { scroll.smoothScrollTo(0, h.top) }, lp(WRAP, WRAP).apply { marginEnd = dp(6) })
    }

    private fun note(t: String) {
        add(text(t, 12f, R.color.muted).apply { setPadding(0, dp(4), 0, 0) }, t)
    }

    private fun choice(label: String, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val group = ChipGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
        options.forEachIndexed { i, o ->
            group.addView(Chip(this).apply {
                text = o
                isCheckable = true
                isChecked = i == selected
                setOnClickListener { onPick(i) }
            })
        }
        add(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(label, 15f, R.color.text).apply { setPadding(0, dp(18), 0, dp(6)) })
            addView(group, lp(MATCH, WRAP))
        }, label + " " + options.joinToString(" "))
    }

    private fun toggle(label: String, hint: String?, value: Boolean, onChange: (Boolean) -> Unit): MaterialSwitch {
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
        add(row, label + " " + (hint ?: ""))
        return sw
    }

    internal companion object {
        /** A backup is text about the videos, not the videos: far below this. */
        const val MAX_BACKUP_BYTES = 32 * 1024 * 1024
    }
}
