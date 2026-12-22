package app.videobrowser.tv

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * ▶ ExoPlayers that read only from the paired phone ([PhoneDataSource]), with no cache of any kind.
 * 🔒 An [isPrivate] one's sound can't be recorded by other apps (a screen recorder's playback
 * capture): `FLAG_SECURE` blacks out only the picture.
 */
object TvPlayers {
    @OptIn(UnstableApi::class)
    fun make(context: Context, link: PhoneLink, isPrivate: Boolean = false): ExoPlayer {
        val p = ExoPlayer.Builder(context)
            .setRenderersFactory(DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(PhoneDataSource.Factory(link)))
            .build()
        if (isPrivate) p.setAudioAttributes(NO_CAPTURE, false)
        return p
    }

    /** Media sound, as the default, but no other app may capture it. */
    val NO_CAPTURE: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .setAllowedCapturePolicy(C.ALLOW_CAPTURE_BY_NONE)
        .build()

    /** [mid] from [start] to [end] ms (either -1: the whole video). */
    fun item(mid: String, start: Long = -1, end: Long = -1): MediaItem {
        val b = MediaItem.Builder().setUri(PhoneDataSource.uriOf(mid))
        if (start >= 0 || end > 0) {
            val clip = MediaItem.ClippingConfiguration.Builder()
            if (start > 0) clip.setStartPositionMs(start)
            if (end > 0) clip.setEndPositionMs(end)
            b.setClippingConfiguration(clip.build())
        }
        return b.build()
    }
}

/**
 * 📱 One player going through [items] of what the phone plays on this TV (docs/ROADMAP-5.md §12).
 * An item that loops plays again until Next; another gives way to the one after it. With [wrap] (a
 * tile of the wall) the first follows the last; without it (the player) the end is the end, and
 * [ended] is called. [changed] hears of everything the phone should.
 */
class RemoteTile(
    val index: Int,
    val player: ExoPlayer,
    private val items: List<RemoteItem>,
    private val wrap: Boolean,
    private val changed: () -> Unit,
    private val ended: () -> Unit = {},
    private val failed: (PlaybackException) -> Unit = {},
) {
    /** `missing` or `decode` while the player is stuck on an error; Next, Previous and a seek try again. */
    var error = ""
        private set

    val item: RemoteItem get() = items[player.currentMediaItemIndex.coerceIn(items.indices)]

    /** Loads the items and starts (unless [paused]) with the first one [resume] knows a place in, or else the first from [startAt] on. */
    fun start(startAt: Int, resume: Map<Int, Long>, paused: Boolean) {
        val again = items.indexOfFirst { it.index in resume }
        val at = if (again >= 0) again else items.indexOfFirst { it.index >= startAt }.coerceAtLeast(0)
        player.setMediaItems(items.map { TvPlayers.item(it.mid, it.start, it.end) }, at, resume[items[at].index] ?: 0L)
        repeat()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { repeat(); changed() }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = changed()
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) changed()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) ended() else if (state == Player.STATE_READY) changed()
            }
            override fun onPlayerError(e: PlaybackException) {
                error = if (e.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) RemoteState.MISSING else RemoteState.DECODE
                failed(e)
                changed()
            }
        })
        player.prepare()
        player.playWhenReady = !paused
    }

    private fun repeat() {
        player.repeatMode = if (item.loop) Player.REPEAT_MODE_ONE else if (wrap) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
    }

    fun control(c: RemoteCommand.Ctl) {
        when (c.what) {
            RemoteCommand.Do.PAUSE -> player.playWhenReady = false
            RemoteCommand.Do.PLAY -> { recover(); player.playWhenReady = true }
            RemoteCommand.Do.NEXT -> step(1)
            RemoteCommand.Do.PREV -> step(-1)
            RemoteCommand.Do.SEEK -> {
                val d = player.duration
                player.seekTo(if (d > 0) c.toMs.coerceAtMost(d) else c.toMs)
                recover()
            }
            RemoteCommand.Do.TILES -> Unit
        }
    }

    /** One item on or back. Past an end: around in the wall; in the player, back goes to the start and on does nothing. */
    fun step(by: Int) {
        val to = player.currentMediaItemIndex + by
        when {
            to in items.indices -> player.seekTo(to, 0)
            wrap -> player.seekTo(Math.floorMod(to, items.size), 0)
            to < 0 -> player.seekTo(0)
            else -> return
        }
        recover()
    }

    private fun recover() {
        if (error.isEmpty()) return
        error = ""
        player.prepare()
        // Nothing else says so until the video is loaded.
        changed()
    }

    fun state(): RemoteTileState {
        val it = item
        val from = it.start.coerceAtLeast(0)
        val known = player.duration.takeIf { d -> d > 0 }
            ?: ((if (it.end > 0) it.end else RemoteLink.video(it.mid)?.durationMs ?: 0) - from).coerceAtLeast(0)
        return RemoteTileState(index, it.mid, it.index, player.currentPosition.coerceAtLeast(0), known)
    }
}
