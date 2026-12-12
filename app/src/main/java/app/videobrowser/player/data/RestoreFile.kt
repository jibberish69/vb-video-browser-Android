package app.videobrowser.player.data

import java.io.File
import java.io.InputStream

/** A checked recovery file, ready for one atomic rename on the same filesystem. */
internal class RestoreFile(private val target: File) {
    private var temporary: File? = null
    private var protectedCopy: File? = null

    fun prepare(text: String, preserveOriginal: Boolean) {
        val recovery = File(target.parentFile, "library-recovery")
        check(recovery.isDirectory || recovery.mkdirs() || recovery.isDirectory)
        val replacement = File.createTempFile("vb-restore-", ".tmp", recovery)
        temporary = replacement
        val bytes = text.toByteArray(Charsets.UTF_8)
        replacement.outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
        check(replacement.length() == bytes.size.toLong() && replacement.matches(bytes.inputStream()))
        // An unsupported local file may be perfectly readable in a newer release.
        // If an independent copy cannot be verified, abort before replacing anything.
        if (preserveOriginal) {
            val original = File.createTempFile("videos-unreadable-", ".json", recovery)
            protectedCopy = original
            target.inputStream().use { input ->
                original.outputStream().use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            check(original.length() == target.length() && original.matches(target.inputStream()))
        }
    }

    private fun File.matches(source: InputStream): Boolean = source.use { expected ->
        inputStream().use { actual ->
            val a = ByteArray(32 * 1024)
            val b = ByteArray(a.size)
            while (true) {
                val size = expected.read(a)
                if (size < 0) break
                var read = 0
                while (read < size) {
                    val n = actual.read(b, read, size - read)
                    if (n <= 0) return false
                    read += n
                }
                for (i in 0 until size) if (a[i] != b[i]) return false
            }
            actual.read() == -1
        }
    }

    fun commit() {
        check(temporary?.renameTo(target) == true)
        temporary = null
        protectedCopy = null // retained in app-private storage
    }

    fun discard() {
        temporary?.delete()
        protectedCopy?.delete()
    }
}
