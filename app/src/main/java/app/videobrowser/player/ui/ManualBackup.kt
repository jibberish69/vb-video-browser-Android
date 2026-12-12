package app.videobrowser.player.ui

import android.content.ContentResolver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import app.videobrowser.player.data.BackupWriter
import app.videobrowser.player.data.Store
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** A single export can finish across rotation. No activity or private payload goes in a Bundle. */
internal class ManualBackup : ViewModel() {
    sealed interface Result {
        class Pick(val report: BackupWriter.Report) : Result
        class Ready(val uri: Uri, val prepared: BackupWriter.Prepared) : Result
        class Saved(val report: BackupWriter.Report) : Result
        class Failed(val reason: String, val unverified: Boolean = false) : Result
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var pending: Result? = null
    private var closed = false
    private val blank = AtomicReference<Pair<ContentResolver, Uri>?>(null)
    val awaitingChoice get() = blank.get()?.second?.takeUnless { busy }
    private var interrupted = false
    var busy = false
        private set
    var writing = false
        private set
    var preflight: BackupWriter.Report? = null
    var onChange: (() -> Unit)? = null

    fun takeResult(): Result? = pending?.also { pending = null; busy = false }

    internal fun awaitForTest() { worker.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) }

    fun picked(resolver: ContentResolver, uri: Uri) { blank.set(resolver to uri) }

    /** Drop any not-yet-authorized private payload when Settings goes into the background. */
    fun pauseCheck() {
        if (busy && !writing) {
            interrupted = true
            pending = pending?.let { onReturn(it) }
        }
    }

    private fun onReturn(result: Result): Result {
        if (interrupted && ((result is Result.Ready && result.prepared.report.withPrivate) ||
            (result is Result.Pick && result.report.withPrivate))) {
            discard()
            return Result.Failed("The private backup was interrupted. Unlock again to make a new copy.")
        }
        return result
    }

    fun check(resolver: ContentResolver, withPrivate: Boolean, uri: Uri? = null) {
        submit(resolver, uri, writing = false) {
            val prepared = BackupWriter.prepare(withPrivate)
            // The picker can be open for a long time. Never take private bytes along to it.
            if (uri == null) Result.Pick(prepared.report) else Result.Ready(uri, prepared)
        }
    }

    fun save(resolver: ContentResolver, uri: Uri, prepared: BackupWriter.Prepared) {
        blank.set(null)
        submit(resolver, uri, writing = true) {
            BackupWriter.write(resolver, uri, prepared)
            Result.Saved(prepared.report)
        }
    }

    /** Only for a just-created picker document that has not been written yet. */
    fun discard() {
        val (resolver, uri) = blank.getAndSet(null) ?: return
        worker.execute { removeNewDocument(resolver, uri) }
    }

    private fun removeNewDocument(resolver: ContentResolver, uri: Uri) =
        runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)

    private fun submit(resolver: ContentResolver, uri: Uri?, writing: Boolean, block: () -> Result) {
        if (busy || closed) return
        busy = true
        interrupted = false
        this.writing = writing
        onChange?.invoke()
        worker.execute {
            val result = try {
                block()
            } catch (e: Exception) {
                blank.set(null)
                val problem = (e as? BackupWriter.Failure)?.problem
                val unverified = problem == BackupWriter.Problem.READ
                val reason = problem?.explanation ?: (e as? Store.PersistenceException)?.problem?.message
                    ?: "The library could not be prepared for backup. Keep the original data and try again."
                val cleanup = if (uri != null && !unverified && !removeNewDocument(resolver, uri))
                    "\n\nThe folder may contain an incomplete file. Do not use that file to restore." else ""
                Result.Failed(reason + cleanup, unverified)
            }
            main.post {
                if (!closed) {
                    pending = onReturn(result)
                    onChange?.invoke()
                }
            }
        }
    }

    override fun onCleared() {
        closed = true
        onChange = null
        pending = null
        // Wait behind a running check. An authorized write already owns its document.
        worker.execute { blank.getAndSet(null)?.let { (resolver, uri) -> removeNewDocument(resolver, uri) } }
        worker.shutdown()
    }
}
