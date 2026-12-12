package app.videobrowser.player.ui

import android.net.Uri
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.videobrowser.player.data.LibraryBackupInput
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import java.text.NumberFormat

/**
 * A picker result opens a review, never a write. Restore the exact checked snapshot even if
 * a cloud provider subsequently changes the document. Do not retain the JSON across recreation.
 */
internal class LibraryRecovery(
    private val host: SettingsActivity,
    private val refresh: () -> Unit,
    private val pick: () -> Unit,
) : DefaultLifecycleObserver {
    init { host.lifecycle.addObserver(this) }

    private var dialog: AlertDialog? = null
    private var ownUnlock = false
    @Volatile private var ticket = 0
    var busy = false
        private set

    private fun showing() = !host.isDestroyed && !host.isFinishing &&
        host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun lockIfNeeded() {
        if (ownUnlock) { ownUnlock = false; Privacy.lock() }
    }

    private var stopRead: (() -> Unit)? = null

    private fun cancel() {
        ticket++
        busy = false
        stopRead?.invoke()
        stopRead = null
    }

    override fun onStop(owner: LifecycleOwner) {
        cancel()
        dialog?.dismiss()
        dialog = null
        lockIfNeeded()
    }

    private fun display(builder: AlertDialog.Builder, onClose: () -> Unit = {}) {
        if (!showing()) { lockIfNeeded(); return }
        dialog?.dismiss()
        val d = PrivacyDialogs.protect(builder.create(), host)
        d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        d.setOnDismissListener { if (dialog === d) { dialog = null; onClose() } }
        dialog = d
        d.show()
    }

    private fun info(title: String, message: String) {
        display(AlertDialog.Builder(host).setTitle(title).setMessage(message)
            .setPositiveButton("Done", null).setNeutralButton("Choose file") { _, _ -> pick() })
    }

    fun guide() = info("Move saved work to this player", """
        Keep the old player installed. Each version has its own storage. Never clear the old app until you've checked your videos, clips and timelines here.

        In the original player, unlock the private area and save a library backup in Settings. Check the file size. A zero-byte file contains nothing to recover.

        Copy ordinary videos first. For encrypted .vbv originals, recover the matching PC vault key, then verify and import the originals in PC vault before restoring the JSON. Imported videos occupy space in this app's private storage.

        Choose the JSON here to review what matches. You can close the review without importing anything. The JSON can carry clips, cuts, marks, edits and playlists. It does not include video files, render jobs, the PIN or the vault key.
    """.trimIndent())

    fun open(uri: Uri) {
        if (busy || !showing() || Privacy.decoy) return
        busy = true
        val id = ++ticket
        display(AlertDialog.Builder(host).setTitle("Checking backup")
            .setMessage("Reading the file and comparing it with this library.")
            .setCancelable(false).setNegativeButton("Cancel") { _, _ -> cancel() })
        val signal = android.os.CancellationSignal()
        val source = java.util.concurrent.atomic.AtomicReference<java.io.InputStream?>()
        stopRead = {
            Thread {
                runCatching { signal.cancel() }
                runCatching { source.getAndSet(null)?.close() }
            }.start()
        }
        Thread {
            val result = runCatching {
                var size = 0
                val resolver = host.contentResolver
                val stream = if (uri.scheme == "content")
                    resolver.openAssetFileDescriptor(uri, "r", signal)?.createInputStream()
                else resolver.openInputStream(uri)
                val text = requireNotNull(stream).use { input ->
                    source.set(input)
                    signal.throwIfCanceled()
                    LibraryBackupInput.read(input) { size = it }
                }
                if (id != ticket) return@Thread
                val report = Store.previewRestore(text) ?: throw LibraryBackupInput.Problem(
                    Store.lastError?.message ?: "No restorable records were found in this backup."
                )
                Triple(text, report, size)
            }
            source.set(null)
            host.runOnUiThread {
                if (id != ticket || !showing()) return@runOnUiThread
                stopRead = null
                busy = false
                dialog?.dismiss()
                if (Privacy.decoy) return@runOnUiThread
                result.onSuccess { (text, report, size) ->
                    if (report.hasPrivate && Privacy.hasPin() && !Privacy.unlocked) {
                        display(AlertDialog.Builder(host).setTitle("Unlock to compare")
                            .setMessage("Unlock the private area to review this backup against the full library.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Unlock") { _, _ ->
                                Unlock.open(host) {
                                    if (id == ticket && showing() && Privacy.unlocked && !Privacy.decoy) {
                                        ownUnlock = true
                                        review(text, report, id, size)
                                    } else Privacy.lock()
                                }
                            })
                    } else review(text, report, id, size)
                }.onFailure {
                    val reason = (it as? LibraryBackupInput.Problem)?.hint
                        ?: "The file could not be read. Check folder access or try a copy saved on this phone."
                    info("Can't use this backup", "$reason\n\nNothing was imported.")
                }
            }
        }.start()
    }

    private fun review(text: String, r: Store.RestorePreview, id: Int, size: Int) {
        val c = r.contents
        val message = buildString {
            append("Checked JSON · ${NumberFormat.getIntegerInstance().format(size)} bytes\n")
            append("${c.videos} videos (${c.privateVideos} private), ${c.clips} clips, ${c.marks} marks, ${c.edits} edits and ${c.playlists} playlists.")
            append("\n\nNew here\n${r.newVideos} video records, ${r.newClips} clips, ${r.newMarks} marks, ${r.newRemovals} saved cuts, ${r.newEdits} edits and ${r.newPlaylists} playlists.")
            if (r.libraryScanned) {
                append("\n\nLocal files\n${r.matched} matched, ${r.missing} missing, ${r.ambiguous} with multiple matches.")
                if (r.missing + r.ambiguous > 0) append(" Unmatched records are kept. Check the originals before removing anything from the old player.")
            } else append("\n\nLocal files have not been scanned. Open the library first to check matches.")
            if (r.conflicts > 0) append("\n\n${r.conflicts} items differ from your saved versions. Choose how to handle them in the next step.")
            if (Store.writeBlocked) append("\n\nThis library could not load. Recovery will preserve a copy of the unreadable file.")
            if (r.hasPrivate && !Privacy.hasPin()) append("\n\nSet a PIN to protect private records before importing.")
            append("\n\nRestoring combines saved work and watch history. The file contains no videos or render jobs. Close to leave this library unchanged.")
        }
        var proceeding = false
        display(AlertDialog.Builder(host).setTitle("Review backup").setMessage(message)
            .setNegativeButton("Close", null)
            .setPositiveButton(if (r.conflicts > 0) "Review changes" else "Restore") { _, _ ->
                proceeding = true
                if (r.conflicts == 0) confirm(text, r, id, false)
                else display(AlertDialog.Builder(host).setTitle("Keep changed versions?")
                    .setMessage("Keep local skips the ${r.conflicts} differing items. Keep both adds the changed copies separately. Both choices merge the other records and preserve your existing versions.")
                    .setPositiveButton("Keep both") { _, _ -> confirm(text, r, id, true) }
                    .setNegativeButton("Keep local") { _, _ -> confirm(text, r, id, false) }
                    .setNeutralButton("Cancel", null)) { if (!busy) lockIfNeeded() }
            }) { if (!proceeding) lockIfNeeded() }
    }

    private fun confirm(text: String, r: Store.RestorePreview, id: Int, both: Boolean) {
        if (busy || id != ticket || !showing() || Privacy.decoy) { lockIfNeeded(); return }
        if (r.hasPrivate && !Privacy.hasPin()) {
            display(PinDialogs.pinSetup(host, allowed = { id == ticket && showing() && !Privacy.hasPin() }) {
                if (showing() && id == ticket && !Privacy.decoy) {
                    Privacy.unlock()
                    ownUnlock = true
                    confirm(text, r, id, both)
                }
            })
            return
        }
        if (r.hasPrivate && !Privacy.unlocked) {
            lockIfNeeded()
            info("Private area locked", "Choose the backup again and unlock before restoring.")
            return
        }
        busy = true
        display(AlertDialog.Builder(host).setTitle("Restoring backup")
            .setMessage("Saving the combined library on this phone.").setCancelable(false))
        Store.restoreAsync(text, both, active = { id == ticket && showing() && !Privacy.decoy }) { n ->
            host.runOnUiThread {
                if (id != ticket || !showing()) return@runOnUiThread
                busy = false
                lockIfNeeded()
                val showCounts = !Privacy.decoy && (!r.hasPrivate || Privacy.unlocked)
                refresh()
                val msg = when {
                    n == null -> Store.lastError?.message ?: "The combined library could not be saved. Check free space and try again."
                    !showCounts -> "The library was saved."
                    else -> buildString {
                        append("Saved ${n.videos} video records. Added ${n.newClips} clips, ${n.newMarks} marks, ${n.newRemovals} cuts, ${n.edits} edits and ${n.playlists} playlists.")
                        if (n.conflicts > 0) append(if (both) "\n\nKept both versions of ${n.conflicts} changed items." else "\n\nKept local versions of ${n.conflicts} changed items.")
                        append("\n\nCheck playback and timelines before removing the original app.")
                    }
                }
                display(AlertDialog.Builder(host).setTitle(if (n == null) "Restore failed" else "Library saved")
                    .setMessage(msg).setPositiveButton("Done", null))
            }
        }
    }
}
