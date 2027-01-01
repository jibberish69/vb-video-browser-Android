package app.videobrowser.player.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.videobrowser.player.R
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Store
import app.videobrowser.player.drone.DroneFiles
import app.videobrowser.player.drone.DronePrefs
import app.videobrowser.player.drone.DronePrefs.Skip
import app.videobrowser.player.drone.FlightStore
import app.videobrowser.player.drone.FlightTask
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.iconButton
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import java.util.concurrent.Executors

/**
 * 🛩 ⚙ Settings → Drone videos (docs/ROADMAP-5.md §6): on or off, the folder with the drone's files,
 * what to do with the dull start and end, and the Main parts waiting for a yes. Public videos only:
 * it shows the same with and without a private area, whichever PIN is open.
 */
class DroneSettingsActivity : VBActivity() {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-drone-settings").apply { isDaemon = true } }
    private lateinit var list: LinearLayout
    @Volatile private var waiting: List<FlightTask.Proposal> = emptyList()
    private var looking = false

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) folderPicked(it) }
    private val askPlaces = registerForActivityResult(ActivityResultContracts.RequestPermission()) { paint(); look() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Store.init(this)
        Secure.apply(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(8), dp(2))
                addView(iconButton(R.drawable.ic_back, "Back") { finish() })
                addView(text("🛩 Drone videos", 18f, R.color.text, bold = true), lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP))
            addView(ScrollView(context).apply { addView(list) }, lp(MATCH, 0, 1f))
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        paint()
    }

    override fun onStart() { super.onStart(); Store.addListener(changed); if (::list.isInitialized) { paint(); refresh() } }
    override fun onStop() { Store.removeListener(changed); super.onStop() }

    /** 🔒 One of the videos shown was hidden, wherever that was done: it goes from the list at once. */
    private val changed: () -> Unit = { if (waiting.isNotEmpty()) runOnUiThread { if (waiting.any(::hidden)) paint() } }
    private fun hidden(p: FlightTask.Proposal) = Store.isPrivate(p.video.key) || Store.isPrivateNow(p.video)
    override fun onDestroy() { io.shutdownNow(); super.onDestroy() }

    private fun head(s: String) = list.addView(text(s, 15f, R.color.text, bold = true).apply { setPadding(0, dp(14), 0, dp(4)) })
    private fun note(s: String) = list.addView(text(s, 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
    private fun button(label: String, tag: String, primary: Boolean = false, go: () -> Unit) =
        list.addView(pill(label, primary) { go() }.named(tag), lp(WRAP, WRAP).apply { topMargin = dp(6) })

    private fun paint() {
        if (isFinishing || isDestroyed) return
        waiting = waiting.filterNot(::hidden)
        list.removeAllViews()
        val on = DronePrefs.on(this)
        note("For videos from DJI drones: how long and how high each flew, their dull start and end skipped, and the good moments suggested as clips. It reads the .SRT files the drone writes next to its videos (turn on Video captions in DJI Fly).")
        button(if (on) "✓ On" else "Turn on", "drone:on", primary = !on) { if (on) turnOff() else turnOn() }
        if (!on) return

        head("The drone's files")
        val folder = DronePrefs.folder(this)
        note(if (folder == null) "Android doesn't show .SRT files to a video app by itself. Pick the folder they are in." else "Folder: ${nameOf(folder)}")
        button(if (folder == null) "📂 Pick the folder with your drone's files" else "📂 Pick another folder", "drone:folder", primary = folder == null) { runCatching { pick.launch(folder) } }
        if (folder != null) button("Forget this folder", "drone:forget") { letGo(folder); DronePrefs.setFolder(this, null); paint() }

        head("Skip the dull start and end of drone videos automatically?")
        note("Takeoff, landing, and hovering at either end. It is set as the video's Main part: the file isn't changed, and a Main part a video has already is left alone.")
        val now = DronePrefs.skip(this)
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf(Skip.ALWAYS to "Yes", Skip.NEVER to "No", Skip.ASK to "Ask each time").forEach { (s, label) ->
                addView(pill(if (s == now) "✓ $label" else label, primary = s == now) {
                    DronePrefs.setSkip(this@DroneSettingsActivity, s)
                    paint()
                    if (s == Skip.ALWAYS) look() else refresh()
                }.named("drone:skip:${s.name}"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
            }
        }, lp(MATCH, WRAP))

        if (waiting.isNotEmpty()) {
            head(if (waiting.size == 1) "1 video to check" else "${waiting.size} videos to check")
            waiting.take(SHOWN).forEachIndexed { i, p ->
                note("${p.video.name}: ${Format.dur(p.range.first)}–${Format.dur(p.range.last)} of ${Format.dur(p.video.durationMs)}")
                list.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(pill("✓ Set", primary = true) { answer(p, true) }.named("drone:yes$i"), lp(WRAP, WRAP).apply { marginEnd = dp(6) })
                    addView(pill("✕ Leave it") { answer(p, false) }.named("drone:no$i"), lp(WRAP, WRAP))
                }, lp(MATCH, WRAP))
            }
            if (waiting.size > SHOWN) note("And ${waiting.size - SHOWN} more after these.")
        }

        if (Build.VERSION.SDK_INT >= 29) {
            head("Where they were filmed")
            if (DroneFiles.maySeePlaces(this)) note("✓ VB Player may read the place saved in each video.")
            else {
                note("Android hides the place saved in a video until you allow it. With it, videos without an .SRT file still have their start point.")
                button("Allow reading places", "drone:places") { askPlaces.launch(Manifest.permission.ACCESS_MEDIA_LOCATION) }
            }
        }

        head("Now")
        note("New videos are looked at while the phone charges and isn't in use. Where you flew stays on this phone: it is not in backups and not sent to a PC or TV.")
        button(if (looking) "Looking…" else "🔄 Look now", "drone:look") { look() }
    }

    private fun turnOn() {
        DronePrefs.setOn(this, true)
        paint()
        fun next() { if (!DroneFiles.maySeePlaces(this)) askPlaces.launch(Manifest.permission.ACCESS_MEDIA_LOCATION) else look() }
        if (DronePrefs.skip(this) != Skip.NOT_ASKED) { next(); return }
        fun chose(s: Skip) { DronePrefs.setSkip(this, s); paint(); next() }
        AlertDialog.Builder(this).setTitle("Skip the dull start and end of drone videos automatically?")
            .setMessage("Takeoff, landing, and hovering at either end. The files aren't changed, and you can change this here at any time.")
            .setPositiveButton("Yes") { _, _ -> chose(Skip.ALWAYS) }
            .setNegativeButton("No") { _, _ -> chose(Skip.NEVER) }
            .setNeutralButton("Ask each time") { _, _ -> chose(Skip.ASK) }
            .setOnCancelListener { next() }
            .show()
    }

    private fun turnOff() {
        AlertDialog.Builder(this).setTitle("Turn off drone videos?")
            .setMessage("What VB Player read of your flights is deleted from this phone. Main parts and clips stay, and so do the drone's own files.")
            .setPositiveButton("Turn off") { _, _ ->
                DronePrefs.setOn(this, false)
                waiting = emptyList()
                paint()
                val app = applicationContext
                // After a look under way, which stops when it sees this.
                FlightTask.whenIdle { if (!DronePrefs.on(app)) FlightStore.clear(app) }
            }
            .setNegativeButton("Keep on", null).show()
    }

    /** 📂 The folder the owner picked, kept (reading, and writing for files moved into the vault). */
    internal fun folderPicked(tree: Uri) {
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val ok = runCatching { contentResolver.takePersistableUriPermission(tree, both) }.isSuccess ||
            runCatching { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess
        if (!ok) { Toast.makeText(this, "Android didn't give VB Player that folder. Pick another.", Toast.LENGTH_LONG).show(); return }
        DronePrefs.folder(this)?.takeIf { it != tree }?.let(::letGo)
        DronePrefs.setFolder(this, tree)
        paint()
        look()
    }

    private fun letGo(tree: Uri) {
        // (Another part of VB Player may use the same folder: Android's leave to it stays then.)
        if (tree.toString() in Prefs.privateFolders || getSharedPreferences("scheduled-library-backup", MODE_PRIVATE).getString("tree", null) == tree.toString()) return
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { contentResolver.releasePersistableUriPermission(tree, both) }
            .onFailure { runCatching { contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
    }

    private fun nameOf(tree: Uri) = (tree.lastPathSegment ?: "").substringAfterLast(':').ifEmpty { "the one you picked" }

    private fun look() {
        if (looking || !DronePrefs.on(this)) return
        looking = true
        paint()
        FlightTask.now(this) { looking = false; if (!isDestroyed) { paint(); refresh() } }
    }

    private fun answer(p: FlightTask.Proposal, yes: Boolean) {
        waiting = waiting - p
        paint()
        val app = applicationContext
        io.execute { runCatching { FlightTask.answer(app, p, yes) } }
    }

    internal fun showWaiting(l: List<FlightTask.Proposal>) { waiting = l; paint() }

    /** Reads again what waits for an answer. */
    private fun refresh() {
        val app = applicationContext
        if (!DronePrefs.on(app)) { waiting = emptyList(); paint(); return }
        runCatching {
            io.execute {
                val l = runCatching { if (MediaRepo.access(app) == MediaRepo.Access.NONE) emptyList() else FlightTask.proposals(app, MediaRepo.load(app)) }.getOrDefault(emptyList())
                runOnUiThread { if (!isDestroyed) showWaiting(l) }
            }
        }
    }

    companion object {
        private const val SHOWN = 20
        fun intent(c: Context) = Intent(c, DroneSettingsActivity::class.java)
    }
}
