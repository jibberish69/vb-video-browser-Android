package app.videobrowser.player.data

import android.content.Context
import android.net.Uri
import app.videobrowser.player.edits.VideoFiles
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * 💾 What the private area keeps on the phone: how much each kind takes, the biggest videos, and
 * copies of the same video kept twice. Read off the main thread (it reads files).
 */
object VaultStorage {
    enum class Kind(val label: String) {
        MOVED("Moved out of the gallery"),
        MADE("Made in VB Player"),
        FROM_APPS("Saved from other apps"),
        PICTURE("Pictures"),
    }

    /** 🔒 Where a private video came from, for the private area's chips. */
    enum class Source(val glyph: String, val label: String) {
        DOWNLOADED("⬇", "Downloaded"),
        MADE("🧩", "Made in VB Player"),
        MOVED("📦", "From the gallery"),
        HIDDEN("👁", "Hidden in place"),
    }

    /** Where VB Player's own private folders are, to tell a video's [Source] (worked out once per list). */
    class Places(context: Context) {
        private val vault = Vault.dir(context).canonicalPath + File.separator
        private val fromApps = VideoFiles.fromAppsDir(context).canonicalPath + File.separator
        private val made = VideoFiles.privateDir(context).canonicalPath + File.separator

        fun sourceOf(ref: VideoRef): Source {
            val u = Uri.parse(ref.uri)
            val path = if (u.scheme == "file") u.path?.let { runCatching { File(it).canonicalPath }.getOrNull() } else null
            return when {
                path == null -> Source.HIDDEN
                path.startsWith(fromApps) -> Source.DOWNLOADED
                path.startsWith(vault) -> Source.MOVED
                path.startsWith(made) -> Source.MADE
                else -> Source.HIDDEN
            }
        }
    }

    /** One file kept privately: a video ([ref]) or a picture. */
    class Item(val file: File, val bytes: Long, val kind: Kind, val ref: VideoRef?)

    class Summary(val items: List<Item>, val free: Long) {
        val total: Long get() = items.sumOf { it.bytes }
        fun bytes(kind: Kind) = items.filter { it.kind == kind }.sumOf { it.bytes }
        fun count(kind: Kind) = items.count { it.kind == kind }
        /** The videos, biggest first. */
        val videos: List<Item> get() = items.filter { it.ref != null }.sortedByDescending { it.bytes }
    }

    /** Everything kept privately now (nothing in a 🎭 decoy session). */
    fun scan(context: Context): Summary {
        val vault = Vault.dir(context).canonicalPath + File.separator
        val fromApps = VideoFiles.fromAppsDir(context).canonicalPath + File.separator
        val videos = VideoFiles.privateVideos(context) { 0 }.mapNotNull { ref ->
            val f = Uri.parse(ref.uri).path?.let { File(it) }?.takeIf { it.isFile } ?: return@mapNotNull null
            val path = f.canonicalPath
            val kind = when {
                path.startsWith(vault) -> Kind.MOVED
                path.startsWith(fromApps) -> Kind.FROM_APPS
                else -> Kind.MADE
            }
            Item(f, f.length(), kind, ref)
        }
        val pictures = PrivatePictures.list(context).map { Item(it, it.length(), Kind.PICTURE, null) }
        return Summary(Privacy.shown(videos + pictures), Vault.freeBytes(context))
    }

    /**
     * Videos kept more than once: the same length and the same bytes at each end ([fingerprint])
     * find the ones that may be, and all their bytes ([whole]) say they are, so a different video
     * that starts and ends alike is never offered for deleting. Each group oldest first (the one to keep).
     */
    fun duplicates(items: List<Item>, fingerprint: (File) -> String? = ::fingerprint, whole: (File) -> String? = ::wholeHash): List<List<Item>> =
        items.filter { it.ref != null && it.bytes > 0 }
            .groupBy { it.bytes }.values.filter { it.size > 1 }
            .flatMap { same -> same.groupBy { fingerprint(it.file) }.filterKeys { it != null }.values.filter { it.size > 1 } }
            .flatMap { maybe -> maybe.groupBy { whole(it.file) }.filterKeys { it != null }.values.filter { it.size > 1 } }
            .map { g -> g.sortedBy { it.file.lastModified() } }

    /** The first and last megabyte of [f], and its length, as one digest (null if it can't be read). */
    fun fingerprint(f: File): String? = runCatching {
        RandomAccessFile(f, "r").use { r ->
            val size = r.length()
            val span = minOf(size, CHECK_BYTES.toLong()).toInt()
            val md = MessageDigest.getInstance("SHA-256")
            md.update(size.toString().toByteArray())
            for (at in listOf(0L, maxOf(0L, size - span)).distinct()) {
                val buf = ByteArray(span)
                r.seek(at)
                r.readFully(buf)
                md.update(buf)
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
    }.getOrNull()

    /** All of [f], as one digest (null if it can't be read). */
    fun wholeHash(f: File): String? = runCatching { f.inputStream().use { Duplicates.digest(it) } }.getOrNull()

    private const val CHECK_BYTES = 1 shl 20
}
