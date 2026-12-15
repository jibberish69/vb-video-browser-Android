package app.videobrowser.player.desk

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Edit
import app.videobrowser.player.data.Look
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Playlist
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.data.Zoom
import app.videobrowser.player.edits.ClipCaptionCodec
import app.videobrowser.player.edits.VideoFiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 📚 The PUBLIC library as a paired PC sees it (docs/DESK.md §8.4): Store's own field shapes, with
 * every video named by its media id instead of its address. Nothing private is ever in it: no
 * private or hidden-in-place video, no clip, edit or playlist that touches one, whatever the
 * phone's own lock or decoy state.
 */
object DeskSnapshot {
    /** One public video and what's saved about it, copied out of the Store. */
    class Video(
        val ref: VideoRef, val fav: Boolean, val pos: Long, val views: Int, val last: Long, val speed: Float,
        val tags: List<String>, val look: Look, val clips: List<Clip>, val marks: List<Long>, val removals: List<LongRange>,
    )

    /** The public view at one moment. */
    class Public(val videos: List<Video>, val playlists: List<Playlist>, val edits: List<Edit>)

    /** One PC's answer: the body, its version, and which media id is which video. */
    class Snapshot(val body: ByteArray, val rev: String, val mids: Map<String, VideoRef>)

    /**
     * Is [ref] public now? Not when it, its address or its name is private, it's in 🗑 Recently
     * deleted, or its file is in VB Player's private folders. [privateNames] from Store.privateNames().
     */
    fun isPublic(ref: VideoRef, privateNames: Set<String>, privateFile: (VideoRef) -> Boolean): Boolean =
        !(Store.isPrivate(ref.key) || Store.isPrivateNow(ref) || Store.isPrivateUri(ref.uri) ||
            ref.name.lowercase(java.util.Locale.ROOT) in privateNames || Store.inBin(ref.key) || privateFile(ref))

    /** A file under VB Player's private folders (the vault and videos from other apps are inside them). */
    fun privateFile(context: Context, ref: VideoRef): Boolean {
        val u = runCatching { Uri.parse(ref.uri) }.getOrNull() ?: return true
        if (u.scheme != "file") return false
        val path = runCatching { File(u.path ?: return true).canonicalPath }.getOrNull() ?: return true
        return listOf(VideoFiles.privateDir(context), Vault.dir(context), VideoFiles.fromAppsDir(context)).any { d ->
            val dir = runCatching { d.canonicalPath }.getOrNull() ?: return true
            path == dir || path.startsWith(dir + File.separator)
        }
    }

    /** Only the phone's own files: not PC or shared-folder links, not built-in samples. */
    private fun local(ref: VideoRef) = !ref.isRemote && (ref.uri.startsWith("content://") || ref.uri.startsWith("file:"))

    /**
     * The public view, from the library's [candidates] and the Store's local videos. Reads the
     * Store only (never Privacy.decoy or Privacy.unlocked), so the phone's lock changes nothing.
     */
    fun collect(candidates: List<VideoRef>, privateFile: (VideoRef) -> Boolean): Public {
        val names = Store.privateNames()
        fun public(ref: VideoRef) = isPublic(ref, names, privateFile)
        val refs = (candidates + Store.all(false).map { it.ref }).filter(::local).distinctBy { it.key }.filter(::public)
        val videos = refs.sortedBy { it.key }.map { r ->
            val rec = Store.get(r.key)
            Video(
                r, rec?.fav == true, rec?.pos ?: 0, rec?.views ?: 0, rec?.last ?: 0, rec?.speed ?: 0f, rec?.tags.orEmpty(),
                Store.look(r.key), Store.clips(r.key), Store.marks(r.key), Store.removals(r.key),
            )
        }
        val edits = Store.edits(private = false).filter { e -> e.parts.all { public(it.video) } }.sortedBy { it.id }
        val playlists = Store.playlists(private = false).filter { !Store.isPrivatePlaylist(it) }
            .map { p -> p.copy(videos = p.videos.filter(::public)) }.sortedBy { it.id }
        return Public(videos, playlists, edits)
    }

    /** [collect] for this phone: the media library read here, the Store read on the main thread. Null when it took too long. */
    fun take(context: Context): Public? {
        val candidates = MediaRepo.load(context)
        val app = context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) return collect(candidates) { privateFile(app, it) }
        var out: Public? = null
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try { out = collect(candidates) { privateFile(app, it) } } finally { done.countDown() }
        }
        return if (done.await(10, TimeUnit.SECONDS)) out else null
    }

    private fun zoom(z: Zoom?): Any = z?.let { JSONObject().put("s", it.s.toDouble()).put("x", it.x.toDouble()).put("y", it.y.toDouble()) } ?: JSONObject.NULL

    /** The JSON for one PC, whose media ids come from [midKey]. */
    fun encode(pub: Public, midKey: ByteArray, now: Long = System.currentTimeMillis()): Snapshot {
        val mids = LinkedHashMap<String, VideoRef>()
        fun mid(r: VideoRef) = DeskMath.mid(midKey, r.key)
        val videos = JSONArray()
        for (v in pub.videos) {
            val m = mid(v.ref)
            mids[m] = v.ref
            videos.put(
                JSONObject().put("mid", m).put("name", v.ref.name).put("durationMs", v.ref.durationMs)
                    .put("width", v.ref.width).put("height", v.ref.height).put("size", v.ref.size)
                    .put("modified", v.ref.modified).put("folder", v.ref.folder)
                    .put("fav", v.fav).put("pos", v.pos).put("views", v.views).put("last", v.last)
                    .put("speed", v.speed.toDouble()).put("tags", JSONArray(v.tags))
                    .put("look", JSONObject().put("shape", v.look.shape).put("turn", v.look.turn).put("mirror", v.look.mirror))
                    .put("clips", Store.Codec.clipsJson(v.clips))
                    .put("marks", JSONArray(v.marks))
                    .put("removals", JSONArray(v.removals.map { JSONArray(listOf(it.first, it.last)) })),
            )
        }
        val playlists = JSONArray()
        for (p in pub.playlists) {
            playlists.put(
                JSONObject().put("id", p.id).put("name", p.name).put("created", p.created).put("updated", p.updated)
                    .put("videos", JSONArray(p.videos.map { mid(it) })),
            )
        }
        val edits = JSONArray()
        for (e in pub.edits) {
            val parts = JSONArray()
            var ok = true
            for (p in e.parts) {
                val po = JSONObject().put("mid", mid(p.video)).put("start", p.start).put("end", p.end)
                    .put("speed", p.speed.toDouble()).put("vol", p.volume.toDouble()).put("zoom", zoom(p.zoom))
                if (p.clipCaptions.isNotEmpty()) {
                    when (val r = ClipCaptionCodec.encode(p.clipCaptions)) {
                        is ClipCaptionCodec.EncodeResult.Valid -> po.put(ClipCaptionCodec.FIELD, r.extension)
                        is ClipCaptionCodec.EncodeResult.Invalid -> ok = false
                    }
                }
                parts.put(po)
            }
            if (!ok) continue
            edits.put(
                JSONObject().put("id", e.id).put("name", e.name).put("loop", e.loop).put("created", e.created).put("updated", e.updated)
                    .put("fade", e.fadeMs).put("blend", e.blend)
                    // The music is a file on the phone: its address stays here.
                    .put("layers", JSONObject().put("title", e.layers.title).put("music", "").put("volume", e.layers.musicVolume.toDouble())
                        .put("captions", JSONArray().apply { e.layers.captions.forEach { c -> put(JSONArray().put(c.startMs).put(c.endMs).put(c.text)) } }))
                    .put("parts", parts),
            )
        }
        val v = videos.toString(); val p = playlists.toString(); val ed = edits.toString()
        val rev = DeskMath.rev(midKey, v + p + ed)
        val body = "{\"area\":\"public\",\"rev\":\"$rev\",\"generated\":$now,\"videos\":$v,\"playlists\":$p,\"edits\":$ed}"
        return Snapshot(body.toByteArray(Charsets.UTF_8), rev, mids)
    }
}
