package app.videobrowser.player.offload

import android.Manifest
import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.DeskRig
import app.videobrowser.player.TransferPc
import app.videobrowser.player.backup.BackupKeys
import app.videobrowser.player.backup.BackupRig
import app.videobrowser.player.data.MediaOpener
import app.videobrowser.player.data.PrivacyShift
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.KeepCheck
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskUpload
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 📱 The phone's gallery with real files in it: Recently deleted, entries still being written, and Android's own numbers for changes. */
class GalleryFake : ContentProvider() {
    class Item(val id: Long, var name: String, var path: String, var date: Long, var taken: Long, var gen: Long, var trashed: Boolean = false, var pending: Boolean = false)

    companion object {
        val items = ConcurrentHashMap<Long, Item>()
        lateinit var dir: File
        var gen = 1L
        var version = "v1"
        /** Android asks the owner before a video of another app is changed. */
        @Volatile var asks = false
        /** Android's index doesn't answer. */
        @Volatile var down = false
        /** Runs when a file is about to go: into Recently deleted, or for good. */
        @Volatile var atGo: (Item) -> Unit = {}
        /** Changes are taken and nothing comes of them. */
        @Volatile var deaf = false
        val requests = CopyOnWriteArrayList<Bundle>()
        fun file(id: Long) = File(dir, "$id.mp4")

        fun reset(c: Context) {
            dir = File(c.cacheDir, "gallery").apply { deleteRecursively(); mkdirs() }
            items.clear(); gen = 1; version = "v1"; asks = false; down = false; atGo = {}; deaf = false; requests.clear()
        }

        fun add(id: Long, name: String, bytes: ByteArray, path: String = "DCIM/Camera/"): VideoRef {
            file(id).writeBytes(bytes)
            items[id] = Item(id, name, path, 1_760_000_000, 1_750_000_000_000, ++gen)
            return VideoRef("content://media/external/video/media/$id", name, bytes.size.toLong(), 60_000, 1920, 1080, path.trimEnd('/').substringAfterLast('/'), 1_760_000_000_000, id)
        }

        /** Other bytes in the same file. [quiet]: with the date it had, as an app can set it. */
        fun change(id: Long, bytes: ByteArray, quiet: Boolean = false) { file(id).writeBytes(bytes); items.getValue(id).let { it.gen = ++gen; if (!quiet) it.date += 60 } }
        fun trash(id: Long) { items.getValue(id).let { it.trashed = true; it.gen = ++gen } }
        fun untrash(id: Long) { items.getValue(id).let { it.trashed = false; it.gen = ++gen } }
        fun delete(id: Long) { items.remove(id); file(id).delete() }
        fun there(r: VideoRef) = items[r.mediaId]?.let { !it.trashed && !it.pending && file(it.id).isFile } == true
        fun trashed(r: VideoRef) = items[r.mediaId]?.trashed == true
    }

    private fun one(u: Uri) = u.lastPathSegment?.toLongOrNull()
    override fun onCreate() = true
    override fun getType(uri: Uri) = "video/mp4"
    override fun query(uri: Uri, p: Array<out String>?, args: Bundle?, cancel: CancellationSignal?): Cursor {
        if (down) throw IllegalStateException("busy")
        val cols = p ?: arrayOf("_id")
        val t = args?.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) ?: 0
        return MatrixCursor(cols).apply {
            for (i in items.values.sortedBy { it.id }) {
                if (one(uri)?.let { it != i.id } == true) continue
                if (i.trashed && t != MediaStore.MATCH_INCLUDE && t != MediaStore.MATCH_ONLY || !i.trashed && t == MediaStore.MATCH_ONLY) continue
                if (i.pending && args?.getInt(MediaStore.QUERY_ARG_MATCH_PENDING) != MediaStore.MATCH_INCLUDE) continue
                addRow(cols.map { when (it) {
                    "_id" -> i.id; "_display_name" -> i.name; "bucket_display_name" -> i.path.trimEnd('/').substringAfterLast('/'); "duration" -> 60_000L; "width" -> 1920; "height" -> 1080
                    "_size" -> file(i.id).length(); "date_modified" -> i.date; "datetaken" -> i.taken; "mime_type" -> "video/mp4"; "relative_path" -> i.path; "_data" -> file(i.id).path
                    "is_trashed" -> if (i.trashed) 1 else 0; "is_pending" -> if (i.pending) 1 else 0; "generation_modified" -> i.gen; "orientation" -> 0; "date_expires" -> i.date + 1
                    else -> null
                } }.toTypedArray())
            }
        }
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor = query(uri, p, null as Bundle?, null)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val i = items[one(uri)] ?: throw java.io.FileNotFoundException()
        return ParcelFileDescriptor.open(file(i.id), if ("w" in mode) ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE else ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor {
        if (!mimeTypeFilter.startsWith("image/")) return openAssetFile(uri, "r")!!
        val f = File(dir, "thumb.png")
        synchronized(items) { if (!f.exists()) f.outputStream().use { Bitmap.createBitmap(384, 216, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 90, it) } }
        return AssetFileDescriptor(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY), 0, f.length())
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = when (method) {
        "get_version" -> Bundle().apply { putString(Intent.EXTRA_TEXT, version) }
        "create_trash_request" -> { requests += extras!!; Bundle().apply { putParcelable("result", PendingIntent.getActivity(context, 1, Intent("ask"), PendingIntent.FLAG_IMMUTABLE)) } }
        else -> null
    }
    override fun insert(uri: Uri, v: ContentValues?): Uri {
        val id = 900L + items.size
        items[id] = Item(id, v!!.getAsString("_display_name"), v.getAsString("relative_path"), 1_770_000_000, v.getAsLong("datetaken") ?: 0, ++gen, pending = v.getAsInteger("is_pending") == 1)
        file(id).createNewFile()
        return Uri.parse("content://media/external_primary/video/media/$id")
    }
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int {
        val i = items[one(uri)] ?: return 0
        v?.getAsInteger("is_trashed")?.let { if (asks) throw SecurityException("ask"); if (it == 1) atGo(i); if (!deaf) { i.trashed = it == 1; i.gen = ++gen } }
        v?.getAsInteger("is_pending")?.let { i.pending = it == 1; i.gen = ++gen }
        return 1
    }
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int {
        if (asks) throw SecurityException("ask")
        val i = items[one(uri)] ?: return 0
        atGo(i)
        if (!deaf) delete(i.id)
        return 1
    }
}

/** A phone with real files and a store PC over real TLS. Its two clocks can be moved. */
class OffloadRig(dir: File, comeMs: Long = 8_000, idleMs: Long = 4_000) {
    val c: Context = ApplicationProvider.getApplicationContext()
    /** Added to the clock that can't be set. */
    @Volatile var skip = 0L
    val events: DeskEvents = DeskEvents(clock = { System.nanoTime() / 1_000_000 + skip }).apply { waitMs = 200 }
    val sealed = DeskSealed(events)
    val upload = DeskUpload(events)
    @Volatile var wall = 1_800_000_000_000L
    @Volatile var store: DeskIdentity? = null
    lateinit var rig: DeskRig
    private val come = comeMs
    private val idle = idleMs
    /** How long the PC is given to read a file it is to delete. */
    @Volatile var reads = 0L
    var hub = make()
    private val routes: OffloadRoutes

    private fun make() = OffloadHub(c, events, sealed, upload, pc = { store?.let { rig.pairing.byFingerprint(it.fingerprintHex) } }, index = OffloadIndex(OffloadIndex.file(c)),
        wall = { wall }, mono = { System.nanoTime() / 1_000_000 + skip }, comeMs = come, idleMs = idle, tickMs = 10, readMs = { reads }).apply {
        others = { rig.pairing.devices() }
        OffloadHub.installForTest(this)
    }

    init {
        routes = OffloadRoutes { hub }
        rig = DeskRig(dir, listOf(events, upload) + sealed.routes + routes.all)
        events.attach(rig.scopes)
        store = rig.desktop
        rig.conn().close()
        OffloadGuard.clock = { System.nanoTime() / 1_000_000 + skip }
        OffloadHub.wire(c)
        OffloadLink.windows = { AutoCloseable {} }; OffloadLink.waitMs = 3_000; OffloadLink.lingerMs = 50
        OffloadTask.hub = { hub }
    }

    val d: DeskPairing.Device get() = rig.device()
    fun entry(r: VideoRef) = hub.index.of(r)
    fun state(r: VideoRef) = entry(r)?.state

    /** VB Player is closed and opened again: nothing in memory is left. */
    fun restart(): OffloadHub {
        hub.awaitForTest()
        val was = hub
        hub = OffloadHub(c, events, sealed, upload, was.pc, OffloadIndex(OffloadIndex.file(c)), { wall }, was.mono, come, idle, 10).apply { others = { rig.pairing.devices() } }
        OffloadHub.installForTest(hub)
        sealed.withdrawAll(d.id)
        return hub
    }

    fun stop() {
        rig.stop()
        OffloadHub.installForTest(null)
        OffloadTask.hub = OffloadHub::get
        OffloadLink.resetForTest()
        StoredRepo.index = StoredRepo.Index { false }
        MediaOpener.resetForTest()
        KeepCheck.resetForTest(); OffloadFiles.resetForTest(); OffloadNow.resetForTest()
        PrivacyShift.resetForTest(); OffloadGuard.resetForTest(c); OffloadInUse.resetForTest(ApplicationProvider.getApplicationContext())
        BackupRig.clean(c)
    }

    companion object {
        fun fresh(c: Context) {
            BackupRig.fresh(c)
            PrivacyShift.resetForTest()
            c.getSharedPreferences("offload", 0).edit().clear().commit()
            GalleryFake.reset(c); OffloadGuard.resetForTest(c)
            Robolectric.setupContentProvider(GalleryFake::class.java, "media")
            shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_EXTERNAL_STORAGE)
            OffloadInUse.resetForTest(ApplicationProvider.getApplicationContext()); OffloadInUse.start(ApplicationProvider.getApplicationContext())
        }
        fun bytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }
        fun idle() { shadowOf(Looper.getMainLooper()).idle() }
        const val BIG = 2_600_000
    }
}

/** 🖥 An honest store PC, as docs/DESK.md §8.23 and the rules agreed after it say; what it says can be bent. */
class OffloadPc(val r: OffloadRig, val id: DeskIdentity = r.rig.desktop) {
    private val pc = TransferPc(r.rig, id)
    val disk: MutableMap<String, ByteArray> = ConcurrentHashMap()
    val deleted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val forgotten: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Says this of a video instead of what is so. */
    val says: MutableMap<String, String> = ConcurrentHashMap()
    /** Every event as it came, and every plan. */
    val seen = CopyOnWriteArrayList<JSONObject>()
    val plans = CopyOnWriteArrayList<JSONObject>()
    val problems = CopyOnWriteArrayList<Throwable>()
    @Volatile var epoch = "e1"
    @Volatile var seq = 0L
    @Volatile var full = false
    /** Doesn't take videos, answer challenges, send its list, or delete. */
    @Volatile var takes = true; @Volatile var answers = true; @Volatile var lists = true; @Volatile var deletes = true
    /** What its disk makes of a video it takes; after it said that it has it ([later]). */
    @Volatile var rot: (ByteArray) -> ByteArray = { it }
    @Volatile var later: (String) -> Unit = {}
    /** How a fetch fails, if it does. */
    @Volatile var fetchError: String? = null
    private var expect: Set<String> = emptySet()
    @Volatile private var going = true
    private val lane = java.util.concurrent.LinkedBlockingQueue<Int>()
    private val threads = listOf(
        Thread { while (going) { val es = try { pc.events() } catch (_: Exception) { if (going) Thread.sleep(30); emptyList() }; es.forEach { e -> seen += e; runCatching { on(e) }.onFailure { if (going) problems += it } } } },
        Thread { while (going) { lane.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue; lane.clear(); runCatching { window() }.onFailure { if (going) problems += it } } },
    )
    fun start() = apply { threads.forEach { it.isDaemon = true; it.start() }; until { r.events.online(r.rig.device(id).id) } }
    fun stop() { going = false; threads.forEach { it.join(3_000) } }
    fun types() = seen.map { it.getString("type") }

    fun post(path: String, o: JSONObject) = r.rig.conn(id).use { it.request("POST", path, mapOf("Content-Type" to "application/json"), o.toString().toByteArray()) }
    fun get(path: String, h: Map<String, String> = emptyMap()) = r.rig.conn(id).use { it.request("GET", path, h) }
    private fun DeskRig.Conn.use(f: (DeskRig.Conn) -> DeskRig.Response): DeskRig.Response = try { f(this) } finally { close() }

    private fun on(e: JSONObject) {
        val b = e.getJSONObject("body")
        when (e.getString("type")) {
            "offload.due" -> lane += 1
            "verify" -> if (answers) post("/v1/verify/${b.getString("reqId")}", pc.answer(b, disk[b.getString("fileId")] ?: ByteArray(0)))
            "fetch" -> {
                val f = disk[b.getString("fileId")]?.takeIf { fetchError == null }
                if (f == null) r.rig.conn(id).request("POST", "/v1/put/${b.getString("reqId")}", mapOf("X-VB-Error" to (fetchError ?: "missing")), ByteArray(0))
                else pc.put(b.getString("reqId"), f.copyOfRange(b.getLong("start").toInt(), minOf(f.size, b.getLong("end").toInt() + 1)), f.size.toLong())
            }
            "store.delete" -> if (deletes) {
                val x = b.getString("fileId")
                val f = disk[x]
                if (says[x] in setOf("away", "unknown", "elsewhere") || x in deleted) Unit
                else if (f == null) forgotten += x
                else if (TransferPc.listHash(f) == b.getString("sha256")) { disk.remove(x); deleted += x }
                inventory()
            }
            "store.forget" -> { val x = b.getString("fileId"); if (x !in disk || says[x] in setOf("away", "unknown", "elsewhere")) { forgotten += x; expect = expect - x }; inventory() }
        }
    }

    private fun window() {
        val a = get("/v1/offload/plan")
        if (a.code != 200) return
        val p = a.json
        plans += p
        fun l(k: String) = p.getJSONArray(k).let { x -> List(x.length()) { i -> x.getString(i) } }
        expect = l("expect").toSet(); deleted -= l("ackDeleted").toSet(); forgotten -= l("ackForgotten").toSet()
        inventory()
        val items = p.getJSONArray("items")
        if (takes) for (i in 0 until items.length()) items.getJSONObject(i).let { x ->
            val f = x.getString("fileId")
            if (full) { post("/v1/stored", JSONObject().put("store", "offload").put("fileId", f).put("error", "pc_full")); return@let }
            if (f !in disk) { val g = get("/v1/offload/file/$f"); if (g.code != 200) return@let; disk[f] = rot(g.body) }
            post("/v1/stored", JSONObject().put("store", "offload").put("fileId", f).put("size", x.getLong("size")).put("sha256", x.getString("sha256")))
            later(f)
            inventory()
        }
    }

    fun list(): JSONObject = synchronized(this) {
        val files = JSONArray()
        for ((k, b) in disk) files.put(JSONObject().put("fileId", k).put("state", says[k] ?: "ok").put("size", b.size).put("sha256", TransferPc.listHash(b)).put("checkedAt", 5L))
        for (k in expect + says.keys) if (k !in disk && k !in deleted) files.put(JSONObject().put("fileId", k).put("state", says[k] ?: "missing"))
        JSONObject().put("epoch", epoch).put("seq", ++seq).put("folder", true).put("files", files).put("deleted", JSONArray(deleted.toList())).put("forgotten", JSONArray(forgotten.toList()))
    }
    fun inventory(o: JSONObject = list()): Int = if (!lists) 0 else synchronized(this) { post("/v1/offload/inventory", o).code }

    companion object {
        fun until(ms: Long = 10_000, f: () -> Boolean) { val t = System.nanoTime() + ms * 1_000_000; while (!f()) { check(System.nanoTime() < t) { "it didn't come" }; Thread.sleep(10) } }
    }
}
