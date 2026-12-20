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
 */
class LoopbackProxy(private val upstream: Upstream, random: SecureRandom = SecureRandom()) : AutoCloseable {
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

    /** The link libVLC gets for [mid]. */
    fun url(mid: String): String {
        require(DeskMath.validMid(mid))
        return "http://127.0.0.1:$port/$token/$mid"
    }

    @Synchronized
    override fun close() {
        closed = true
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
        if (parts.size != 3 || parts[0].isNotEmpty() || !DeskMath.same(parts[1].toByteArray(Charsets.US_ASCII), tokenBytes) ||
            !DeskMath.validMid(parts[2])) return answer(out, 404)
        val a = try {
            upstream.open(parts[2], req.header("Range"), head)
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
