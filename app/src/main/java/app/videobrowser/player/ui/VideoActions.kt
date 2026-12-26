package app.videobrowser.player.ui

import android.app.RecoverableSecurityException
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.Html
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import app.videobrowser.player.R
import app.videobrowser.player.data.Exposed
import app.videobrowser.player.data.MediaRepo
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.Trash
import app.videobrowser.player.data.Vault
import app.videobrowser.player.data.VaultBatch
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.edits.VideoFiles
import app.videobrowser.player.util.Format
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.text
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Deleting videos and showing their details. Create one per screen as a field (it registers
 * for the system's "allow deleting" answer, which has to happen before the screen starts).
 */
class VideoActions(
    private val activity: AppCompatActivity,
    /** Runs just before Android's own "allow deleting" screen opens (the private area must not lock for it). */
    private val beforeSystemPrompt: () -> Unit = {},
    /**
     * 🔒 Videos moved into the vault or back to the gallery: the screen's list changes. Given the ones
     * now dealt with (out of the gallery, or back in it), which needn't stay picked. Null: this screen
     * leaves moves to the library screens.
     */
    private val onVaultChanged: ((List<VideoRef>) -> Unit)? = null,
    /** 🔍 After a move into the vault, look for other copies still in the gallery and say so ([Exposed]). */
    private val looksAfter: Boolean = true,
    private val onDeleted: (List<VideoRef>) -> Unit,
) {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    /** Told of videos really deleted or sent to Recently deleted (not ones Android was refused or failed on). */
    val deletedListeners = java.util.concurrent.CopyOnWriteArrayList<(List<VideoRef>) -> Unit>()
    private fun told(gone: List<VideoRef>) { if (gone.isNotEmpty()) deletedListeners.forEach { it(gone) } }
    private var waiting: List<VideoRef> = emptyList()
    /** 🗑 [waiting] are going to Recently deleted (Android's trash question), not deleted for good. */
    private var waitingTrash = false
    /** Asked about after the trash question: deleted for good (private videos never go to Recently deleted). */
    private var thenDelete: List<VideoRef> = emptyList()
    /** 💾 The copy kept when [waiting] are extra copies of it (their saved data moves onto it). */
    private var waitingCopiesOf: VideoRef? = null
    /** 🔒 Gallery originals of videos copied into the vault, waiting for Android's OK to remove them. */
    private var removing: List<VideoRef> = emptyList()
    /** 🔒 Waiting for “All files access”, turned on in Android's settings: then their originals go. */
    private var afterAccess: List<VideoRef> = emptyList()
    private var progress: AlertDialog? = null
    private val vaultListener = { showVault() }

    init {
        // Android's "allow deleting" screen may outlive this one (rotation, low memory): remember
        // which videos were waiting, so they're forgotten (or retried) when the answer comes back.
        val registry = activity.savedStateRegistry
        registry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply {
                putParcelableArrayList("waiting", ArrayList(waiting))
                putBoolean("waitingTrash", waitingTrash)
                putParcelableArrayList("thenDelete", ArrayList(thenDelete))
                waitingCopiesOf?.let { putParcelable("copiesOf", it) }
                putParcelableArrayList("removing", ArrayList(removing))
                renameWaiting?.let { (r, n) -> putParcelable("renameRef", r); putString("renameName", n) }
        renameAllWaiting?.let { batch -> putParcelableArrayList("renameAllRefs", ArrayList(batch.map { it.first })); putStringArrayList("renameAllNames", ArrayList(batch.map { it.second })) }
            }
        }
        activity.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onCreate(owner: androidx.lifecycle.LifecycleOwner) {
                registry.consumeRestoredStateForKey(STATE_KEY)?.let { b ->
                    androidx.core.os.BundleCompat.getParcelableArrayList(b, "waiting", VideoRef::class.java)?.let { waiting = it }
                    waitingTrash = b.getBoolean("waitingTrash")
                    androidx.core.os.BundleCompat.getParcelableArrayList(b, "thenDelete", VideoRef::class.java)?.let { thenDelete = it }
                    waitingCopiesOf = androidx.core.os.BundleCompat.getParcelable(b, "copiesOf", VideoRef::class.java)
                    androidx.core.os.BundleCompat.getParcelableArrayList(b, "removing", VideoRef::class.java)?.let { removing = it }
                    val r = androidx.core.os.BundleCompat.getParcelable(b, "renameRef", VideoRef::class.java)
                    val n = b.getString("renameName")
                    if (r != null && n != null) renameWaiting = r to n
      val allRefs = androidx.core.os.BundleCompat.getParcelableArrayList(b, "renameAllRefs", VideoRef::class.java)
      val allNames = b.getStringArrayList("renameAllNames")
      if (allRefs != null && allNames != null && allRefs.size == allNames.size) renameAllWaiting = allRefs.zip(allNames)
                }
            }
            // 🔒 A move into the vault carries on while the screen is turned or left: show how it's going, or finish it.
            override fun onResume(owner: androidx.lifecycle.LifecycleOwner) {
                if (onVaultChanged != null) { Vault.addListener(vaultListener); showVault() }
                val refs = afterAccess
                afterAccess = emptyList()
                // (Compared with the vault's copies once more: the owner was away.)
                if (refs.isNotEmpty() && allFiles() && !app.videobrowser.player.data.Privacy.decoy) moveIntoVault(refs, ask = false, join = true)
            }
            override fun onPause(owner: androidx.lifecycle.LifecycleOwner) { Vault.removeListener(vaultListener) }
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) { progress?.dismiss(); progress = null }
        })
    }

    private val askRemove = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val refs = removing
        removing = emptyList()
        if (result.resultCode == AppCompatActivity.RESULT_OK) {
            // Android 11+: the system removed them (checked again). Android 10: allowed now, so try again.
            removeOriginals(refs, askAgain = Build.VERSION.SDK_INT < 30)
        } else {
            stillInGallery(refs, Still.NOT_ALLOWED)
        }
    }

    private val askSystem = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val refs = waiting
        val copiesOf = waitingCopiesOf
        val trash = waitingTrash
        waiting = emptyList()
        waitingCopiesOf = null
        waitingTrash = false
        if (result.resultCode == AppCompatActivity.RESULT_OK) {
            // 🗑 Android 11+: the system moved them to Recently deleted, or deleted them. Android 10: allowed now, so try again.
            when {
                trash -> finished(emptyList(), emptyList(), copiesOf, trashed = refs)
                Build.VERSION.SDK_INT >= 30 -> finished(refs, emptyList(), copiesOf)
                else -> deleteNow(refs, copiesOf)
            }
        }
        // Private ones asked about next: those are deleted for good.
        val next = thenDelete
        thenDelete = emptyList()
        if (next.isNotEmpty()) askToDelete(next, copiesOf)
    }

    /* ---------- delete ---------- */

    /**
     * Asks first, then deletes the files from the phone. [copiesOf]: they're extra copies of that
     * video, which stays; their clips, history and timeline parts move onto it instead of going.
     */
    fun confirmDelete(refs: List<VideoRef>, copiesOf: VideoRef? = null) {
        val links = refs.filter { it.isRemote }
        val local = refs.filter { it.onPhone }
        if (local.isEmpty() && refs.any { it.isStored }) {
            Toast.makeText(activity, "There's no file on the phone to delete: ${if (refs.size == 1) "it is" else "they are"} only on your PC", Toast.LENGTH_LONG).show()
            return
        }
        if (local.isEmpty()) {
            Toast.makeText(activity, "Videos on the PC can only be deleted in Video Browser", Toast.LENGTH_LONG).show()
            return
        }
        val what = if (local.size == 1) "“${local[0].name}”" else "${local.size} videos"
        AlertDialog.Builder(activity)
            .setTitle("Delete $what?")
            .setMessage(
                (if (copiesOf != null) "This deletes the extra cop${if (local.size == 1) "y" else "ies"} from the phone. Clips, history and timeline parts stay, with the copy kept. "
                else "This deletes the file${if (local.size == 1) "" else "s"} from the phone, with ${if (local.size == 1) "its" else "their"} clips and history in VB Player. ") +
                    // 🗑 Android 11+: gallery videos (not private ones) wait 30 days in Recently deleted first.
                    (if (local.any { goesToTrash(it) }) "${if (local.all { goesToTrash(it) }) "It goes" else "Videos from the gallery go"} to 🗑 Recently deleted for 30 days first: ⋮ → Recently deleted brings ${if (local.size == 1) "it" else "them"} back, with clips, marks and history."
                    else "It can't be undone.") +
                    if (links.isNotEmpty()) "\n\n${links.size} video${if (links.size == 1) "" else "s"} from the PC will be left alone." else ""
            )
            .setPositiveButton("Delete") { _, _ -> deleteNow(local, copiesOf) }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** 🗑 Whether deleting [r] sends it to Android's Recently deleted: a gallery video, on Android 11+, not a private one. */
    private fun goesToTrash(r: VideoRef) = Trash.supported() && r.uri.startsWith("content://media/") && !Store.isPrivate(r.key)

    /** Deletes without asking (after [confirmDelete], or for tests). */
    fun deleteNow(refs: List<VideoRef>, copiesOf: VideoRef? = null) {
        val toTrash = refs.filter { goesToTrash(it) }
        val media = refs.filter { it.uri.startsWith("content://media/") } - toTrash.toSet()
        val others = refs - media.toSet() - toTrash.toSet()
        io.execute {
            val done = ArrayList<VideoRef>()
            val failed = ArrayList<VideoRef>()
            val needAsk = ArrayList<VideoRef>()
            val trashed = ArrayList<VideoRef>()
            val needTrash = ArrayList<VideoRef>()
            try {
                if (toTrash.isNotEmpty()) trashFiles(toTrash, trashed, failed, needTrash)
                deleteFiles(others, media, done, failed, needAsk)
            } finally {
                // Whatever happened, report it, so deleted videos are always forgotten.
                main.post {
                    // The screen was recreated (turned) while deleting: its launcher and views are gone.
                    // Keep the saved data tidy; the new screen reloads its list, and the rest can be deleted again.
                    if (activity.isDestroyed) {
                        if (done.isNotEmpty()) forget(done, copiesOf)
                        if (trashed.isNotEmpty()) { if (copiesOf != null) forget(trashed, copiesOf) else Store.toBin(trashed) }
                        told(done + trashed)
                        return@post
                    }
                    when {
                        needTrash.isNotEmpty() -> { thenDelete = needAsk.toList(); askToTrash(needTrash, copiesOf) }
                        needAsk.isNotEmpty() -> askToDelete(needAsk, copiesOf)
                    }
                    if (done.isNotEmpty() || failed.isNotEmpty() || trashed.isNotEmpty()) finished(done, failed, copiesOf, trashed)
                }
            }
        }
    }

    /** 🗑 Into Recently deleted at once where VB Player may (its own videos, or All files access); the rest after Android asks. */
    private fun trashFiles(refs: List<VideoRef>, trashed: MutableList<VideoRef>, failed: MutableList<VideoRef>, needTrash: MutableList<VideoRef>) {
        if (Build.VERSION.SDK_INT < 30) { failed += refs; return }
        for (r in refs) {
            try {
                if (Trash.setDirect(activity.applicationContext, Uri.parse(r.uri), true)) trashed += r else needTrash += r
            } catch (_: SecurityException) {
                needTrash += r
            } catch (_: Exception) {
                failed += r
            }
        }
    }

    /** 🗑 Android asks the user itself before an app moves videos it didn't make to Recently deleted. */
    private fun askToTrash(refs: List<VideoRef>, copiesOf: VideoRef?) {
        if (Build.VERSION.SDK_INT < 30) return
        val sender = runCatching { Trash.request(activity, refs.map { Uri.parse(it.uri) }, true) }.getOrNull()
        if (sender == null) { finished(emptyList(), refs, copiesOf); return }
        waiting = refs
        waitingCopiesOf = copiesOf
        waitingTrash = true
        beforeSystemPrompt()
        askSystem.launch(IntentSenderRequest.Builder(sender).build())
    }

    private fun deleteFiles(others: List<VideoRef>, media: List<VideoRef>, done: MutableList<VideoRef>, failed: MutableList<VideoRef>, needAsk: MutableList<VideoRef>) {
        val app = activity.applicationContext
        run {
            // Files found by "Find hidden videos", and files in folders picked with the system picker.
            for (r in others) {
                val uri = Uri.parse(r.uri)
                val ok = runCatching {
                    when (uri.scheme) {
                        "file" -> Vault.delete(app, r) || File(uri.path!!).delete()
                        "content" -> DocumentsContract.deleteDocument(app.contentResolver, uri)
                        else -> false
                    }
                }.getOrDefault(false)
                if (ok) done += r else failed += r
            }
            // Videos in the phone's library.
            if (media.isEmpty()) return
            val canDirect = Build.VERSION.SDK_INT < 30 || runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
            for (r in media) {
                if (!canDirect) { needAsk += r; continue }
                try {
                    if (app.contentResolver.delete(Uri.parse(r.uri), null, null) > 0) done += r else failed += r
                } catch (e: SecurityException) {
                    if (Build.VERSION.SDK_INT >= 29 && Android10.isRecoverable(e)) needAsk += r else failed += r
                } catch (e: Exception) {
                    failed += r
                }
            }
        }
    }

    /** Android asks the user itself before an app deletes videos it didn't make. */
    private fun askToDelete(refs: List<VideoRef>, copiesOf: VideoRef?) {
        val uris = refs.map { Uri.parse(it.uri) }
        val sender = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                MediaStore.createDeleteRequest(activity.contentResolver, uris).intentSender
            } else if (Build.VERSION.SDK_INT == 29) {
                // Android 10: one at a time, through the exception's own request.
                Android10.deleteRequest(activity.contentResolver, uris[0])
            } else null
        }.getOrNull()
        if (sender == null) { finished(emptyList(), refs, copiesOf); return }
        waiting = refs
        waitingCopiesOf = copiesOf
        beforeSystemPrompt()
        askSystem.launch(IntentSenderRequest.Builder(sender).build())
    }

    private fun finished(done: List<VideoRef>, failed: List<VideoRef>, copiesOf: VideoRef?, trashed: List<VideoRef> = emptyList()) {
        if (done.isNotEmpty() || trashed.isNotEmpty()) {
            // Close what shows them first: a closing player tile saves its place, which would bring
            // the saved record back (and, for a private video, outside the private area).
            onDeleted(done + trashed)
            told(done + trashed)
            // ✂ A trimmed or cut file whose original this was: it takes the original's name now that the name is free.
            for (g in done + trashed) app.videobrowser.player.edits.Exports.takeName.remove(g.key)?.let { (made, name) ->
                val n = Rename.fileName(Rename.baseName(name), made.name)
                if (n != null && n != made.name) renameNow(made, n, askAgain = false, quiet = true)
            }
            app.videobrowser.player.player.PlayQueue.drop((done + trashed).mapTo(HashSet()) { it.key })
            if (done.isNotEmpty()) forget(done, copiesOf)
            // 🗑 Their saved data waits with them in the bin (extra copies' moves onto the copy kept).
            if (trashed.isNotEmpty()) { if (copiesOf != null) forget(trashed, copiesOf) else Store.toBin(trashed) }
        }
        val gone = done.size + trashed.size
        val msg = when {
            failed.isEmpty() && trashed.isNotEmpty() && done.isEmpty() -> "🗑 ${if (gone == 1) "In" else "$gone in"} Recently deleted for 30 days (⋮ → Recently deleted to bring ${if (gone == 1) "it" else "them"} back)"
            failed.isEmpty() -> "Deleted ${if (gone == 1) "1 video" else "$gone videos"}"
            gone == 0 -> "Couldn't delete ${if (failed.size == 1) "it" else "them"}"
            else -> "Deleted $gone; couldn't delete ${failed.size}"
        }
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * Deleted videos are forgotten, unless they were extra copies of [copiesOf]: then what was saved
     * for them moves onto it. A copy with the same name and size shares its saved record, which
     * forgetting would take from the copy kept.
     */
    private fun forget(done: List<VideoRef>, copiesOf: VideoRef?) {
        if (copiesOf == null) { Store.forget(done); return }
        val private = Store.isPrivate(copiesOf.key) || done.any { Store.isPrivate(it.key) }
        // The same video: its length and size as saved (a storage list doesn't read them), for trimming.
        val known = (listOf(copiesOf) + done).mapNotNull { Store.get(it.key)?.ref }.firstOrNull { it.durationMs > 0 }
        val kept = if (copiesOf.durationMs <= 0 && known != null) copiesOf.copy(durationMs = known.durationMs, width = known.width, height = known.height) else copiesOf
        for (r in done) if (r.uri != kept.uri) Store.relocate(r, kept, private)
    }

    /** Android 10's way of asking to delete another app's video. */
    private companion object {
        const val STATE_KEY = "vbplayer.videoActions"
        /** Room kept free on the phone while moving into the vault. */
        const val ROOM_TO_SPARE = 200L * 1024 * 1024
    }

    @androidx.annotation.RequiresApi(29)
    private object Android10 {
        fun isRecoverable(e: SecurityException) = e is RecoverableSecurityException

        fun deleteRequest(cr: android.content.ContentResolver, uri: Uri): android.content.IntentSender? = try {
            cr.delete(uri, null, null)
            null
        } catch (e: RecoverableSecurityException) {
            e.userAction.actionIntent.intentSender
        }
    }

    /* ---------- ✏ rename ---------- */

    /**
     * ✏ A rename waiting for Android's OK to change a video another app made (kept if the screen is
     * turned or recreated meanwhile, so the answer still renames it).
     */
    private var renameWaiting: Pair<VideoRef, String>? = null
  /** ✏ Rename all: the videos and their new names, waiting for Android's OK to the one write request for the whole selection (kept if the screen is turned or recreated meanwhile, so the answer still renames them). */
  private var renameAllWaiting: List<Pair<VideoRef, String>>? = null

    /** ✏ Where this screen shows a rename: the video before and after (set by the screen). */
    var onRenamed: ((VideoRef, VideoRef) -> Unit)? = null

    private val askWrite = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
          // ✏ Rename all: the batch asked about first, so one answer covers the whole selection.
  val batch = renameAllWaiting
  if (batch != null) {
    renameAllWaiting = null
    if (result.resultCode == AppCompatActivity.RESULT_OK) {
      Toast.makeText(activity, "✏ Renaming ${batch.size} videos: “${batch.first().second}” to “${batch.last().second}”", Toast.LENGTH_LONG).show()
      renamePending(batch)
    } else Toast.makeText(activity, "Not renamed: Android needs your OK to rename videos another app made", Toast.LENGTH_LONG).show()
    return@registerForActivityResult
  }
  val w = renameWaiting ?: return@registerForActivityResult
        renameWaiting = null
        if (result.resultCode == AppCompatActivity.RESULT_OK) renameNow(w.first, w.second, askAgain = false)
        else Toast.makeText(activity, "Not renamed: Android needs your OK to rename a video another app made", Toast.LENGTH_LONG).show()
    }

    /** ✏ Renames a video's file (keeping its type), with its clips, edits and history following it. */
    fun rename(ref: VideoRef) {
        val u = Uri.parse(ref.uri)
        val why = when {
            ref.isStored -> "This video is only on your PC. Bring it back to the phone, then rename it."
            ref.isRemote -> "Videos on the PC are renamed in Video Browser on the PC."
            u.scheme == "file" && !app.videobrowser.player.edits.VideoFiles.isPrivateFile(activity, ref.uri) && Store.isPrivate(ref.key) ->
                "Another app hid this one, so rename it in that app (VB Player would lose track of it for that app)."
            u.scheme == "android.resource" -> "VB Player's own practice video can't be renamed."
            else -> null
        }
        if (why != null) { Toast.makeText(activity, why, Toast.LENGTH_LONG).show(); return }
        Rename.ask(activity, "✏ Rename the video", Rename.baseName(ref.name), "Name") { typed ->
            val name = Rename.fileName(typed, ref.name) ?: return@ask
            if (name != ref.name) renameNow(ref, name, askAgain = true)
        }
    }

    /** ✏ One name for several videos, numbered in the order given: "Name 1", "Name 2"… */
    fun renameAll(refs: List<VideoRef>) {
        val local = refs.filter { it.onPhone && !it.uri.startsWith("android.resource") }
        if (local.isEmpty()) return
        Rename.ask(activity, "✏ Rename ${local.size} videos", "", "Name (each gets a number after it)") { typed ->
            val names = app.videobrowser.player.player.RenameMath.numbered(typed, local.size)
                val pending = local.mapIndexedNotNull { i, r ->
      val name = Rename.fileName(names[i], r.name)
      if (name != null && name != r.name) r to name else null
    }
    if (pending.isEmpty()) return@ask
    // ✏ Rename all: one write request for the whole selection, so Android asks once instead of once per video another app made. Android 11+ only: below that a request cannot cover a list, so each video is renamed as before and the ones Android will not let be renamed are reported.
    val sender = writeRequest(pending.map { Uri.parse(it.first.uri) })
    if (sender != null) {
      renameAllWaiting = pending
      beforeSystemPrompt()
      askWrite.launch(IntentSenderRequest.Builder(sender).build())
      return@ask
    }
            Toast.makeText(activity, "✏ Renaming ${local.size} videos: “${names.first()}” to “${names.last()}”", Toast.LENGTH_LONG).show()
    renamePending(pending)
        }
    }

    /** ✏ Rename all: rename each video in the batch, reporting the ones Android will not let be renamed. */
private fun renamePending(pending: List<Pair<VideoRef, String>>) {
  pending.forEach { (r, name) -> renameNow(r, name, askAgain = false, quiet = true, log = true) }
}

internal fun renameNow(ref: VideoRef, name: String, askAgain: Boolean, quiet: Boolean = false, log: Boolean = false) {
        val app = activity.applicationContext
        io.execute {
            // 🔒 The gallery's original of a vault video, if Android left it there, is known by the old name: it stays hidden.
            val original = Vault.entryAt(app, ref.uri)?.let { e -> MediaRepo.load(app).firstOrNull { Vault.madeFrom(e, it) } }
            val result = runCatching { renameFile(app, ref, name) }
            main.post {
                // The file has its new name: its clips, edits and history follow it, whatever became of this screen.
                result.onSuccess { to ->
                    Store.relocate(ref, to, private = Store.isPrivate(ref.key))
                    if (original != null) Store.setPrivate(listOf(original), true)
                    if (!quiet || log) Store.addLog(to, "✏ Renamed from “${ref.name}”")
                }
                if (activity.isDestroyed) return@post
                result.onSuccess { to ->
                    onRenamed?.invoke(ref, to)
                    if (!quiet) Toast.makeText(activity, "✏ Renamed to “${to.name}”", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    // ✏ Rename all: one Android won't let be renamed without asking says so (renamed on its own, it asks).
                    if (quiet && log) Toast.makeText(activity, "Couldn't rename “${ref.name}”: another app made it. Rename it on its own and Android will ask for your OK.", Toast.LENGTH_LONG).show()
                    // Otherwise it quietly keeps the name it has.
                    if (quiet) return@onFailure
                    val sender = if (askAgain && e is SecurityException) writeRequest(Uri.parse(ref.uri), e) else null
                    if (sender != null) {
                        renameWaiting = ref to name
                        beforeSystemPrompt()
                        askWrite.launch(IntentSenderRequest.Builder(sender).build())
                    } else {
                        Toast.makeText(activity, "Couldn't rename it${e.message?.let { ": $it" } ?: ""}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** Android's "allow changing" screen for a video another app made. */
    private fun writeRequest(uri: Uri, e: SecurityException): android.content.IntentSender? = runCatching {
        if (Build.VERSION.SDK_INT >= 30) MediaStore.createWriteRequest(activity.contentResolver, listOf(uri)).intentSender
        else if (Build.VERSION.SDK_INT == 29 && Android10.isRecoverable(e)) (e as RecoverableSecurityException).userAction.actionIntent.intentSender
        else null
    }.getOrNull()

    /** One "allow changing" screen for a whole selection (Android 11+): one request covering every video being renamed, so Android asks once. Below Android 11 a request cannot cover a list, so this returns null and Rename all renames each video as before. */
private fun writeRequest(uris: List<Uri>): android.content.IntentSender? = runCatching {
  if (Build.VERSION.SDK_INT >= 30) MediaStore.createWriteRequest(activity.contentResolver, uris).intentSender else null
}.getOrNull()

/** Renames the file itself (call off the main thread); gives the video under its new name (and address, if that changed). */
private fun renameFile(context: android.content.Context, ref: VideoRef, name: String): VideoRef {
        val u = Uri.parse(ref.uri)
        val cr = context.contentResolver
        fun shownName(uri: Uri, col: String): String? = runCatching {
            cr.query(uri, arrayOf(col), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return when {
            // 🔒 VB Player's own private videos.
            app.videobrowser.player.edits.VideoFiles.isPrivateFile(context, ref.uri) -> {
                Vault.entryAt(context, ref.uri)?.let { return Vault.rename(context, it, name) }
                synchronized(VideoFiles) {
                    val f = File(u.path!!)
                    val dir = f.parentFile ?: throw java.io.IOException("no folder")
                    val target = File(dir, app.videobrowser.player.player.ExportPlan.unique(name) { File(dir, it).exists() })
                    if (!f.renameTo(target)) throw java.io.IOException("the file couldn't be renamed")
                    ref.copy(uri = Uri.fromFile(target).toString(), name = target.name)
                }
            }
            // A video in the phone's gallery.
            u.scheme == "content" && u.authority == MediaStore.AUTHORITY -> {
                if (Build.VERSION.SDK_INT >= 29) {
                    val n = cr.update(u, android.content.ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
                    if (n == 0) throw java.io.IOException("Android didn't rename it")
                    ref.copy(name = shownName(u, MediaStore.MediaColumns.DISPLAY_NAME) ?: name)
                } else {
                    @Suppress("DEPRECATION")
                    val path = shownName(u, MediaStore.MediaColumns.DATA) ?: throw java.io.IOException("Android didn't say where it is")
                    val f = File(path)
                    val target = File(f.parentFile, name)
                    if (target.exists()) throw java.io.IOException("a video with that name is already in its folder")
                    if (!f.renameTo(target)) throw java.io.IOException("the file couldn't be renamed")
                    @Suppress("DEPRECATION")
                    cr.update(u, android.content.ContentValues().apply { put(MediaStore.MediaColumns.DATA, target.path); put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
                    android.media.MediaScannerConnection.scanFile(context, arrayOf(f.path, target.path), null, null)
                    ref.copy(name = name)
                }
            }
            // A file opened from a file manager, or in a folder picked for the private area.
            u.scheme == "content" && DocumentsContract.isDocumentUri(context, u) -> {
                val nu = DocumentsContract.renameDocument(cr, u, name) ?: u
                ref.copy(uri = nu.toString(), name = shownName(nu, android.provider.OpenableColumns.DISPLAY_NAME) ?: name)
            }
            // A video saved on Android 8 or 9 (named by its path).
            u.scheme == "file" -> {
                val f = File(u.path!!)
                val target = File(f.parentFile, name)
                if (target.exists()) throw java.io.IOException("a video with that name is already in its folder")
                if (!f.renameTo(target)) throw java.io.IOException("the file couldn't be renamed")
                android.media.MediaScannerConnection.scanFile(context, arrayOf(f.path, target.path), null, null)
                ref.copy(uri = Uri.fromFile(target).toString(), name = name)
            }
            else -> throw UnsupportedOperationException("VB Player can't rename this one")
        }
    }

    /* ---------- 🔒 the vault ---------- */

    /**
     * 🔒 Hide: videos from the phone's gallery move into the vault, out of the gallery, so other apps
     * can't see them; the rest (PC links, files hidden by other apps) are hidden in VB Player.
     * Each becomes private once it's in the vault, so one that couldn't be moved is still in the list
     * and still picked. [after]: the screen's list, once some are hidden.
     */
    fun confirmHide(refs: List<VideoRef>, after: () -> Unit) {
        if (Vault.busy()) { stillMoving(); return }
        val gallery = refs.filter { Vault.canMoveIn(it) }
        val n = gallery.size
        val what = if (n == 1) "it" else "them"
        AlertDialog.Builder(activity)
            .setTitle(if (refs.size == 1) "🔒 Hide “${refs[0].name}”" else "🔒 Hide ${refs.size} videos")
            .setMessage(
                "VB Player moves ${if (n == 1) "the video" else "the $n videos"} out of the phone's gallery into its vault, " +
                    "so WhatsApp, Photos, the Files app and other apps can't see $what. Android may ask you to allow removing $what from the gallery.\n\n" +
                    "In the vault, $what live${if (n == 1) "s" else ""} only in VB Player: uninstalling VB Player or clearing its storage deletes $what. " +
                    "🔓 Unhide puts a video back in the gallery.\n\nCopies online (Google Photos) or already sent to someone stay where they are." +
                    (if (refs.size > n) "\n\n${refs.size - n} of them ${if (refs.size - n == 1) "isn't" else "aren't"} in the gallery, so ${if (refs.size - n == 1) "it's" else "they're"} just hidden in VB Player." else ""),
            )
            .setPositiveButton("Move into the vault") { _, _ ->
                // The rest (PC links, files hidden by other apps) have nothing to move.
                val rest = refs.filterNot { Vault.canMoveIn(it) }
                if (rest.isNotEmpty()) { Store.setPrivate(rest, true); after() }
                moveIntoVault(gallery, ask = false)
            }
            .setNeutralButton("Only hide in VB Player") { _, _ ->
                Store.setPrivate(refs, true)
                after()
                Toast.makeText(activity, "Hidden in VB Player only: ${if (n == 1) "it's" else "they're"} still in the phone's gallery", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * 🔒 Moves gallery videos (already hidden) into the vault, after saying what that means unless [ask]
     * is false. [join]: one the vault has already, every byte, under any name, only leaves the gallery.
     */
    fun moveIntoVault(refs: List<VideoRef>, ask: Boolean = true, join: Boolean = false) {
        val list = refs.filter { Vault.canMoveIn(it) }
        if (list.isEmpty()) return
        if (Vault.busy()) { stillMoving(); return }
        if (ask) {
            val n = list.size
            val what = if (n == 1) "it" else "them"
            // Copied before, and Android didn't remove the gallery's then: only that is left to do.
            val copied = Vault.copiedFrom(activity).let { have -> list.all { it.uri in have } }
            AlertDialog.Builder(activity)
                .setTitle(
                    if (copied || join) (if (n == 1) "🔒 Take “${list[0].name}” out of the gallery?" else "🔒 Take $n videos out of the gallery?")
                    else if (n == 1) "🔒 Move “${list[0].name}” into the vault?" else "🔒 Move $n videos into the vault?",
                )
                .setMessage(
                    if (join) "${if (n == 1) "It's" else "Each is"} compared with what's in the vault, byte for byte. If the vault has it already, it just leaves the gallery; if not, it's moved into the vault first. " +
                        (if (allFiles()) "" else "Android asks you first: tap Allow. ") +
                        "Then the vault's is the only copy on this phone: uninstalling VB Player or clearing its storage deletes it."
                    else if (copied) "The vault has ${if (n == 1) "its copy" else "their copies"} already. VB Player compares ${if (n == 1) "the two" else "each two"} once more, then removes the gallery's. " +
                        (if (allFiles()) "" else "Android asks you first: tap Allow. ") +
                        "Then the vault's is the only copy: uninstalling VB Player or clearing its storage deletes $what."
                    else
                    "They leave the phone's gallery, so WhatsApp, Photos and other apps can't see $what. Android may ask you to allow removing $what from the gallery.\n\n" +
                        "In the vault, $what live${if (n == 1) "s" else ""} only in VB Player: uninstalling VB Player or clearing its storage deletes $what. " +
                        "🔓 Unhide puts a video back in the gallery.",
                )
                .setPositiveButton(if (copied || join) "Take out" else "Move into the vault") { _, _ -> moveIntoVault(list, ask = false, join = join) }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        // The copies are made before the gallery's go, so for a while both take room.
        val need = Vault.bytesToCopy(activity, list, join)
        val free = Vault.freeBytes(activity)
        if (need > 0 && need + ROOM_TO_SPARE > free) {
            // As many as there is room for, in the order picked; each batch's originals go, which makes room for the next.
            val copied = Vault.copiedFrom(activity)
            val fit = VaultBatch.fitting(list.map { if (it.uri in copied) 0L else it.size }, free - ROOM_TO_SPARE).map { list[it] }
            val rest = list.size - fit.size
            AlertDialog.Builder(activity)
                .setTitle(if (list.size == 1) "Not enough room to move it" else "Not enough room to move them all at once")
                .setMessage(
                    "Moving makes a copy first, then removes the gallery's: it needs ${Format.size(need + ROOM_TO_SPARE)} free, and the phone has ${Format.size(free)}. " +
                        (if (fit.isEmpty()) "Free up some space, then try again. " else "There's room for ${fit.size} of them now. The other $rest can go after that, once these have left the gallery. ") +
                        "Nothing is unpicked until it has moved.",
                )
                .apply {
                    if (fit.isEmpty()) setPositiveButton("OK", null)
                    else setPositiveButton("Move ${fit.size} now") { _, _ -> moveIntoVault(fit, ask = false, join = join) }.setNegativeButton("Not now", null)
                }
                .show()
            return
        }
        Vault.start(activity, list, into = true, join = join)
        showVault()
    }

    /** 🔓 Unhide: videos kept in VB Player's own storage go into the phone's gallery. */
    fun confirmPutBack(refs: List<VideoRef>) {
        val list = refs.filter { app.videobrowser.player.edits.VideoFiles.isPrivateFile(activity, it.uri) }
        if (list.isEmpty()) return
        if (Vault.busy()) { stillMoving(); return }
        val n = list.size
        AlertDialog.Builder(activity)
            .setTitle(if (n == 1) "🔓 Put “${list[0].name}” back in the gallery?" else "🔓 Put $n videos back in the gallery?")
            .setMessage(
                "${if (n == 1) "It goes" else "They go"} back where ${if (n == 1) "it was" else "they were"} in the phone's storage (or Movies/VB Player), " +
                    "and WhatsApp, Photos and other apps can see ${if (n == 1) "it" else "them"} again. Clips and history stay with ${if (n == 1) "it" else "them"}.",
            )
            .setPositiveButton("Put back") { _, _ ->
                if (Build.VERSION.SDK_INT <= 28 && androidx.core.content.ContextCompat.checkSelfPermission(activity, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    Toast.makeText(activity, "VB Player needs access to the phone's storage for this: allow it in Android's settings", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                Vault.start(activity, list, into = false)
                showVault()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun stillMoving() = Toast.makeText(activity, "Still moving the last ones. These stay picked: try again when that's done.", Toast.LENGTH_LONG).show()

    private fun vaultChanged(dealtWith: List<VideoRef> = emptyList()) { onVaultChanged?.invoke(dealtWith) }

    /** 🔒 Some couldn't be moved: how many and why. They're as they were, and still picked. */
    private fun couldntMove(job: Vault.Job) {
        val n = job.failed.size
        val left = job.refs.size - job.done.size - n
        AlertDialog.Builder(activity)
            .setTitle(if (job.refs.size == 1) "Couldn't move it" else "Moved ${job.done.size} of ${job.refs.size}")
            .setMessage(
                (if (n > 0) "${if (n == 1) "1 video" else "$n videos"} couldn't be moved: ${job.problem ?: "a problem copying"}. " else "") +
                    (if (left > 0) "${if (left == 1) "1 video was" else "$left videos were"} left when you stopped. " else "") +
                    (if (job.into) "${if (n + left == 1) "It's" else "They're"} still in the gallery, and still picked, so you can try again."
                    else "${if (n + left == 1) "It's" else "They're"} still in the vault, and still picked, so you can try again."),
            )
            .setPositiveButton("OK", null)
            .show()
    }

    /** How the move is going (a box with a bar), or, once it's done, what happened. */
    private fun showVault() {
        if (activity.isFinishing || activity.isDestroyed) return
        // 🎭 A decoy session: a move the real session started isn't shown (its videos' names, and a
        // Stop that would end it), and once done it waits for the real PIN to be taken and reported.
        if (app.videobrowser.player.data.Privacy.decoy) { progress?.dismiss(); progress = null; return }
        val job = Vault.current
        if (job != null && !job.finished) {
            val box = progress ?: run {
                val bar = android.widget.ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; id = android.R.id.progress }
                val label = activity.text("", 14f, R.color.text).apply { id = android.R.id.text1 }
                val content = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(activity.dp(22), activity.dp(8), activity.dp(22), 0)
                    addView(label)
                    addView(bar)
                }
                AlertDialog.Builder(activity)
                    .setTitle(if (job.into) "🔒 Moving into the vault" else "🔓 Putting back in the gallery")
                    .setView(content)
                    .setCancelable(false)
                    .setNegativeButton("Stop") { _, _ -> job.cancelled = true }
                    .show().also { progress = it }
            }
            val total = maxOf(1L, job.total)
            box.findViewById<android.widget.ProgressBar>(android.R.id.progress)?.progress = (job.copied * 1000 / total).toInt().coerceIn(0, 1000)
            box.findViewById<android.widget.TextView>(android.R.id.text1)?.text =
                "${minOf(job.index + 1, job.refs.size)} of ${job.refs.size}: ${job.refs.getOrNull(job.index)?.name ?: ""}\n" +
                    "${Format.size(job.copied)} of ${Format.size(job.total)}"
            return
        }
        progress?.dismiss()
        progress = null
        // Done: the screen showing takes it (one that's paused would miss Android's question).
        if (!activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val done = Vault.take() ?: return
        vaultChanged()
        if (done.done.size < done.refs.size) couldntMove(done)
        if (done.into) {
            removeOriginals(done.done.map { it.first }, askAgain = true)
        } else {
            val n = done.done.size
            if (n > 0) Toast.makeText(activity, "🔓 ${if (n == 1) "1 video" else "$n videos"} back in the gallery", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Removes the gallery's originals of videos now in the vault: at once where VB Player may
     * (ones it put there, or with All files access), else after Android asks the user.
     */
    private fun removeOriginals(refs: List<VideoRef>, askAgain: Boolean) {
        val list = refs.filter { Vault.canMoveIn(it) }
        if (list.isEmpty()) { if (refs.isNotEmpty()) { vaultChanged(refs); moved(refs) }; return }
        val app = activity.applicationContext
        io.execute {
            val gone = ArrayList<VideoRef>()
            val ask = ArrayList<VideoRef>()
            for (r in list) {
                val uri = Uri.parse(r.uri)
                try {
                    if (app.contentResolver.delete(uri, null, null) > 0 || !exists(uri)) gone += r else ask += r
                } catch (e: SecurityException) {
                    ask += r
                } catch (e: Exception) {
                    if (!exists(uri)) gone += r else ask += r
                }
            }
            main.post {
                if (activity.isDestroyed) return@post
                if (gone.isNotEmpty()) { onDeleted(gone); told(gone); vaultChanged(gone) }
                when {
                    ask.isEmpty() -> moved(list)
                    askAgain -> askToRemove(ask)
                    else -> stillInGallery(ask, Still.STAYED)
                }
            }
        }
    }

    private fun exists(uri: Uri): Boolean = runCatching {
        activity.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count > 0 } ?: false
    }.getOrDefault(true)

    private fun askToRemove(refs: List<VideoRef>) {
        val uris = refs.map { Uri.parse(it.uri) }
        val sender = runCatching {
            if (Build.VERSION.SDK_INT >= 30) MediaStore.createDeleteRequest(activity.contentResolver, uris).intentSender
            else if (Build.VERSION.SDK_INT == 29) Android10.deleteRequest(activity.contentResolver, uris[0])
            else null
        }.getOrNull()
        if (sender == null) { stillInGallery(refs, Still.NO_QUESTION); return }
        removing = refs
        beforeSystemPrompt()
        askRemove.launch(IntentSenderRequest.Builder(sender).build())
    }

    /** [refs], the gallery's originals, are gone from it. Whether another copy is still there is looked at, never taken for granted. */
    private fun moved(refs: List<VideoRef>) {
        movedMessage(refs.size)
        if (looksAfter) lookForCopies(refs)
    }

    /** 🔍 Other copies in the gallery of videos that just went into the vault. Names none: this can be the public library. */
    private fun lookForCopies(refs: List<VideoRef>) {
        val app = activity.applicationContext
        val uris = refs.mapTo(HashSet()) { it.uri }
        Exposed.later {
            val moved = Vault.entries(app).filter { it.from in uris }.mapTo(HashSet()) { it.ref.uri }
            if (moved.isEmpty()) return@later
            val r = Exposed.look(app, { it.uri in moved }, Exposed.QUICK_MS, { activity.isDestroyed }) ?: return@later
            // (An original of theirs Android left there has had its own question.)
            val n = r.finds.count { it.copy.uri !in uris }
            if (n > 0) main.post { otherCopies(n) }
        }
    }

    private fun otherCopies(n: Int) {
        if (activity.isFinishing || activity.isDestroyed || Privacy.decoy) return
        val open = Privacy.unlocked
        AlertDialog.Builder(activity)
            .setTitle(if (n == 1) "⚠ Another copy is still in the gallery" else "⚠ $n other copies are still in the gallery")
            .setMessage(
                "What you moved is in the vault. But the phone's gallery also has ${if (n == 1) "a video that is" else "videos that are"} the same, or very like it, under another name or in another folder. " +
                    "WhatsApp, Messages and other apps can still see ${if (n == 1) "that one" else "those"}." +
                    (if (open) "" else "\n\nTo look at ${if (n == 1) "it" else "them"}: 🔒 Private → ⋮ → ${ExposedActivity.TITLE}"),
            )
            .setPositiveButton(if (open) "Show me" else "OK") { _, _ ->
                if (open && Privacy.unlocked) activity.startActivity(ExposedActivity.intent(activity))
            }
            .apply { if (open) setNegativeButton("Later", null) }
            .show()
    }

    private fun movedMessage(n: Int) {
        Toast.makeText(
            activity,
            "🔒 ${if (n == 1) "1 video" else "$n videos"} moved into the vault and out of the gallery. Type your PIN in Search to see ${if (n == 1) "it" else "them"}.",
            Toast.LENGTH_LONG,
        ).show()
    }

    /** Why the gallery still has its originals. */
    private enum class Still { NOT_ALLOWED, NO_QUESTION, STAYED }

    private fun allFiles() = Build.VERSION.SDK_INT >= 30 && runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    /** 🔒 Android's switch that lets VB Player take videos out of the gallery without a question each time. */
    private fun askAllFiles(refs: List<VideoRef>) {
        if (Build.VERSION.SDK_INT < 30) return
        AlertDialog.Builder(activity)
            .setTitle("Allow “All files access”")
            .setMessage(
                "With it VB Player can take videos out of the gallery itself, without Android asking each time. It also lets VB Player read and change the other shared files on this phone; you can turn it off again there.\n\n" +
                    "On the next screen, turn on “Allow access to manage all files”, then come back: ${if (refs.size == 1) "the video leaves" else "the ${refs.size} videos leave"} the gallery then.",
            )
            .setPositiveButton("Continue") { _, _ ->
                afterAccess = refs
                beforeSystemPrompt()
                val exact = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${activity.packageName}"))
                runCatching { activity.startActivity(exact) }
                    .onFailure { runCatching { activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    /** The gallery's originals weren't removed ([why]): the vault has its copies, the gallery still has them too. */
    private fun stillInGallery(refs: List<VideoRef>, why: Still) {
        if (activity.isFinishing || activity.isDestroyed) return
        vaultChanged()
        val n = refs.size
        AlertDialog.Builder(activity)
            .setTitle(if (n == 1) "Still in the gallery" else "$n still in the gallery")
            .setMessage(
                when (why) {
                    Still.NOT_ALLOWED -> "Android asked whether VB Player may delete ${if (n == 1) "it" else "them"} from the gallery, and the answer wasn't Allow"
                    Still.NO_QUESTION -> "Android wouldn't let VB Player ask to remove ${if (n == 1) "it" else "them"} from the gallery"
                    Still.STAYED -> "Android didn't remove ${if (n == 1) "it" else "them"} from the gallery, though it was allowed"
                } + ", so other apps can still see ${if (n == 1) "it" else "them"} there. The vault has ${if (n == 1) "its copy" else "their copies"}, safe.\n\n" +
                    (if (why == Still.NOT_ALLOWED) "Try again, and tap Allow in Android's box. " else "") +
                    "Later: 🔒 Private → 🔒 Take ${if (n == 1) "it" else "them"} out of the gallery, at the top.",
            )
            .apply { if (Build.VERSION.SDK_INT >= 30 && !allFiles()) setNeutralButton("All files access…") { _, _ -> askAllFiles(refs) } }
            .setPositiveButton("Try again") { _, _ -> removeOriginals(refs, askAgain = true) }
            .setNegativeButton("Later", null)
            .show()
    }

    /* ---------- info ---------- */

    /** ℹ️ A video's details; with [canRename], a ✏ Rename button too. */
    fun showInfo(ref: VideoRef, canRename: Boolean = false) {
        val app = activity.applicationContext
        io.execute {
            val rows = infoRows(ref, app)
            val onMap = FlightMapActivity.forVideo(app, ref)
            main.post {
                // Closed, or recreated (turned) while reading the file: there's no window to show it on.
                if (activity.isFinishing || activity.isDestroyed) return@post
                val html = rows.joinToString("<br>") { (k, v) -> "<b>${esc(k)}</b>: ${esc(v)}" }
                val tv = activity.text("", 15f, R.color.text).apply {
                    text = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
                    setPadding(activity.dp(22), activity.dp(12), activity.dp(22), activity.dp(8))
                    setLineSpacing(0f, 1.2f)
                    setTextIsSelectable(true)
                }
                AlertDialog.Builder(activity)
                    .setTitle("ℹ️ ${ref.name}")
                    .setView(ScrollView(activity).apply { addView(tv) })
                    .setPositiveButton("OK", null)
                    .apply { if (canRename && ref.onPhone) setNeutralButton("✏ Rename") { _, _ -> rename(ref) } }
                    .apply { if (onMap != null) setNegativeButton("🗺 Map") { _, _ -> activity.startActivity(onMap) } }
                    .show()
            }
        }
    }

    private fun esc(s: String) = Html.escapeHtml(s)

    /** Everything worth knowing about a video, in plain words. */
    private fun infoRows(ref: VideoRef, context: android.content.Context): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        val uri = Uri.parse(ref.uri)
        rows += "Name" to ref.name
        rows += "Where" to where(ref, context)
        if (ref.size > 0) rows += "Size" to "${Format.size(ref.size)} (${String.format(Locale.US, "%,d", ref.size)} bytes)"
        // Tracks: codecs, picture, frame rate.
        var dur = ref.durationMs
        if (ref.onPhone) runCatching {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(context, uri, null)
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (f.containsKey(MediaFormat.KEY_DURATION)) dur = maxOf(dur, f.getLong(MediaFormat.KEY_DURATION) / 1000)
                    if (mime.startsWith("video/")) {
                        val w = f.getInteger(MediaFormat.KEY_WIDTH)
                        val h = f.getInteger(MediaFormat.KEY_HEIGHT)
                        val fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrNull() else null
                        rows += "Picture" to "${w}×$h${Format.res(w, h).let { if (it.isNotEmpty()) " ($it)" else "" }}${fps?.let { ", $it fps" } ?: ""}"
                        rows += "Video" to codec(mime)
                    } else if (mime.startsWith("audio/")) {
                        val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                        val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                        rows += "Sound" to codec(mime) + (if (ch > 0) ", ${if (ch == 1) "mono" else if (ch == 2) "stereo" else "$ch channels"}" else "") +
                            (if (rate > 0) ", ${rate / 1000.0} kHz" else "")
                    }
                }
            } finally {
                ex.release()
            }
        }
        if (dur > 0) rows += "Length" to Format.dur(dur)
        if (dur > 0 && ref.size > 0) rows += "Bit rate" to String.format(Locale.US, "%.1f Mbit/s", ref.size * 8.0 / (dur / 1000.0) / 1_000_000)
        if (ref.modified > 0) rows += "Date" to Format.date(ref.modified)
        app.videobrowser.player.drone.FlightStore.info(context, ref)?.let { rows += it }
        val rec = Store.get(ref.key)
        if (rec != null) {
            if (rec.views > 0) rows += "Watched" to "${rec.views} time${if (rec.views == 1) "" else "s"}" + (if (rec.last > 0) ", last on ${Format.date(rec.last)}" else "")
            if (rec.playMs > 60_000) rows += "Time watched" to Format.dur(rec.playMs)
            if (rec.pos > 0) rows += "Stopped at" to Format.dur(rec.pos)
            if (rec.clips.isNotEmpty()) rows += "Clips" to rec.clips.size.toString()
            if (rec.tags.isNotEmpty()) rows += "Tags" to rec.tags.joinToString(", ")
            if (rec.speed > 0f && rec.speed != 1f) rows += "Opens at" to Format.speed(rec.speed)
            // 🧾 What was done to the file, newest first.
            Store.log(ref.key).asReversed().forEachIndexed { i, (at, what) -> rows += (if (i == 0) "History" else "") to "${Format.date(at)}: $what" }
        }
        if (Store.isPrivate(ref.key)) rows += "Private" to "yes: only shown in the private area"
        return rows
    }

    private fun where(ref: VideoRef, context: android.content.Context): String {
        val uri = Uri.parse(ref.uri)
        return when {
            ref.isStored -> "Only on your PC (VB Desk)"
            ref.isRemote -> "Video Browser on the PC (${uri.host})"
            uri.scheme == "file" -> uri.path ?: ref.uri
            ref.uri.startsWith("content://media/") -> runCatching {
                @Suppress("DEPRECATION")
                context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull() ?: (ref.folder.ifEmpty { "Phone" })
            else -> "Picked folder: ${ref.folder}"
        }
    }

    private fun codec(mime: String): String = when (mime) {
        "video/avc" -> "H.264"
        "video/hevc" -> "H.265 (HEVC)"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/av01" -> "AV1"
        "video/mp4v-es" -> "MPEG-4"
        "video/3gpp" -> "H.263"
        "video/mpeg2" -> "MPEG-2"
        "audio/mp4a-latm" -> "AAC"
        "audio/mpeg" -> "MP3"
        "audio/opus" -> "Opus"
        "audio/vorbis" -> "Vorbis"
        "audio/ac3" -> "AC-3"
        "audio/eac3" -> "E-AC-3"
        "audio/flac" -> "FLAC"
        else -> mime.substringAfter('/')
    }
}
