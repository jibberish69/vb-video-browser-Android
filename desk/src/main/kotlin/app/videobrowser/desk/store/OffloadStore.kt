package app.videobrowser.desk.store

import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.bool
import app.videobrowser.desk.J.int
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.transfer.core.TransferMath
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * What the phone wants kept on this PC (`GET /v1/offload/plan`, ROADMAP-5 §13.3), checked.
 *
 * **Only public videos.** An item is taken only when it says so itself, twice: `"kind":"plain"` and
 * `"area":"public"`. Anything else is in [refused] by its id (nothing about it is kept, logged or shown).
 *
 * *Seam:* private videos (sealed `"kind":"segment"` items) would be parsed here. The owner hasn't
 * agreed to keep those on the PC, so nothing takes them.
 */
class OffloadPlan(val items: List<Item>, val refused: List<String>) {
    /** One public video: [sha256] is the phone's own whole-file hash ([TransferMath.listHash]), made before the plan. */
    data class Item(val fileId: String, val mid: String, val size: Long, val sha256: String)

    companion object {
        /** So many videos are kept at most: the list of them must fit one request. */
        const val MAX = 4_000
        private val SHA = Regex("^[0-9a-f]{64}$")

        fun parse(o: JsonObject): OffloadPlan {
            val items = LinkedHashMap<String, Item>()
            val refused = LinkedHashSet<String>()
            for (e in o.arr("items").take(MAX)) {
                val x = e as? JsonObject ?: continue
                val i = Item(x.str("fileId"), x.str("mid"), x.long("size"), x.str("sha256").lowercase())
                if (!TransferMath.validId(i.fileId)) continue
                val ok = x.str("kind") == "plain" && x.str("area") == "public" && DeskMath.validMid(i.mid) && i.size > 0 && SHA.matches(i.sha256)
                // The same id for two files is good for neither.
                if (!ok || items.containsKey(i.fileId)) refused += i.fileId else items[i.fileId] = i
            }
            items.keys.removeAll(refused)
            return OffloadPlan(items.values.toList(), refused.toList())
        }
    }
}

/** What is known of a stored video. [name] is its file's name in `offload/`; [sha256] is "" while not known (its record was lost). */
data class Kept(
    val id: String,
    val name: String,
    val size: Long,
    val sha256: String,
    /** When it came here. */
    val stored: Long,
    /** When it was last read whole; 0: due now. */
    val checked: Long = 0,
    val content: Content = Content.UNCHECKED,
    val place: Place = Place.HERE,
    /** The `offload` folder it was last seen in. */
    val dir: String = "",
    /** The phone asked for its deletion, which wasn't finished. */
    val deleting: Boolean = false,
    /** The owner said the drive it was on is gone for good. */
    val lost: Boolean = false,
) {
    enum class Content { OK, UNCHECKED, DAMAGED }
    enum class Place {
        HERE,
        /** Its folder is here, without it. */
        MISSING,
        /** Its folder isn't here at all: a drive that's unplugged, or a folder that was moved. */
        AWAY,
    }

    /** As the phone hears it (`state` in the inventory). */
    val state: String get() = when {
        place == Place.AWAY -> "away"
        place == Place.MISSING -> "missing"
        content == Content.DAMAGED -> "damaged"
        content == Content.UNCHECKED -> "unchecked"
        else -> "ok"
    }

    internal fun json() = J.obj(
        "id" to id, "name" to name, "size" to size, "sha256" to sha256, "stored" to stored, "checked" to checked, "content" to content.name,
        "place" to place.name, "dir" to dir, "deleting" to deleting, "lost" to lost,
    )

    companion object {
        internal fun parse(o: JsonObject): Kept? {
            val id = o.str("id")
            if (!TransferMath.validId(id) || OffloadStore.idOf(o.str("name")) != id || o.long("size", -1) < 0) return null
            return Kept(
                id, o.str("name"), o.long("size"), o.str("sha256"), o.long("stored"), o.long("checked"),
                Content.entries.firstOrNull { it.name == o.str("content") } ?: Content.UNCHECKED,
                Place.entries.firstOrNull { it.name == o.str("place") } ?: Place.HERE,
                o.str("dir"), o.bool("deleting"), o.bool("lost"),
            )
        }
    }
}

/**
 * 📒 VB Desk's own list of one phone's stored videos (`offload-<phone>.json` in VB Desk's folder,
 * away from the videos): what remembers that there *were* videos when their drive is unplugged or
 * their folder gone, when each was last checked, and a second record of each one's hash. The first
 * is beside the videos ([OffloadStore]); either can be lost.
 */
class OffloadBook(private val file: Path) {
    private var entries: Map<String, Kept> = emptyMap()

    init { reload() }

    /** Reads it again: another VB Desk may have had the folder since. One that can't be read counts as none (the videos' own records make it again). */
    @Synchronized fun reload() {
        val o = runCatching { J.parse(Files.readString(file)) }.getOrNull()?.takeIf { it.int("v") == 1 }
        entries = o?.arr("videos").orEmpty().mapNotNull { (it as? JsonObject)?.let(Kept::parse) }.associateBy { it.id }
    }

    @Synchronized fun all(): List<Kept> = entries.values.toList()
    @Synchronized fun get(id: String): Kept? = entries[id]

    /** Changes it; on disk when this returns. When it can't be written the change still holds in memory, and [must] throws. */
    @Synchronized fun edit(must: Boolean = false, f: (MutableMap<String, Kept>) -> Unit) {
        val m = LinkedHashMap(entries)
        f(m)
        if (m == entries && !(must && unsaved)) return
        entries = m
        unsaved = true
        try {
            BackupStore.writeDurable(file, J.obj("v" to 1, "videos" to m.values.map { it.json() }).toString().toByteArray(Charsets.UTF_8))
            OffloadDisk.settle(file)
            unsaved = false
        } catch (e: IOException) { if (must) throw e }
    }

    private var unsaved = false

    companion object {
        fun of(home: Path, folder: String): OffloadBook = OffloadBook(home.resolve("offload-$folder.json"))
    }
}

/** 💽 Reading a file back from the drive itself, and making sure what was written is on it. */
internal object OffloadDisk {
    /** The file couldn't be opened (another program has it): that says nothing about what is in it. */
    class NotOpened(cause: IOException) : IOException("The file can't be opened now", cause)

    /** `FILE_FLAG_NO_BUFFERING` on Windows, `O_DIRECT` on Linux: past the copy Windows keeps in memory. */
    private val direct: OpenOption? = runCatching {
        Class.forName("com.sun.nio.file.ExtendedOpenOption").enumConstants.first { (it as Enum<*>).name == "DIRECT" } as OpenOption
    }.getOrNull()

    /**
     * [file]'s size and whole-file hash, read from the drive past Windows' memory where the drive
     * allows it, and in the ordinary way otherwise. Null when [go] said to stop (asked at each MiB).
     */
    fun hash(file: Path, go: () -> Boolean = { true }, uncached: (Boolean) -> Unit = {}): BlobStore.Stored? {
        val block = runCatching { Files.getFileStore(file).blockSize.toInt() }.getOrDefault(4096)
        if (direct != null && block in 1..BUFFER && BUFFER % block == 0) {
            val buf = ByteBuffer.allocateDirect(BUFFER + block).alignedSlice(block)
            val ch = runCatching { FileChannel.open(file, StandardOpenOption.READ, direct) }.getOrNull()
            val folder = file.toAbsolutePath().parent.toString()
            var any = folder in works
            if (ch != null) try { return ch.use { read(it, buf, { any = any || it > 0; go() }) }.also { works += folder; uncached(true) } } catch (e: IOException) {
                // A drive that can't be read this way at all is read the ordinary way. One that can,
                // and now fails, has a fault, which Windows' memory must not cover up.
                if (any) throw e
            }
        }
        uncached(false)
        val ch = try { FileChannel.open(file, StandardOpenOption.READ) } catch (e: IOException) { throw NotOpened(e) }
        return ch.use { read(it, ByteBuffer.allocateDirect(BUFFER)) { go() } }
    }

    /** Folders a file was read from past Windows' memory. */
    private val works: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun read(ch: FileChannel, buf: ByteBuffer, go: (pos: Long) -> Boolean): BlobStore.Stored? {
        val size = ch.size()
        val slices = ArrayList<ByteArray>()
        val h = TransferMath.SliceHasher(0) { _, s -> slices += s }
        val bytes = ByteArray(BUFFER)
        var pos = 0L
        while (pos < size) {
            if (!go(pos)) return null
            buf.clear().limit(BUFFER)
            val n = ch.read(buf, pos)
            // Read past Windows' memory, only whole blocks may be asked for.
            if (n <= 0 || (n < BUFFER && pos + n < size)) throw IOException("Short read")
            buf.flip()
            buf.get(bytes, 0, n)
            h.update(bytes, 0, n)
            pos += n
        }
        h.finish()
        return BlobStore.Stored(size, TransferMath.listHashHex(slices))
    }

    /**
     * After a rename: [file] and its name are on the drive when this returns. On Windows flushing a
     * file writes out NTFS's own journal, the rename before it included, and tells the drive to empty its cache;
     * elsewhere the folder is flushed too (Windows won't open a folder, which is fine).
     */
    fun settle(file: Path) {
        FileChannel.open(file, StandardOpenOption.WRITE).use { it.force(true) }
        runCatching { FileChannel.open(file.parent, StandardOpenOption.READ).use { it.force(true) } }
    }

    /** [f], a few times: a virus scanner, or Explorer making a picture, lets go of a file soon. */
    fun patiently(f: () -> Unit) {
        for (wait in listOf(100L, 300L, 600L)) try { return f() } catch (e: FileAlreadyExistsException) { throw e } catch (_: FileSystemException) { Thread.sleep(wait) }
        f()
    }

    private const val BUFFER = 1 shl 20
}

/**
 * 📦 One phone's videos kept only on this PC (ROADMAP-5 §13.5), in `offload/` of [blob]'s folder.
 * **Each may be the only copy there is**, so everything here errs on the side of keeping:
 *
 * - `offload/<fileId>.mp4` (or `.mov`, `.mkv`, ... by what it is): the video as it was on the phone;
 *   any player plays it. The spec wants the names to say nothing, so [README] tells the owner how to look.
 * - `offload/index/<fileId>.json`: one record per video (size, hash, when it came), so a damaged one
 *   costs one record and not all. [book] is the second copy of all of them.
 * - `offload/<fileId>.part`: a video on its way. The phone still has it.
 *
 * **Stored** ([part], [Incoming.finish]) means: written, flushed to the drive, read back from it,
 * the same as the hash the phone gave beforehand, renamed over nothing, and in both records.
 *
 * **Nothing stored is ever deleted, overwritten or pruned, but by [delete]**: the phone's request for
 * that one id. A file that turns out bad, or that is in the way, is renamed ([setAside]). A video with
 * no record is taken in again ([scan]). Files VB Desk doesn't know are left alone.
 *
 * One at a time per folder: [blob] holds the folder's lock. Safe to call from several threads; whole
 * files are read outside the object's lock, so playing never waits for a check.
 */
class OffloadStore(
    val blob: BlobStore,
    private val book: OffloadBook,
    private val now: () -> Long = System::currentTimeMillis,
    /** Called between a file's rename and its records (the tests cut the power there). */
    private val afterRename: () -> Unit = {},
    /** Called on a file about to be read back (the tests flip a byte there). */
    private val beforeReadBack: (Path) -> Unit = {},
) {
    private val dir: Path get() = blob.root.resolve(DIR)
    private val here: String get() = dir.toAbsolutePath().normalize().toString()
    /** Files looked at for a missing video, and not it: name, size and time. */
    private val notThese = HashSet<String>()
    @Volatile private var dropped: Set<String> = emptySet()

    init { book.reload(); scan() }

    /* ---------- reading ---------- */

    fun all(): List<Kept> = book.all()

    /** The store path of the video [id], for the phone to play or bring back; null when it isn't here. */
    fun locate(id: String): String? {
        if (!TransferMath.validId(id)) return null
        val name = book.get(id)?.name?.takeIf { Files.isRegularFile(dir.resolve(it)) } ?: names().firstOrNull { idOf(it) == id } ?: return null
        return "$DIR/$name"
    }

    /** Some are in another folder or on a drive that isn't here: nothing new is taken, or there would be two halves. */
    fun away(): Boolean = book.all().any { it.place == Kept.Place.AWAY }

    /* ---------- a video comes ---------- */

    /** What to do about an item of the phone's plan. */
    enum class Asked {
        /** It is here, just read whole again, and both records are on disk: say so. */
        HERE,
        FETCH,
        /** Another video has that id, and is fine. Neither gives way: the phone must use a new id. */
        TAKEN,
        STOPPED,
    }

    /** Looks at what is here of [item]. A bad file of that id stays until a good one is whole ([Incoming.finish]). */
    fun ask(item: OffloadPlan.Item, go: () -> Boolean = { true }): Asked {
        scan()
        val name = locate(item.fileId)?.substringAfterLast('/') ?: return Asked.FETCH
        val file = dir.resolve(name)
        val e = book.get(item.fileId)
        val st = OffloadDisk.hash(file, go) ?: return Asked.STOPPED
        if (st.size == item.size && TransferMath.sameHex(st.sha256, item.sha256)) {
            record(Kept(item.fileId, name, item.size, item.sha256, e?.stored ?: now(), now(), Kept.Content.OK, Kept.Place.HERE, here))
            return Asked.HERE
        }
        if (e != null && e.sha256.isNotEmpty() && st.size == e.size && TransferMath.sameHex(st.sha256, e.sha256)) return Asked.TAKEN
        return Asked.FETCH
    }

    /** Starts (or goes on with) taking in [item]. [BlobStore.Full] when it wouldn't leave [BlobStore.MIN_FREE]. */
    fun part(item: OffloadPlan.Item): Incoming {
        Files.createDirectories(dir)
        dropped = dropped - item.fileId
        val p = dir.resolve(item.fileId + PART)
        val from = if (Files.isRegularFile(p)) minOf(Files.size(p), item.size).let { it - it % TransferMath.SLICE } else 0L
        if (blob.free() < BlobStore.MIN_FREE + item.size - from) throw BlobStore.Full()
        return Incoming(item, p, from)
    }

    /** One video being written. Closed without [finish], its `.part` stays, to go on from. */
    inner class Incoming internal constructor(val item: OffloadPlan.Item, private val part: Path, from: Long) : Closeable {
        private val ch = FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        /** Where to go on from (whole MiBs), and how much is written. */
        var written = from; private set

        init { try { ch.truncate(from); ch.position(from) } catch (e: IOException) { ch.close(); throw e } }

        fun write(b: ByteArray, off: Int, len: Int) {
            if (written + len > item.size) throw IOException("More than the file's size")
            val buf = ByteBuffer.wrap(b, off, len)
            try { while (buf.hasRemaining()) ch.write(buf) } catch (e: IOException) { throw DiskTrouble(e) }
            written += len
        }

        /**
         * Everything between the last byte and saying "stored". False when what the drive gives back
         * isn't what the phone said it would be: the `.part` is gone, to be fetched from the start.
         * Null when [go] said to stop. Throws when anything couldn't be written: then nothing may be said.
         */
        fun finish(go: () -> Boolean = { true }): Boolean? {
            if (written != item.size) throw IOException("Short file")
            try { ch.force(true) } catch (e: IOException) { throw DiskTrouble(e) }
            ch.close()
            beforeReadBack(part)
            val back = OffloadDisk.hash(part, go) ?: return null
            if (back.size != item.size || !TransferMath.sameHex(back.sha256, item.sha256)) { Files.deleteIfExists(part); return false }
            synchronized(this@OffloadStore) {
                if (item.fileId in dropped) { Files.deleteIfExists(part); return null }
                val name = item.fileId + kind(part)
                // The bad one it was fetched for ([ask]) is kept beside it; a rename never goes over a file.
                names().filter { idOf(it) == item.fileId }.forEach(::setAside)
                OffloadDisk.patiently { Files.move(part, dir.resolve(name)) }
                OffloadDisk.patiently { OffloadDisk.settle(dir.resolve(name)) }
                afterRename()
                record(Kept(item.fileId, name, item.size, item.sha256, now(), now(), Kept.Content.OK, Kept.Place.HERE, here))
            }
            return true
        }

        override fun close() { runCatching { ch.close() } }
    }

    /** The drive (not the network) failed while a video was being written. */
    class DiskTrouble(cause: IOException) : IOException("The disk can't be written", cause)

    /** [k] in both records, on disk, and read back, or this throws. */
    @Synchronized private fun record(k: Kept) {
        writeCard(k)
        val c = readCard(k.id)
        if (c == null || c.name != k.name || c.size != k.size || c.sha256 != k.sha256) throw IOException("The record read back isn't what was written")
        book.edit(must = true) { it[k.id] = k }
        readme()
    }

    /* ---------- what is here ---------- */

    /**
     * Compares the records with the folder: what isn't here is said to be missing (or away, with its
     * folder), what came back is here again, a file with no record gets one (its hash is read by [check]), and
     * a record lost on one side is made again from the other. Reads no videos. Throws when the folder
     * can't be listed: that isn't "everything is missing".
     */
    @Synchronized fun scan() {
        val there = Files.isDirectory(dir)
        val byId = (if (there) names() else emptyList()).filter { idOf(it) != null }.groupBy { idOf(it)!! }
        val cardIds = if (there) cardIds() else emptySet()
        val sizes = byId.values.flatten().associateWith { n -> runCatching { Files.size(dir.resolve(n)) }.getOrDefault(-1L) }
        book.edit { m ->
            for (id in cardIds) if (id !in m) readCard(id)?.let { m[id] = it.copy(dir = here) }
            for ((id, ns) in byId) if (id !in m) {
                m[id] = Kept(id, ns.first(), sizes.getValue(ns.first()).coerceAtLeast(0), "", runCatching { Files.getLastModifiedTime(dir.resolve(ns.first())).toMillis() }.getOrDefault(now()), dir = here)
            }
            // The whole folder was moved (some of what was in it is here): what it lacked is missing here.
            val same = m.values.filter { it.id in byId }.mapTo(HashSet()) { it.dir } + here
            for (e in m.values.toList()) {
                val ns = byId[e.id]
                if (ns == null) {
                    val gone = there && e.dir in same
                    if (e.deleting && gone) { m -= e.id; continue }
                    m[e.id] = if (gone) e.copy(place = Kept.Place.MISSING, dir = here) else e.copy(place = if (e.lost) Kept.Place.MISSING else Kept.Place.AWAY)
                    continue
                }
                val name = if (e.name in ns) e.name else ns.first()
                val size = sizes.getValue(name)
                var x = e.copy(name = name, place = Kept.Place.HERE, dir = here, lost = false)
                if (size >= 0 && e.sha256.isEmpty()) x = x.copy(size = size)
                else if (size >= 0 && size != e.size) x = x.copy(content = Kept.Content.DAMAGED)
                // It was gone and is back: read again before it counts as good.
                if (e.place == Kept.Place.MISSING && x.content == Kept.Content.OK) x = x.copy(content = Kept.Content.UNCHECKED, checked = 0)
                m[e.id] = x
            }
        }
        for (e in book.all()) if (e.place == Kept.Place.HERE && e.sha256.isNotEmpty() && e.id !in cardIds) runCatching { writeCard(e) }
        if (there) { readme(); reap() }
    }

    /**
     * Reads the video whose check is due most: those never checked, then those last read more than
     * [CHECK_MS] ago, and bad ones every [AGAIN_MS] (a cable, not the drive, may have been the fault).
     * [go] is asked at every MiB (and may wait, to read slowly). False when none was due.
     */
    fun checkNext(go: () -> Boolean = { true }): Boolean {
        val t = now()
        val e = book.all().filter { it.place == Kept.Place.HERE && it.id !in skip }.filter {
            val age = t - it.checked
            it.checked == 0L || age < 0 || age >= if (it.content == Kept.Content.DAMAGED) AGAIN_MS else CHECK_MS
        }.minByOrNull { it.checked } ?: run { skip.clear(); return false }
        check(e.id, go)
        return true
    }

    /** Those that couldn't be opened in this round of [checkNext]. */
    private val skip: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Everything here is due for a check now. */
    fun checkAll() = book.edit { m -> for (e in m.values.toList()) if (e.place == Kept.Place.HERE) m[e.id] = e.copy(checked = 0) }

    /** Reads the video [id] whole, and writes down whether it is still what the phone sent. */
    fun check(id: String, go: () -> Boolean = { true }) {
        val e = book.get(id) ?: return
        val file = dir.resolve(e.name)
        var st: BlobStore.Stored? = null
        for (last in listOf(false, true)) {
            try { st = OffloadDisk.hash(file, go) ?: return; break } catch (x: OffloadDisk.NotOpened) { skip += id; scan(); return } catch (x: java.nio.channels.ClosedByInterruptException) { return } catch (x: IOException) {
                // The drive was pulled out: nothing is known about the video.
                if (!Files.isRegularFile(file)) { scan(); return }
            }
            if (last) break
        }
        val got = st
        // Two records that differ: the video itself says which is right.
        val card = readCard(id)?.sha256.orEmpty()
        val sha = when {
            got == null -> e.sha256
            e.sha256.isEmpty() -> card.ifEmpty { got.sha256 }
            TransferMath.sameHex(card, got.sha256) -> card
            else -> e.sha256
        }
        val good = got != null && TransferMath.sameHex(got.sha256, sha)
        synchronized(this) {
            val was = book.get(id)
            if (was == null || was.name != e.name || was.sha256 != e.sha256) return
            val k = was.copy(sha256 = sha, size = if (good) got!!.size else was.size, checked = now(), content = if (good) Kept.Content.OK else Kept.Content.DAMAGED)
            if (Files.isRegularFile(file) && good && card != sha) runCatching { writeCard(k) }
            book.edit { it[id] = k }
        }
    }

    /**
     * A missing (or damaged) video may be here under another name: the owner renamed it, or it was
     * set aside. Files nobody knows, of just its size, are read, and the one that is it gets its name
     * back. Nothing else is touched. False when [go] said to stop.
     */
    fun findRenamed(go: () -> Boolean = { true }): Boolean {
        val wanted = book.all().filter { it.sha256.isNotEmpty() && (it.place == Kept.Place.MISSING || it.place == Kept.Place.HERE && it.content == Kept.Content.DAMAGED) }
        if (wanted.isEmpty() || !Files.isDirectory(dir)) return true
        val used = book.all().map { it.name }.toSet()
        for (n in names()) {
            if (n in used || n.endsWith(PART) || n == README) continue
            val f = dir.resolve(n)
            val size = runCatching { Files.size(f) }.getOrNull() ?: continue
            if (wanted.none { it.size == size }) continue
            val mark = "$n $size ${runCatching { Files.getLastModifiedTime(f).toMillis() }.getOrDefault(0)}"
            if (mark in notThese) continue
            val st = try { OffloadDisk.hash(f, go) ?: return false } catch (_: IOException) { continue }
            val e = wanted.firstOrNull { it.size == st.size && TransferMath.sameHex(it.sha256, st.sha256) }
            if (e == null) { notThese += mark; continue }
            synchronized(this) {
                if (Files.exists(dir.resolve(e.name))) setAside(e.name)
                Files.move(f, dir.resolve(e.name))
                OffloadDisk.settle(dir.resolve(e.name))
                scan()
                book.edit { m -> m[e.id]?.let { m[e.id] = it.copy(checked = now(), content = Kept.Content.OK) } }
            }
        }
        return true
    }

    /* ---------- the phone is done with one ---------- */

    /**
     * The phone asked for exactly this video to go: the only way anything stored leaves. False when
     * it couldn't be done now (its drive isn't here, or a program has it open): it stays listed, so the phone asks again.
     */
    @Synchronized fun delete(id: String): Boolean {
        if (!TransferMath.validId(id)) return false
        dropped = dropped + id
        val e = book.get(id)
        val there = Files.isDirectory(dir)
        if (e != null && !e.lost && (!there || e.place == Kept.Place.AWAY)) return false
        // Written down first, so a crash in the middle never leaves a video "missing" that was asked to go.
        if (e != null) book.edit { it[id] = e.copy(deleting = true) }
        if (there) try {
            for (n in names()) if (idOf(n) == id || n == id + PART || ASIDE.matchEntire(n)?.groupValues?.get(1) == id) OffloadDisk.patiently { Files.deleteIfExists(dir.resolve(n)) }
            Files.deleteIfExists(card(id))
        } catch (x: IOException) { return false }
        book.edit { it -= id }
        if (there) readme()
        return true
    }

    /* ---------- on disk ---------- */

    private fun names(): List<String> = if (!Files.isDirectory(dir)) emptyList() else
        Files.list(dir).use { s -> s.filter { Files.isRegularFile(it) }.map { it.fileName.toString() }.sorted().toList() }

    /** [name] is kept under another name, out of the way. */
    private fun setAside(name: String) {
        val id = idOf(name)!!
        val ext = name.substringAfterLast('.')
        var n = 1
        while (Files.exists(dir.resolve("$id.damaged-$n.$ext"))) n++
        Files.move(dir.resolve(name), dir.resolve("$id.damaged-$n.$ext"))
    }

    /** What is left of videos that never came whole goes after a week; the phone has them all. */
    private fun reap() {
        for (n in names()) if (PARTIAL.matches(n)) runCatching {
            val f = dir.resolve(n)
            if (now() - Files.getLastModifiedTime(f).toMillis() > REAP_MS) Files.deleteIfExists(f)
        }
    }

    private fun card(id: String): Path = dir.resolve(CARDS).resolve("$id.json")

    private fun cardIds(): Set<String> {
        val d = dir.resolve(CARDS)
        if (!Files.isDirectory(d)) return emptySet()
        return Files.list(d).use { s -> s.map { it.fileName.toString() }.toList() }.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.filterTo(HashSet(), TransferMath::validId)
    }

    private fun sum(id: String, name: String, size: Long, sha: String, stored: Long): String =
        TransferMath.hex(MessageDigest.getInstance("SHA-256").digest("$id|$name|$size|$sha|$stored".toByteArray(Charsets.UTF_8)))

    private fun writeCard(k: Kept) {
        val o = J.obj("v" to 1, "id" to k.id, "name" to k.name, "size" to k.size, "sha256" to k.sha256, "stored" to k.stored, "check" to sum(k.id, k.name, k.size, k.sha256, k.stored))
        BackupStore.writeDurable(card(k.id), o.toString().toByteArray(Charsets.UTF_8))
        OffloadDisk.settle(card(k.id))
    }

    /** The record beside the video; null when there is none, or a bit of it changed (its own check fails). */
    private fun readCard(id: String): Kept? {
        val o = runCatching { J.parse(Files.readString(card(id))) }.getOrNull() ?: return null
        val k = Kept.parse(o)?.takeIf { it.id == id } ?: return null
        return k.takeIf { o.str("check") == sum(k.id, k.name, k.size, k.sha256, k.stored) }
    }

    /** The note for whoever finds the folder; gone with the last video (best effort). */
    private fun readme() {
        runCatching {
            val f = dir.resolve(README)
            val any = book.all().any { it.place == Kept.Place.HERE }
            if (any && !Files.exists(f)) Files.writeString(f, README_TEXT)
            else if (!any && Files.exists(f) && Files.readString(f) == README_TEXT) Files.delete(f)
        }
    }

    companion object {
        const val DIR = BackupStore.OFFLOAD
        private const val CARDS = "index"
        private const val PART = ".part"
        /** A good video is read again after 30 days, a bad one after a day. */
        const val CHECK_MS = 30L * 86_400_000
        const val AGAIN_MS = 86_400_000L
        private const val REAP_MS = 7L * 86_400_000
        private const val EXT = "mp4|mov|mkv|webm|avi|ts|3gp"
        private val NAME = Regex("^([0-9a-f]{32})\\.(?:$EXT)$")
        private val ASIDE = Regex("^([0-9a-f]{32})\\.(?:damaged|other)-\\d+\\.(?:$EXT)$")
        private val PARTIAL = Regex("^[0-9a-f]{32}\\.part$")
        const val README = "READ ME - these are the only copies.txt"
        const val README_TEXT = "The videos in this folder were moved here from your phone to free up space.\r\n" +
            "They are the only copies: your phone no longer has them, and VB Desk's backups don't hold them.\r\n\r\n" +
            "If you delete this folder, or the drive fails, these videos are gone for good.\r\n\r\n" +
            "To find one without VB Desk, turn on large icons in Explorer's View menu, and open it in any video player.\r\n" +
            "To delete one, or bring it back, use VB Player on your phone.\r\n" +
            "Please don't move or rename these files. A copy of this folder on another drive is a good idea.\r\n"

        /** The video [name] is, or null when it isn't one of a stored video's. */
        internal fun idOf(name: String): String? = NAME.matchEntire(name)?.groupValues?.get(1)

        /** `.mp4`, or what the file really is, so that Windows opens it with the right program. */
        internal fun kind(file: Path): String {
            val b = ByteArray(200)
            val n = Files.newInputStream(file).use { it.readNBytes(b, 0, b.size) }
            fun at(i: Int, s: String) = n >= i + s.length && String(b, i, s.length, Charsets.ISO_8859_1) == s
            return when {
                at(4, "ftyp") -> if (at(8, "qt  ")) ".mov" else if (at(8, "3g")) ".3gp" else ".mp4"
                n > 4 && at(0, "\u001A\u0045\u00DF\u00A3") -> if (String(b, 0, n, Charsets.ISO_8859_1).contains("webm")) ".webm" else ".mkv"
                at(0, "RIFF") && at(8, "AVI ") -> ".avi"
                at(0, "G") && at(188, "G") -> ".ts"
                at(4, "moov") || at(4, "mdat") || at(4, "wide") -> ".mov"
                else -> ".mp4"
            }
        }

        /** How many stored videos are in the phone folder [phoneDir]. */
        fun count(phoneDir: Path): Int = runCatching {
            Files.list(phoneDir.resolve(DIR)).use { s -> s.filter { idOf(it.fileName.toString()) != null }.count().toInt() }
        }.getOrDefault(0)
    }
}
