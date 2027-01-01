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
import app.videobrowser.player.data.Prefs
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
        /** The private area's folder it's filed in (private videos only; "" when none). */
        val vaultFolder: String = "",
    )

    /** The public view at one moment. */
    class Public(val videos: List<Video>, val playlists: List<Playlist>, val edits: List<Edit>)

    /**
     * The private area as one device's scope sees it (§8.10.1): the real one under REAL, empty
     * under DECOY. Both come from [collectPrivate]; only the viewer differs.
     */
    class Private(val videos: List<Video>, val playlists: List<Playlist>, val edits: List<Edit>, val folders: List<String>)

    /** One PC's answer: the body, its version, and which media id is which video. */
    class Snapshot(val body: ByteArray, val rev: String, val mids: Map<String, VideoRef>)

    /**
     * Is [ref] public now? Not when it, its address or its name is private ([index]), it's in 🗑
     * Recently deleted, it's in a folder left out of the library (🙈 [hiddenFolders], as the
     * phone's own library leaves it out), or its file is in VB Player's private folders.
     */
    fun isPublic(ref: VideoRef, index: Store.PrivateIndex, hiddenFolders: Set<String>, privateFile: (VideoRef) -> Boolean): Boolean =
        !(index.isPrivate(ref.key) || index.isPrivateNow(ref) || index.isPrivateUri(ref.uri) ||
            ref.name.lowercase(java.util.Locale.ROOT) in index.names || index.inBin(ref.key) ||
            (ref.folder.isNotEmpty() && ref.folder in hiddenFolders) || privateFile(ref))

    /** A file under VB Player's private folders (the vault and videos from other apps are inside them). */
    fun privateFile(context: Context, ref: VideoRef): Boolean = privateFiles(context)(ref)

    /** [privateFile] with the private folders' real paths worked out once, for a long list. */
    fun privateFiles(context: Context): (VideoRef) -> Boolean {
        val dirs = listOf(VideoFiles.privateDir(context), Vault.dir(context), VideoFiles.fromAppsDir(context))
            .map { d -> runCatching { d.canonicalPath }.getOrNull() }
        return check@{ ref ->
            val u = runCatching { Uri.parse(ref.uri) }.getOrNull() ?: return@check true
            if (u.scheme != "file") return@check false
            val path = runCatching { File(u.path ?: return@check true).canonicalPath }.getOrNull() ?: return@check true
            dirs.any { dir -> dir == null || path == dir || path.startsWith(dir + File.separator) }
        }
    }

    /**
     * The phone's own videos: not PC or shared-folder links, not built-in samples. 🖥 One kept only
     * on the store PC is still the phone's: its record, clips and edits are here.
     */
    private fun local(ref: VideoRef) = ref.isStored || !ref.isRemote && (ref.uri.startsWith("content://") || ref.uri.startsWith("file:"))

    /**
     * The public view, from the library's [candidates] and the Store's local videos. Reads the
     * Store only (never Privacy.decoy or Privacy.unlocked), so the phone's lock changes nothing.
     * Who's private is read once ([Store.privateIndex]), so a big library stays quick.
     */
    fun collect(candidates: List<VideoRef>, hiddenFolders: Set<String> = emptySet(), privateFile: (VideoRef) -> Boolean): Public {
        val index = Store.privateIndex()
        fun public(ref: VideoRef) = isPublic(ref, index, hiddenFolders, privateFile)
        val refs = (candidates + Store.all(false).map { it.ref }).filter(::local).distinctBy { it.key }.filter(::public)
        val videos = refs.sortedBy { it.key }.map { video(it) }
        val edits = Store.edits(private = false).filter { e -> e.parts.all { public(it.video) } }.sortedBy { it.id }
        val playlists = Store.playlists(private = false).filter { !Store.isPrivatePlaylist(it) }
            .map { p -> p.copy(videos = p.videos.filter(::public)) }.sortedBy { it.id }
        return Public(videos, playlists, edits)
    }

    /**
     * [collect] for this phone: the media library read here, the Store read on the main thread.
     * Null when it took too long, or when the media library couldn't be read (not the same as no
     * videos: the PC keeps what it has rather than see most of its library vanish).
     */
    fun take(context: Context): Public? {
        val candidates = MediaRepo.loadOrNull(context) ?: return null
        val app = context.applicationContext
        val hidden = Prefs.hiddenFolders
        // The files' real paths off the main thread; only the Store copy needs it.
        val files = privateFiles(app)
        val known = HashMap<String, Boolean>().apply { candidates.forEach { put(it.uri, files(it)) } }
        val check: (VideoRef) -> Boolean = { known[it.uri] ?: files(it) }
        if (Looper.myLooper() == Looper.getMainLooper()) return collect(candidates, hidden, check)
        var out: Public? = null
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try { out = collect(candidates, hidden, check) } finally { done.countDown() }
        }
        return if (done.await(10, TimeUnit.SECONDS)) out else null
    }

    private fun video(r: VideoRef, vaultFolder: String = ""): Video {
        val rec = Store.get(r.key)
        return Video(
            r, rec?.fav == true, rec?.pos ?: 0, rec?.views ?: 0, rec?.last ?: 0, rec?.speed ?: 0f, rec?.tags.orEmpty(),
            Store.look(r.key), Store.clips(r.key), Store.marks(r.key), Store.removals(r.key), vaultFolder,
        )
    }

    /**
     * The private area for [viewer] (always `private = true`; `decoy` under a DECOY scope, when the
     * Store answers with nothing). Its videos are the private records that are on this phone and
     * can be read now: a vault or app file that's there at its size ([fileThere]), or a gallery
     * video still in the media library ([candidates]) — which is how videos hidden in place get in.
     * One kept only on the PC counts as there. Not remote ones, not ones in 🗑 Recently deleted. Never reads the phone's own lock.
     */
    fun collectPrivate(viewer: Store.Viewer, candidates: List<VideoRef>, fileThere: (VideoRef) -> Boolean = ::fileThere): Private {
        require(viewer.private)
        val inLibrary = candidates.mapTo(HashSet()) { it.uri }
        val videos = Store.all(viewer).filter { rec ->
            val r = rec.ref
            local(r) && !Store.inBin(r.key) && (r.isStored || if (r.uri.startsWith("file:")) fileThere(r) else r.uri in inLibrary)
        }.sortedBy { it.ref.key }.map { video(it.ref, it.vaultFolder) }
        val edits = Store.edits(viewer).sortedBy { it.id }
        val playlists = Store.playlists(viewer).sortedBy { it.id }
        return Private(videos, playlists, edits, Store.vaultFolders(viewer))
    }

    /** A `file:` video whose file is there with the size in its key. */
    fun fileThere(ref: VideoRef): Boolean {
        val path = runCatching { Uri.parse(ref.uri).path }.getOrNull() ?: return false
        val f = File(path)
        return f.isFile && (ref.size < 0 || f.length() == ref.size)
    }

    /** [collectPrivate] for this phone, as [take] does it. Null exactly when [take] would be (the media library unread). */
    fun takePrivate(context: Context, viewer: Store.Viewer): Private? {
        val candidates = MediaRepo.loadOrNull(context) ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) return collectPrivate(viewer, candidates)
        var out: Private? = null
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try { out = collectPrivate(viewer, candidates) } finally { done.countDown() }
        }
        return if (done.await(10, TimeUnit.SECONDS)) out else null
    }

    private fun zoom(z: Zoom?): Any = z?.let { JSONObject().put("s", it.s.toDouble()).put("x", it.x.toDouble()).put("y", it.y.toDouble()) } ?: JSONObject.NULL

    /**
     * The JSON for one PC, whose media ids come from [midKey]. A video kept only on the store PC says
     * `"stored":true`, and to that PC alone ([storePc]) which file of its store it is (`storeId`).
     */
    fun encode(pub: Public, midKey: ByteArray, now: Long = System.currentTimeMillis(), storePc: Boolean = false): Snapshot {
        val (mids, parts) = parts(pub.videos, pub.playlists, pub.edits, midKey, withFolder = false, storePc)
        val (v, p, ed) = parts
        val rev = DeskMath.rev(midKey, v + p + ed)
        val body = "{\"area\":\"public\",\"rev\":\"$rev\",\"generated\":$now,\"videos\":$v,\"playlists\":$p,\"edits\":$ed}"
        return Snapshot(body.toByteArray(Charsets.UTF_8), rev, mids)
    }

    /**
     * The private area's JSON for one device (§8.10.1): the public shapes, each video then with its
     * `vaultFolder`, and the area's `folders`. An empty area (a real one, or the decoy's) is the same
     * bytes but for `generated`, with the same rev.
     */
    fun encodePrivate(priv: Private, midKey: ByteArray, now: Long = System.currentTimeMillis(), storePc: Boolean = false): Snapshot {
        val (mids, parts) = parts(priv.videos, priv.playlists, priv.edits, midKey, withFolder = true, storePc)
        val (v, p, ed) = parts
        val f = JSONArray(priv.folders).toString()
        val rev = DeskMath.rev(midKey, v + p + ed + f, DeskMath.REV_PRIVATE)
        val body = "{\"area\":\"private\",\"rev\":\"$rev\",\"generated\":$now,\"videos\":$v,\"playlists\":$p,\"edits\":$ed,\"folders\":$f}"
        return Snapshot(body.toByteArray(Charsets.UTF_8), rev, mids)
    }

    private fun parts(
        list: List<Video>, lists: List<Playlist>, edList: List<Edit>, midKey: ByteArray, withFolder: Boolean, storePc: Boolean,
    ): Pair<Map<String, VideoRef>, Triple<String, String, String>> {
        val mids = LinkedHashMap<String, VideoRef>()
        fun mid(r: VideoRef) = DeskMath.mid(midKey, r.key)
        val videos = JSONArray()
        for (v in list) {
            val m = mid(v.ref)
            mids[m] = v.ref
            val o = JSONObject().put("mid", m).put("name", v.ref.name).put("durationMs", v.ref.durationMs)
                .put("width", v.ref.width).put("height", v.ref.height).put("size", v.ref.size)
                .put("modified", v.ref.modified).put("folder", v.ref.folder)
                .put("fav", v.fav).put("pos", v.pos).put("views", v.views).put("last", v.last)
                .put("speed", v.speed.toDouble()).put("tags", JSONArray(v.tags))
                .put("look", JSONObject().put("shape", v.look.shape).put("turn", v.look.turn).put("mirror", v.look.mirror))
                .put("clips", Store.Codec.clipsJson(v.clips))
                .put("marks", JSONArray(v.marks))
                .put("removals", JSONArray(v.removals.map { JSONArray(listOf(it.first, it.last)) }))
            if (withFolder) o.put("vaultFolder", v.vaultFolder)
            // Only when it is so: every other video's bytes (and the rev) are as they always were.
            if (v.ref.isStored) {
                o.put("stored", true)
                if (storePc) v.ref.storedId?.let { o.put("storeId", it) }
            }
            videos.put(o)
        }
        val playlists = JSONArray()
        for (p in lists) {
            playlists.put(
                JSONObject().put("id", p.id).put("name", p.name).put("created", p.created).put("updated", p.updated)
                    .put("videos", JSONArray(p.videos.map { mid(it) })),
            )
        }
        val edits = JSONArray()
        for (e in edList) {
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
                    // The music is a file on the phone: its address stays here, only whether there is any goes.
                    .put("layers", JSONObject().put("title", e.layers.title).put("music", "").put("hasMusic", e.layers.music.isNotBlank()).put("volume", e.layers.musicVolume.toDouble())
                        .put("captions", JSONArray().apply { e.layers.captions.forEach { c -> put(JSONArray().put(c.startMs).put(c.endMs).put(c.text)) } }))
                    .put("parts", parts),
            )
        }
        return mids to Triple(videos.toString(), playlists.toString(), edits.toString())
    }
}
