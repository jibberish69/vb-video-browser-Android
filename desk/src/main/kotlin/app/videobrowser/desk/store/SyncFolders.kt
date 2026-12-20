package app.videobrowser.desk.store

import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.J
import app.videobrowser.desk.J.obj
import app.videobrowser.desk.J.str
import java.nio.file.Files
import java.nio.file.Path

/**
 * ☁ Is a folder synced to the internet? (ROADMAP-5 §3.4, §1.7, §15.) VB Desk MUST NOT keep its
 * store (sealed backups, videos moved off the phone) inside a folder that a cloud tool uploads,
 * because sealed private files would then leave the home network. Checked when the folder is
 * picked, at every start and at the start of every window.
 *
 * Known roots: OneDrive (the `OneDrive`, `OneDriveConsumer` and `OneDriveCommercial`
 * environment folders), Dropbox (the paths in its `info.json`, and any folder holding a
 * `.dropbox` marker), Google Drive for desktop (its mounted `My Drive` drives and a mirrored
 * `My Drive` or `Google Drive` folder), and iCloud Drive (`iCloudDrive` in the user's folder).
 * Best effort: a sync tool not known here can't be told, so the setup text says to pick a plain
 * local folder.
 */
class SyncFolders(
    private val env: (String) -> String? = System::getenv,
    private val userHome: Path = Path.of(System.getProperty("user.home")),
    /** Drive roots to look for a mounted Google Drive on (`G:\`, ...). */
    private val driveRoots: () -> List<Path> = { java.io.File.listRoots().map { it.toPath() } },
    private val ignoreCase: Boolean = DeskFiles.isWindows,
) {
    /** A synced root and the tool behind it. */
    data class Root(val tool: String, val path: Path)

    /** The synced roots found on this PC now. */
    fun roots(): List<Root> {
        val out = ArrayList<Root>()
        for (v in listOf("OneDrive", "OneDriveConsumer", "OneDriveCommercial")) env(v)?.takeIf { it.isNotBlank() }?.let { out += Root("OneDrive", Path.of(it)) }
        for (base in listOfNotNull(env("APPDATA"), env("LOCALAPPDATA"), userHome.resolve(".dropbox").toString())) {
            val info = Path.of(base).let { if (it.fileName?.toString() == ".dropbox") it.resolve("info.json") else it.resolve("Dropbox").resolve("info.json") }
            out += dropboxPaths(info).map { Root("Dropbox", it) }
        }
        out += Root("Dropbox", userHome.resolve("Dropbox"))
        for (r in runCatching(driveRoots).getOrDefault(emptyList())) {
            val my = r.resolve("My Drive")
            if (runCatching { Files.isDirectory(my) }.getOrDefault(false)) out += Root("Google Drive", my)
        }
        out += Root("Google Drive", userHome.resolve("My Drive"))
        out += Root("Google Drive", userHome.resolve("Google Drive"))
        out += Root("iCloud Drive", userHome.resolve("iCloudDrive"))
        out += Root("iCloud Drive", userHome.resolve("Library").resolve("Mobile Documents"))
        return out.distinctBy { key(it.path) }
    }

    /**
     * The tool [folder] is synced by, or null for a plain local folder. [folder] need not exist
     * yet (a folder about to be made inside a synced one is synced too).
     */
    fun syncedBy(folder: Path): String? {
        val f = real(folder)
        for (r in roots()) if (inside(f, real(r.path))) return r.tool
        // A Dropbox root marks itself with a .dropbox file, wherever it is.
        var p: Path? = f
        while (p != null) {
            if (runCatching { Files.exists(p.resolve(".dropbox")) }.getOrDefault(false)) return "Dropbox"
            p = p.parent
        }
        return null
    }

    /** True when [folder] may be used for the store. */
    fun allowed(folder: Path): Boolean = syncedBy(folder) == null

    private fun dropboxPaths(info: Path): List<Path> {
        if (!runCatching { Files.isRegularFile(info) }.getOrDefault(false)) return emptyList()
        val o = runCatching { J.parse(Files.readString(info)) }.getOrNull() ?: return emptyList()
        return o.keys.mapNotNull { k -> o.obj(k)?.str("path")?.takeIf { it.isNotBlank() }?.let { runCatching { Path.of(it) }.getOrNull() } }
    }

    /** The real path where it exists (links followed), the normal absolute path otherwise. */
    private fun real(p: Path): Path {
        val abs = p.toAbsolutePath().normalize()
        var existing: Path? = abs
        val rest = ArrayList<Path>()
        while (existing != null && !Files.exists(existing)) { existing.fileName?.let { rest.add(0, it) }; existing = existing.parent }
        val base = existing?.let { runCatching { it.toRealPath() }.getOrDefault(it) } ?: return abs
        return rest.fold(base) { acc, n -> acc.resolve(n) }
    }

    private fun key(p: Path): String = p.toAbsolutePath().normalize().toString().let { if (ignoreCase) it.lowercase() else it }

    private fun inside(child: Path, root: Path): Boolean {
        val c = key(child)
        val r = key(root).trimEnd('/', '\\')
        return c == r || c.startsWith("$r/") || c.startsWith("$r\\")
    }

    companion object {
        /** Said when a folder is picked inside a synced one. */
        const val REFUSED = "This folder is synced to the internet. Choose a folder on this PC."
        /** Said when the store folder has become synced since: backups and moving videos off pause. */
        const val PAUSED = "Your store folder is now synced to the internet. Backups are paused until you choose a folder on this PC."
    }
}
