package app.videobrowser.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.clips.ClipsActivity
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.findNamed

/** Home: the library of videos on this phone. */
class MainActivity : VBActivity(), LibraryPanel.Listener {
    private lateinit var library: LibraryPanel
    private var askedOnce = false
    private val actions = VideoActions(this, onVaultChanged = { library.privacyChanged() }) { library.removeDeleted(it) }
    internal fun actionsForTest() = actions
    /** 🔄 Saving a turned copy (asks for what Android needs first). */
    private val export = app.videobrowser.player.edits.ExportStarter(this)
    @Suppress("unused") private val autoReplace = app.videobrowser.player.edits.AutoReplace(this, actions)
    /** 💾 Clips, marks and tags kept in a file, and brought back from one. */
    private val clipInfo = ClipInfoFiles(this, private = false) { library.privacyChanged() }

    private val askAccess = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        library.reload()
        if (MediaRepo.access(this) == MediaRepo.Access.NONE && askedOnce) offerSettings()
        askedOnce = true
    }

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                .onFailure { runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
            play(listOf(MediaRepo.fromUri(this, uri)))
        }
    }

    override fun onResume() {
        super.onResume()
        Walkthroughs.attach(this)
        app.videobrowser.player.update.AfterUpdate.check(this) // ⬆ Once after an update: Auto Blocker back on
    }

    override fun onPause() {
        Walkthroughs.detach(this)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ✏ A rename (also one Android asked about while this screen was being recreated) shows here.
        actions.onRenamed = { old, now -> library.renamed(old, now) }
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this)
        library = LibraryPanel(this, pickMode = false, listener = this)
        clipInfo.here = { library.allVideos() }
        val rootView = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            if (Store.writeBlocked) addView(android.widget.TextView(this@MainActivity).apply {
                text = "Saved data needs attention. Automatic saves are paused to preserve the original file. " +
                    (Store.lastError?.message ?: "This document could not be read.") + " Open Settings to restore a supported backup."
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundColor(android.graphics.Color.rgb(105, 41, 30))
                setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
            })
            addView(library, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(NavBar(this@MainActivity, NavBar.Tab.VIDEOS))
        }
        setContentView(rootView)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        if (app.videobrowser.player.BuildConfig.BUILD_TYPE != "preview" && MediaRepo.access(this) == MediaRepo.Access.NONE && savedInstanceState == null) {
            askAccess.launch(MediaRepo.permissions())
        } else {
            library.reload()
        }
        // 🏠 ▶ Continue on the app's icon.
        if (savedInstanceState == null) fromShortcut(intent)
        // VB Player stopped last time: offer the report first (the rest waits for another day).
        if (app.videobrowser.player.util.CrashLog.pending(this) != null && savedInstanceState == null) {
            library.post { if (!isFinishing) app.videobrowser.player.util.CrashLog.offer(this) }
        } else if (!Prefs.helpSeen) {
            // A new install: the welcome cards, once.
            Prefs.helpSeen = true
            Prefs.seenVersion = WhatsNew.versionCode(this)
            library.post { Welcome.show(this) { library.postDelayed({ firstTips() }, 400) } }
        } else if (savedInstanceState == null && Prefs.seenVersion < WhatsNew.versionCode(this)) {
            // ✨ Updated: what's new, once.
            library.post { if (!isFinishing) WhatsNew.showOnce(this) { firstTips(force = true) } }
        } else {
            library.postDelayed({ firstTips() }, 900)
        }
    }

    /**
     * 💡 What's where on the library: when ? is tapped ([force]), or once if tips are turned on.
     */
    private fun firstTips(force: Boolean = false) {
        if (isFinishing || isDestroyed || window.decorView.findNamed("lib:first") == null && !force) return
        Tips.show(this, "library", listOf(
            Tips.Step("lib:first", "Tap a video to play it. Long-press one to pick it (tap more to pick several), then 🔒 Hide or ▦ Play, or ⋯ for favorites, info and deleting."),
            Tips.Step("tab:clips", "The parts of videos you save are in Clips, with the clip wall. Edits, next to it, are videos with the boring parts cut out."),
            Tips.Step("chip:private", "Videos you hide are behind your PIN here."),
            Tips.Step("lib:menu", "⋮ has Open a file, Open a link, ⚙ Settings and ❓ Help, with the tutorials."),
            Tips.Step("lib:help", "Tap ? on any screen to see what its buttons do."),
        ), force = force, helpTopic = "start")
    }

    override fun onHelp() = firstTips(force = true)

    /** Are videos picked (after a long-press)? */
    internal fun picking() = library.picking()
    internal fun showingList() = library.showingList()

    override fun onRestart() {
        super.onRestart()
        Secure.apply(this) // the setting may have changed
        // Back from the player: resume bars, views and clips may have changed; the phone may have new videos.
        library.reload()
    }

    override fun onRequestAccess() {
        if (MediaRepo.access(this) == MediaRepo.Access.NONE && askedOnce && !shouldShowRequestPermissionRationale(MediaRepo.permissions()[0])) {
            offerSettings()
        } else {
            askedOnce = true
            askAccess.launch(MediaRepo.permissions())
        }
    }

    private fun offerSettings() {
        AlertDialog.Builder(this)
            .setTitle("Allow access to videos")
            .setMessage("Android is no longer asking. Open VB Player's settings, tap Permissions → Photos and videos, and choose Allow.")
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        fromShortcut(intent)
    }

    /** 🏠 ▶ Continue: plays the video it names, or says why not. */
    private fun fromShortcut(i: Intent?) {
        if (i?.action != Shortcuts.ACTION || !i.hasExtra(Shortcuts.EXTRA_CONTINUE)) return
        val r = Shortcuts.continueFrom(i)
        i.removeExtra(Shortcuts.EXTRA_CONTINUE)
        androidx.core.content.pm.ShortcutManagerCompat.reportShortcutUsed(this, Shortcuts.CONTINUE)
        if (r != null) play(listOf(r)) else android.widget.Toast.makeText(this, "That video isn't in the library any more", android.widget.Toast.LENGTH_SHORT).show()
    }

    override fun onPlay(refs: List<VideoRef>) = play(refs)
    override fun onPlayFrom(ref: VideoRef, after: List<VideoRef>) =
        startActivity(PlayerActivity.intent(this, listOf(ref)).putParcelableArrayListExtra(PlayerActivity.EXTRA_UP_NEXT, ArrayList(after)))
    override fun onPlayWhole(ref: VideoRef) = startActivity(PlayerActivity.intent(this, listOf(ref)).putExtra(PlayerActivity.EXTRA_WHOLE, true))

    override fun onPlayList(refs: List<VideoRef>, name: String) {
        startActivity(PlayerActivity.listIntent(this, refs, name))
    }

    private fun play(refs: List<VideoRef>) {
        startActivity(PlayerActivity.intent(this, refs))
    }

    /** ▤ A video's clips: pick one to start its clips playlist at (or the whole video). */
    override fun onTrimFiles(trims: List<Triple<VideoRef, Long, Long>>) =
        export.saveFilesParts(trims.map { (v, s, e) -> Triple(v, Rename.baseName(v.name) + " (trimmed)", listOf(app.videobrowser.player.data.EditPart(v, s, e))) }, app.videobrowser.player.edits.Exports.Made.TRIM)

    override fun onTurnFile(ref: VideoRef) { app.videobrowser.player.edits.FileTools.askTurn(this, export, ref) }

    override fun onClipsOf(ref: VideoRef) {
        ClipChooser.show(this, ref, onWhole = { startActivity(PlayerActivity.intent(this, listOf(ref)).putExtra(PlayerActivity.EXTRA_WHOLE, true)) }) { c ->
            startActivity(PlayerActivity.loopIntent(this, listOf(ref)).putExtra(PlayerActivity.EXTRA_START_CLIP, c.id))
        }
    }

    override fun onOpenPrivate() {
        startActivity(Intent(this, PrivateActivity::class.java))
    }

    override fun onPrivateButton() {
        // Fingerprint if it's turned on, else the PIN (or setting one up the first time).
        Unlock.open(this) { onOpenPrivate() }
    }

    override fun onFingerprint(): Boolean {
        if (!Unlock.fingerprintOn(this)) return false
        Unlock.fingerprint(this, "Private area", onOk = { app.videobrowser.player.data.Privacy.unlock(); app.videobrowser.player.data.PinAttempts.succeeded(); onOpenPrivate() })
        return true
    }

    override fun onDelete(refs: List<VideoRef>) = actions.confirmDelete(refs)
    override fun onHide(refs: List<VideoRef>): Boolean { actions.confirmHide(refs) { library.privacyChanged() }; return true }

    override fun onInfo(ref: VideoRef) = actions.showInfo(ref, canRename = true)
    override fun onRename(ref: VideoRef) = actions.rename(ref)
    override fun onRenameAll(refs: List<VideoRef>) = actions.renameAll(refs)
    override fun onSaveClipInfo(refs: List<VideoRef>) = clipInfo.save(refs)

    override fun onLoopClips(refs: List<VideoRef>) {
        startActivity(PlayerActivity.loopIntent(this, refs))
    }

    override fun onClips() {
        startActivity(Intent(this, ClipsActivity::class.java))
    }

    override fun onMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 2, 2, "📂 Open a file…")
            menu.add(0, 3, 3, "🔗 Open a link…")
            menu.add(0, 4, 4, "🖥 Videos on your PC")
            menu.add(0, 13, 4, "📡 Network videos (NAS, shared folders)")
            menu.add(0, 15, 4, "📥 Bring clip info back from a file…")
            menu.add(0, 8, 4, "🧹 Find videos kept twice")
            menu.add(0, 9, 4, "📊 Watch stats")
            menu.add(0, 14, 4, "🗺 Map")
            if (app.videobrowser.player.data.Trash.supported()) menu.add(0, 10, 4, "🗑 Recently deleted")
            menu.add(0, 11, 4, "🗜 Shrink big videos")
            menu.add(0, 12, 4, "🧽 Free up space")
            menu.add(0, 5, 5, "⚙ Settings")
            menu.add(0, 6, 6, "❓ Help and tutorials")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> onClips()
                    7 -> startActivity(app.videobrowser.player.edits.EditsActivity.intent(this@MainActivity))
                    2 -> openFile.launch(arrayOf("video/*"))
                    3 -> askLink()
                    4 -> startActivity(app.videobrowser.player.pc.PcActivity.intent(this@MainActivity))
                    5 -> startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                    8 -> startActivity(DuplicatesActivity.intent(this@MainActivity))
                    9 -> startActivity(StatsActivity.intent(this@MainActivity))
                    14 -> startActivity(FlightMapActivity.intent(this@MainActivity))
                    15 -> clipInfo.bringBack()
                    10 -> startActivity(TrashActivity.intent(this@MainActivity))
                    11 -> startActivity(ShrinkActivity.intent(this@MainActivity))
                    12 -> startActivity(CleanupActivity.intent(this@MainActivity))
                    13 -> startActivity(app.videobrowser.player.net.NetActivity.intent(this@MainActivity))
                    6 -> Help.show(this@MainActivity)
                }
                true
            }
            showActionSheet(this@MainActivity, "Library tools", menu)
        }
    }

    private fun askLink() {
        val input = EditText(this).apply {
            hint = "http://192.168.1.10:8787/play/…"
            setSingleLine()
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle("Open a link")
            .setMessage("Paste a play link from Video Browser (in a web browser, its ↗ button copies one), or any video link.")
            .setView(input)
            .setPositiveButton("Play") { _, _ ->
                val s = input.text.toString().trim()
                val uri = Uri.parse(if (s.startsWith("http")) s else "http://$s")
                if (uri.host.isNullOrBlank()) Toast.makeText(this, "That isn't a link", Toast.LENGTH_SHORT).show()
                else play(listOf(MediaRepo.fromUri(this, uri)))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Opens the Video Browser app (the PC's library on the home Wi-Fi), if it is installed. */
    override fun onStop() {
        super.onStop()
        Store.flush()
        ContinueWidget.update(this)
        Shortcuts.update(this)
    }
}
