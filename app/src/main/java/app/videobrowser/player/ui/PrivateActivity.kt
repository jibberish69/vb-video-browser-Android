package app.videobrowser.player.ui

import android.content.Intent
import androidx.lifecycle.Lifecycle
import app.videobrowser.player.pcvault.PcRemoteCutJobs
import app.videobrowser.player.pcvault.PcVaultActivity
import app.videobrowser.player.pcvault.PcVaultSelection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.clips.ClipsActivity
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.HiddenRepo
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.text

/**
 * 🔒 The private area: videos other apps have hidden on the phone, and videos hidden in
 * VB Player. Opened with the PIN; closes itself as soon as you leave the app.
 *
 * 🎭 Under the decoy PIN it is a private area with nothing in it (ROADMAP-5 §0.4 rule 2): the same
 * menu, entry for entry, and what is done there (a folder added, a search, a PC-vault key made) is
 * kept in [DecoyMemory] for that session only. Nothing real is read for it or changed by it.
 */
class PrivateActivity : VBActivity(), LibraryPanel.Listener {
    private val guard = Privacy.Guard(this)
    private lateinit var library: LibraryPanel
    private var seenImports = PcRemoteCutJobs.importGeneration
    private val importsChanged = {
        val now = PcRemoteCutJobs.importGeneration
        if (now != seenImports && Privacy.unlocked && !Privacy.decoy && !isFinishing) {
            seenImports = now
            library.reload()
        }
    }
    private var preparingPcSelection = false
    private var waitingForFilesAccess = false
    private var reportNextScan = false
    private val actions = VideoActions(this, beforeSystemPrompt = { guard.expectReturn() }, onVaultChanged = { moved -> library.unpick(moved); library.reload() }) { library.removeDeleted(it) }
    /** 💾 Private clips, marks and tags kept in a file, and brought back from one. */
    internal val clipInfo = ClipInfoFiles(this, private = true, beforePicker = { guard.expectReturn() }) { library.reload() }
    /** 🔄 Saving a turned copy, kept private. */
    private val export = app.videobrowser.player.edits.ExportStarter(this) { guard.expectReturn() }
    @Suppress("unused") private val autoReplace = app.videobrowser.player.edits.AutoReplace(this, actions, { true })

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) folderPicked(tree)
    }

    /** A folder was picked to look through (📂 Add a folder…). */
    internal fun folderPicked(tree: Uri) {
        if (!Privacy.unlocked) return
        if (Privacy.decoy) {
            // 🎭 Remembered for this decoy session only: the real list (and Android's grants) stay as they are.
            DecoyMemory.update(DECOY_FOLDERS) { it + tree.toString() }
        } else {
            // Keep reading and writing (deleting) after a restart; fall back to reading only if writing wasn't offered.
            runCatching { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                .onFailure { runCatching { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
            Prefs.privateFolders = Prefs.privateFolders + tree.toString()
        }
        reportNextScan = true
        reloadLibrary()
    }

    /** Looks through the phone again; under the decoy PIN, reports finding nothing as an empty real area would. */
    private fun reloadLibrary() {
        library.reload()
        if (!Privacy.decoy || !reportNextScan) return
        val searched = DecoyMemory.get(DECOY_SEARCHED) && HiddenRepo.canSearchPhone(this)
        // About as long as looking through a folder with nothing in it takes.
        library.postDelayed({
            if (Privacy.unlocked && Privacy.decoy && !isFinishing && !isDestroyed) {
                onScanned(HiddenRepo.Result(emptyList(), emptyMap(), searchedPhone = searched))
            }
        }, DECOY_SCAN_MS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ✏ A rename (also one Android asked about while this screen was being recreated) shows here.
        actions.onRenamed = { old, now -> library.renamed(old, now) }
        Prefs.init(this)
        Store.init(this)
        guard.create()
        library = LibraryPanel(this, pickMode = false, listener = this, privateMode = true)
        clipInfo.here = { library.allVideos() }
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(8), 0)
            setBackgroundColor(color(R.color.bg))
            addView(iconButton(R.drawable.ic_back, "Leave the private area") { finish() })
            addView(text("🔒 Private", 17f, R.color.text, bold = true), lp(0, WRAP, 1f))
            addView(iconButton(R.drawable.ic_lock, "Lock now") { Privacy.lock(app.videobrowser.player.data.LockCause.MANUAL); finish() })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(banner, lp(MATCH, WRAP))
            addView(library, lp(MATCH, 0, 1f))
            // 🔒 Private mode: Clips, Timeline, Edits and Jobs of the private area, without unlocking again.
            addView(NavBar(this@PrivateActivity, NavBar.Tab.VIDEOS, private = true), lp(MATCH, WRAP))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        library.reload()
    }

    override fun onStart() {
        super.onStart()
        if (!guard.start()) return
        PcRemoteCutJobs.observe(importsChanged)
        importsChanged()
    }

    override fun onPause() {
        Walkthroughs.detach(this)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // 🚨 Wrong PINs typed since the private area last really opened (never told under the decoy PIN).
        if (!Privacy.decoy) {
            val fresh = Prefs.wrongPinTimes.filter { it > Prefs.wrongPinSeen }
            if (fresh.isNotEmpty()) {
                Prefs.wrongPinSeen = System.currentTimeMillis()
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("🚨 Wrong PIN tried ${fresh.size} time${if (fresh.size == 1) "" else "s"}")
                    .setMessage("Someone typed a wrong PIN at the private area's lock since you were last here:\n\n" + fresh.takeLast(8).let { shown -> val from = app.videobrowser.player.data.BreakInLog.from(Prefs.wrongPinFrom); shown.joinToString("\n") { app.videobrowser.player.data.BreakInLog.line(it, app.videobrowser.player.util.Format.date(it), java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it)), from) } })
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
        // 🛩 What a drone video hidden since then left outside (nothing under the decoy PIN).
        app.videobrowser.player.drone.DroneSiblings.offer(this, droneCopies)
        Walkthroughs.attach(this)
        library.postDelayed({ privateTips() }, 900)
        // Back from Android's "All files access" screen.
        if (waitingForFilesAccess) {
            waitingForFilesAccess = false
            if (HiddenRepo.canSearchPhone(this)) startPhoneSearch()
            else Toast.makeText(this, "VB Player can't look through the phone without “All files access”", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStop() {
        PcRemoteCutJobs.remove(importsChanged)
        super.onStop()
        Store.flush()
        guard.stop()
    }

    override fun onRestart() {
        super.onRestart()
        library.refresh(keepScroll = true)
    }

    /* ---------- library ---------- */

    override fun onPlay(refs: List<VideoRef>) {
        startActivity(PlayerActivity.intent(this, refs).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
    }

    override fun onPlayWhole(ref: VideoRef) =
        startActivity(PlayerActivity.intent(this, listOf(ref)).putExtra(PlayerActivity.EXTRA_WHOLE, true).putExtra(PlayerActivity.EXTRA_PRIVATE, true))

    override fun onPlayFrom(ref: VideoRef, after: List<VideoRef>) =
        startActivity(PlayerActivity.intent(this, listOf(ref)).putExtra(PlayerActivity.EXTRA_PRIVATE, true)
            .putParcelableArrayListExtra(PlayerActivity.EXTRA_UP_NEXT, ArrayList(after)))

    override fun onPlayList(refs: List<VideoRef>, name: String) {
        startActivity(PlayerActivity.listIntent(this, refs, name).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
    }

    override fun onClips() {
        startActivity(Intent(this, ClipsActivity::class.java).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
    }

    /** ▤ A private video's clips: pick one to start its clips playlist at (or the whole video). */
    override fun onTrimFiles(trims: List<Triple<VideoRef, Long, Long>>) =
        export.saveFilesParts(trims.map { (v, s, e) -> Triple(v, Rename.baseName(v.name) + " (trimmed)", listOf(app.videobrowser.player.data.EditPart(v, s, e))) }, app.videobrowser.player.edits.Exports.Made.TRIM)

    override fun onTurnFile(ref: VideoRef) { app.videobrowser.player.edits.FileTools.askTurn(this, export, ref) }

    override fun onClipsOf(ref: VideoRef) {
        ClipChooser.show(this, ref, onWhole = {
            startActivity(PlayerActivity.intent(this, listOf(ref)).putExtra(PlayerActivity.EXTRA_WHOLE, true).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
        }) { c ->
            startActivity(PlayerActivity.loopIntent(this, listOf(ref)).putExtra(PlayerActivity.EXTRA_START_CLIP, c.id).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
        }
    }

    override fun onRequestAccess() = findHidden()

    override fun onDelete(refs: List<VideoRef>) = actions.confirmDelete(refs)
    override fun onPutBack(refs: List<VideoRef>) = actions.confirmPutBack(refs)
    override fun onMoveIntoVault(refs: List<VideoRef>) = actions.moveIntoVault(refs)

    override fun onInfo(ref: VideoRef) = actions.showInfo(ref, canRename = true)
    override fun onSendToPc(refs: List<VideoRef>) {
        if (preparingPcSelection || !Privacy.unlocked) return
        preparingPcSelection = true
        // 🎭 The decoy session opens the same screen, as a real area with nothing in it does.
        val decoy = Privacy.decoy
        val selected = if (decoy) emptyList() else refs.filter { it.onPhone }
        Thread({
            val result = runCatching { PcVaultActivity.intent(applicationContext, selected) }
            runOnUiThread {
                preparingPcSelection = false
                val next = result.getOrNull()
                if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                    !Privacy.unlocked || Privacy.decoy != decoy) {
                    PcVaultSelection.discard(this, next?.getStringExtra(PcVaultActivity.EXTRA_SELECTION))
                } else if (next != null) {
                    startActivity(next)
                } else {
                    Toast.makeText(this, "Couldn't prepare the selected videos. Check the phone's free space and try again.", Toast.LENGTH_LONG).show()
                }
            }
        }, "pcvault-selection").start()
    }

    override fun onRename(ref: VideoRef) = actions.rename(ref)
    override fun onRenameAll(refs: List<VideoRef>) = actions.renameAll(refs)
    override fun onSaveClipInfo(refs: List<VideoRef>) = clipInfo.save(refs)

    /** 💡 What's where in the private area: when ? is tapped ([force]), or once if tips are on. */
    private fun privateTips(force: Boolean = false) {
        if (isFinishing || isDestroyed) return
        Tips.show(this, "private", listOf(
            Tips.Step("lib:first", "Long-press a video to pick it. Then ⋯: 🔓 show it in the main library again, delete it, or open it in Astra VB Player or Clip Cutter (only these apps, and only that video)."),
            Tips.Step("lib:menu", "⋮ → Find hidden videos looks through the phone for videos other apps have hidden. Private clips and edits are there too."),
        ), force = force, helpTopic = "private")
    }

    override fun onHelp() = privateTips(force = true)

    override fun onOpenIn(ref: VideoRef, app: app.videobrowser.player.data.TrustedApps.App) = VaultShare.open(this, ref, app)

    override fun onLoopClips(refs: List<VideoRef>) {
        startActivity(PlayerActivity.loopIntent(this, refs).putExtra(PlayerActivity.EXTRA_PRIVATE, true))
    }

    override fun onScanned(result: HiddenRepo.Result) {
        if (!reportNextScan || isFinishing || isDestroyed) return
        reportNextScan = false
        val lines = result.folders.entries.sortedByDescending { it.value }.take(12)
            .joinToString("\n") { (f, n) -> "• $f: $n" }
        AlertDialog.Builder(this)
            .setTitle(if (result.videos.isEmpty()) "No hidden videos found" else "Found ${result.videos.size} hidden videos")
            .setMessage(
                if (result.videos.isEmpty()) {
                    "VB Player looked ${if (result.searchedPhone) "through the whole phone" else "in the folders you added"} and found no hidden videos.\n\n" +
                        "Some hide apps encrypt videos or keep them inside their own app storage. Android doesn't let any other app read those, so only that app can play them."
                } else "Where they are:\n$lines"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    /** The added folders as this session sees them: the real list, or under the decoy PIN its own. */
    private fun addedFolders(): Set<String> = if (Privacy.decoy) DecoyMemory.get(DECOY_FOLDERS) else Prefs.privateFolders

    /** 🛩 The gallery's copies of a hidden drone video, hidden or deleted as any other video is. */
    private val droneCopies = object : app.videobrowser.player.drone.DroneSiblings.Actions {
        override fun hide(copies: List<VideoRef>) = actions.confirmHide(copies) { library.reload() }
        override fun delete(copies: List<VideoRef>) = actions.confirmDelete(copies)
    }

    override fun onMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            // 🎭 Every entry is here under the decoy PIN too (ROADMAP-5 §0.4 rule 2): each reads and
            // changes the decoy session's own state there, never the real one. A new entry is added
            // once, here, for both, with its decoy state in DecoyMemory.
            menu.add(0, 1, 1, "🔍 Find hidden videos on the phone")
            menu.add(0, 19, 1, ExposedActivity.TITLE)
            menu.add(0, 2, 2, "📂 Add a folder…")
            if (addedFolders().isNotEmpty()) menu.add(0, 3, 3, "Forget the added folders")
            menu.add(0, 4, 4, "✂ Private clips")
            menu.add(0, 18, 4, "✨ Suggested clips, found at night")
            menu.add(0, 7, 4, "🎬 Private edits")
            menu.add(0, 9, 4, "📷 Pictures (${app.videobrowser.player.data.Privacy.shown(app.videobrowser.player.data.PrivatePictures.list(this@PrivateActivity)).size})")
            menu.add(0, 10, 4, "⬇ Private jobs (saving videos)")
            menu.add(0, 11, 4, "💾 Storage: space used, duplicates")
            // 🎭 Under the decoy PIN: the "make a key" screen, as for a real area with no key yet.
            menu.add(0, 12, 4, "🖥 PC vault: key, send videos")
            menu.add(0, 17, 4, "📥 Bring clip info back from a file…")
            menu.add(0, 13, 4, "💾 Include the private area in PC backups")
            menu.add(0, 14, 4, app.videobrowser.player.drone.DroneSiblings.TITLE)
            menu.add(0, 15, 4, "🗺 Map")
            menu.add(0, 16, 4, CacheCopiesActivity.TITLE)
            menu.add(0, 5, 5, "Change the PIN")
            menu.add(0, 6, 6, "🔒 Lock now")
            menu.add(0, 8, 8, "❓ Help")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> findHidden()
                    19 -> startActivity(ExposedActivity.intent(this@PrivateActivity))
                    2 -> addFolder()
                    3 -> {
                        if (Privacy.decoy) DecoyMemory.set(DECOY_FOLDERS, emptySet()) else { Prefs.privateFolders = emptySet() }
                        library.reload()
                    }
                    4 -> onClips()
                    7 -> startActivity(app.videobrowser.player.edits.EditsActivity.intent(this@PrivateActivity, private = true))
                    9 -> startActivity(PicturesActivity.intent(this@PrivateActivity))
                    11 -> startActivity(VaultStorageActivity.intent(this@PrivateActivity))
                    12 -> onSendToPc(library.shownVideos())
                    13 -> PrivateBackupDialog.open(this@PrivateActivity)
                    17 -> clipInfo.bringBack()
                    18 -> startActivity(SuggestedActivity.intent(this@PrivateActivity, private = true))
                    16 -> startActivity(CacheCopiesActivity.intent(this@PrivateActivity, private = true))
                    14 -> app.videobrowser.player.drone.DroneSiblings.show(this@PrivateActivity, droneCopies)
                    15 -> startActivity(FlightMapActivity.intent(this@PrivateActivity, private = true))
                    10 -> startActivity(app.videobrowser.player.edits.JobsActivity.intent(this@PrivateActivity, private = true))
                    // The current PIN first, even in here: open with the 🎭 decoy PIN, nobody may set a real one.
                    5 -> PinDialogs.changePin(this@PrivateActivity)
                    6 -> { Privacy.lock(app.videobrowser.player.data.LockCause.MANUAL); finish() }
                    8 -> Help.show(this@PrivateActivity, "private", tutorials = false)
                }
                true
            }
            showActionSheet(this@PrivateActivity, "Private library tools", menu)
        }
    }

    /** Looking through the whole phone needs Android's "All files access" (asked for only now). */
    private fun findHidden() {
        if (HiddenRepo.canSearchPhone(this)) { startPhoneSearch(); return }
        if (Build.VERSION.SDK_INT >= 30) {
            AlertDialog.Builder(this)
                .setTitle("Allow “All files access”")
                .setMessage(
                    "Hidden videos sit in folders Android keeps out of the normal video list, so VB Player needs " +
                        "“All files access” to look for them. Looking only reads: it changes nothing. With this access Android also no longer asks each time " +
                        "when you delete videos here, or move them into the vault and out of the gallery.\n\n" +
                        "On the next screen, turn on “Allow access to manage all files”, then come back."
                )
                .setPositiveButton("Continue") { _, _ ->
                    waitingForFilesAccess = true
                    guard.expectReturn()
                    val exact = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                    runCatching { startActivity(exact) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                }
                .setNegativeButton("Add a folder instead") { _, _ -> addFolder() }
                .show()
        } else {
            askStorage.launch(MediaRepo.permissions())
        }
    }

    private val askStorage = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (HiddenRepo.canSearchPhone(this)) startPhoneSearch()
    }

    private fun addFolder() {
        guard.expectReturn()
        pickFolder.launch(null)
    }

    private fun startPhoneSearch() {
        // 🎭 A decoy session searches (finding nothing) without changing the real setting.
        if (Privacy.decoy) DecoyMemory.set(DECOY_SEARCHED, true) else Prefs.privateScanAll = true
        reportNextScan = true
        Toast.makeText(this, "Looking for hidden videos…", Toast.LENGTH_SHORT).show()
        reloadLibrary()
    }

    companion object {
        /** 🎭 Folders added under the decoy PIN, for that session. */
        internal val DECOY_FOLDERS = DecoyMemory.Slot<Set<String>>("privateFolders", { emptySet() })
        /** 🎭 "Find hidden videos on the phone" tapped under the decoy PIN, for that session. */
        internal val DECOY_SEARCHED = DecoyMemory.Slot("searchedPhone", { false })
        /** How long the decoy session's search for hidden videos seems to take. */
        internal const val DECOY_SCAN_MS = 900L
    }
}
