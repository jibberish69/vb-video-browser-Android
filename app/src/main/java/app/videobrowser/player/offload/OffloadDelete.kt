package app.videobrowser.player.offload

import android.app.RecoverableSecurityException
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredRepo
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.dedupe.KeepCheck
import app.videobrowser.player.offload.OffloadIndex.Entry
import app.videobrowser.player.offload.OffloadIndex.State
import app.videobrowser.player.transfer.core.TransferMath
import app.videobrowser.player.ui.ThumbLoader
import java.io.File
import java.security.MessageDigest

/**
 * 🗑 The one place where the phone's own file of a video goes because the PC has it (docs/ROADMAP-5.md §13.4).
 * Off the main thread.
 *
 * For each video: every check of [problem]; the index says it is leaving; its picture is kept; its record
 * is pointed at the PC's file, never forgotten, and all of it is on disk; every check once more; only
 * then the file goes. Whatever goes wrong before that puts the record back ([undo]) and leaves the file.
 *
 * - **Android 11 and later:** always to Recently deleted, where it can be taken back for 30 days. Android
 *   may ask the owner, for as long as they like: when that is over, only what Android's index says
 *   counts, and a file in Recently deleted is read whole again and the PC's copy checked again
 *   before the video counts as moved ([settle]).
 * - **Android 10 and earlier:** there is no way back, so nothing is left to a question of Android's: it
 *   only gives leave to change the file ([leave10]). Then, with the PC there, a new challenge and a
 *   whole read, and the file is deleted right after ([deleteNow]).
 */
class OffloadDelete(private val hub: OffloadHub) {
    private val c = hub.c
    private val index = hub.index

    /** What became of the owner's tap. [ask]: Android wants to ask first about [asked]. [left]: why the others stay. */
    class Result(val gone: List<Entry>, val ask: IntentSender?, val asked: List<Entry>, val left: List<Pair<Entry, String>>)

    /** Why [e]'s file may not go now, in words after "because"; null when it may. [again]: read the file whole even if nothing says it changed. */
    fun problem(e: Entry, again: Boolean = !OffloadFiles.stampTells(e.ref)): String? {
        if (index.get(e.id)?.let { it.state == e.state && it.sha == e.sha && it.problem == null && it.sha.isNotEmpty() } != true || (e.state != State.CHECKED && e.state != State.LEAVING)) return "its state changed meanwhile"
        if (index.retired(e.id)) return "your PC was asked to delete its copy once. Copy it again first"
        if (OffloadGuard.held(c, e.ref.uri)) return OffloadGuard.WORDS
        copyProblem(e)?.let { return it }
        if (!hub.isPublic(e.ref) || Store.isPrivateNow(e.ref)) return "it isn't in the library any more"
        OffloadInUse.by(e.ref)?.let { return it }
        KeepCheck.fileProblem(c, e.ref)?.let { return it }
        val now = index.get(e.id) ?: return "its state changed meanwhile"
        if (again || now.proof.isEmpty() || OffloadFiles.stamp(c, e.ref) != now.proof) if (!hub.prove(now)) return "it changed since it was copied"
        return null
    }

    /** Why the PC's copy can't be relied on now, or null. */
    private fun copyProblem(e: Entry): String? {
        val d = hub.pc()
        if (d == null || d.fp != e.fp) return "it was copied to another PC"
        if (!hub.fresh(e.id)) return "your PC has to check its copy again"
        val now = index.get(e.id) ?: return "its state changed meanwhile"
        val last = hub.listed(d.fp)
        val f = last?.files?.firstOrNull { it.id == e.id }
        val good = last != null && index.mark(d.fp)?.let { it.epoch == last.epoch && it.seq == last.seq && it.name == now.saidIn } == true &&
            f != null && now.said == OffloadInventory.OK && f.state == OffloadInventory.OK && TransferMath.sameHex(f.sha, e.sha)
        return if (good) null else "your PC hasn't said that its copy is good"
    }

    /** Videos Android is asking the owner about now: only [answered] says when that is over. */
    private val asking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Android 11 and later: up to [AT_ONCE] of [ids] go to Recently deleted, or Android is to ask about them. */
    @RequiresApi(30)
    @Synchronized fun trash(ids: List<String>): Result {
        val gone = ArrayList<Entry>(); val left = ArrayList<Pair<Entry, String>>(); var ask = ArrayList<Entry>()
        for (id in ids.take(AT_ONCE)) {
            val e = index.get(id) ?: continue
            val stays = move(e)
            if (stays != null) { left += e to stays; continue }
            val x = index.get(id)!!
            // VB Player's own, or with All files access: no question.
            val direct = runCatching { Trash.setDirect(c, Uri.parse(x.ref.uri), true) }.getOrDefault(false)
            when {
                OffloadFiles.row(c, x.ref.uri).where != OffloadFiles.Where.PRESENT -> gone += x
                direct -> { undo(x); left += x to "Android didn't delete it" }
                else -> ask += x
            }
        }
        asking += ask.map { it.id }
        // The question opens right after this: the others took their time.
        ask = ask.filterTo(ArrayList()) { x -> problem(x)?.let { why -> undo(x); left += x to why; false } ?: true }
        val sender = if (ask.isEmpty()) null else runCatching { Trash.request(c, ask.map { Uri.parse(it.ref.uri) }, true) }.getOrNull()
        if (sender == null) { ask.forEach { undo(it); left += it to "Android couldn't be asked" }; ask.clear() }
        asking.retainAll(ask.mapTo(HashSet()) { it.id })
        settle()
        return Result(gone, sender, ask, left)
    }

    /**
     * Android's question about [ids] is over, whatever was said. Also after the app was closed under it:
     * what it had put back by then ([undo]) may have gone to Recently deleted all the same.
     */
    @Synchronized fun answered(ids: Collection<String> = asking.toList()) {
        asking.removeAll(ids.toSet())
        for (id in ids) index.get(id)?.takeIf { it.state == State.CHECKED }?.let { keepOnPc(id) }
        settle()
    }

    /**
     * [id]'s file on the phone went without VB Player (deleted in another app, say) while the PC has a checked
     * copy: the video stays in the library, kept only on the PC. False when that isn't so.
     */
    @Synchronized fun keepOnPc(id: String): Boolean {
        val e = index.get(id)?.takeIf { it.state == State.CHECKED || it.state == State.BACK } ?: return false
        val where = OffloadFiles.row(c, e.ref.uri).where
        if (where != OffloadFiles.Where.TRASHED && where != OffloadFiles.Where.GONE) return false
        if (!index.edit { update(id) { it.copy(state = State.LEAVING, problem = null) } }) return false
        val ok = Store.batch {
            val r = Store.get(e.ref.key)?.ref
            if (Store.isPrivate(e.ref.key) || Store.inBin(e.ref.key) || (r != null && r.uri != e.ref.uri)) false
            else { if (r == null) Store.touch(e.ref.asStored(id)) else Store.relocate(r, r.asStored(id), private = false); true }
        }
        if (!ok || !Store.saveNow()) { undoTo(e); return false }
        settle()
        return true
    }

    private fun undoTo(e: Entry) { undo(e); index.edit { update(e.id) { if (it.state == State.LEAVING) e else it } } }

    /** Android 10: whether Android has to ask before [e]'s file may be changed. Changes nothing itself. Null: no need, or it can't be asked. */
    fun leave10(e: Entry): IntentSender? {
        if (Build.VERSION.SDK_INT != 29) return null
        return try {
            c.contentResolver.openFileDescriptor(Uri.parse(e.ref.uri), "rw")?.close()
            null
        } catch (x: SecurityException) { Ten.sender(x) } catch (_: Exception) { null }
    }

    @RequiresApi(29)
    private object Ten { fun sender(x: SecurityException) = (x as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender }

    /** Android 10 and earlier, the owner having said so and Android too: [id]'s file is deleted for good, with the PC there. Null when it is, else why not. */
    @Synchronized fun deleteNow(id: String, stop: () -> Boolean): String? {
        if (Build.VERSION.SDK_INT >= 30) return "Android keeps deleted videos"
        val e = index.get(id)?.takeIf { it.state == State.CHECKED } ?: return "its state changed meanwhile"
        val d = hub.pc()?.takeIf { it.fp == e.fp } ?: return "it was copied to another PC"
        if (hub.come(d, stop) != null || hub.challenge(d, e, stop = stop) != true) return "your PC didn't answer"
        if (stop()) return "it was stopped"
        move(e)?.let { return it }
        val x = index.get(id)!!
        runCatching { c.contentResolver.delete(Uri.parse(x.ref.uri), null, null) }
        settle()
        return if (index.get(id)?.state == State.MOVED) null else "Android didn't delete it"
    }

    /** Everything but the delete: afterwards the record names the PC's file, on disk. Null when that is so and every check held twice. */
    private fun move(e: Entry): String? {
        // From here on no other copy on the PC goes because of this file.
        if (OffloadGuard.take(c, listOf(e.ref)).isNotEmpty()) return OffloadGuard.WORDS
        problem(e)?.let { OffloadGuard.stayed(c, listOf(e.ref)); return it }
        if (!poster(e.ref)) { OffloadGuard.stayed(c, listOf(e.ref)); return "its picture can't be kept" }
        if (!index.edit { update(e.id) { if (it.state == State.CHECKED) it.copy(state = State.LEAVING) else it } } || !StoredRepo.index.holds(e.id)) return "it can't be written down"
        val x = index.get(e.id)?.takeIf { it.state == State.LEAVING } ?: return "its state changed meanwhile"
        val ok = Store.batch {
            val r = Store.get(x.ref.key)?.ref
            // Never while it is private: this would show it again.
            if (Store.isPrivate(x.ref.key) || Store.inBin(x.ref.key) || (r != null && r.uri != x.ref.uri)) false
            else { Store.relocate(r ?: x.ref, (r ?: x.ref).asStored(x.id), private = false); true }
        }
        val why = when {
            !ok -> "it isn't in the library any more"
            !Store.saveNow() -> "it can't be written down"
            // Here the file was read whole a moment ago, or its stamp says it hasn't changed.
            else -> problem(x, again = false)
        }
        if (why != null) undo(x)
        return why
    }

    /** For tests: how a video's picture is had. */
    internal var picture: (Context, VideoRef) -> android.graphics.Bitmap? = ThumbLoader::poster

    private fun poster(ref: VideoRef): Boolean {
        val b = runCatching { picture(c, ref) }.getOrNull() ?: return false
        if (!StoredRepo.keepPoster(c, ref, b)) return false
        val name = MessageDigest.getInstance("SHA-256").digest(ref.key.toByteArray()).joinToString("") { "%02x".format(it) } + ".jpg"
        return OffloadFiles.sync(File(c.noBackupFilesDir, "offload/posters/$name")) && StoredRepo.poster(c, ref) != null
    }

    /** The file is still here: the video plays from it, as before. The record first: until then the index holds the other address. */
    private fun undo(e: Entry): Boolean {
        Store.batch {
            val r = Store.get(e.ref.key)?.ref
            if (r != null && r.storedId == e.id) Store.relocate(r, r.copy(uri = e.ref.uri, mediaId = e.ref.mediaId, folder = e.ref.folder, modified = e.ref.modified), private = Store.isPrivate(e.ref.key))
        }
        if (!Store.saveNow()) return false
        OffloadGuard.stayed(c, listOf(e.ref))
        return index.edit { update(e.id) { if (it.state == State.LEAVING) it.copy(state = State.CHECKED, problem = null) else it } }
    }

    /**
     * What became of every video that was leaving, by what Android's index says now and nothing else: after
     * its question (whatever the answer), after a restart, whenever the PC said something. [reach]: the PC is
     * there, and may be asked for a new challenge.
     */
    @Synchronized fun settle(reach: Boolean = false, stop: () -> Boolean = { false }) {
        for (e in index.all()) {
            if (e.state != State.LEAVING || e.id in asking || stop()) continue
            when (OffloadFiles.row(c, e.ref.uri).where) {
                OffloadFiles.Where.PRESENT -> undo(e)
                OffloadFiles.Where.GONE -> index.edit { update(e.id) { it.copy(state = State.MOVED, problem = null) } }
                OffloadFiles.Where.UNKNOWN -> Unit
                OffloadFiles.Where.TRASHED -> trashed(e, reach, stop)
            }
        }
    }

    private val read = HashSet<String>()

    /** [e]'s file is in Recently deleted: it counts as moved once that very file, and the PC's copy, are what they should be. */
    private fun trashed(e: Entry, reach: Boolean, stop: () -> Boolean) {
        val same = e.id in read || runCatching { OffloadFiles.open(c, e.ref.uri).use { TransferMath.sameHex(OffloadFiles.hash(it, e.ref.size, stop = stop) ?: return, e.sha) } }
            // Another size is another file. One that can't be read says nothing.
            .getOrElse { runCatching { OffloadFiles.open(c, e.ref.uri).use { it.size == e.ref.size } }.getOrNull().let { if (it == false) false else return } }
        if (same) read += e.id
        val bad = !same || (e.saidIn == index.mark(e.fp)?.name && (e.said == OffloadInventory.DAMAGED || e.said == OffloadInventory.MISSING))
        if (!bad && !hub.fresh(e.id) && reach) hub.pc()?.takeIf { it.fp == e.fp }?.let { if (hub.challenge(it, e, stop = stop) == false) { takeBack(e); return } }
        when {
            bad -> takeBack(e)
            copyProblem(e) == null -> index.edit { update(e.id) { it.copy(state = State.MOVED, problem = null) } }
        }
    }

    /** The file in Recently deleted is the good one: back at once where Android allows it, else the owner is told how ([RESTORE]). */
    private fun takeBack(e: Entry) {
        if (Build.VERSION.SDK_INT >= 30 && runCatching { Trash.setDirect(c, Uri.parse(e.ref.uri), false) }.getOrDefault(false) &&
            OffloadFiles.row(c, e.ref.uri).where == OffloadFiles.Where.PRESENT) { undo(e); return }
        index.edit { update(e.id) { it.copy(problem = RESTORE) } }
        OffloadNotice.update(c, index)
    }

    /** Android's question to take what must come back out of Recently deleted, or null: nothing has to. */
    @RequiresApi(30)
    fun restore(): IntentSender? = index.all().filter { it.state == State.LEAVING && it.problem == RESTORE }.takeIf { it.isNotEmpty() }
        ?.let { l -> runCatching { Trash.request(c, l.map { Uri.parse(it.ref.uri) }, false) }.getOrNull() }

    companion object {
        /** So few that a question of Android's is answered soon, and a late change can be put right by hand. */
        const val AT_ONCE = 5
        /** [Entry.problem] of a video that has to come back from Recently deleted. */
        const val RESTORE = "restore"
    }
}
