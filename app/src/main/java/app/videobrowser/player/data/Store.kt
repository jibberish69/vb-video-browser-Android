package app.videobrowser.player.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Per-video memory: resume point, views, favorites, play time and clips.
 * Kept in one JSON file in the app's private storage. Call from the main thread;
 * writes happen in the background, shortly after the last change.
 */
object Store {
    private const val FILE = "videos.json"
    private val records = LinkedHashMap<String, VideoRecord>()
    /** Videos that belong to the private area: hidden everywhere else. */
    private val privateKeys = LinkedHashSet<String>()
    private var file: File? = null
    private val writer = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val saveSoon = Runnable { writeNow() }
    private val listeners = mutableSetOf<() -> Unit>()

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, FILE)
        file = f
        if (f.isFile) {
            val text = runCatching { f.readText() }.getOrNull() ?: return
            runCatching { Codec.decode(text) }.getOrNull()?.let { records.putAll(it) }
            runCatching { Codec.decodePrivate(text) }.getOrNull()?.let { privateKeys.addAll(it) }
        }
    }

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    private fun changed() {
        main.removeCallbacks(saveSoon)
        main.postDelayed(saveSoon, 600)
        listeners.toList().forEach { it() }
    }

    /** Writes now (background thread). Called when leaving a screen. */
    fun flush() {
        main.removeCallbacks(saveSoon)
        writeNow()
    }

    private fun writeNow() {
        val target = file ?: return
        val text = synchronized(this) { Codec.encode(records, privateKeys) }
        writer.execute {
            runCatching {
                val tmp = File(target.parentFile, "$FILE.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(target)) {
                    target.writeText(text)
                    tmp.delete()
                }
            }
        }
    }

    @Synchronized
    fun get(key: String): VideoRecord? = records[key]

    /** The record for a video, created if needed; keeps the newest uri/details. */
    @Synchronized
    fun touch(ref: VideoRef): VideoRecord {
        val r = records.getOrPut(ref.key) { VideoRecord(ref) }
        if (r.ref != ref) {
            // Keep known details when the new reference lacks them (a link has no size or length).
            r.ref = ref.copy(
                durationMs = if (ref.durationMs > 0) ref.durationMs else r.ref.durationMs,
                width = if (ref.width > 0) ref.width else r.ref.width,
                height = if (ref.height > 0) ref.height else r.ref.height,
            )
        }
        return r
    }

    /**
     * After the phone's library loads: a video that was moved or re-imported keeps its name and
     * size (its key) but gets a new address. Point saved records at the new one so My clips,
     * the clip wall and the lists still play it.
     */
    fun syncWithLibrary(videos: List<VideoRef>) {
        var any = false
        synchronized(this) {
            val byKey = videos.associateBy { it.key }
            for (r in records.values) {
                if (r.ref.isRemote) continue
                val now = byKey[r.ref.key] ?: continue
                if (now.uri != r.ref.uri) {
                    r.ref = r.ref.copy(uri = now.uri, mediaId = now.mediaId, folder = now.folder, modified = now.modified)
                    any = true
                }
            }
        }
        if (any) changed()
    }

    fun position(key: String): Long = get(key)?.pos ?: 0

    /** ⚙ Privacy → Don't keep watch history: no resume points, views or play time. */
    private fun keepHistory() = !(Prefs.ready && Prefs.incognito)

    fun savePosition(ref: VideoRef, pos: Long, durationMs: Long) {
        if (!keepHistory()) return
        val r = touch(ref)
        // Near the end counts as finished, so the next play starts at the beginning.
        r.pos = if (durationMs > 0 && pos > durationMs - 10_000) 0 else pos
        if (durationMs > 0 && r.ref.durationMs <= 0) r.ref = r.ref.copy(durationMs = durationMs)
        changed()
    }

    fun addView(ref: VideoRef) {
        if (!keepHistory()) return
        val r = touch(ref)
        r.views++
        r.last = System.currentTimeMillis()
        changed()
    }

    fun addPlayTime(ref: VideoRef, ms: Long) {
        if (ms <= 0 || !keepHistory()) return
        touch(ref).playMs += ms
        changed()
    }

    fun isFavorite(key: String) = get(key)?.fav == true

    fun setFavorite(ref: VideoRef, fav: Boolean) {
        touch(ref).fav = fav
        changed()
    }

    fun clips(key: String): List<Clip> = synchronized(this) { records[key]?.clips?.toList() ?: emptyList() }

    /** The clips a loop plays: the ones that are on, in time order. */
    fun loopableClips(key: String): List<Clip> = clips(key).filter { it.on }.sortedBy { it.start }

    /** Does this video open playing its clips in a loop? */
    fun loopsClips(key: String): Boolean = synchronized(this) { records[key]?.loopClips == true }

    fun setLoopClips(ref: VideoRef, on: Boolean) {
        synchronized(this) {
            if (!on && records[ref.key] == null) return
            touch(ref).loopClips = on
        }
        changed()
    }

    fun addClip(ref: VideoRef, start: Long, end: Long, repeat: Int, rating: Int, zoom: Zoom?): Clip {
        val c = Clip(
            id = UUID.randomUUID().toString().substring(0, 8),
            start = minOf(start, end), end = maxOf(start, end),
            repeat = repeat, rating = rating, zoom = zoom?.takeIf { it.isZoomed },
        )
        synchronized(this) { touch(ref).clips += c }
        changed()
        return c
    }

    fun updateClip(key: String, clip: Clip) {
        synchronized(this) {
            val list = records[key]?.clips ?: return
            val i = list.indexOfFirst { it.id == clip.id }
            if (i >= 0) list[i] = clip
        }
        changed()
    }

    /** Forgets deleted videos completely: history, favorites, clips, private mark. */
    fun forget(refs: Collection<VideoRef>) {
        synchronized(this) {
            for (r in refs) {
                records.remove(r.key)
                privateKeys.remove(r.key)
            }
        }
        changed()
    }

    fun deleteClip(key: String, id: String) {
        synchronized(this) { records[key]?.clips?.removeAll { it.id == id } }
        changed()
    }

    /** Clips from normal videos, or (private = true) only from private ones. */
    @Synchronized
    fun allClips(private: Boolean = false): List<ClipRef> =
        records.values.filter { (it.ref.key in privateKeys) == private }
            .flatMap { r -> r.clips.filter { it.on }.map { ClipRef(r.ref, it) } }
            .sortedByDescending { it.clip.created }

    /** Records of normal videos, or (private = true) only of private ones. */
    @Synchronized
    fun all(private: Boolean = false): List<VideoRecord> = records.values.filter { (it.ref.key in privateKeys) == private }

    @Synchronized
    fun isPrivate(key: String) = key in privateKeys

    /** Moves videos into (or out of) the private area. */
    fun setPrivate(refs: Collection<VideoRef>, private: Boolean) {
        var any = false
        synchronized(this) {
            for (r in refs) {
                any = if (private) privateKeys.add(r.key) or any else privateKeys.remove(r.key) or any
                if (private) touch(r)
            }
        }
        if (any) changed()
    }

    /** Forgets resume points, views and play time; keeps favorites and clips. */
    fun clearHistory() {
        synchronized(this) {
            val it = records.values.iterator()
            while (it.hasNext()) {
                val r = it.next()
                r.pos = 0; r.last = 0; r.views = 0; r.playMs = 0
                if (!r.fav && r.clips.isEmpty() && r.ref.key !in privateKeys) it.remove()
            }
        }
        changed()
    }

    /** For tests: forgets everything in memory (the file stays unless deleted). */
    @Synchronized
    fun resetForTest() {
        records.clear()
        privateKeys.clear()
        file = null
    }

    /** JSON in and out, kept apart so it can be tested on its own. */
    object Codec {
        fun encode(records: Map<String, VideoRecord>, privateKeys: Set<String> = emptySet()): String {
            val vids = JSONObject()
            for ((key, r) in records) {
                val o = JSONObject()
                o.put("uri", r.ref.uri)
                o.put("name", r.ref.name)
                o.put("size", r.ref.size)
                o.put("dur", r.ref.durationMs)
                o.put("w", r.ref.width)
                o.put("h", r.ref.height)
                o.put("folder", r.ref.folder)
                o.put("modified", r.ref.modified)
                o.put("mediaId", r.ref.mediaId)
                o.put("pos", r.pos)
                o.put("last", r.last)
                o.put("views", r.views)
                o.put("fav", r.fav)
                o.put("playMs", r.playMs)
                if (r.loopClips) o.put("loopClips", true)
                val clips = JSONArray()
                for (c in r.clips) {
                    val co = JSONObject()
                    co.put("id", c.id)
                    co.put("start", c.start)
                    co.put("end", c.end)
                    co.put("repeat", c.repeat)
                    co.put("rating", c.rating)
                    co.put("on", c.on)
                    co.put("created", c.created)
                    c.zoom?.let { z -> co.put("zoom", JSONObject().put("s", z.s.toDouble()).put("x", z.x.toDouble()).put("y", z.y.toDouble())) }
                    clips.put(co)
                }
                o.put("clips", clips)
                vids.put(key, o)
            }
            return JSONObject().put("version", 1).put("videos", vids).put("private", JSONArray(privateKeys.toList())).toString()
        }

        fun decodePrivate(text: String): Set<String> {
            val arr = JSONObject(text).optJSONArray("private") ?: return emptySet()
            return (0 until arr.length()).map { arr.getString(it) }.toSet()
        }

        fun decode(text: String): Map<String, VideoRecord> {
            val out = LinkedHashMap<String, VideoRecord>()
            val vids = JSONObject(text).optJSONObject("videos") ?: return out
            for (key in vids.keys()) {
                val o = vids.getJSONObject(key)
                val ref = VideoRef(
                    uri = o.optString("uri"),
                    name = o.optString("name"),
                    size = o.optLong("size", -1),
                    durationMs = o.optLong("dur"),
                    width = o.optInt("w"),
                    height = o.optInt("h"),
                    folder = o.optString("folder"),
                    modified = o.optLong("modified"),
                    mediaId = o.optLong("mediaId", -1),
                )
                val clips = mutableListOf<Clip>()
                val arr = o.optJSONArray("clips") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    val z = c.optJSONObject("zoom")?.let {
                        Zoom(it.optDouble("s", 1.0).toFloat(), it.optDouble("x", 0.5).toFloat(), it.optDouble("y", 0.5).toFloat())
                    }
                    clips += Clip(
                        id = c.optString("id"),
                        start = c.optLong("start"),
                        end = c.optLong("end"),
                        repeat = c.optInt("repeat", 1),
                        rating = c.optInt("rating"),
                        zoom = z,
                        on = c.optBoolean("on", true),
                        created = c.optLong("created"),
                    )
                }
                out[key] = VideoRecord(
                    ref = ref,
                    pos = o.optLong("pos"),
                    last = o.optLong("last"),
                    views = o.optInt("views"),
                    fav = o.optBoolean("fav"),
                    playMs = o.optLong("playMs"),
                    clips = clips,
                    loopClips = o.optBoolean("loopClips"),
                )
            }
            return out
        }
    }
}
