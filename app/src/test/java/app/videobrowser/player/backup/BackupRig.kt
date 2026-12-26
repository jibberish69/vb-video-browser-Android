package app.videobrowser.player.backup

import android.content.Context
import android.net.Uri
import app.videobrowser.player.DeskRig
import app.videobrowser.player.TransferPc
import app.videobrowser.player.data.DerivedKey
import app.videobrowser.player.data.DecoyMemory
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskIdentity
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskSealed
import app.videobrowser.player.desk.DeskUpload
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.core.PackMath
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A phone with the backups running over real TLS, 4 MiB segments, and its keys in the clear (no Keystore here). */
class BackupRig(val ctx: Context, dir: File, val segment: Long = 4 * MIB, batch: Int = 2, comeMs: Long = 60_000, idleMs: Long = 120_000) {
    val events = DeskEvents().apply { waitMs = 300 }
    val sealed = DeskSealed(events)
    val upload = DeskUpload(events)
    @Volatile var wall = 1_765_800_000_000L
    /** The store PC (null: none picked). */
    @Volatile var store: DeskIdentity? = null
    lateinit var rig: DeskRig
    val hub: BackupHub = BackupHub(ctx, events, sealed, upload, pc = { store?.let { rig.pairing.byFingerprint(it.fingerprintHex) } },
        segment = segment, batch = batch, wall = { wall }, comeMs = comeMs, idleMs = idleMs, tickMs = 10)
    init {
        rig = DeskRig(dir, listOf(events, upload) + sealed.routes + BackupRoutes(hub).all)
        events.attach(rig.scopes)
        store = rig.desktop
        rig.conn().close()
        BackupTask.hub = { hub }
    }
    val device: DeskPairing.Device get() = rig.device()
    val index: BackupIndex get() = BackupIndex.get(ctx, device.fp)
    fun stop() = rig.stop()

    companion object {
        const val MIB = 1L shl 20

        private val plain = object : VaultKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.reversedArray()
            override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
        }
        private val dkPlain = object : DerivedKey.Wrap {
            override fun wrap(plain: ByteArray) = plain.reversedArray()
            override fun unwrap(wrapped: ByteArray) = wrapped.reversedArray()
        }

        fun fresh(ctx: Context) {
            Prefs.init(ctx)
            VaultKey.wrap = plain
            BackupKeys.resetForTest(); BackupKeys.wrap = plain
            DerivedKey.resetForTest(); DerivedKey.wrap = dkPlain
            ctx.noBackupFilesDir.deleteRecursively(); ctx.noBackupFilesDir.mkdirs()
            app.videobrowser.player.edits.VideoFiles.privateDir(ctx).deleteRecursively()
            for (p in listOf("pcvault", "night", "store_pc")) ctx.getSharedPreferences(p, 0).edit().clear().commit()
            BackupStatus.resetForTest(ctx)
            BackupIndex.resetForTest(); BackupRestore.resetForTest(); BackupNow.resetForTest()
            File(ctx.filesDir, "videos.json").delete()
            Store.resetForTest(); Store.init(ctx)
            Privacy.resetForTest(); DecoyMemory.clear()
        }

        fun clean(ctx: Context) {
            fresh(ctx)
            BackupTask.hub = BackupHub::get
            BackupKeys.resetForTest(); DerivedKey.resetForTest(); DerivedKey.wrap = DerivedKey.Keystore; VaultKey.wrap = VaultKey.Keystore
        }

        val K = ByteArray(32) { (it * 5 + 1).toByte() }

        /** The vault key on the phone, its backup checked, and the private area included. */
        fun include(ctx: Context, key: ByteArray = K) {
            check(VaultKey.set(ctx, key)); VaultKey.recordVerified(ctx); BackupStatus.setIncluded(ctx, true)
        }

        /** A private video of [n] bytes on the phone. */
        fun video(ctx: Context, name: String, n: Int, seed: Long = name.hashCode().toLong(), private: Boolean = true): VideoRef {
            val f = File(File(ctx.filesDir, "hidden").apply { mkdirs() }, name)
            f.writeBytes(ByteArray(n).also { Random(seed).nextBytes(it) })
            f.setLastModified(1_700_000_000_000L)
            val r = VideoRef(Uri.fromFile(f).toString(), name, n.toLong(), 60_000, 1920, 1080, "hidden", f.lastModified())
            if (private) Store.setPrivate(listOf(r), true) else Store.touch(r)
            return r
        }
        fun file(r: VideoRef) = File(Uri.parse(r.uri).path!!)
    }
}

/**
 * 🖥 An honest store PC over a [BackupRig]: takes `backup.due` as VB Desk does (the public part and
 * its commit, then the chain's segments and theirs), answers `verify`, `fetch` and `backup.list`,
 * on threads of its own. [disk] is what it holds, by id.
 */
class BackupPc(val r: BackupRig, val id: DeskIdentity = r.rig.desktop, val disk: MutableMap<String, ByteArray> = ConcurrentHashMap()) {
    private val pc = TransferPc(r.rig, id)
    class Set(val setId: String, val created: Long, val records: JSONObject, val sealedId: String)
    /** Committed sets, newest first; the chains committed, in order. */
    val sets = CopyOnWriteArrayList<Set>()
    val chains = CopyOnWriteArrayList<Pair<String, List<String>>>()
    val plans = CopyOnWriteArrayList<JSONObject>()
    /** Ids in the order they were fetched from `/sealed`. */
    val pulled = CopyOnWriteArrayList<String>()
    /** Every event as it came. */
    val seen = CopyOnWriteArrayList<JSONObject>()
    @Volatile var full = false
    /** How many segments its disk takes. */
    @Volatile var room = Int.MAX_VALUE
    /** Keeps only this many sets, and the segments they and the last chain need, as VB Desk does (0: everything stays). */
    @Volatile var keeps = 0
    private val segIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val needs = ConcurrentHashMap<String, List<String>>()
    /** What it did, in order: what it asked for (by kind and size) and each commit. Its events are in [seen]. */
    val log = CopyOnWriteArrayList<String>()

    private fun gc() {
        if (keeps == 0) return
        while (sets.size > keeps) sets.removeAt(sets.size - 1)
        val kept = chains.lastOrNull()?.second.orEmpty() + sets.flatMap { needs[it.setId].orEmpty() }
        for (s in segIds.toList()) if (s !in kept) { segIds -= s; disk.remove(s) }
    }
    /** Runs before a segment is pulled (the n-th asked for): false ends the window there. */
    @Volatile var before: (n: Int, seg: String) -> Boolean = { _, _ -> true }
    /** What the disk makes of a file it was given. */
    @Volatile var rot: (id: String, b: ByteArray) -> ByteArray = { _, b -> b }
    /** Another phone's backups it lets this one read. */
    @Volatile var adopted: Pair<String, BackupPc>? = null
    @Volatile private var going = true
    private val asked = java.util.concurrent.atomic.AtomicInteger()
    private val lane = java.util.concurrent.LinkedBlockingQueue<String>()
    private val threads = listOf(
        Thread { while (going) { val es = try { pc.events() } catch (_: Exception) { if (going) Thread.sleep(50); emptyList() }; es.forEach { e -> seen += e; runCatching { on(e) }.onFailure { if (going) problems += it } } } },
        Thread { while (going) { val s = lane.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue; busy = true; runCatching { due(s) }.onFailure { if (going) problems += it }; busy = false } },
    )
    val problems = CopyOnWriteArrayList<Throwable>()
    @Volatile private var busy = false
    /** Requests that failed on a connection kept open, and were made again on a new one. */
    val retried = CopyOnWriteArrayList<String>()

    /** Waits until it has done with every plan it was told of. */
    fun settle() = apply { while (lane.isNotEmpty() || busy) Thread.sleep(5); Thread.sleep(60); while (lane.isNotEmpty() || busy) Thread.sleep(5) }

    fun start() = apply { threads.forEach { it.isDaemon = true; it.start() } }
    fun stop() { going = false; threads.forEach { it.join(3_000) } }

    private val conns = ThreadLocal<DeskRig.Conn>()
    /** One request on this thread's own connection (opened again when the server closed it), as VB Desk keeps its own. */
    fun request(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null): DeskRig.Response {
        conns.get()?.let { c -> runCatching { return c.request(method, path, headers, body) }.onFailure { retried += "$method $path $it" }; c.close() }
        return r.rig.conn(id).also { conns.set(it) }.request(method, path, headers, body)
    }
    private fun stored(id: String, b: ByteArray) = post("/v1/stored", JSONObject().put("store", "backup").put("fileId", id).put("size", b.size).put("sha256", TransferPc.listHash(b))).code == 200

    private fun on(e: JSONObject) {
        val b = e.getJSONObject("body")
        when (e.getString("type")) {
            "backup.due" -> lane += b.getString("setId")
            "backup.list" -> inventory()
            "verify" -> check(post("/v1/verify/${b.getString("reqId")}", pc.answer(b, held(b.getString("fileId")) ?: ByteArray(0))).code in setOf(204, 409)) { "verify" }
            "fetch" -> {
                val f = held(b.getString("fileId"))
                if (f == null) request("POST", "/v1/put/${b.getString("reqId")}", mapOf("X-VB-Error" to "missing"), ByteArray(0))
                else { val a = b.getLong("start").toInt(); request("POST", "/v1/put/${b.getString("reqId")}", mapOf("X-VB-Total" to "${f.size}"), f.copyOfRange(a, minOf(f.size, b.getLong("end").toInt() + 1))) }
            }
        }
    }

    private fun held(id: String) = disk[id] ?: adopted?.second?.disk?.get(id)

    private fun pull(path: String, id: String, seg: Boolean = false): Boolean {
        disk[id]?.let { return stored(id, it) }
        if (full || seg && segIds.size >= room) { post("/v1/stored", JSONObject().put("store", "backup").put("fileId", id).put("error", "pc_full")); return false }
        repeat(3) {
            val a = request("GET", path)
            if (a.code != 200) return false
            if (a.body.size != a.headers["content-length"]!!.toInt()) return false
            pulled += id
            log += "${if (seg) "segment" else path.substringBefore('?').substringBeforeLast('/')} ${a.body.size}"
            if (seg) segIds += id
            disk[id] = rot(id, a.body)
            if (stored(id, disk.getValue(id))) return true
            disk.remove(id)
        }
        return false
    }

    fun post(path: String, o: JSONObject) = request("POST", path, mapOf("Content-Type" to "application/json"), o.toString().toByteArray())

    private fun commit(o: JSONObject): Boolean {
        val until = System.nanoTime() + 60_000_000_000
        while (going && System.nanoTime() < until) {
            when (post("/v1/backup/commit", o).code) { 200 -> { log += "commit ${o.getString("part")}"; return true } 409 -> Thread.sleep(20); else -> return false }
        }
        return false
    }

    private fun due(setId: String) {
        val a = request("GET", "/v1/backup/plan?setId=$setId")
        if (a.code != 200) return
        val p = a.json
        plans += p
        log += "plan ${p.keys().asSequence().toList()}"
        if (sets.none { it.setId == setId }) {
            val s = p.getJSONObject("sealedRecords"); val rec = p.getJSONObject("records")
            if (pull("/v1/sealed/${s.getString("fileId")}?store=backup", s.getString("fileId")) &&
                pull("/v1/backup/records?setId=$setId", rec.getString("fileId")) &&
                commit(JSONObject().put("setId", setId).put("part", "public"))) {
                sets.add(0, Set(setId, p.getLong("created"), rec, s.getString("fileId")))
                needs[setId] = chains.lastOrNull()?.second.orEmpty()
                gc()
                inventory()
            }
        }
        val c = p.optJSONObject("chain") ?: return
        val segs = c.getJSONArray("segments").let { x -> List(x.length()) { x.getJSONObject(it) } }
        for (s in segs) {
            val seg = s.getString("segId")
            if (s.getBoolean("reuse") && seg in disk) continue
            if (!before(asked.incrementAndGet(), seg)) return
            if (!pull("/v1/sealed/$seg?store=backup", seg, seg = true)) return
        }
        if (commit(JSONObject().put("setId", setId).put("part", "private").put("chainId", c.getString("chainId")))) {
            chains += c.getString("chainId") to segs.map { it.getString("segId") }
            gc()
            inventory()
        }
    }

    fun list(): JSONObject = JSONObject().put("sets", JSONArray().apply {
        sets.forEach { s -> put(JSONObject().put("setId", s.setId).put("created", s.created).put("records", s.records).put("sealedRecords", s.sealedId)) }
    }).put("freeBytes", 512_000_000_000)

    fun inventory() {
        check(post("/v1/backup/inventory", list()).code == 204)
        adopted?.let { (label, o) -> check(post("/v1/backup/inventory", o.list().put("adopted", JSONObject().put("label", label).put("last", 1L))).code == 204) }
    }

    /** The bytes of the sealed file [f], put together from the segments here, unmasked with [key]. */
    fun file(f: BackupIndex.Sent, key: ByteArray = BackupRig.K): ByteArray = f.pieces.sortedBy { it.fileOffset }.fold(ByteArray(0)) { a, p ->
        val b = disk.getValue(p.segId).copyOfRange(p.offset.toInt(), (p.offset + p.length).toInt())
        if (p.masked) PackMath.mask(PackMath.maskKey(key, TransferMath.unhex(p.segId)!!), p.offset, b)
        a + b
    }
}

val String.isId get() = TransferMath.validId(this)
