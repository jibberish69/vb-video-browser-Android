package app.videobrowser.desk

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.videobrowser.player.data.Clip
import app.videobrowser.player.data.Look
import app.videobrowser.desk.J.str
import app.videobrowser.player.player.TagMath
import kotlinx.serialization.json.JsonObject

/**
 * ✏ Changes made in the PC's lists and players: favorites, tags, playlists, clips, how a picture is
 * turned, where a video was left, and the private folders, for one area (public, or the open private one). Each goes to the phone as ops through the area's [queue], as marking clips
 * does, and shows here at once: [library] is what the phone last sent ([base]) with the changes
 * made since on top ([log]), until the phone's own library shows them ([settle]).
 *
 * Everything runs on the window's thread. In the private area it lives in a slot of the
 * [PrivateMirror] and is wiped with it.
 */
class LibraryEditor(
    private val base: () -> DeskLibrary,
    private val queue: () -> OpsQueue?,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : PrivateMirror.Wipeable {
    private sealed class Change {
        class Video(val mid: String, val fav: Boolean? = null, val tags: List<String>? = null, val look: Look? = null, val pos: Long? = null) : Change()
        class ClipSet(val mid: String, val id: String, val after: Clip) : Change()
        class ClipDrop(val mid: String, val id: String) : Change()
        class ListAdd(val list: DeskPlaylist) : Change()
        class ListSet(val id: String, val name: String?, val mids: List<String>?) : Change()
        class ListDrop(val id: String) : Change()
        class InFolder(val mids: Set<String>, val folder: String) : Change()
        class FolderName(val from: String, val to: String) : Change()
        class FolderDrop(val folder: String) : Change()
    }

    private val log = mutableStateListOf<Change>()
    /** When the queue was first seen with nothing waiting since the last change (-1: not yet). */
    private var settledAt = -1L
    private var dead = false
    /** What to tell the owner, until the screen has shown it. */
    var notice by mutableStateOf<String?>(null)

    /** The area's library as the lists show it. */
    val library: DeskLibrary by derivedStateOf { if (log.isEmpty()) base() else over(base()) }

    /** A change made here isn't in the phone's library yet. */
    val busy: Boolean get() = log.isNotEmpty()

    /* ---------- videos ---------- */

    fun favorite(mids: Collection<String>, on: Boolean) = send(
        mids.mapNotNull { library.byMid[it] }.filter { it.fav != on }.map { Ops.videoSet(it.mid, fav = on) to Change.Video(it.mid, fav = on) },
    )

    /** Tags for several videos at once: [common] is what all of them had; what is no longer [chosen] goes, the rest stays. */
    fun tagVideos(mids: Collection<String>, common: Set<String>, chosen: Set<String>) = send(
        mids.mapNotNull { library.byMid[it] }.mapNotNull { v ->
            val t = TagMath.apply(v.tags, common, chosen).take(Ops.MAX_TAGS)
            if (t == v.tags) null else Ops.videoSet(v.mid, tags = t) to Change.Video(v.mid, tags = t)
        },
    )

    /** 🖼 How [mid]'s picture is shown, kept on the phone (its [Ops.OPS2]). */
    fun look(mid: String, look: Look): Boolean {
        val v = library.byMid[mid] ?: return false
        return v.look != look && send(listOf(Ops.videoSet(mid, look = look) to Change.Video(mid, look = look)))
    }

    /** ⏯ Where watching [mid] stopped, kept on the phone (its [Ops.OPS2]). Nothing is said when it can't be. */
    fun left(mid: String, atMs: Long): Boolean {
        val v = library.byMid[mid] ?: return false
        if (atMs <= 0 || kotlin.math.abs(v.pos - atMs) < SAME_PLACE_MS || queue() == null) return false
        return send(listOf(Ops.videoSet(mid, pos = atMs) to Change.Video(mid, pos = atMs)))
    }

    /* ---------- 📁 the private area's folders ---------- */

    /** Files videos in the folder [name], a new one when there's none by that name ("": out of any folder). Gives its name. */
    fun putInFolder(mids: Collection<String>, name: String): String? {
        val to = folderName(name)
        val list = mids.filter { m -> library.byMid[m]?.let { it.vaultFolder != to } == true }
        if (list.isEmpty()) return null
        return to.takeIf { send(listOf(Ops.folderPut(list, to) to Change.InFolder(list.toSet(), to))) }
    }

    /** Calls the folder [from] [name]; one there is by that name takes its videos. Gives the name it goes by now. */
    fun renameFolder(from: String, name: String): String? {
        val n = name.trim().take(Ops.MAX_FOLDER)
        if (n.isEmpty() || n == from) return null
        val to = if (n.equals(from, ignoreCase = true)) n else folderName(n)
        return to.takeIf { send(listOf(Ops.folderRename(from, to) to Change.FolderName(from, to))) }
    }

    fun deleteFolder(folder: String): Boolean = send(listOf(Ops.folderDelete(folder) to Change.FolderDrop(folder)))

    /** [name] by the capitals of the folder there already is. */
    private fun folderName(name: String): String = name.trim().take(Ops.MAX_FOLDER).let { n -> library.folders.firstOrNull { it.equals(n, ignoreCase = true) } ?: n }

    /* ---------- playlists ---------- */

    fun newPlaylist(name: String, mids: List<String>): Boolean {
        val n = name.trim().take(Ops.MAX_NAME)
        if (n.isEmpty() || mids.isEmpty()) return false
        val op = Ops.playlistAdd(n, mids.distinct())
        return send(listOf(op to Change.ListAdd(DeskPlaylist(NEW + op.str("id"), n, mids.distinct()))))
    }

    fun addTo(p: DeskPlaylist, mids: List<String>) = change(p, null, (p.mids + mids).distinct())

    fun takeOut(p: DeskPlaylist, mids: Collection<String>): Boolean {
        val left = p.mids.filter { it !in mids }
        // The phone keeps no empty playlist.
        if (left.isEmpty()) { notice = "A playlist needs at least one video. Delete the playlist instead."; return false }
        return change(p, null, left)
    }

    /** ⇅ The playlist plays in the order of [mids] (the phone's [Ops.OPS2]; an older one keeps its own order). */
    fun order(p: DeskPlaylist, mids: List<String>): Boolean = mids.toSet() == p.mids.toSet() && change(p, null, mids)

    fun rename(p: DeskPlaylist, name: String) = change(p, name.trim().take(Ops.MAX_NAME).ifEmpty { p.name }, null)

    fun delete(p: DeskPlaylist): Boolean = !fresh(p) && send(listOf(Ops.playlistDelete(p) to Change.ListDrop(p.id)))

    private fun change(p: DeskPlaylist, name: String?, mids: List<String>?): Boolean {
        if (fresh(p)) return false
        val op = Ops.playlistSet(p, name, mids) ?: return false
        return send(listOf(op to Change.ListSet(p.id, name, mids)))
    }

    /** Made here a moment ago: the phone hasn't given it its id yet. */
    private fun fresh(p: DeskPlaylist): Boolean = p.id.startsWith(NEW).also { if (it) notice = "Still saving that playlist to the phone. Try again in a moment." }

    /* ---------- clips ---------- */

    fun changeClips(rows: Collection<ClipRow>, f: (Clip) -> Clip) = send(
        rows.mapNotNull { r ->
            val before = library.byMid[r.video.mid]?.clip(r.clip.id) ?: return@mapNotNull null
            val after = f(before)
            Ops.clipSet(r.video.mid, before.id, before, after)?.let { it to Change.ClipSet(r.video.mid, before.id, after) }
        },
    )

    fun tagClips(rows: Collection<ClipRow>, common: Set<String>, chosen: Set<String>) =
        changeClips(rows) { it.copy(tags = TagMath.apply(it.tags, common, chosen).take(Ops.MAX_TAGS)) }

    fun deleteClips(rows: Collection<ClipRow>) = send(
        rows.mapNotNull { r ->
            val c = library.byMid[r.video.mid]?.clip(r.clip.id) ?: return@mapNotNull null
            Ops.clipDelete(r.video.mid, c.id, c) to Change.ClipDrop(r.video.mid, c.id)
        },
    )

    /* ---------- the phone's side ---------- */

    private fun send(list: List<Pair<JsonObject, Change>>): Boolean {
        if (dead || list.isEmpty()) return false
        val q = queue() ?: run { notice = "Can't save to the phone right now. Is VB Player up to date and Desktop access on?"; return false }
        q.addAll(list.map { it.first })
        log += list.map { it.second }
        settledAt = -1
        return true
    }

    /**
     * Lets go of the changes once the phone's library has them: when the queue has nothing waiting
     * and the library read is the one the phone answered with, or after [SETTLE_MS] (a change the
     * phone refused never shows there). Not while that library is still being read ([reading]).
     */
    fun settle(reading: Boolean = false) {
        if (dead || log.isEmpty()) return
        val q = queue() ?: return
        if (q.waiting > 0) { settledAt = -1; return }
        if (settledAt < 0 || reading) settledAt = now()
        if ((q.rev.isNotEmpty() && q.rev == base().rev) || now() - settledAt >= SETTLE_MS) log.clear()
    }

    private fun over(lib: DeskLibrary): DeskLibrary {
        val videos = LinkedHashMap<String, DeskVideo>().apply { for (v in lib.videos) put(v.mid, v) }
        val lists = LinkedHashMap<String, DeskPlaylist>().apply { for (p in lib.playlists) put(p.id, p) }
        var folders = lib.folders
        fun refile(to: String, which: (DeskVideo) -> Boolean) { for (e in videos) if (which(e.value)) e.setValue(e.value.with(vaultFolder = to)) }
        for (c in log) when (c) {
            is Change.Video -> videos.computeIfPresent(c.mid) { _, v -> v.with(fav = c.fav ?: v.fav, tags = c.tags ?: v.tags, look = c.look ?: v.look, pos = c.pos ?: v.pos) }
            is Change.ClipSet -> videos.computeIfPresent(c.mid) { _, v -> v.with(clips = v.clips.map { if (it.id == c.id) c.after else it }) }
            is Change.ClipDrop -> videos.computeIfPresent(c.mid) { _, v -> v.with(clips = v.clips.filter { it.id != c.id }) }
            // Once the phone's library has it, under its own id, this one gives way.
            is Change.ListAdd -> if (lists.values.none { it.name == c.list.name && it.mids == c.list.mids }) lists[c.list.id] = c.list
            is Change.ListSet -> lists.computeIfPresent(c.id) { _, p -> p.copy(name = c.name ?: p.name, mids = c.mids ?: p.mids) }
            is Change.ListDrop -> lists.remove(c.id)
            is Change.InFolder -> { refile(c.folder) { it.mid in c.mids }; if (c.folder.isNotEmpty()) folders = folders + c.folder }
            is Change.FolderName -> if (c.from in folders) { refile(c.to) { it.vaultFolder == c.from }; folders = folders - c.from + c.to }
            is Change.FolderDrop -> { refile("") { it.vaultFolder == c.folder }; folders = folders - c.folder }
        }
        return DeskLibrary(lib.rev, lib.generated, videos.values.toList(), lists.values.toList(), folders.distinct().sortedBy { it.lowercase() }, lib.edits)
    }

    override fun wipe() {
        dead = true
        log.clear()
        notice = null
    }

    companion object {
        /** What a playlist's id starts with until the phone has given it one. */
        const val NEW = "new:"
        const val SETTLE_MS = 6_000L
        /** A place this near the one the phone has isn't worth a change there. */
        const val SAME_PLACE_MS = 2_000L
        private val KEY = PrivateMirror.Key<LibraryEditor>("lists")

        /** The open private area's; null once it has locked. */
        fun of(area: PrivateArea): LibraryEditor? {
            val m = area.mirror ?: return null
            m.peek(KEY)?.let { return it }
            return m.slot(KEY) { LibraryEditor({ m.library }, { app.videobrowser.desk.clip.PrivateMarks.of(area)?.queue }) }
        }
    }
}
