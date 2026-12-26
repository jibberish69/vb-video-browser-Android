package app.videobrowser.player.net

import java.io.InputStream
import java.io.OutputStream

/**
 * 🔌 The small web server pieces shared by the 🔌 Bridge (links for the player on this phone) and
 * 🖥 VB Desk (the PC app): reading a request, and handing out a whole file or the part a Range
 * header asks for (206), "can't give that part" (416), or the headers only (HEAD). Plain Java
 * sockets, no Android, so the desktop can use it too and it can be tested on the computer.
 */
object HttpCore {
    /** One file to read: its size, and bytes from any point. */
    interface Source : AutoCloseable {
        val size: Long
        /** Reads up to [len] bytes at [pos] into [buf] (fewer at the end; -1 past it). */
        fun read(pos: Long, buf: ByteArray, len: Int): Int
    }

    /** A request as read: its method, the target as sent ("/v1/media/x?y=1"), and its header lines. */
    class Request(val method: String, val target: String, val lines: List<String>) {
        val path: String get() = target.substringBefore('?')
        val query: String get() = target.substringAfter('?', "")

        /** The first header called [name] (any case), trimmed; null when there's none. */
        fun header(name: String): String? =
            lines.drop(1).firstOrNull { it.startsWith("$name:", true) }?.substringAfter(':')?.trim()
    }

    /**
     * Reads one request's line and headers, or null (closed, too long, too many lines, or not a
     * request). At most [maxLines] lines (the request line included) of [maxLine] characters each,
     * and [maxTotal] bytes in all.
     */
    fun readRequest(input: InputStream, maxLines: Int = 100, maxLine: Int = 8192, maxTotal: Int = Int.MAX_VALUE): Request? {
        val lines = ArrayList<String>()
        var total = 0
        while (true) {
            val l = readLine(input, maxLine) ?: return null
            total += l.length + 2
            if (total > maxTotal) return null
            if (l.isEmpty()) break
            lines += l
            if (lines.size > maxLines) return null
        }
        val first = lines.firstOrNull() ?: return null
        val parts = first.split(' ')
        if (parts.size < 2) return null
        return Request(parts[0], parts[1], lines)
    }

    /** One line, without its line end; null at the end of the stream with nothing read, or past [max] characters. */
    fun readLine(input: InputStream, max: Int = 8192): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > max) return null
        }
    }

    /** A response's status line and headers, ready to write. */
    fun head(code: Int, reason: String, headers: List<Pair<String, String>>): ByteArray {
        val sb = StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        return sb.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1)
    }

    /**
     * Hands out [src] as [type]: the part the Range header [range] asks for (206), the whole file
     * without one (200), or 416 when that part can't be given. [extra] headers go after
     * Content-Length. With [headOnly] the headers alone. [keepGoing] is asked between chunks and
     * stops the stream when it says no. True when everything promised was sent (the connection
     * may be used again); false when the file ended early or the stream was stopped.
     */
    fun serveRange(
        out: OutputStream, src: Source, range: String?, type: String, headOnly: Boolean,
        extra: List<Pair<String, String>> = emptyList(), keepGoing: () -> Boolean = { true },
    ): Boolean {
        val size = src.size
        val span = BridgeMath.range(range, size)
        if (span == null) {
            out.write(head(416, "Range Not Satisfiable", listOf("Content-Range" to "bytes */$size", "Content-Length" to "0") + extra))
            out.flush()
            return true
        }
        val (from, to) = span
        val partial = range != null
        val headers = ArrayList<Pair<String, String>>()
        headers += "Content-Type" to type
        headers += "Accept-Ranges" to "bytes"
        headers += "Content-Length" to "${to - from + 1}"
        headers += extra
        if (partial) headers += "Content-Range" to "bytes $from-$to/$size"
        out.write(if (partial) head(206, "Partial Content", headers) else head(200, "OK", headers))
        if (headOnly) { out.flush(); return true }
        val buf = ByteArray(256 * 1024)
        var pos = from
        while (pos <= to) {
            if (!keepGoing()) { out.flush(); return false }
            val n = src.read(pos, buf, minOf(buf.size.toLong(), to - pos + 1).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            pos += n
        }
        out.flush()
        return pos > to
    }
}
