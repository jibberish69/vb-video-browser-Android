package app.videobrowser.tv

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import app.videobrowser.player.desk.DeskMath
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import javax.net.ssl.HttpsURLConnection

/**
 * ▶ Media3 reads a phone video through this: `vbtv://media/<mid>` becomes `GET /v1/media/<mid>`
 * with a `Range`, over the pinned mutual-TLS [PhoneLink]. Bytes go straight to the player: there
 * is no Media3 cache, nothing on the TV's disk.
 */
@OptIn(UnstableApi::class)
class PhoneDataSource(private val link: PhoneLink) : BaseDataSource(/* isNetwork = */ true) {
    private var connection: HttpsURLConnection? = null
    private var stream: InputStream? = null
    private var uri: Uri? = null
    private var remaining: Long = C.LENGTH_UNSET.toLong()
    private var opened = false

    class Factory(private val link: PhoneLink) : DataSource.Factory {
        override fun createDataSource(): DataSource = PhoneDataSource(link)
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val mid = midOf(dataSpec.uri) ?: throw DataSourceException(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        transferInitializing(dataSpec)
        val from = dataSpec.position
        val to = if (dataSpec.length == C.LENGTH_UNSET.toLong()) null else from + dataSpec.length - 1
        try {
            openStream(dataSpec, mid, from, to)
        } catch (e: DataSourceException) {
            throw e
        } catch (e: IOException) {
            close()
            throw quiet(e)
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    private fun openStream(dataSpec: DataSpec, mid: String, from: Long, to: Long?) {
        val c = link.media(mid, from, to)
        connection = c
        when (c.responseCode) {
            206, 200 -> Unit
            416 -> { close(); throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) }
            404 -> { close(); throw DataSourceException(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) }
            else -> { close(); throw DataSourceException(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) }
        }
        val input = c.inputStream
        // A 200 is the whole file: skip to where we were asked to start.
        if (c.responseCode == 200 && from > 0) skipFully(input, from)
        stream = input
        val sent = c.getHeaderField("Content-Length")?.toLongOrNull()
        val body = when {
            sent == null -> C.LENGTH_UNSET.toLong()
            c.responseCode == 200 -> sent - from
            else -> sent
        }
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else body
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val want = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val n = try { stream!!.read(buffer, offset, want) } catch (e: IOException) { throw quiet(e) }
        if (n < 0) {
            // The phone's file got shorter while we read it (§8.5): an error, never padding.
            if (remaining != C.LENGTH_UNSET.toLong()) throw DataSourceException(PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
            return C.RESULT_END_OF_INPUT
        }
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        runCatching { stream?.close() }
        connection?.disconnect()
        stream = null
        connection = null
        if (opened) { opened = false; transferEnded() }
    }

    companion object {
        const val SCHEME = "vbtv"

        /** The player's address for [mid]: a media id only, never a name or path. */
        fun uriOf(mid: String): Uri = Uri.parse("$SCHEME://media/$mid")

        fun midOf(uri: Uri): String? =
            uri.lastPathSegment?.takeIf { uri.scheme == SCHEME && uri.host == "media" && DeskMath.validMid(it) }

        /**
         * 🤫 A network failure as Media3 sees it: only its kind, never the original exception.
         * Media3 logs every playback error with its cause, and a socket's message names the
         * phone's and the TV's addresses and ports ("failed to connect to /192.168.1.20 …").
         */
        fun quiet(e: IOException): DataSourceException = DataSourceException(
            if (e is SocketTimeoutException) PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            else PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        )

        private fun skipFully(s: InputStream, n: Long) {
            var left = n
            val buf = ByteArray(16 * 1024)
            while (left > 0) {
                val r = s.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (r < 0) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                left -= r
            }
        }
    }
}
