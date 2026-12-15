package app.videobrowser.tv

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/** ▶ ExoPlayers that read only from the paired phone ([PhoneDataSource]), with no cache of any kind. */
object TvPlayers {
    @OptIn(UnstableApi::class)
    fun make(context: Context, link: PhoneLink): ExoPlayer =
        ExoPlayer.Builder(context)
            .setRenderersFactory(DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(PhoneDataSource.Factory(link)))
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
