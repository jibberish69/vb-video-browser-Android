package app.videobrowser.desk.render

import app.videobrowser.desk.DeskFiles
import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.desk.J.strings
import app.videobrowser.desk.PrivateClient
import app.videobrowser.desk.Sealer
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path

/**
 * 📒 The **public** videos VB Desk saved on this PC, with the videos each was made from (ROADMAP-5
 * §0.5, §9.3), so it can offer to delete one when a video in it became private. Sealed for this
 * Windows user, and also where the owner wants the videos ([folder]). Private renders are never
 * written here, nor anywhere but the private area's own memory.
 */
class RenderLog(private val home: Path, private val sealer: () -> Sealer) {
    /** A saved video: its [file], the [mids] (as they were then) of the videos in it, and the [phone] they are on. */
    data class Entry(val file: Path, val mids: List<String>, val phone: String, val at: Long)

    private val entries = ArrayList<Entry>()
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
                (e as? JsonObject)?.let { entries += Entry(Path.of(it.str("file")), it.strings("mids"), it.str("phone"), it.long("at")) }
            }
        }
        loaded = true
    }

    private fun file(s: Sealer) = home.resolve("renders.json${s.suffix}")

    private fun save() {
        val s = sealer()
        val o = J.obj("folder" to place, "saved" to entries.map { J.obj("file" to it.file.toString(), "mids" to it.mids, "phone" to it.phone, "at" to it.at) })
        DeskFiles.writePrivate(file(s), s.seal(o.toString().toByteArray(Charsets.UTF_8)))
    }

    /** Where saved videos go: the owner's choice, or `Videos\VB Desk`. */
    var folder: Path
        @Synchronized get() {
            runCatching { load() }
            return place.takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() } ?: Path.of(System.getProperty("user.home"), "Videos", "VB Desk")
        }
        @Synchronized set(v) { load(); place = v.toString(); save() }

    /** Written down **before** the video gets its name, so no saved video is ever missing here. */
    @Synchronized fun add(e: Entry) { load(); entries += e; save() }

    /** The saved videos that are still where they were put. */
    @Synchronized fun all(): List<Entry> { load(); return entries.filter { Files.exists(it.file) } }

    /** Deletes a saved video and forgets it; false when the file can't be deleted (it is open, say): it stays listed. */
    @Synchronized fun delete(e: Entry): Boolean {
        load()
        if (runCatching { Files.deleteIfExists(e.file) }.isFailure) return false
        entries.remove(e)
        save()
        return true
    }

    /** Forgets what isn't there any more, or never got its name. */
    @Synchronized fun tidy() { load(); if (entries.retainAll { Files.exists(it.file) }) save() }

    /**
     * Asks [phone], through the private area open now, which saved videos hold one that is private
     * by now. Only inside that area may the answer be shown. A phone with nothing to say answers
     * the same under either PIN.
     */
    fun nowPrivate(pc: PrivateClient, phone: String): List<Entry> {
        val mine = all().filter { it.phone == phone }
        val gone = HashSet<String>()
        for (some in mine.flatMap { it.mids }.distinct().chunked(PER_ASK)) {
            val a = pc.call("POST", "/v1/renders/check", J.obj("mids" to some).toString().toByteArray(), background = true)
            if (a.status != 200) return emptyList()
            gone += J.parse(a.text)?.strings("private").orEmpty()
        }
        return mine.filter { e -> e.mids.any { it in gone } }
    }

    private companion object {
        /** Well under the phone's 64 KiB for one request (a mid is 22 letters). */
        const val PER_ASK = 2_000
    }
}
