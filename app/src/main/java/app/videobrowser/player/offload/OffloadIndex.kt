package app.videobrowser.player.offload

import android.content.Context
import app.videobrowser.player.backup.BackupKeys
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.pcvault.VaultKey
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import javax.crypto.AEADBadTagException

/**
 * 📦 Which videos are on their way to the PC, kept only there, or back from it (docs/ROADMAP-5.md §13.5):
 * `noBackupFilesDir/offload/index.bin`, locked with a key in Android's Keystore and written in one
 * step, synced. Every change is on disk before anything acts on it.
 *
 * Only public videos are in it by name. One that becomes private while its file is on the phone is let
 * go of: what stays is what tells its copy on the PC apart, until the PC has deleted that ([Drop]).
 */
class OffloadIndex(private val file: File, private val wrap: () -> VaultKey.Wrap = { BackupKeys.wrap }) : StoredRepo.Index {
    /** How far a video is. Its file on the phone is there in every state but [MOVED] (and maybe [LEAVING]). */
    enum class State {
        /** Chosen; not read yet. */
        WAITING,
        /** Its whole hash is known: the PC may fetch it. */
        OFFERED,
        /** On the PC's disk, and it answered a challenge about it. */
        CHECKED,
        /** Its record already names the PC's file. The phone's own is being deleted, Android is asking the owner, or it is in Recently deleted and not all of it is confirmed yet. */
        LEAVING,
        /** Only on the PC. */
        MOVED,
        /** On the phone again, whole; the PC still has its file. */
        BACK,
    }

    data class Entry(
        /** The PC's name for the file: random, used for this file only and never again. */
        val id: String,
        /** The video as it is (or was) on the phone. */
        val ref: VideoRef,
        /** The store PC that has it: its certificate's fingerprint, and what it was called. */
        val fp: String,
        val pc: String,
        val state: State = State.WAITING,
        /** `listHash` of the whole file, "" until it was read. */
        val sha: String = "",
        /** The phone's file ([OffloadFiles.stamp]) when it was read for [sha]. */
        val stamp: String = "",
        /** The same, when the whole file was read again and found equal to [sha] after the PC said it has it; "" until then. */
        val proof: String = "",
        /** The folder in the phone's storage it was in, for bringing it back. */
        val path: String = "",
        val taken: Long = 0,
        val mime: String = "",
        /** When a challenge was last passed (the phone's clock: only shown, never relied on). */
        val checkedAt: Long = 0,
        /** What the PC last said of it ([OffloadInventory]), "" before it said anything. */
        val said: String = "",
        /** Which inventory said so ([Mark.name]). */
        val saidIn: String = "",
        /** `pc_full`, `failed`, `changed` or `unreadable`: why it isn't getting on; null when it is. */
        val problem: String? = null,
        val tries: Int = 0,
        /** Being brought back: the gallery entry (or file) it is written to. */
        val into: String = "",
        /** The PC can't find it, and the owner gave it up: until the PC says it let go too. */
        val givenUp: Boolean = false,
        /** The PC has other bytes under this id (offload-rules S10): no proof of anything, and it does nothing it is asked about it. */
        val foreign: Boolean = false,
    ) {
        /** The PC may be the only place this video is. */
        val onPcOnly get() = state == State.MOVED || state == State.LEAVING
        /** The phone relies on the PC having its file (offload-rules S4). */
        val expected get() = !givenUp && (state == State.CHECKED || state == State.BACK || onPcOnly)
    }

    /**
     * A file on the PC that is to go. Its id proves nothing any more (offload-rules D5). [sha] is what the
     * PC may delete, and nothing else. [chosen]: the owner said so in so many words; otherwise it is asked
     * for only while a file on the phone is found to be the very same ([OffloadHub.askDrops]).
     * [said]: what the PC last said of it. [quit]: the owner waits no longer, so the PC is asked to let go of it
     * instead. [foreign]: as [Entry.foreign]; it is asked for no more. [quiet]: it is a video that became private, so no
     * screen outside the private area tells of it. [ref]: the public video it was of, for when its file on the phone
     * goes before the PC was heard ([OffloadHub.askDrops]); null for a [quiet] one.
     */
    data class Drop(val id: String, val fp: String, val sha: String, val size: Long, val at: Long, val chosen: Boolean = false,
                    val said: String = "", val quit: Boolean = false, val foreign: Boolean = false, val quiet: Boolean = false, val ref: VideoRef? = null)

    /** The last inventory taken from a PC, and the runs of it that are over. */
    data class Mark(val epoch: String, val seq: Long, val over: List<String> = emptyList()) { val name get() = "$epoch:$seq" }

    private class All(val e: LinkedHashMap<String, Entry> = LinkedHashMap(), val d: LinkedHashMap<String, Drop> = LinkedHashMap(), val m: LinkedHashMap<String, Mark> = LinkedHashMap(), val strange: Int = 0,
        val r: LinkedHashSet<String> = LinkedHashSet())

    /** Read without a lock: the Store asks [holds] while it is held itself, and an [edit] may be asking the Store. */
    @Volatile private var now = All()
    @Volatile private var loaded = false
    private val loading = Any()
    private val random = SecureRandom()

    /** Told after every change, on the thread that made it. */
    @Volatile var changed: () -> Unit = {}

    /** The index is there and can't be read now. Nothing is changed then, and every stored video counts as held. */
    class Unreadable(cause: Throwable) : Exception("the list of videos on the PC can't be read", cause)

    private fun load() {
        if (!loaded) synchronized(loading) { if (!loaded) loadHeld() }
    }

    private fun loadHeld() {
        if (file.isFile) try {
            now = parse(JSONObject(String(wrap().unwrap(file.readBytes()), Charsets.UTF_8)))
        } catch (x: Exception) {
            // Its key is gone for good, or it is damaged: kept aside. The saved records still name every
            // stored video, and the PC's own list says the rest.
            val lost = x is AEADBadTagException || x is org.json.JSONException
            if (!lost || !file.renameTo(File(file.path + ".damaged-" + System.currentTimeMillis()))) throw Unreadable(x)
        }
        loaded = true
    }

    fun all(): List<Entry> { load(); return now.e.values.toList() }
    fun get(id: String): Entry? { load(); return now.e[id] }
    fun drops(): List<Drop> { load(); return now.d.values.toList() }
    fun drop(id: String): Drop? { load(); return now.d[id] }
    fun mark(fp: String): Mark? { load(); return now.m[fp] }
    /** Was the PC ever asked to delete [id]? Then its copy is no reason to delete anything here, ever again (offload-rules S14). */
    fun retired(id: String): Boolean { load(); return id in now.r }
    /** Files the PC keeps for this phone that the phone knows nothing of, as last said. */
    fun strangers(): Int { load(); return now.strange }

    /** The video of [ref]'s name and size, whichever state it is in. */
    fun of(ref: VideoRef): Entry? = all().firstOrNull { it.ref.key == ref.key }

    override fun holds(fileId: String): Boolean = try { get(fileId)?.onPcOnly == true } catch (_: Unreadable) { true }

    /** An id no file ever had. */
    fun newId(): String {
        load()
        while (true) TransferMath.hex(ByteArray(16).also(random::nextBytes)).let { if (it !in now.e && it !in now.d && it !in now.r) return it }
    }

    /** What [edit] changes. */
    inner class Edit internal constructor(internal val e: LinkedHashMap<String, Entry>, internal val d: LinkedHashMap<String, Drop>, internal val m: LinkedHashMap<String, Mark>, var strangers: Int, internal val retiredIds: LinkedHashSet<String>) {
        operator fun get(id: String): Entry? = e[id]
        val entries: List<Entry> get() = e.values.toList()
        val drops: List<Drop> get() = d.values.toList()
        fun drop(id: String): Drop? = d[id]
        fun put(x: Entry) { check(x.id !in d) { "an id that was let go of is never used again" }; e[x.id] = x }
        fun put(x: Drop) { e.remove(x.id); d[x.id] = x }
        /** The PC is about to be asked to delete [id]. */
        fun retire(id: String) { retiredIds += id }
        fun retired(id: String) = id in retiredIds
        /** The phone's file of [x] went before the PC deleted its copy: that is relied on again. */
        fun revive(x: Drop, video: VideoRef, pc: String) { d.remove(x.id); e[x.id] = Entry(x.id, video, x.fp, pc, State.BACK, sha = x.sha, said = x.said) }
        fun mark(fp: String): Mark? = m[fp]
        fun mark(fp: String, x: Mark) { m[fp] = x }
        /** Changes [id] when it's there. */
        fun update(id: String, f: (Entry) -> Entry) { e[id]?.let { put(f(it)) } }
        fun remove(id: String) { e.remove(id); d.remove(id) }
        /** [x]'s file on the PC is to go. One the PC was never told of leaves nothing. */
        fun letGo(x: Entry, now: Long, chosen: Boolean, quiet: Boolean = false) { if (x.sha.isEmpty()) remove(x.id) else put(Drop(x.id, x.fp, x.sha, x.ref.size, now, chosen, said = x.said, quiet = quiet, ref = x.ref.takeIf { !quiet })) }
    }

    /**
     * Changes the index and has it on disk before it returns. False, with nothing changed, when it
     * couldn't be written (or read).
     */
    fun edit(f: Edit.() -> Unit): Boolean {
        val ok = synchronized(this) {
            try {
                load()
                val x = Edit(LinkedHashMap(now.e), LinkedHashMap(now.d), LinkedHashMap(now.m), now.strange, LinkedHashSet(now.r)).apply(f)
                if (x.e == now.e && x.d == now.d && x.m == now.m && x.strangers == now.strange && x.retiredIds == now.r) return true
                BackupKeys.replace(file, wrap().wrap(json(x).toString().toByteArray(Charsets.UTF_8)))
                OffloadFiles.syncDir(file.parentFile)
                now = All(x.e, x.d, x.m, x.strangers, x.retiredIds)
                true
            } catch (_: Exception) { false }
        }
        if (ok) runCatching { changed() }
        return ok
    }

    private fun json(x: Edit) = JSONObject().put("v", 1).put("strange", x.strangers).put("retired", JSONArray(x.retiredIds))
        .put("videos", JSONArray().apply { x.e.values.forEach { put(json(it)) } })
        .put("drops", JSONArray().apply { x.d.values.forEach { put(JSONObject().put("id", it.id).put("fp", it.fp).put("sha", it.sha).put("size", it.size).put("at", it.at).put("chosen", it.chosen).put("said", it.said).put("quit", it.quit).put("foreign", it.foreign).put("quiet", it.quiet).apply { it.ref?.let { r -> put("ref", json(r)) } }) } })
        .put("marks", JSONObject().apply { x.m.forEach { (fp, m) -> put(fp, JSONObject().put("epoch", m.epoch).put("seq", m.seq).put("over", JSONArray(m.over))) } })

    private fun json(e: Entry) = json(e.ref).put("id", e.id)
        .put("fp", e.fp).put("pc", e.pc).put("state", e.state.name).put("sha", e.sha).put("stamp", e.stamp).put("proof", e.proof).put("path", e.path).put("taken", e.taken).put("mime", e.mime)
        .put("checked", e.checkedAt).put("said", e.said).put("saidIn", e.saidIn).put("problem", e.problem).put("tries", e.tries).put("into", e.into).put("givenUp", e.givenUp).put("foreign", e.foreign)

    private fun json(r: VideoRef) = JSONObject().put("uri", r.uri).put("name", r.name).put("size", r.size)
        .put("ms", r.durationMs).put("w", r.width).put("h", r.height).put("folder", r.folder).put("modified", r.modified).put("media", r.mediaId)
    private fun ref(o: JSONObject) = VideoRef(o.optString("uri"), o.optString("name"), o.optLong("size"), o.optLong("ms"), o.optInt("w"), o.optInt("h"), o.optString("folder"), o.optLong("modified"), o.optLong("media", -1))

    private fun parse(o: JSONObject): All {
        val a = All(strange = o.optInt("strange"))
        o.optJSONArray("retired")?.let { l -> for (i in 0 until l.length()) a.r += l.getString(i) }
        o.getJSONArray("videos").let { l -> for (i in 0 until l.length()) entry(l.getJSONObject(i))?.let { a.e[it.id] = it } }
        o.getJSONArray("drops").let { l ->
            for (i in 0 until l.length()) l.getJSONObject(i).let { x ->
                val id = x.optString("id")
                if (TransferMath.validId(id)) a.d[id] = Drop(id, x.optString("fp"), x.optString("sha"), x.optLong("size"), x.optLong("at"), x.optBoolean("chosen"),
                    x.optString("said"), x.optBoolean("quit"), x.optBoolean("foreign"), x.optBoolean("quiet"), x.optJSONObject("ref")?.let(::ref))
            }
        }
        o.optJSONObject("marks")?.let { m -> for (fp in m.keys()) m.getJSONObject(fp).let { x ->
            a.m[fp] = Mark(x.getString("epoch"), x.getLong("seq"), x.getJSONArray("over").let { l -> List(l.length()) { l.getString(it) } })
        } }
        return a
    }

    private fun entry(o: JSONObject): Entry? {
        val id = o.optString("id").takeIf(TransferMath::validId) ?: return null
        return Entry(id, ref(o),
            // (A state from a newer version: it may be only on the PC, so it is kept as that.)
            o.optString("fp"), o.optString("pc"), State.values().firstOrNull { it.name == o.optString("state") } ?: State.LEAVING,
            o.optString("sha"), o.optString("stamp"), o.optString("proof"), o.optString("path"), o.optLong("taken"), o.optString("mime"), o.optLong("checked"), o.optString("said"), o.optString("saidIn"),
            o.optString("problem").ifEmpty { null }, o.optInt("tries"), o.optString("into"), o.optBoolean("givenUp"), o.optBoolean("foreign"))
    }

    /** The index [of] gives, asked for only when it is needed (the app starts without reading it). */
    class Lazy(private val of: () -> OffloadIndex) : StoredRepo.Index { override fun holds(fileId: String) = of().holds(fileId) }

    companion object {
        fun file(c: Context) = File(c.noBackupFilesDir, "offload/index.bin")
        /** The most videos one PC takes (docs/DESK.md §8.23). */
        const val MAX = 4_000
    }
}
