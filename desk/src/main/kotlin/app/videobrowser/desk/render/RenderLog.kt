package app.videobrowser.desk.render

import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.desk.PrivateClient
import app.videobrowser.desk.Sealer
import app.videobrowser.desk.media.Ffmpeg
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * 📒 The **public** videos VB Desk saved on this PC, with the videos each was made from (ROADMAP-5
 * §0.5, §9.3), so it can offer to delete one when a video in it became private. Sealed for this
 * Windows user, and also where the owner wants the videos ([folder]). Private renders are never
 * written here, nor anywhere but the private area's own memory.
 *
 * **VB Desk deletes only a file it can show it wrote.** A path says nothing: the owner may have moved
 * the video away and put another in its place. So each one is written down with its size and SHA-256,
 * and a file is deleted only when it still is that, byte for byte ([look], [delete]). Anything else,
 * and anything that can't be read, is left alone, and the screen says so.
 */
class RenderLog(private val home: Path, private val sealer: () -> Sealer) {
    /**
     * A saved video: its [file], the [mids] (as they were then) of the videos in it, the [phone]
     * they are on, and what the file was when VB Desk wrote it ([size], [sha256]).
     */
    data class Entry(val file: Path, val mids: List<String>, val phone: String, val at: Long, val size: Long = -1, val sha256: String = "")

    /** What is at a saved video's place now. */
    enum class Now {
        /** The very file VB Desk wrote. */
        OURS,
        /** Something else (another file, or the video changed since): never touched. */
        OTHER,
        /** Nothing: the owner moved or deleted it. */
        GONE,
        /** Its folder can't be reached (a drive that isn't connected), or the file can't be read. */
        AWAY,
    }

    private val entries = ArrayList<Entry>()
    /** What a VB Desk before or after this one, or another kind of PC, wrote and this one can't read: kept as it is. */
    private val odd = ArrayList<JsonElement>()
    /** Half-made videos in the owner's folder, by their exact names: [begin] to [ended]. */
    private val parts = ArrayList<Path>()
    /** The [parts] of this very run. */
    private val going = HashSet<Path>()
    private var place = ""
    private var loaded = false

    @Synchronized private fun load() {
        if (loaded) return
        val s = sealer()
        val f = file(s)
        if (Files.isRegularFile(f)) {
            // Left alone and tried again later when Windows can't open it now.
            val o = J.parse(String(s.open(Files.readAllBytes(f)), Charsets.UTF_8))
            place = o?.str("folder").orEmpty()
            o?.arr("saved")?.forEach { e ->
                val v = runCatching {
                    (e as JsonObject).let { Entry(Path.of(it.str("file").also { p -> require(p.isNotEmpty()) }), it.strings("mids"), it.str("phone"), it.long("at"), it.long("size", -1), it.str("sha256")) }
                }.getOrNull()
                if (v != null) entries += v else odd += e
            }
            o?.strings("parts")?.forEach { p -> runCatching { parts.add(Path.of(p)) } }
        }
        loaded = true
    }

    private fun file(s: Sealer) = home.resolve("renders.json${s.suffix}")

    private fun save() {
        val s = sealer()
        val o = J.obj(
            "folder" to place, "parts" to parts.map { it.toString() },
            "saved" to entries.map { J.obj("file" to it.file.toString(), "mids" to it.mids, "phone" to it.phone, "at" to it.at, "size" to it.size, "sha256" to it.sha256) } + odd,
        )
        DeskFiles.writePrivate(file(s), s.seal(o.toString().toByteArray(Charsets.UTF_8)))
    }

    /** Where saved videos go: the owner's choice, or `Videos\VB Desk`. */
    var folder: Path
        @Synchronized get() {
            runCatching { load() }
            return place.takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() } ?: Path.of(System.getProperty("user.home"), "Videos", "VB Desk")
        }
        @Synchronized set(v) { load(); place = v.toString(); save() }

    /* ---------- half made ---------- */

    /** A video about to be made in [part], written down **before** the file is there, so a crash leaves nothing unknown. */
    @Synchronized fun begin(part: Path) { load(); parts.add(part); going.add(part); save() }

    /** [part] is gone (named, or deleted). One that can't be deleted now stays written down. */
    @Synchronized fun ended(part: Path) {
        going.remove(part)
        if (gone(part) && parts.remove(part)) save()
    }

    /* ---------- saved ---------- */

    /**
     * Written down **before** the video gets its name, so no saved video is ever missing here
     * ([forget] it when it doesn't get it). [e]'s place is free now: whatever was written down as
     * being there is there no more.
     */
    @Synchronized fun add(e: Entry) { load(); entries.removeAll { it.file == e.file }; entries += e; save() }

    /** Every saved video that isn't known to be gone. */
    @Synchronized fun all(): List<Entry> { load(); return entries.filterNot { gone(it.file) } }

    /** Forgets [e]; its file, if there is one, stays. */
    @Synchronized fun forget(e: Entry) { load(); if (entries.remove(e)) save() }

    /** Nothing at [f], in a folder that is there: a drive that isn't connected says nothing about its files. */
    private fun gone(f: Path) = f.parent?.let { Files.isDirectory(it) } == true && Files.notExists(f, LinkOption.NOFOLLOW_LINKS)

    /** What is at [e]'s place now. Reads the whole file when it could be the one: off the window's thread. */
    fun look(e: Entry): Now = check(e).first

    private fun check(e: Entry): Pair<Now, BasicFileAttributes?> {
        if (gone(e.file)) return Now.GONE to null
        return try {
            val before = attributes(e.file)
            if (!before.isRegularFile || e.sha256.isEmpty() || before.size() != e.size) return Now.OTHER to null
            val same = Ffmpeg.sha256(e.file).equals(e.sha256, true)
            // Changed or replaced while it was read: nothing is known of it.
            if (same && same(before, attributes(e.file))) Now.OURS to before else Now.OTHER to null
        } catch (x: java.io.IOException) { Now.AWAY to null }
    }

    private fun attributes(f: Path) = Files.readAttributes(f, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    private fun same(a: BasicFileAttributes, b: BasicFileAttributes) =
        a.size() == b.size() && a.lastModifiedTime() == b.lastModifiedTime() && a.creationTime() == b.creationTime() && a.fileKey() == b.fileKey()

    /**
     * Deletes a saved video and forgets it, if what is there is still the file VB Desk wrote; gives
     * what was found. [Now.OURS] with the file still there: it can't be deleted now (it is open,
     * say). Whatever isn't deleted stays written down.
     */
    fun delete(e: Entry): Now {
        val (now, seen) = check(e)
        if (now == Now.OURS) {
            // Read just now, and looked at once more: it is the same file, not touched since.
            if (runCatching { same(seen!!, attributes(e.file)) }.getOrDefault(false).not()) return Now.OTHER
            if (runCatching { Files.deleteIfExists(e.file) }.isFailure) return Now.OURS
        }
        if (now == Now.OURS || now == Now.GONE) { forget(e); return Now.GONE }
        return now
    }

    /** Forgets what the owner deleted or moved away, and removes what an earlier run left half made. */
    @Synchronized fun tidy() {
        load()
        var changed = entries.removeAll { gone(it.file) }
        for (p in parts.toList()) {
            if (p in going) continue
            // Only by the very name written down, and only a name VB Desk gives.
            if (PART.matches(p.fileName?.toString().orEmpty())) runCatching { if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) Files.delete(p) } else { parts.remove(p); changed = true; continue }
            if (gone(p)) { parts.remove(p); changed = true }
        }
        if (changed) save()
    }

    /**
     * Which of [mids] are private by now, asked of the phone through the private area open now. Only
     * inside that area may the answer be shown. A phone with nothing to say answers the same under
     * either PIN.
     */
    internal fun nowPrivate(pc: PrivateClient, mids: Collection<String>): Set<String> {
        val gone = HashSet<String>()
        for (some in mids.distinct().chunked(PER_ASK)) {
            val a = pc.call("POST", "/v1/renders/check", J.obj("mids" to some).toString().toByteArray(), background = true)
            if (a.status != 200) break
            gone += J.parse(a.text)?.strings("private").orEmpty()
        }
        return gone
    }

    companion object {
        /** Well under the phone's 64 KiB for one request (a mid is 22 letters). */
        private const val PER_ASK = 2_000
        private val PART = Regex("^\\.vbdesk-[0-9a-f]{32}\\.part$")
        /** A name for a half-made video that no other file has. */
        internal fun partName() = ".vbdesk-" + app.videobrowser.player.pcvault.VaultCrypto.run { hex(randomBytes(16)) } + ".part"
    }
}
