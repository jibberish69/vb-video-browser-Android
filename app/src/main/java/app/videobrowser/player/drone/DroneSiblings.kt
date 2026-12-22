package app.videobrowser.player.drone

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.ui.PrivacyDialogs
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 🔒 What a hidden drone video leaves outside the private area (docs/ROADMAP-5.md §6.11): its `.SRT` (the
 * whole flight, with times), its `.LRF` (all of it in low resolution) and its album copy, all of which other
 * apps still see. Worked out anew each time from the private videos there are, so nothing on the phone
 * says there are any; shown only with the private area open by the real PIN.
 */
object DroneSiblings {
    enum class Kind(val label: String) {
        SRT("Flight data, with places and times"),
        LRF("Low-resolution copy"),
        COPY("Copy in the gallery"),
    }

    /** One file left outside. [video]: the private video it goes with; [ref]: the copy itself, for [Kind.COPY]. [shared]: a public video has that name too, so it may be that one's. */
    data class Sibling(val kind: Kind, val name: String, val uri: Uri, val size: Long, val video: VideoRef, val ref: VideoRef? = null, val shared: Boolean = false)

    /** A file already moved into the vault. */
    class Kept(internal val folder: File, val name: String, val size: Long)

    private fun allowed() = Privacy.unlocked && !Privacy.decoy

    /** For tests: the gallery's videos. */
    @Volatile internal var gallery: (Context) -> List<VideoRef> = { MediaRepo.load(it) }

    /** Everything left outside, by video. Empty unless the real private area is open. Off the main thread. */
    fun list(c: Context): List<Sibling> {
        if (!allowed()) return emptyList()
        val private = Store.all(Store.Viewer(private = true, decoy = false)).map { it.ref }
        if (private.isEmpty()) return emptyList()
        val index = Store.privateIndex()
        val public = gallery(c).filterNot { index.isPrivate(it.key) || index.isPrivateNow(it) }
        val publicNames = public.mapTo(HashSet()) { DjiDetect.base(it.name) }
        val files = DroneFiles.index(c).orEmpty()
        val out = ArrayList<Sibling>()
        for (v in private) {
            val base = DjiDetect.base(v.name)
            files[base].orEmpty().forEach { out += Sibling(if (it.isSrt) Kind.SRT else Kind.LRF, it.name, it.uri, it.size, v, shared = base in publicNames) }
            val name = DjiDetect.name(v.name) ?: continue
            // Either way round: the drone's own file left outside tells as much as the album's copy.
            for (p in public) {
                val other = DjiDetect.name(p.name) ?: continue
                val (album, original) = if (name.kind == DjiDetect.Kind.ALBUM) name to other else other to name
                if (album.kind != DjiDetect.Kind.ALBUM || album.index != original.index) continue
                val file = if (name.kind == DjiDetect.Kind.ALBUM) p else v
                val recorded = if (original.startMs == null) recordedMs(c, file) else null
                if (DjiDetect.sameTake(album, original, recorded)) out += Sibling(Kind.COPY, p.name, Uri.parse(p.uri), p.size, v, ref = p)
            }
        }
        return if (allowed()) out.distinctBy { it.uri } else emptyList()
    }

    private fun recordedMs(c: Context, v: VideoRef): Long? = DroneFiles.open(c, v)?.use { Mp4Boxes.read(it).createdMs.takeIf { t -> t > 0 } }

    /* ---------- moving and deleting ---------- */

    private fun dir(c: Context) = File(VideoFiles.privateDir(c), "drone-files")
    private const val DATA = "data"
    private const val INFO = "info.json"

    /**
     * 🔒 Moves an `.SRT` or `.LRF` ([Sibling.ref] null) into the vault: copied, checked, then deleted outside. An
     * `.SRT` is read first, so the flight stays known. Null when done, or what to tell the owner; then nothing changed.
     */
    fun moveIntoVault(c: Context, s: Sibling): String? {
        if (!allowed() || s.kind == Kind.COPY) return "Open the private area first."
        val folder = File(dir(c), UUID.randomUUID().toString().take(12))
        val copied = runCatching {
            check(folder.mkdirs())
            val part = File(folder, DATA)
            val n = c.contentResolver.openInputStream(s.uri)!!.use { i -> part.outputStream().use { o -> i.copyTo(o, 1 shl 16).also { o.fd.sync() } } }
            check(n > 0 && (s.size < 0 || n == s.size) && part.length() == n)
            // Written last: a folder without it is a copy that didn't finish.
            File(folder, INFO).writeText(JSONObject().put("name", s.name).put("size", n).toString())
            if (s.kind == Kind.SRT) runCatching { readFlight(c, part, s.video) }
        }.isSuccess
        if (!copied) { folder.deleteRecursively(); return "${s.name} couldn't be copied. Check the phone's free space and try again." }
        if (delete(c, s.uri)) return null
        folder.deleteRecursively()
        return NOT_REMOVED
    }

    private fun readFlight(c: Context, srt: File, v: VideoRef) {
        if (!DronePrefs.on(c) || FlightStore.header(c, v.key, true)?.source == FlightSource.SRT) return
        val fit = srt.inputStream().use { SrtParser.parse(it) }?.let { SrtParser.fit(it, v.durationMs) } ?: return
        FlightStore.save(c, v, Flight(FlightSource.SRT, fit))
    }

    /** 🗑 Deletes an `.SRT` or `.LRF` outside. Null when done, or what to tell the owner. */
    fun delete(c: Context, s: Sibling): String? =
        if (!allowed() || s.kind == Kind.COPY) "Open the private area first." else if (delete(c, s.uri)) null else NOT_REMOVED

    private const val NOT_REMOVED = "Android didn't let VB Player remove it. Pick the drone folder again in Settings, Drone videos, and try once more."

    /** For tests. */
    @Volatile internal var remover: (Context, Uri) -> Boolean = { c, u -> DocumentsContract.deleteDocument(c.contentResolver, u) }
    private fun delete(c: Context, u: Uri) = runCatching { remover(c, u) }.getOrDefault(false)

    /** The files moved into the vault (none under the decoy PIN). */
    fun kept(c: Context): List<Kept> = if (!allowed()) emptyList() else dir(c).listFiles().orEmpty().mapNotNull { f ->
        runCatching { JSONObject(File(f, INFO).readText()).let { Kept(f, it.getString("name"), it.getLong("size")) } }.getOrNull()
    }.sortedBy { it.name.lowercase() }

    /** 🔓 Puts a kept file back in the picked drone folder. Null when done, or what to tell the owner. */
    fun putBack(c: Context, k: Kept): String? {
        if (!allowed()) return "Open the private area first."
        val tree = DronePrefs.folder(c) ?: return "Pick the drone folder first: Settings, Drone videos."
        var made: Uri? = null
        val ok = runCatching {
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            made = DocumentsContract.createDocument(c.contentResolver, root, "application/octet-stream", k.name)
            val n = c.contentResolver.openOutputStream(made!!)!!.use { o -> File(k.folder, DATA).inputStream().use { it.copyTo(o) } }
            check(n == k.size)
        }.isSuccess
        if (!ok) { made?.let { delete(c, it) }; return "${k.name} couldn't be put back. It is still in the vault." }
        k.folder.deleteRecursively()
        return null
    }

    fun deleteKept(k: Kept): Boolean = allowed() && k.folder.deleteRecursively()

    /* ---------- the list, inside the private area ---------- */

    /** What the private area does with a copy in the gallery: its own ways to hide and to delete a video. */
    interface Actions {
        fun hide(copies: List<VideoRef>)
        fun delete(copies: List<VideoRef>)
    }

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-drone-siblings").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    /** What [offer] has shown since the app started, so it says a thing once. In memory only. */
    private val offered = HashSet<Uri>()

    const val TITLE = "🛩 Files left by hidden drone videos"
    const val NOTHING = "Nothing to do: no files of hidden drone videos were found outside the private area.\n\nVB Player looks for flight data and low-resolution copies in the folder picked in Settings, Drone videos, and for copies DJI Fly saved in the gallery."

    /** The list, from the private area's menu. The same under the decoy PIN as with nothing hidden: it says there's nothing. */
    fun show(a: Activity, actions: Actions) = load(a) { l, k -> dialog(a, actions, l, k) }

    /** Asked after videos were hidden: shows the list only when there is something new in it. */
    fun offer(a: Activity, actions: Actions) = load(a) { l, k ->
        val fresh = synchronized(offered) { l.count { offered.add(it.uri) } }
        if (fresh > 0) dialog(a, actions, l, k)
    }

    private fun load(a: Activity, then: (List<Sibling>, List<Kept>) -> Unit) {
        val app = a.applicationContext
        io.execute {
            val l = runCatching { list(app) }.getOrDefault(emptyList())
            val k = runCatching { kept(app) }.getOrDefault(emptyList())
            main.post { if (!a.isFinishing && !a.isDestroyed && Privacy.unlocked) { if (allowed()) then(l, k) else then(emptyList(), emptyList()) } }
        }
    }

    private fun dialog(a: Activity, actions: Actions, left: List<Sibling>, kept: List<Kept>) {
        lateinit var d: AlertDialog
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(8)) }
        fun note(s: String) = box.addView(a.text(s, 13f, R.color.muted), lp(MATCH, WRAP).apply { bottomMargin = a.dp(6) })
        fun buttons(vararg b: Triple<String, String, () -> Unit>) = box.addView(LinearLayout(a).apply {
            b.forEach { (label, tag, go) -> addView(a.pill(label) { d.dismiss(); go() }.named(tag), lp(WRAP, WRAP).apply { marginEnd = a.dp(6) }) }
        }, lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
        fun work(f: () -> String?) = io.execute {
            val said = runCatching(f).getOrElse { "That didn't work. Try again." }
            main.post {
                if (a.isFinishing || a.isDestroyed || !allowed()) return@post
                if (said != null) Toast.makeText(a, said, Toast.LENGTH_LONG).show()
                show(a, actions)
            }
        }
        if (left.isEmpty() && kept.isEmpty()) note(NOTHING)
        if (left.isNotEmpty()) note("Other apps, and photo apps that upload to the cloud, still see these.")
        left.forEachIndexed { i, s ->
            box.addView(a.text(s.name, 15f, R.color.text, bold = true))
            note(s.kind.label + (if (s.size > 0) ", ${Format.size(s.size)}" else "") + ". Goes with ${s.video.name}." +
                if (s.shared) " A video that isn't hidden has this name too: check which one it belongs to." else "")
            buttons(
                Triple("Move into the vault", "sibling:vault$i") { s.ref?.let { actions.hide(listOf(it)) } ?: work { moveIntoVault(a.applicationContext, s) } },
                Triple("Delete", "sibling:delete$i") { s.ref?.let { actions.delete(listOf(it)) } ?: sure(a, s.name) { work { delete(a.applicationContext, s) } } },
            )
        }
        if (kept.isNotEmpty()) box.addView(a.text("In the vault", 15f, R.color.text, bold = true), lp(MATCH, WRAP).apply { bottomMargin = a.dp(6) })
        kept.forEachIndexed { i, k ->
            note("${k.name}, ${Format.size(k.size)}")
            buttons(
                Triple("Put back", "sibling:back$i") { work { putBack(a.applicationContext, k) } },
                Triple("Delete", "sibling:drop$i") { sure(a, k.name) { work { deleteKept(k); null } } },
            )
        }
        d = AlertDialog.Builder(a).setTitle(TITLE).setView(ScrollView(a).apply { addView(box) }).setPositiveButton("Close", null).create()
        PrivacyDialogs.protect(d, a)
        d.show()
    }

    private fun sure(a: Activity, name: String, go: () -> Unit) {
        val d = AlertDialog.Builder(a).setTitle("Delete $name?").setMessage("It can't be undone.")
            .setPositiveButton("Delete") { _, _ -> go() }.setNegativeButton("Keep", null).create()
        PrivacyDialogs.protect(d, a)
        d.show()
    }

    internal fun awaitForTest() { io.submit {}.get() }

    internal fun resetForTest() {
        awaitForTest()
        gallery = { MediaRepo.load(it) }
        remover = { c, u -> DocumentsContract.deleteDocument(c.contentResolver, u) }
        synchronized(offered) { offered.clear() }
    }
}
