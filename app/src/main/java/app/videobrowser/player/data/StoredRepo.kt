package app.videobrowser.player.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.security.MessageDigest

/**
 * 🖥 The videos whose file is only on the PC (ROADMAP-5 §13.5), next to [MediaRepo] and
 * [HiddenRepo]. Each is a saved record whose address is `vbstore:<file id>`: the record is all the
 * phone has of it, so [Store] never drops one on its own.
 */
object StoredRepo {
    /** What VB Player knows is on the PC. Lane 3A's index answers; until then, nothing is known. */
    fun interface Index { fun holds(fileId: String): Boolean }

    @Volatile var index: Index = Index { false }

    /** The stored videos [v] may see (none under the 🎭 decoy PIN), by name. */
    fun list(v: Store.Viewer): List<VideoRef> =
        Store.all(v).map { it.ref }.filter { it.isStored }.sortedBy { it.name.lowercase() }

    /* ---------- pictures ---------- */

    private const val PICTURES = "stored video pictures"

    private fun dir(c: Context) = File(c.noBackupFilesDir, "offload/posters")

    private fun nameOf(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) } + ".jpg"

    /** 🔒 A video that becomes private leaves no picture outside the private area (nor anywhere on disk). */
    private val step = PrivacyShift.FileStep(PICTURES, ::dir, ::nameOf, keepPrivate = false)

    /** When the app starts: follows videos into the private area, and lets go of pictures nothing needs. */
    fun start(context: Context) {
        val c = context.applicationContext ?: context
        PrivacyShift.register(step)
        if (dir(c).list().isNullOrEmpty()) return
        Thread { runCatching { prune(c) } }.apply { name = "vb-stored-pictures"; isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /**
     * Keeps [picture] of the public video [ref] for its tile, once its file here is gone: to be
     * called before that. False, with nothing kept, for a private video (its pictures are never
     * written) or when it can't be saved.
     */
    fun keepPoster(context: Context, ref: VideoRef, picture: Bitmap): Boolean {
        if (Store.isPrivateNow(ref)) return false
        val f = step.publicFile(context, ref.key)
        val saved = runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.outputStream().use { check(picture.compress(Bitmap.CompressFormat.JPEG, 80, it)) }
            check(tmp.renameTo(f))
        }.isSuccess
        // Hidden while it was being written.
        if (Store.isPrivateNow(ref)) { f.delete(); return false }
        return saved
    }

    /** The picture kept for [ref], or null (always for a private video). Off the main thread. */
    fun poster(context: Context, ref: VideoRef): Bitmap? {
        if (Store.isPrivateNow(ref)) return null
        val f = step.publicFile(context, ref.key)
        return if (f.isFile) BitmapFactory.decodeFile(f.path) else null
    }

    /**
     * Pictures of videos no longer stored (back on the phone, or deleted) go. One less than a day
     * old stays: it's kept just before its video's file goes.
     */
    internal fun prune(context: Context, now: Long = System.currentTimeMillis()) {
        // Saved data that couldn't be read says nothing about which are needed.
        if (!Store.loaded) return
        val needed = list(Store.Viewer(private = false, decoy = false)).mapTo(HashSet()) { nameOf(it.key) }
        dir(context).listFiles()?.forEach { f ->
            if (f.isFile && f.name !in needed && now - f.lastModified() > 86_400_000L) f.delete()
        }
    }

    /** For tests. */
    fun resetForTest() { index = Index { false } }
}
