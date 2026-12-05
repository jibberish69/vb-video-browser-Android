package app.videobrowser.player.pcvault

import java.io.IOException
import java.io.InputStream

/** Key backups fit in a few hundred bytes. Apply the limit while reading even if a provider
 * cannot report its size. One extra byte distinguishes an exact-size input from an oversize one.
 */
internal object VaultBackupInput {
    const val LIMIT = 8192

    fun read(input: InputStream): String {
        val bytes = ByteArray(LIMIT + 1)
        var used = 0
        while (used < bytes.size) {
            val count = input.read(bytes, used, bytes.size - used)
            if (count == -1) return String(bytes, 0, used, Charsets.UTF_8)
            if (count <= 0) throw IOException("Key backup could not be read")
            used += count
        }
        throw IOException("Key backup exceeds 8 KiB")
    }
}
