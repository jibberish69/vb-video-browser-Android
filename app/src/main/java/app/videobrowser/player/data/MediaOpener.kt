package app.videobrowser.player.data

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import java.io.Closeable
import java.io.FileNotFoundException

/**
 * 🖥 The bytes of videos kept only on the PC, by file id (ROADMAP-5 §13.5). Lane 3A sets the real
 * one in [MediaOpener.stored]; until then nothing can be opened.
 */
fun interface StoredSource {
    /**
     * Opens the stored file [fileId]. [private]: it's a private video now (its key and its scope
     * differ). Called off the main thread; throws [StoredUnavailable] when the PC can't be asked.
     */
    fun open(fileId: String, private: Boolean): StoredMedia
}

/** One stored file opened for reading, from any place in it. Used by one thread at a time. */
interface StoredMedia : Closeable {
    val size: Long

    /** Up to [length] bytes from [position] into [buffer] at [offset]: how many (at least 1), or -1 at the end. */
    fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

/** A stored video can't be read now. A [FileNotFoundException], so a player says so at once instead of trying again. */
class StoredUnavailable(cause: Throwable? = null) : FileNotFoundException(MediaOpener.UNAVAILABLE) {
    init { if (cause != null) initCause(cause) }
}

/**
 * 📂 The one place a video is opened by its address, wherever its file is: on the phone, behind a
 * link, or only on the PC (`vbstore:`). Players take [mediaSourceFactory], frame readers [setSource].
 *
 * Screens check who may see a video before they open it, as for any private file; this only refuses
 * a stored address that belongs to no saved video.
 */
@OptIn(UnstableApi::class)
object MediaOpener {
    const val UNAVAILABLE = "This video is on your PC. Open VB Desk there."

    /** Where stored videos are read from. */
    @Volatile var stored: StoredSource = NONE

    private val NONE get() = StoredSource { _, _ -> throw StoredUnavailable() }

    /** For tests. */
    fun resetForTest() { stored = NONE }

    /** Opens the stored video at [uri] (`vbstore:…`). Throws [StoredUnavailable] when it can't be. */
    fun openStored(uri: String): StoredMedia {
        val known = Store.storedAt(uri) ?: throw StoredUnavailable()
        val media = try {
            stored.open(known.ref.storedId!!, known.private)
        } catch (e: StoredUnavailable) {
            throw e
        } catch (e: Exception) {
            throw StoredUnavailable(e)
        }
        // The size is part of what a video is: another size is another file.
        if (known.ref.size >= 0 && media.size != known.ref.size) { runCatching { media.close() }; throw StoredUnavailable() }
        return media
    }

    /** Is [error] (or what caused it) a stored video that couldn't be reached? */
    fun unavailable(error: Throwable?): Boolean = generateSequence(error) { it.cause }.take(10).any { it is StoredUnavailable }

    /** What players read through: stored videos from [stored], everything else as Media3 does by itself. */
    fun dataSourceFactory(context: Context): DataSource.Factory {
        val others = DefaultDataSource.Factory(context.applicationContext ?: context)
        return DataSource.Factory { Switching(others) }
    }

    fun mediaSourceFactory(context: Context): MediaSource.Factory = DefaultMediaSourceFactory(dataSourceFactory(context))

    /** Points Android's frame reader at [uri]. Off the main thread for anything but a phone file. */
    fun setSource(r: MediaMetadataRetriever, context: Context, uri: String) {
        val u = Uri.parse(uri)
        when (u.scheme) {
            "file" -> r.setDataSource(u.path)
            "http", "https" -> r.setDataSource(uri, HashMap())
            STORED -> r.setDataSource(StoredFrames(openStored(uri)))
            else -> r.setDataSource(context, u)
        }
    }

    private val STORED = VideoRef.STORED_SCHEME.removeSuffix(":")

    /** Picks the reader when an address is opened: one player can play both kinds one after another. */
    private class Switching(private val others: DataSource.Factory) : DataSource {
        private val listeners = ArrayList<TransferListener>()
        private var other: DataSource? = null
        private var kept: DataSource? = null
        private var now: DataSource? = null

        override fun addTransferListener(l: TransferListener) {
            listeners += l
            other?.addTransferListener(l)
            kept?.addTransferListener(l)
        }

        override fun open(spec: DataSpec): Long {
            val d = if (spec.uri.scheme == STORED) kept ?: StoredDataSource().also { s -> kept = s; listeners.forEach(s::addTransferListener) }
                else other ?: others.createDataSource().also { s -> other = s; listeners.forEach(s::addTransferListener) }
            now = d
            return d.open(spec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = now!!.read(buffer, offset, length)
        override fun getUri(): Uri? = now?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = now?.responseHeaders ?: emptyMap()
        override fun close() { try { now?.close() } finally { now = null } }
    }

    /** A stored video as Media3 reads it. */
    private class StoredDataSource : BaseDataSource(/* isNetwork = */ true) {
        private var media: StoredMedia? = null
        private var at = 0L
        private var left = 0L
        private var from: Uri? = null
        private var started = false

        override fun open(spec: DataSpec): Long {
            from = spec.uri
            transferInitializing(spec)
            val m = openStored(spec.uri.toString())
            media = m
            if (spec.position > m.size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            at = spec.position
            left = m.size - at
            if (spec.length != C.LENGTH_UNSET.toLong()) left = minOf(left, spec.length)
            started = true
            transferStarted(spec)
            return left
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left <= 0) return C.RESULT_END_OF_INPUT
            val n = media!!.readAt(at, buffer, offset, minOf(length.toLong(), left).toInt())
            // It ended before the size it said: never a short file passed off as the whole one.
            if (n <= 0) throw java.io.EOFException("the stored file ended early")
            at += n; left -= n
            bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri? = from

        override fun close() {
            from = null
            val m = media
            media = null
            try { m?.close() } finally { if (started) { started = false; transferEnded() } }
        }
    }

    /** A stored video as Android's frame reader reads it (which closes it when it's released). */
    private class StoredFrames(private val media: StoredMedia) : MediaDataSource() {
        override fun getSize(): Long = media.size
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = when {
            size == 0 -> 0
            position >= media.size -> -1
            else -> media.readAt(position, buffer, offset, minOf(size.toLong(), media.size - position).toInt())
        }
        override fun close() = media.close()
    }
}
