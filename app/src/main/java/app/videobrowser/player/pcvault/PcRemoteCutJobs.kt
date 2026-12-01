package app.videobrowser.player.pcvault

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** One private operation at a time. A remote request keeps its ID across a process restart or lost response. */
internal object PcRemoteCutJobs {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    var busy = false
        private set
    var importGeneration = 0L
        private set
    var message = ""
        private set

    fun observe(listener: () -> Unit) { listeners.add(listener) }
    fun remove(listener: () -> Unit) { listeners.remove(listener) }
    private fun notifyChange() = listeners.toList().forEach { it() }
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "pc-cut-pending.json"))

    fun pending(context: Context): PcCutRequest? = try {
        file(context).openRead().bufferedReader().use { PcCutRequest.fromJson(JSONObject(it.readText())) }
    } catch (_: FileNotFoundException) { null }

    fun forget(context: Context) {
        if (busy) return
        file(context).delete()
        message = ""
        notifyChange()
    }

    fun render(context: Context, request: PcCutRequest, key: ByteArray) {
        if (busy || !Privacy.unlocked || Privacy.decoy) return
        val old = pending(context)
        require(old == null || old == request)
        val saved = file(context)
        val out = saved.startWrite()
        try {
            out.write(request.json().put("server", request.server).toString().toByteArray(Charsets.UTF_8))
            saved.finishWrite(out)
        } catch (ex: Exception) {
            saved.failWrite(out)
            throw ex
        }
        run(context, key, remote = true) { app -> PcRemoteCut.run(app, key, request) }
    }

    fun importFile(context: Context, uri: Uri, key: ByteArray) {
        if (busy || !Privacy.unlocked || Privacy.decoy) return
        run(context, key, remote = false) { app ->
            val cr = app.contentResolver
            val size = runCatching { cr.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1
            cr.openInputStream(uri)?.use { PcRemoteCut.importVideo(app, key, it, size) }
                ?: throw IOException("The selected file could not be opened.")
        }
    }

    private fun run(context: Context, key: ByteArray, remote: Boolean, work: (Context) -> VideoRef) {
        val app = context.applicationContext
        busy = true
        message = if (remote) "Rendering on the PC and receiving the private copy…" else "Checking and importing the encrypted file…"
        notifyChange()
        Thread({
            val result = runCatching { work(app) }
            key.fill(0)
            main.post {
                busy = false
                result.fold(onSuccess = { ref ->
                    importGeneration++
                    if (Privacy.unlocked && !Privacy.decoy) Store.setPrivate(listOf(ref), true)
                    if (remote) file(app).delete()
                    message = if (remote) "PC master saved. Android copy is in Private, under Saved from other apps."
                        else "Video imported into Private, under Saved from other apps."
                }, onFailure = { ex ->
                    message = when (ex) {
                        is VaultCrypto.Damaged -> "The file could not be authenticated with this vault key."
                        is java.net.SocketTimeoutException -> "The PC did not respond in time."
                        is java.net.ConnectException -> "Could not connect to the PC."
                        is IOException -> ex.localizedMessage?.take(180) ?: "Transfer interrupted."
                        else -> "The encrypted video could not be imported."
                    } + if (remote) " Retry this request to retrieve the same cut." else ""
                })
                notifyChange()
            }
        }, "vb-private-pc-cut").start()
    }
}
