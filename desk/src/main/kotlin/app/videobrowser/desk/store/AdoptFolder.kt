package app.videobrowser.desk.store

import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.J
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.desk.Sealer
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * 📱➡📱 Restoring a lost phone's backups onto another phone (ROADMAP-5 §3.6). Each phone's folder
 * keeps the phone's name and the last date it was seen in `phone.json` (sealed for this Windows
 * user), for this list alone: [others] says only the name and the last backup's date. The owner
 * picks one and confirms **on this PC** ([adopt]); from then on VB Desk sends that folder's
 * inventory to the phone paired now and serves its files to it. Nothing in the old folder changes
 * until the owner moves it over ([move]).
 */
class AdoptFolder(
    private val home: Path,
    private val settings: StoreSettings,
    private val sealer: Sealer,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Another phone's folder: its [dir] name (never shown), the phone's [label] and its [last] backup's date. */
    data class Other(val dir: String, val label: String, val last: Long)

    /** The phone [to] (its folder name) reads the backups in the folder [from], picked at [at]. [restored]: when it last had all of the newest plain records there, 0 for never. */
    data class Adoption(val to: String, val from: String, val label: String, val last: Long, val at: Long, val restored: Long = 0)

    /** A move that would lose something: said to the owner. */
    class NotYet(message: String) : IOException(message)

    /** [fp]'s folder keeps its phone's name and that it was seen now. */
    fun seen(fp: String, name: String) {
        val dir = settings.phoneDir(fp)
        if (Files.isDirectory(dir)) writePhone(dir, name, now())
    }

    /** The other phones with backups here, the latest first. */
    fun others(fp: String): List<Other> {
        val mine = StoreSettings.phoneName(fp)
        if (!Files.isDirectory(settings.base)) return emptyList()
        val dirs = Files.list(settings.base).use { s -> s.filter(Files::isDirectory).map { it.fileName.toString() }.toList() }
        return dirs.filter { StoreSettings.NAME.matches(it) && it != mine }.mapNotNull { d ->
            val last = lastBackup(settings.base.resolve(d)) ?: return@mapNotNull null
            Other(d, label(settings.base.resolve(d)), last)
        }.sortedByDescending { it.last }
    }

    /** The owner confirmed on this PC: [fp] may read [o]'s backups. */
    fun adopt(fp: String, o: Other): Adoption {
        require(others(fp).any { it.dir == o.dir }) { "Those backups aren't here any more." }
        return Adoption(StoreSettings.phoneName(fp), o.dir, o.label, o.last, now()).also(::write)
    }

    /**
     * [fp] was just sent all of the old phone's newest plain records: a backup it makes from now on
     * has them. Its sealed records don't count, since the phone may have no key that opens them.
     */
    fun restored(fp: String) { active(fp)?.let { write(it.copy(restored = now())) } }

    private fun write(a: Adoption) {
        val json = J.obj("v" to 1, "to" to a.to, "from" to a.from, "label" to a.label, "last" to a.last, "at" to a.at, "restored" to a.restored)
        DeskFiles.writePrivate(file(), sealer.seal(json.toString().toByteArray(Charsets.UTF_8)))
    }

    /** The adoption [fp] has now (its folder still there), or null. */
    fun active(fp: String): Adoption? {
        val o = read(file()) ?: return null
        val a = Adoption(o.str("to"), o.str("from"), o.str("label"), o.long("last"), o.long("at"), o.long("restored"))
        return a.takeIf { it.to == StoreSettings.phoneName(fp) && it.from != it.to && StoreSettings.NAME.matches(it.from) && Files.isDirectory(settings.base.resolve(it.from)) }
    }

    /** [fp] no longer reads the other phone's backups; they stay as they are. */
    fun stop() { Files.deleteIfExists(file()) }

    /**
     * **Move these backups to this phone:** the old folder becomes [fp]'s. When [fp] has a folder
     * of its own already, the old phone's sets join it as its oldest. Both stores must be closed;
     * [open] opens one. Refused ([NotYet]) while [fp] has backups of its own but none made
     * since it was sent the old phone's newest plain records ([restored]): they would be a new
     * phone's empty ones, and the old phone's, perhaps the only ones that open without a key, would go.
     */
    fun move(fp: String, name: String, open: (Path) -> BackupStore) {
        val a = active(fp) ?: throw NotYet("There are no backups to move.")
        val from = settings.base.resolve(a.from)
        val to = settings.phoneDir(fp)
        if (!Files.exists(to)) Files.move(from, to)
        else open(to).use { mine ->
            open(from).use { old ->
                val own = mine.sets()
                // [created] too: a window that was open during the restore stores records from before it.
                val waitsForLatest = old.hasLatest() && own.isNotEmpty() && (a.restored == 0L || own.none { minOf(it.created, it.stored) > a.restored })
                if (waitsForLatest) throw NotYet(WAIT)
                mine.absorb(old)
            }
            from.toFile().deleteRecursively()
        }
        writePhone(to, name, now())
        stop()
    }

    private fun file(): Path = home.resolve(FILE + sealer.suffix)

    private fun writePhone(dir: Path, name: String, at: Long) {
        val json = J.obj("v" to 1, "label" to name, "seen" to at)
        BackupStore.writeDurable(dir.resolve(PHONE + sealer.suffix), sealer.seal(json.toString().toByteArray(Charsets.UTF_8)))
    }

    private fun label(dir: Path): String = read(dir.resolve(PHONE + sealer.suffix))?.str("label").orEmpty().ifEmpty { "A phone" }

    private fun read(f: Path): JsonObject? = runCatching {
        J.parse(String(sealer.open(Files.readAllBytes(f)), Charsets.UTF_8))?.takeIf { it.int("v") == 1 }
    }.getOrNull()

    /** The last committed set's date in [dir], read without opening the store. */
    private fun lastBackup(dir: Path): Long? {
        val sets = dir.resolve("backup").resolve("sets")
        if (!Files.isDirectory(sets)) return null
        return Files.list(sets).use { s -> s.filter { it.fileName.toString().endsWith(".json") }.toList() }
            .mapNotNull { f -> runCatching { J.parse(Files.readString(f))?.long("created") }.getOrNull() }.maxOrNull()
    }

    companion object {
        const val FILE = "adopted.json"
        const val PHONE = "phone.json"
        const val WAIT = "On your phone, first restore the newest of these backups, then tap Back up now there. After that backup these ones can move."
    }
}
