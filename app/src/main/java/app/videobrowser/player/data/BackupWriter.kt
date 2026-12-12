package app.videobrowser.player.data

import android.content.ContentResolver
import android.net.Uri
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The same export checks apply to a picked document and a scheduled public snapshot. */
internal object BackupWriter {
    const val LIMIT = 32 * 1024 * 1024

    /** Safe for the lock screen and job status. Never retain names, provider paths or JSON here. */
    class Report(
        val counts: Store.BackupContents,
        val withPrivate: Boolean,
        val mended: Int,
        val omitted: Int,
    ) {
        fun items(number: Int, name: String) = "$number $name" + if (number == 1) "" else "s"
        val omissions get() = items(omitted, "timeline")
        val summary get() = with(counts) {
            val detail = if (withPrivate) " ($privateVideos private)" else ""
            "${items(videos, "video")}$detail, ${items(clips, "clip")}, ${items(marks, "mark")}, " +
                "${items(edits, "timeline")} and ${items(playlists, "playlist")}."
        }
    }

    class Prepared(val bytes: ByteArray, val report: Report)

    enum class Problem(val explanation: String) {
        EMPTY("There are no videos, timelines or playlists in this selection. Choose another selection or add something to the library first."),
        ALL_OMITTED("None of the selected timelines can be backed up. Keep the original library and check these timelines before trying again."),
        TOO_LARGE("This backup exceeds the 32 MiB restore limit. Try exporting only public records."),
        INVALID("The selected records could not be prepared for restore. Keep the original library and try again."),
        WRITE("The file could not be written. Check free space and folder access, then try again."),
        READ("The storage provider could not read the file back. The unencrypted file may be complete. Keep it safe until you can verify a new copy in another folder."),
        MISMATCH("The saved file did not match the backup. Save a new copy in another folder before relying on it."),
    }

    class Failure(val problem: Problem) : IOException(problem.explanation)

    fun prepare(withPrivate: Boolean): Prepared = validate(Store.backup(withPrivate), withPrivate)

    internal fun validate(backup: Store.Backup, withPrivate: Boolean, limit: Int = LIMIT): Prepared {
        if (backup.text.length > limit) throw Failure(Problem.TOO_LARGE)
        val bytes = backup.text.toByteArray(Charsets.UTF_8)
        if (bytes.size > limit) throw Failure(Problem.TOO_LARGE)
        // Validate the actual UTF-8 representation. A successful readback must match it exactly.
        val text = String(bytes, Charsets.UTF_8)
        if (text != backup.text) throw Failure(Problem.INVALID)
        try {
            LibraryBackupInput.validateText(text)
        } catch (_: LibraryBackupInput.Problem) {
            throw Failure(Problem.INVALID)
        }
        val counts = Store.inspect(text, allowEmpty = true) ?: throw Failure(Problem.INVALID)
        if (!withPrivate && counts.privateVideos != 0) throw Failure(Problem.INVALID)
        if (counts.videos == 0 && counts.edits == 0 && counts.playlists == 0)
            throw Failure(if (backup.leftOut.isEmpty()) Problem.EMPTY else Problem.ALL_OMITTED)
        return Prepared(bytes, Report(counts, withPrivate, backup.mended, backup.leftOut.size))
    }

    /** Only used on a document just created by CreateDocument or DocumentFile.createFile. */
    fun write(resolver: ContentResolver, uri: Uri, prepared: Prepared) {
        transfer(prepared.bytes, output = {
            // Some cloud providers accept only "w". Never retry a write once the stream opened.
            val stream = try {
                resolver.openOutputStream(uri, "wt")
            } catch (_: FileNotFoundException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
            stream ?: resolver.openOutputStream(uri, "w")
        }, input = { resolver.openInputStream(uri) })
    }

    internal fun transfer(bytes: ByteArray, output: () -> OutputStream?, input: () -> InputStream?) {
        try {
            requireNotNull(output()).use { it.write(bytes); it.flush() }
        } catch (_: Exception) {
            throw Failure(Problem.WRITE)
        }
        val matches = try {
            requireNotNull(input()).use { matches(it, bytes) }
        } catch (_: Exception) {
            throw Failure(Problem.READ)
        }
        if (!matches) throw Failure(Problem.MISMATCH)
    }

    /** Read at most the expected byte count and one extra byte, even with an endless provider. */
    private fun matches(input: InputStream, bytes: ByteArray): Boolean {
        val buffer = ByteArray(64 * 1024)
        var offset = 0
        while (offset < bytes.size) {
            val n = input.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
            if (n < 0) return false
            if (n == 0) throw IOException("No progress")
            for (i in 0 until n) if (buffer[i] != bytes[offset + i]) return false
            offset += n
        }
        return input.read() == -1
    }
}
