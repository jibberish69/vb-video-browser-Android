package app.videobrowser.player.drone

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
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
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs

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

    /**
     * One file left outside. [video]: the private video it goes with; [ref]: the copy itself, for [Kind.COPY];
     * [folder]: where in the picked folder. [proven]: it is as long as that video. Otherwise it only has the
     * name, and DJI starts its numbers again on each card, so it may be another flight's: it can be
     * moved, which can be undone, but not deleted. [shared]: a video that isn't hidden fits it as well.
     */
    data class Sibling(val kind: Kind, val name: String, val uri: Uri, val size: Long, val video: VideoRef, val ref: VideoRef? = null,
        val proven: Boolean = true, val shared: Boolean = false, val folder: String = "", internal val parent: String? = null)

    /** A file already moved into the vault, from the document folder [parent]. */
    class Kept(internal val folder: File, val name: String, val size: Long, val proven: Boolean = true, internal val parent: String? = null)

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
        val publicNamed = public.groupBy { DjiDetect.base(it.name) }
        val names = private.associateWith { DroneNames.of(c, it) }
        val named = HashMap<String, MutableList<VideoRef>>()
        for ((v, n) in names) n.mapTo(HashSet(), DjiDetect::base).forEach { named.getOrPut(it) { ArrayList() } += v }
        val out = ArrayList<Sibling>()
        for ((base, items) in DroneFiles.index(c).orEmpty()) {
            val mine = named[base] ?: continue
            for (i in items) sibling(c, i, mine, publicNamed[base].orEmpty())?.let { out += it }
        }
        for (v in private) {
            val name = names.getValue(v).firstNotNullOfOrNull(DjiDetect::name) ?: continue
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

    /** [i], which has the name of the private videos [mine] and of the [public] ones: whose it is, or null when it's none of theirs. */
    private fun sibling(c: Context, i: DroneFiles.Item, mine: List<VideoRef>, public: List<VideoRef>): Sibling? {
        val ms = DroneFiles.lengthOf(c, i)
        fun length(v: VideoRef) = maxOf(v.durationMs, Store.knownLength(v))
        fun fits(v: VideoRef) = ms != null && length(v) > 0 && (if (i.isSrt) SrtParser.fits(ms, length(v)) else abs(ms - length(v)) <= maxOf(length(v) / 100, 1_000))
        /** Its length or the file's isn't known. */
        fun open(v: VideoRef) = ms == null || length(v) <= 0
        val own = mine.filter(::fits).minByOrNull { abs(ms!! - length(it)) }
        val v = own ?: mine.firstOrNull(::open) ?: return null
        val shared = public.any { fits(it) || open(it) }
        return Sibling(if (i.isSrt) Kind.SRT else Kind.LRF, i.name, i.uri, i.size, v, proven = own != null && !shared, shared = shared, folder = i.folder, parent = i.parent)
    }

    private fun recordedMs(c: Context, v: VideoRef): Long? = DroneFiles.open(c, v)?.use { Mp4Boxes.read(it).createdMs.takeIf { t -> t > 0 } }

    /* ---------- moving and deleting ---------- */

    private fun dir(c: Context) = File(VideoFiles.privateDir(c), "drone-files")
    private const val DATA = "data"
    private const val INFO = "info.json"

    /**
     * 🔒 Moves an `.SRT` or `.LRF` ([Sibling.ref] null) into the vault: copied, on the phone's disk, then deleted
     * outside. An `.SRT` is read first, so the flight stays known. Null when done, or what to tell the owner. The
     * vault's copy only goes again when the file outside is seen to be whole still.
     */
    fun moveIntoVault(c: Context, s: Sibling): String? {
        if (!allowed() || s.kind == Kind.COPY) return "Open the private area first."
        // (A copy that never finished: the file outside wasn't touched.)
        dir(c).listFiles()?.forEach { if (!File(it, INFO).exists()) it.deleteRecursively() }
        val folder = File(dir(c), UUID.randomUUID().toString().take(12))
        var sha = ByteArray(0)
        var size = 0L
        val copied = runCatching {
            check(folder.mkdirs())
            val part = File(folder, DATA)
            val d = MessageDigest.getInstance("SHA-256")
            val n = DroneFiles.stream(c, s.uri)!!.use { i -> part.outputStream().use { o -> DigestInputStream(i, d).copyTo(o, 1 shl 16).also { o.fd.sync() } } }
            check(n > 0 && (s.size < 0 || n == s.size) && part.length() == n)
            sha = d.digest(); size = n
            // Written last: a folder without it is a copy that didn't finish.
            val info = JSONObject().put("name", s.name).put("size", n).put("proven", s.proven).put("parent", s.parent)
            File(folder, INFO).outputStream().use { it.write(info.toString().toByteArray()); it.fd.sync() }
            for (f in listOf(folder, dir(c))) syncFolder(f)
            if (s.kind == Kind.SRT && s.proven) runCatching { readFlight(c, part, s.video) }
        }.isSuccess
        if (!copied) { folder.deleteRecursively(); return "${s.name} couldn't be copied. Check the phone's free space and try again." }
        if (delete(c, s.uri)) return null
        return when (outside(c, s.uri, size, sha)) {
            Outside.WHOLE -> { folder.deleteRecursively(); NOT_REMOVED }
            // It did remove it, whatever it said.
            Outside.GONE -> null
            Outside.UNSURE -> "${s.name} is in the vault, but Android didn't say whether the one outside is gone. Check the drone folder."
        }
    }

    private enum class Outside { WHOLE, GONE, UNSURE }

    /** Whether the file at [u] is still the [size] bytes that were copied. */
    private fun outside(c: Context, u: Uri, size: Long, sha: ByteArray): Outside = try {
        val d = MessageDigest.getInstance("SHA-256")
        val n = DroneFiles.stream(c, u)!!.use { i -> val b = ByteArray(1 shl 16); var n = 0L; while (true) { val r = i.read(b); if (r < 0) break; d.update(b, 0, r); n += r }; n }
        if (n == size && d.digest().contentEquals(sha)) Outside.WHOLE else Outside.UNSURE
    } catch (_: java.io.FileNotFoundException) { Outside.GONE } catch (_: Exception) { Outside.UNSURE }

    /** A new file's name is on the disk too, not only what's in it. */
    private fun syncFolder(f: File) {
        runCatching { Os.open(f.path, OsConstants.O_RDONLY, 0).let { d -> try { Os.fsync(d) } finally { Os.close(d) } } }
    }

    private fun readFlight(c: Context, srt: File, v: VideoRef) {
        if (!DronePrefs.on(c) || FlightStore.header(c, v.key, true)?.source == FlightSource.SRT) return
        val fit = srt.inputStream().use { SrtParser.parse(it) }?.let { SrtParser.fit(it, v.durationMs) } ?: return
        FlightStore.save(c, v, Flight(FlightSource.SRT, fit))
    }

    /** 🗑 Deletes an `.SRT` or `.LRF` outside, one that is [Sibling.proven] only. Null when done, or what to tell the owner. */
    fun delete(c: Context, s: Sibling): String? =
        if (!allowed() || s.kind == Kind.COPY) "Open the private area first."
        else if (!s.proven) "${s.name} may be another flight's, so it isn't deleted." else if (delete(c, s.uri)) null else NOT_REMOVED

    private const val NOT_REMOVED = "Android didn't let VB Player remove it. Pick the drone folder again in Settings, Drone videos, and try once more."

    /** For tests. */
    @Volatile internal var remover: (Context, Uri) -> Boolean = { c, u -> DocumentsContract.deleteDocument(c.contentResolver, u) }
    private fun delete(c: Context, u: Uri) = runCatching { remover(c, u) }.getOrDefault(false)

    /** The files moved into the vault (none under the decoy PIN). */
    fun kept(c: Context): List<Kept> = if (!allowed()) emptyList() else dir(c).listFiles().orEmpty().mapNotNull { f ->
        runCatching { JSONObject(File(f, INFO).readText()).let { Kept(f, it.getString("name"), it.getLong("size"), it.optBoolean("proven", true), it.optString("parent").ifEmpty { null }) } }.getOrNull()
    }.sortedBy { it.name.lowercase() }

    /** 🔓 Puts a kept file back where it was, or else in the picked drone folder. Null when done, or what to tell the owner. */
    fun putBack(c: Context, k: Kept): String? {
        if (!allowed()) return "Open the private area first."
        val tree = DronePrefs.folder(c) ?: return "Pick the drone folder first: Settings, Drone videos."
        var made: Uri? = null
        val ok = runCatching {
            made = listOfNotNull(k.parent, DocumentsContract.getTreeDocumentId(tree)).firstNotNullOfOrNull { id ->
                runCatching { DocumentsContract.createDocument(c.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, id), "application/octet-stream", k.name) }.getOrNull()
            }
            val d = MessageDigest.getInstance("SHA-256")
            val n = c.contentResolver.openOutputStream(made!!)!!.use { o -> DigestInputStream(File(k.folder, DATA).inputStream(), d).use { it.copyTo(o) } }
            check(n == k.size && outside(c, made!!, n, d.digest()) == Outside.WHOLE)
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
            note(s.kind.label + (if (s.size > 0) ", ${Format.size(s.size)}" else "") + (if (s.proven) ". Goes with ${s.video.name}." else ". May go with ${s.video.name}.") +
                (if (s.folder.isNotEmpty()) " In ${s.folder}." else "") +
                (if (s.shared) " A video that isn't hidden has this name too, so it may be that one's." else if (!s.proven) " It has the same name, but it couldn't be checked that it's the same flight." else "") +
                if (!s.proven) " It can be put back from the vault." else "")
            buttons(*listOfNotNull(
                Triple("Move into the vault", "sibling:vault$i") { s.ref?.let { actions.hide(listOf(it)) } ?: work { moveIntoVault(a.applicationContext, s) } },
                if (!s.proven) null else Triple("Delete", "sibling:delete$i") { s.ref?.let { actions.delete(listOf(it)) } ?: sure(a, s.name) { work { delete(a.applicationContext, s) } } },
            ).toTypedArray())
        }
        if (kept.isNotEmpty()) box.addView(a.text("In the vault", 15f, R.color.text, bold = true), lp(MATCH, WRAP).apply { bottomMargin = a.dp(6) })
        kept.forEachIndexed { i, k ->
            note("${k.name}, ${Format.size(k.size)}")
            buttons(
                Triple("Put back", "sibling:back$i") { work { putBack(a.applicationContext, k) } },
                Triple("Delete", "sibling:drop$i") { sure(a, k.name, if (k.proven) "" else "It may be another flight's, and this may be the only copy. ") { work { deleteKept(k); null } } },
            )
        }
        d = AlertDialog.Builder(a).setTitle(TITLE).setView(ScrollView(a).apply { addView(box) }).setPositiveButton("Close", null).create()
        PrivacyDialogs.protect(d, a)
        d.show()
    }

    private fun sure(a: Activity, name: String, why: String = "", go: () -> Unit) {
        val d = AlertDialog.Builder(a).setTitle("Delete $name?").setMessage(why + "It can't be undone.")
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
