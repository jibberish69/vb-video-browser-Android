package app.videobrowser.player.net

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * 🔌 Hands files from a shared folder to the player as ordinary web links on this phone only
 * (127.0.0.1), with a secret part in each link so other apps can't read through it. Seeking works:
 * a request for part of a file gets just that part. The player, the frame reader and saving all
 * take web links already, so a shared folder's videos play, clip and save like the PC's.
 */
class Bridge(private val token: String, private val open: (source: String, path: String) -> Source?) {
    /** One file to read: its size, and bytes from any point. */
    interface Source : AutoCloseable {
        val size: Long
        /** Reads up to [len] bytes at [pos] into [buf] (fewer at the end; -1 past it). */
        fun read(pos: Long, buf: ByteArray, len: Int): Int
    }

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "vb-bridge").apply { isDaemon = true } }

    val port: Int get() = server?.localPort ?: -1
    val running: Boolean get() = server?.isClosed == false

    /** Starts on [wanted] (so links saved earlier keep working), or any free port when that's taken. */
    @Synchronized
    fun start(wanted: Int = 0): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val loop = InetAddress.getByName("127.0.0.1")
        val s = runCatching { ServerSocket(wanted, 16, loop) }.getOrElse { ServerSocket(0, 16, loop) }
        server = s
        Thread({
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: continue
                pool.execute { runCatching { serve(c) }; runCatching { c.close() } }
            }
        }, "vb-bridge-accept").apply { isDaemon = true }.start()
        return s.localPort
    }

    @Synchronized
    fun stop() { runCatching { server?.close() }; server = null }

    /** The link for [path] in [source] (a share's id). */
    fun link(source: String, path: String): String =
        "http://127.0.0.1:$port/net/$token/" + BridgeMath.encode(source) + "/" + path.trimStart('/').split('/').joinToString("/") { BridgeMath.encode(it) }

    private fun serve(c: Socket) {
        c.soTimeout = 30_000
        val input = BufferedInputStream(c.getInputStream())
        val lines = ArrayList<String>()
        while (true) {
            val l = readLine(input) ?: return
            if (l.isEmpty()) break
            lines += l
            if (lines.size > 100) return
        }
        val request = lines.firstOrNull() ?: return
        val (method, target) = request.split(' ').let { if (it.size < 2) return else it[0] to it[1] }
        val out = c.getOutputStream()
        val head = method.equals("HEAD", true)
        if (!head && !method.equals("GET", true)) return answer(out, 405, "Method Not Allowed")
        val parts = target.substringBefore('?').trimStart('/').split('/')
        if (parts.size < 4 || parts[0] != "net" || parts[1] != token) return answer(out, 404, "Not Found")
        val source = URLDecoder.decode(parts[2], "UTF-8")
        val path = parts.drop(3).joinToString("/") { URLDecoder.decode(it, "UTF-8") }
        val file = runCatching { open(source, path) }.getOrNull() ?: return answer(out, 404, "Not Found")
        file.use { f ->
            val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
            val span = BridgeMath.range(range, f.size)
            if (span == null) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${f.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val (from, to) = span
            val partial = range != null
            val sb = StringBuilder()
            sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            sb.append("Content-Type: ${BridgeMath.type(path)}\r\nAccept-Ranges: bytes\r\nContent-Length: ${to - from + 1}\r\nConnection: close\r\n")
            if (partial) sb.append("Content-Range: bytes $from-$to/${f.size}\r\n")
            sb.append("\r\n")
            out.write(sb.toString().toByteArray())
            if (head) return
            val buf = ByteArray(256 * 1024)
            var pos = from
            while (pos <= to) {
                val n = f.read(pos, buf, minOf(buf.size.toLong(), to - pos + 1).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                pos += n
            }
            out.flush()
        }
    }

    private fun answer(out: OutputStream, code: Int, text: String) {
        out.write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    private fun readLine(i: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
    }
}

/** 🔌 The bridge's small rules, plain so they can be tested. */
object BridgeMath {
    fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** The bytes asked for by a Range header ("bytes=100-", "bytes=0-0", "bytes=-500"), inclusive; the whole file without one; null when it can't be given. */
    fun range(header: String?, size: Long): Pair<Long, Long>? {
        if (size <= 0) return if (header == null) 0L to -1L else null
        if (header == null) return 0L to size - 1
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val a = spec.substringBefore('-').trim(); val b = spec.substringAfter('-', "").trim()
        return when {
            a.isEmpty() -> b.toLongOrNull()?.takeIf { it > 0 }?.let { maxOf(0, size - it) to size - 1 }
            else -> {
                val from = a.toLongOrNull() ?: return null
                if (from >= size) return null
                val to = (b.toLongOrNull() ?: (size - 1)).coerceAtMost(size - 1)
                if (to < from) null else from to to
            }
        }
    }

    fun type(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "3gp" -> "video/3gpp"
        "wmv" -> "video/x-ms-wmv"
        "flv" -> "video/x-flv"
        else -> "application/octet-stream"
    }

    private val VIDEO = setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m2ts", "mts", "3gp", "wmv", "flv", "mpg", "mpeg")
    fun isVideo(name: String) = name.substringAfterLast('.', "").lowercase() in VIDEO
}
