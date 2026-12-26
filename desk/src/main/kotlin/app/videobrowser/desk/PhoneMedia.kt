package app.videobrowser.desk

import uk.co.caprica.vlcj.media.callback.seekable.SeekableCallbackMedia
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/**
 * 📥 One of the phone's videos read from any point, for libVLC: an open `/v1/media` answer that
 * is read on while libVLC reads on, and asked for again with `Range: bytes=<pos>-` when it seeks
 * elsewhere (a short skip forward just reads past the bytes). Plain Java, so it's tested
 * without libVLC.
 */
class RangeReader(private val upstream: LoopbackProxy.Upstream, private val mid: String, knownSize: Long) : Closeable {
    var size: Long = knownSize; private set
    var pos: Long = 0; private set
    private var stream: InputStream? = null
    private var streamPos = 0L
    @Volatile private var closed = false

    /** How many bytes ahead a seek reads through instead of asking the phone again. */
    private val skipLimit = 256 * 1024L

    /** The size, asked of the phone (HEAD) when the library didn't say. -1 when it's not known. */
    fun size(): Long {
        if (size >= 0) return size
        val a = upstream.open(mid, null, true) ?: return -1
        a.use { size = a.headers.firstOrNull { it.first.equals("Content-Length", true) }?.second?.toLongOrNull() ?: -1 }
        return size
    }

    fun seek(to: Long): Boolean {
        if (to < 0 || (size >= 0 && to > size)) return false
        pos = to
        return true
    }

    /** Up to [len] bytes at [pos] into [buf]; -1 at the end. */
    fun read(buf: ByteArray, len: Int): Int {
        if (closed) throw IOException("Closed")
        if (len <= 0) return 0
        if (size >= 0 && pos >= size) return -1
        var s = stream
        if (s != null && streamPos != pos) {
            val ahead = pos - streamPos
            if (ahead in 1..skipLimit && skipFully(s, ahead)) streamPos = pos else { drop(); s = null }
        }
        if (s == null) {
            val a = upstream.open(mid, "bytes=$pos-", false) ?: throw IOException("Gone")
            when (a.status) {
                206 -> Unit
                // A whole file instead of the part: fine from the start only.
                200 -> if (pos != 0L) { a.close(); throw IOException("No ranges") }
                416 -> { a.close(); return -1 }
                else -> { a.close(); throw IOException("Status ${a.status}") }
            }
            s = a.body
            stream = s
            streamPos = pos
        }
        // A failed or cut stream (see PhoneClient's read deadline) is let go: a later read asks again.
        val n = try { s.read(buf, 0, len) } catch (e: IOException) { drop(); throw e }
        if (n < 0) { drop(); return -1 }
        pos += n
        streamPos = pos
        return n
    }

    private fun skipFully(s: InputStream, n: Long): Boolean {
        var left = n
        while (left > 0) {
            val k = s.skip(left)
            if (k <= 0) { if (s.read() < 0) return false else left-- } else left -= k
        }
        return true
    }

    private fun drop() { runCatching { stream?.close() }; stream = null }

    /** Back to the start (libVLC opens a media again for each of a clip's repeats). */
    fun rewind() { drop(); pos = 0 }

    override fun close() { closed = true; drop() }
}

/**
 * 🎞 A phone video as vlcj media: libVLC gets bytes through callbacks and never a link, so no
 * address, token or mid reaches libVLC's network code, its log or a proxy set in Windows
 * (docs/DESK.md §10). Each player plays its own [PhoneMedia]; [close] cuts it.
 */
class PhoneMedia(upstream: LoopbackProxy.Upstream, mid: String, size: Long) : SeekableCallbackMedia(), Closeable {
    private val reader = RangeReader(upstream, mid, size)

    override fun onGetSize(): Long = sizeForVlc()
    override fun onOpen(): Boolean = openForVlc()
    override fun onRead(buffer: ByteArray, bufferSize: Int): Int = readForVlc(buffer, bufferSize)
    override fun onSeek(offset: Long): Boolean = seekForVlc(offset)
    override fun onClose() = closeForVlc()

    /** The size for libVLC: 0 when it isn't known (or can't be asked). */
    internal fun sizeForVlc(): Long = runCatching { reader.size() }.getOrDefault(-1).let { if (it < 0) 0 else it }

    internal fun openForVlc(): Boolean { reader.rewind(); return true }

    /** libVLC wants the bytes read, 0 at the end, -1 for an error. */
    internal fun readForVlc(buffer: ByteArray, bufferSize: Int): Int {
        val n = try { reader.read(buffer, bufferSize) } catch (e: IOException) { return -1 }
        return if (n < 0) 0 else n
    }

    internal fun seekForVlc(offset: Long): Boolean = reader.seek(offset)

    /** libVLC is done with it for now (it may open it again for a repeat): let the connection go. */
    internal fun closeForVlc() = reader.rewind()

    override fun close() = reader.close()
}
