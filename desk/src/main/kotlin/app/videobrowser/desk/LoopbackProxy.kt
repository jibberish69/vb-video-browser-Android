package app.videobrowser.desk

import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.net.HttpCore
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * 🔁 Hands the phone's videos to libVLC as plain links on this PC only
 * (`http://127.0.0.1:<port>/<token>/<mid>`, docs/DESK.md §10), so the phone's mutual TLS and its
 * keys stay inside VB Desk and libVLC never talks to the phone itself. [token] is 128 random bits
 * made fresh each run, so another program on the PC can't read through it; the links live in
 * memory only. A Range header goes to the phone as it came, and the phone's 200/206/416 comes
 * back as it was, so seeking works.
 *
 * libVLC itself plays through [PhoneMedia] (no link at all, so a system proxy set in Windows can
 * never see one); these links are for tools that can only take a URL (ffmpeg, docs/DESK-PLAN.md
 * §4), and for `-Dvbdesk.vlc=links`. [close] cuts every connection still open, not only the
 * listener, so a forgotten phone stops streaming at once.
 *
 * **Links without a mid** ([alias]): `http://127.0.0.1:<port>/<token>/<id>` with a fresh random
 * [id][alias] each time, so a tool's command line (which Windows may record) never holds a mid
 * (ROADMAP-5 §1.8). With [opaque] only those links work and a mid in a link is a plain 404: the
 * private area's own proxy ([PrivateArea.links]) is made that way, for the private reads nobody
 * watches, and lives only as long as its scope.
 *
 * **For ffmpeg** (ROADMAP-5 §1.8, §9.3) three more kinds of link, all with fresh random ids:
 * - [steady]: a phone video read in pieces, so a tool that stops reading for minutes (the next
 *   part of an edit, waiting its turn) holds no connection to the phone;
 * - [document]: a text held in memory (a filter graph, the captions), never a file;
 * - [file]: a public video already on this PC, so ffmpeg never needs its `file` protocol.
 * [revoke] and [close] let them go, and zero the bytes held for them.
 */
class LoopbackProxy(
    private val upstream: Upstream,
    private val random: SecureRandom = SecureRandom(),
    /** Only [alias] links: a mid in a link is never served. */
    val opaque: Boolean = false,
) : AutoCloseable {
    /** Where the bytes come from (the phone, or a stand-in in the tests). */
    fun interface Upstream {
        /** The answer for [mid] (with [range] as sent, and headers only for [head]); null when there's no such video. */
        fun open(mid: String, range: String?, head: Boolean): Answer?
    }

    /** An answer to pass on: its status, the headers worth passing, and its body. */
    class Answer(val status: Int, val headers: List<Pair<String, String>>, val body: InputStream) : Closeable {
        override fun close() = body.close()
    }

    val token: String = DeskMath.b64u(ByteArray(16).also(random::nextBytes))
    private val tokenBytes = token.toByteArray(Charsets.US_ASCII)
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "vbdesk-proxy").apply { isDaemon = true } }
    private val open: MutableSet<Closeable> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
    @Volatile private var closed = false

    val port: Int get() = server?.localPort ?: -1

    @Synchronized
    fun start(): Int {
        check(!closed) { "Closed" }
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        server = s
        Thread({
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: continue
                if (closed) { runCatching { c.close() }; continue }
                open += c
                runCatching {
                    pool.execute {
                        try { runCatching { serve(c) } } finally { runCatching { c.close() }; open -= c }
                    }
                }.onFailure { runCatching { c.close() }; open -= c }
            }
        }, "vbdesk-proxy-accept").apply { isDaemon = true }.start()
        return s.localPort
    }

    /** The link libVLC gets for [mid]. Not on an [opaque] proxy (use [alias]). */
    fun url(mid: String): String {
        check(!opaque) { "Opaque" }
        require(DeskMath.validMid(mid))
        return "http://127.0.0.1:$port/$token/$mid"
    }

    /** Random link ids to the mids they stand for (memory only, gone at [close]). */
    private val aliases = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * A new link for [mid] that doesn't hold it: `…/<token>/<id>`, [id][ALIAS_BYTES] random each
     * call. Works until [revoke] or [close]. [start] first.
     *
     * After [close] it fails with an [IOException][java.io.IOException]: [PrivateClient.Locked] on
     * an [opaque] proxy (the private area's, closed by the wipe), so a worker that still holds the
     * proxy stops the way every private request does after a lock.
     */
    fun alias(mid: String): String {
        require(DeskMath.validMid(mid))
        if (closed) throw closedError()
        var id: String
        do { id = ALIAS_PREFIX + DeskMath.b64u(ByteArray(ALIAS_BYTES).also(random::nextBytes)) } while (aliases.putIfAbsent(id, mid) != null)
        // A close that came meanwhile: the new link never works.
        if (closed) { aliases.remove(id); throw closedError() }
        return "http://127.0.0.1:$port/$token/$id"
    }

    private fun closedError(): java.io.IOException = if (opaque) PrivateClient.Locked() else java.io.IOException("Closed")

    /** What a [steady], [document] or [file] link serves: a source per connection, and what to let go at the end. */
    private class Held(val type: String, val open: () -> HttpCore.Source, val drop: () -> Unit)
    private val held = java.util.concurrent.ConcurrentHashMap<String, Held>()

    private fun hold(h: Held): String {
        if (closed) { h.drop(); throw closedError() }
        var id: String
        do { id = ALIAS_PREFIX + DeskMath.b64u(ByteArray(ALIAS_BYTES).also(random::nextBytes)) } while (held.putIfAbsent(id, h) != null)
        // A close that came meanwhile: the new link never works, and nothing is kept.
        if (closed) { held.remove(id); h.drop(); throw closedError() }
        return "http://127.0.0.1:$port/$token/$id"
    }

    /**
     * A link for [mid] read from the phone [PIECE] bytes at a time: each piece is taken whole, so
     * the reader may pause as long as it likes. [lost] is called when the phone stops answering in
     * the middle (a reader only sees its input end early then). [start] first.
     */
    fun steady(mid: String, lost: () -> Unit = {}): String {
        require(DeskMath.validMid(mid))
        val p = Pieces(upstream, mid, lost)
        return hold(Held("application/octet-stream", { p.open() }, p::drop))
    }

    /** A link to [bytes] (taken over: zeroed when the link goes), served from memory only. [start] first. */
    fun document(bytes: ByteArray): String = hold(Held("text/plain; charset=utf-8", { Bytes(bytes) }, { bytes.fill(0) }))

    /** A link to a **public** video already on this PC. The path never leaves this process. [start] first. */
    fun file(path: java.nio.file.Path): String = hold(Held("application/octet-stream", { FileSource(path) }, {}))

    /** [link] (one [alias], [steady], [document] or [file] gave) stops working; its connections still open are left to end. */
    fun revoke(link: String) {
        val id = link.substringAfterLast('/')
        aliases.remove(id)
        held.remove(id)?.drop?.invoke()
    }

    private class Bytes(private val b: ByteArray) : HttpCore.Source {
        override val size = b.size.toLong()
        override fun read(pos: Long, buf: ByteArray, len: Int): Int {
            if (pos >= b.size) return -1
            val n = minOf(len.toLong(), b.size - pos).toInt()
            System.arraycopy(b, pos.toInt(), buf, 0, n)
            return n
        }
        override fun close() {}
    }

    private class FileSource(path: java.nio.file.Path) : HttpCore.Source {
        private val ch = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ)
        override val size = ch.size()
        override fun read(pos: Long, buf: ByteArray, len: Int): Int = ch.read(java.nio.ByteBuffer.wrap(buf, 0, len), pos)
        override fun close() = ch.close()
    }

    /** One phone video read in pieces, the last few kept (zeroed as they go: they may be private). */
    private class Pieces(private val upstream: Upstream, private val mid: String, private val lost: () -> Unit) {
        private val kept = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean =
                (size > PIECES_KEPT).also { if (it) eldest.value.fill(0) }
        }
        private var total = -1L
        @Volatile private var dropped = false

        fun open(): HttpCore.Source {
            val n = size()
            return object : HttpCore.Source {
                override val size = n
                override fun read(pos: Long, buf: ByteArray, len: Int): Int = this@Pieces.read(pos, buf, len)
                override fun close() {}
            }
        }

        @Synchronized private fun size(): Long {
            if (total < 0) total = trying {
                val a = upstream.open(mid, null, true) ?: throw java.io.FileNotFoundException()
                a.use { it.headers.firstOrNull { h -> h.first.equals("Content-Length", true) }?.second?.toLongOrNull() }
                    ?: throw java.io.IOException("No size")
            }
            return total
        }

        @Synchronized fun read(pos: Long, buf: ByteArray, len: Int): Int {
            if (dropped) throw java.io.IOException("Closed")
            if (pos >= total) return -1
            val at = pos / PIECE
            val piece = kept[at] ?: trying { fetch(at * PIECE, minOf(PIECE, total - at * PIECE).toInt()) }.also {
                if (dropped) { it.fill(0); throw java.io.IOException("Closed") }
                kept[at] = it
            }
            val from = (pos - at * PIECE).toInt()
            val n = minOf(len, piece.size - from)
            System.arraycopy(piece, from, buf, 0, n)
            return n
        }

        private fun fetch(from: Long, len: Int): ByteArray {
            val a = upstream.open(mid, "bytes=$from-${from + len - 1}", false) ?: throw java.io.FileNotFoundException()
            a.use {
                if (it.status != 206 && !(it.status == 200 && from == 0L)) throw java.io.IOException("Status ${it.status}")
                val b = ByteArray(len)
                var n = 0
                try {
                    while (n < len) {
                        val r = it.body.read(b, n, len - n)
                        if (r < 0) throw java.io.EOFException()
                        n += r
                    }
                    // To the very end of the answer: one closed before its end takes its connection with
                    // it, and the phone lets in only so many new ones a minute (the lock needs one too).
                    // A whole file sent for a part isn't read on: it could be any length.
                    if ((it.status == 206 || len.toLong() == total) && it.body.read() >= 0) throw java.io.IOException("Too long")
                } catch (e: java.io.IOException) { b.fill(0); throw e }
                return b
            }
        }

        /** [f], tried again after a moment when the phone doesn't answer; [lost] when it never does. */
        private fun <T> trying(f: () -> T): T {
            var last: java.io.IOException? = null
            for (wait in RETRY_MS) {
                if (dropped) throw java.io.IOException("Closed")
                if (wait > 0) Thread.sleep(wait)
                try { return f() } catch (e: PrivateClient.Locked) { last = e; break } catch (e: java.io.FileNotFoundException) { last = e; break } catch (e: java.io.IOException) { last = e }
            }
            if (!dropped) lost()
            throw last!!
        }

        // Not waiting for a fetch under way: it sees [dropped] when it ends and zeroes its own piece.
        fun drop() {
            dropped = true
            Thread({ synchronized(this) { for (b in kept.values) b.fill(0); kept.clear() } }, "vbdesk-proxy-drop").apply { isDaemon = true }.start()
        }
    }

    /** How many [alias] links work now (for the tests). */
    internal val aliasCount: Int get() = aliases.size + held.size

    @Synchronized
    override fun close() {
        closed = true
        aliases.clear()
        for (id in held.keys.toList()) held.remove(id)?.drop?.invoke()
        runCatching { server?.close() }
        server = null
        for (c in open.toList()) runCatching { c.close() }
        open.clear()
        pool.shutdownNow()
    }

    private fun serve(c: Socket) {
        if (!accepts(c.inetAddress)) return
        c.soTimeout = 30_000
        val input = BufferedInputStream(c.getInputStream())
        val out = c.getOutputStream()
        val req = HttpCore.readRequest(input, maxTotal = DeskMath.MAX_HEAD_BYTES) ?: return
        val head = req.method == "HEAD"
        if (!head && req.method != "GET") return answer(out, 405, listOf("Allow" to "GET, HEAD"))
        val parts = req.path.split('/')
        // "/<token>/<mid>" exactly: "", token, mid.
        if (parts.size != 3 || parts[0].isNotEmpty() || !DeskMath.same(parts[1].toByteArray(Charsets.US_ASCII), tokenBytes)) return answer(out, 404)
        held[parts[2]]?.let { return serveHeld(it, req.header("Range"), head, out) }
        val mid = resolve(parts[2]) ?: return answer(out, 404)
        val a = try {
            upstream.open(mid, req.header("Range"), head)
        } catch (e: Exception) {
            return answer(out, 502)
        } ?: return answer(out, 404)
        open += a
        if (closed) { a.close(); return }
        try {
            val headers = a.headers.filter { (k, _) -> k.lowercase() in PASSED } +
                listOf("Cache-Control" to "no-store", "Connection" to "close")
            out.write(HttpCore.head(a.status, reason(a.status), headers))
            if (!head && a.status != 304 && a.status != 416) copy(a.body, out)
            out.flush()
        } finally {
            open -= a
            a.close()
        }
    }

    private fun serveHeld(h: Held, range: String?, head: Boolean, out: OutputStream) {
        val src = try { h.open() } catch (e: Exception) { return answer(out, 502) }
        val c = Closeable { src.close() }
        open.add(c)
        try { if (!closed) HttpCore.serveRange(out, src, range, h.type, head, listOf("Cache-Control" to "no-store", "Connection" to "close")) } finally { open.remove(c); runCatching { src.close() } }
        out.flush()
    }

    /** The mid a link's last part stands for: an [alias] id, or (unless [opaque]) a mid itself. */
    private fun resolve(part: String): String? = when {
        part.startsWith(ALIAS_PREFIX) -> aliases[part]
        opaque -> null
        DeskMath.validMid(part) -> part
        else -> null
    }

    private fun copy(from: InputStream, to: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = from.read(buf)
            if (n < 0) break
            to.write(buf, 0, n)
        }
    }

    private fun answer(out: OutputStream, code: Int, extra: List<Pair<String, String>> = emptyList()) {
        out.write(HttpCore.head(code, reason(code), listOf("Content-Length" to "0", "Cache-Control" to "no-store", "Connection" to "close") + extra))
        out.flush()
    }

    internal companion object {
        /** Only programs on this PC: the listener is on 127.0.0.1, and every connection is checked again. */
        fun accepts(peer: InetAddress): Boolean = peer.isLoopbackAddress

        val PASSED = setOf("content-type", "content-length", "content-range", "accept-ranges")

        /** An [alias] id starts with this (never a mid's first character) and has this many random bytes. */
        const val ALIAS_PREFIX = "~"
        const val ALIAS_BYTES = 16

        /** How much of a phone video a [steady] link takes at a time, how many pieces it keeps, and its waits between tries. */
        const val PIECE = 2L shl 20
        const val PIECES_KEPT = 3
        val RETRY_MS = longArrayOf(0, 500, 2_000)

        fun reason(code: Int) = when (code) {
            200 -> "OK"
            206 -> "Partial Content"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            416 -> "Range Not Satisfiable"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Status"
        }
    }
}
