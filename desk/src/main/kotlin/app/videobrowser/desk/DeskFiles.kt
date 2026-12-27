package app.videobrowser.desk

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/**
 * 📁 Where VB Desk keeps its few files (docs/DESK.md §3.4): `%APPDATA%\VB Desk` on Windows,
 * `~/.config/vbdesk` elsewhere (a development machine). The `vbdesk.home` system property moves
 * it (the tests use a temporary folder). Only the identity and the paired phones live here:
 * nothing about any video is ever written to disk.
 */
object DeskFiles {
    val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    fun home(): Path {
        System.getProperty("vbdesk.home")?.takeIf { it.isNotBlank() }?.let { return Path.of(it) }
        val appData = System.getenv("APPDATA")
        return if (isWindows && !appData.isNullOrBlank()) Path.of(appData, "VB Desk")
        else Path.of(System.getProperty("user.home"), ".config", "vbdesk")
    }

    /** [dir], made if missing, readable by this user only where the file system can say so (0700). */
    fun privateDir(dir: Path): Path {
        if (!Files.isDirectory(dir)) Files.createDirectories(dir)
        runCatching { Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")) }
        return dir
    }

    /**
     * Writes [bytes] to [file] all at once (a temporary file moved into place), readable by this
     * user only: mode 0600 on Linux and macOS, an owner-only access list on Windows (best effort).
     */
    fun writePrivate(file: Path, bytes: ByteArray) {
        privateDir(file.parent)
        val tmp = Files.createTempFile(file.parent, ".vbdesk", ".tmp")
        try {
            ownerOnly(tmp)
            Files.write(tmp, bytes)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun ownerOnly(file: Path) {
        val posix = runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
        if (posix.isSuccess) return
        runCatching {
            val view = Files.getFileAttributeView(file, AclFileAttributeView::class.java) ?: return
            val me = view.owner
            view.acl = listOf(
                AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(me)
                    .setPermissions(AclEntryPermission.entries.toSet()).build(),
            )
        }
    }
}
