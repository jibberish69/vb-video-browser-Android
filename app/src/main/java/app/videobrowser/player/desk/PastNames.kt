package app.videobrowser.player.desk

import android.content.Context
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🔒 The media ids paired PCs knew a video by before it was renamed, so that one renamed and hidden
 * later is still found by [RendersCheck].
 *
 * Of an earlier name only the ids made from it are kept (`HMAC(midKey, key)`, one for each PC paired
 * at that time; a PC paired later never knew it), by the name the video has now. One small file, in
 * storage no backup takes, wrapped by the Keystore key that wraps the paired PCs' own list. So
 * nothing has to move when a video is hidden or shown again. A video forgotten takes its line along;
 * one in Recently deleted keeps it, since it can come back.
 */
class PastNames(private val file: File, private val wrap: VaultKey.Wrap, private val sureMs: Long = 2_000, private val devices: () -> List<DeskPairing.Device>) {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "vb-past-names").apply { isDaemon = true } }
    private var loaded = false
    /** By the name it has now: `device id:mid`, oldest first. */
    private val past = LinkedHashMap<String, List<String>>()
    private val pending = AtomicBoolean(false)
    private val onMove: (VideoRef, VideoRef) -> Unit = { from, to -> worker.execute { runCatching { moved(from.key, to.key) } } }
    private val onChange: () -> Unit = { if (pending.compareAndSet(false, true)) worker.execute { pending.set(false); runCatching { tidy() } } }

    fun start() { Store.addRelocateListener(onMove); Store.addListener(onChange); onChange() }
    fun stop() { Store.removeRelocateListener(onMove); Store.removeListener(onChange) }

    /** What the device [id] knew the video now called [key] by before. */
    @Synchronized
    fun of(key: String, id: String): List<String> {
        load()
        return past[key].orEmpty().mapNotNull { l -> l.takeIf { it.startsWith("$id:") }?.substring(id.length + 1) }
    }

    private fun moved(from: String, to: String) {
        if (from == to) return
        val known = devices()
        // The Store is never asked with this one's lock held.
        val stays = Store.get(from) != null
        synchronized(this) {
            load()
            val old = past[from].orEmpty()
            if (old.isEmpty() && known.isEmpty()) return
            if (!stays) past.remove(from)
            past[to] = (past[to].orEmpty() + old + known.map { it.id + ":" + DeskMath.mid(it.midKey, from) }).distinct().takeLast(KEPT)
            save()
        }
    }

    /**
     * Lets go of every video that is nowhere any more. Looked at twice, a moment apart: a rename
     * changes the saved data first and is told here just after.
     */
    private fun tidy() {
        val gone = missing()
        if (gone.isNotEmpty()) DeskMain.post(sureMs) { worker.execute { runCatching {
            val still = missing()
            synchronized(this) { if (past.keys.removeAll(gone.filterTo(HashSet()) { it in still })) save() }
        } } }
    }

    private fun missing(): Set<String> {
        val all = synchronized(this) { load(); past.keys.toList() }
        // While the saved data can't be read, nothing in it counts as forgotten.
        if (all.isEmpty() || !Store.loaded) return emptySet()
        return synchronized(Store) { all.filterTo(HashSet()) { Store.get(it) == null && !Store.inBin(it) && !Store.isPrivate(it) } }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        runCatching {
            val o = JSONObject(String(wrap.unwrap(file.readBytes()), Charsets.UTF_8))
            for (k in o.keys()) o.getJSONArray(k).let { a -> past[k] = (0 until a.length()).map(a::getString) }
        }
    }

    private fun save() {
        val o = JSONObject().apply { past.forEach { (k, l) -> put(k, JSONArray(l)) } }
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { it.write(wrap.wrap(o.toString().toByteArray())); it.fd.sync() }
        if (!tmp.renameTo(file)) tmp.delete()
    }

    /** For tests: everything heard of so far is written down. */
    internal fun idle() { worker.submit {}.get(10, TimeUnit.SECONDS) }

    companion object {
        /** Earlier ids remembered of one video, all PCs together. */
        private const val KEPT = 64
        @Volatile private var shared: PastNames? = null

        fun get(context: Context): PastNames = shared ?: synchronized(this) {
            val app = context.applicationContext ?: context
            shared ?: PastNames(File(File(app.noBackupFilesDir, "desk"), "past.bin"), DeskPairing.wrap) { DeskPairing.get(app).devices() }.also { shared = it }
        }

        /** Listens from now on (when VB Player starts). */
        fun start(context: Context) = get(context).start()
    }
}
