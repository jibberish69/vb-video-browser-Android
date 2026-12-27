package app.videobrowser.player.offload

import app.videobrowser.player.data.Store
import app.videobrowser.player.data.StoredMedia
import app.videobrowser.player.data.StoredSource
import app.videobrowser.player.data.StoredUnavailable
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.desk.DeskEvents
import app.videobrowser.player.desk.DeskPairing
import app.videobrowser.player.desk.DeskServerHolder
import app.videobrowser.player.jobs.StoreWindow
import app.videobrowser.player.transfer.core.TransferMath
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 🖥 Reads videos kept only on the PC, for players and frame readers (`MediaOpener` makes both kinds of
 * source of it): pieces of at most 4 MiB, following the place that is read, one ahead.
 *
 * Private ones aren't read: which one is played, and when, would show on the PC (ROADMAP-5 §16, Q2).
 * They can only be brought back ([BringBack]).
 */
class OffloadSource(private val hub: () -> OffloadHub) : StoredSource {
    override fun open(fileId: String, private: Boolean): StoredMedia {
        if (private) throw StoredUnavailable()
        val h = hub()
        val e = h.index.get(fileId)
        val d = (if (e != null) h.device(e.fp) else h.pc()) ?: throw StoredUnavailable()
        val size = e?.ref?.size ?: Store.storedAt(VideoRef.STORED_SCHEME + fileId)?.ref?.size ?: throw StoredUnavailable()
        val link = OffloadLink.take(h, d) ?: throw StoredUnavailable()
        return Media(h, d, fileId, size, link)
    }

    /** One piece on its way, or here: bytes [from] until [from] + [len]. */
    private class Piece(val from: Long, val len: Int) {
        val bytes = ByteArray(len)
        /** How many have come. */
        var got = 0
        var failed = false
        var dropped = false
        val end get() = from + len
    }

    private class Media(private val h: OffloadHub, private val d: DeskPairing.Device, private val id: String, override val size: Long, private val link: AutoCloseable) : StoredMedia {
        private val lock = Object()
        private val pieces = ArrayList<Piece>()
        private var closed = false
        private var next = FIRST

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= size) return -1
            if (length == 0) return 0
            synchronized(lock) {
                var tries = 0
                while (true) {
                    if (closed) throw StoredUnavailable()
                    val p = pieces.firstOrNull { position in it.from until it.end } ?: ask(position)
                    val at = (position - p.from).toInt()
                    if (p.got > at) {
                        val n = minOf(length, p.got - at)
                        System.arraycopy(p.bytes, at, buffer, offset, n)
                        // The next one while this one is read.
                        if (p.end < size && at + n > p.len / 2 && pieces.none { p.end in it.from until it.end }) ask(p.end)
                        return n
                    }
                    if (p.failed) {
                        pieces.remove(p)
                        if (++tries >= TRIES) throw StoredUnavailable()
                        continue
                    }
                    // (Woken for the other pieces too.)
                    val before = p.got; val until = System.nanoTime() + WAIT_MS * 1_000_000
                    while (p.got == before && !p.failed && !closed) { val left = (until - System.nanoTime()) / 1_000_000; if (left <= 0) break; lock.wait(left) }
                    if (p.got == before && !p.failed && !closed) { p.dropped = true; pieces.remove(p); if (++tries >= TRIES) throw StoredUnavailable() }
                }
                @Suppress("UNREACHABLE_CODE") -1
            }
        }

        /** Asks for the piece at [from], under the lock. A place just jumped to begins small, so it shows soon. */
        private fun ask(from: Long): Piece {
            val follows = pieces.any { it.end == from }
            next = if (follows) minOf(next * 2, MOST) else FIRST
            val until = pieces.filter { it.from > from }.minOfOrNull { it.from } ?: size
            val p = Piece(from, minOf(next.toLong(), size - from, until - from).toInt())
            if (!follows) pieces.removeAll { x -> (x.got < x.len).also { if (it) x.dropped = true } }
            pieces += p
            while (pieces.size > KEEP) pieces.removeAt(0).dropped = true
            READERS.execute { fetch(p) }
            return p
        }

        private fun fetch(p: Piece) {
            val f = synchronized(lock) { if (p.dropped || closed) null else h.upload.fetch(d, id, p.from, p.end - 1, OffloadHub.STORE, DeskEvents.Kind.SEALED) }
            val ok = f != null && runCatching {
                val s = f.take(WAIT_MS) ?: return@runCatching false
                if (f.total != size) return@runCatching false
                val b = ByteArray(64 * 1024)
                while (p.got < p.len) {
                    val n = s.read(b, 0, minOf(b.size, p.len - p.got)); if (n < 0) break
                    synchronized(lock) {
                        if (p.dropped || closed) return@runCatching false
                        System.arraycopy(b, 0, p.bytes, p.got, n); p.got += n
                        lock.notifyAll()
                    }
                }
                p.got == p.len && f.done()
            }.getOrDefault(false)
            // (Every byte that came is good to use: it was read off a connection only the PC can answer on.)
            if (!ok) { f?.giveUp(); synchronized(lock) { if (p.got < p.len) p.failed = true; lock.notifyAll() } }
        }

        override fun close() {
            synchronized(lock) { if (closed) return; closed = true; pieces.forEach { it.dropped = true }; pieces.clear(); lock.notifyAll() }
            runCatching { link.close() }
        }
    }

    companion object {
        private const val FIRST = 1 shl 20
        private const val MOST = 4 shl 20
        private const val KEEP = 4
        private const val TRIES = 3
        private const val WAIT_MS = 15_000L
        private val READERS = Executors.newCachedThreadPool { r -> Thread(r, "vb-stored-read").apply { isDaemon = true } }
        init { check(MOST <= TransferMath.CHUNK_REQ) }
    }
}

/**
 * 🔌 Keeps the desk server up while something reads from the PC, and a little after, so going from one
 * video to the next doesn't start it again.
 */
internal object OffloadLink {
    /** For tests: how the store window opens. */
    @Volatile var windows: (OffloadHub) -> AutoCloseable? = { StoreWindow.open(it.c, DeskServerHolder.User.TRANSFER) }
    @Volatile var waitMs = 20_000L
    @Volatile var lingerMs = 30_000L

    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vb-stored-link").apply { isDaemon = true } }
    private var window: AutoCloseable? = null
    private var users = 0
    private var ending: ScheduledFuture<*>? = null

    /** Null when there is no home Wi-Fi, or [d] doesn't come. Close it when done. Off the main thread. */
    fun take(h: OffloadHub, d: DeskPairing.Device): AutoCloseable? {
        synchronized(this) {
            ending?.cancel(false); ending = null
            (window as? StoreWindow.Window)?.takeIf { it.lost }?.let { runCatching { it.close() }; window = null }
            if (window == null) window = runCatching { windows(h) }.getOrNull() ?: return null
            users++
        }
        val until = System.nanoTime() + waitMs * 1_000_000
        while (!h.events.online(d.id)) {
            if (System.nanoTime() >= until || Thread.currentThread().isInterrupted) { release(); return null }
            try { Thread.sleep(50) } catch (_: InterruptedException) { release(); Thread.currentThread().interrupt(); return null }
        }
        var open = true
        return AutoCloseable { synchronized(this) { if (!open) return@AutoCloseable; open = false }; release() }
    }

    @Synchronized private fun release() {
        if (--users > 0) return
        ending = timer.schedule({ synchronized(this) { if (users == 0) { runCatching { window?.close() }; window = null } } }, lingerMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized internal fun resetForTest() {
        ending?.cancel(false); runCatching { window?.close() }; window = null; users = 0
        windows = { StoreWindow.open(it.c, DeskServerHolder.User.TRANSFER) }; waitMs = 20_000L; lingerMs = 30_000L
    }
}
