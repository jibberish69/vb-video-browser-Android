package app.videobrowser.player.player

import androidx.annotation.OptIn
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.util.concurrent.atomic.AtomicInteger

/**
 * 🧠 Read-ahead for every video on screen comes out of one budget ([BufferMath]): with one video it
 * may read far ahead; with twelve, each a twelfth; and all of them together never more than half of
 * VB Player's memory. Without it, each video could keep up to about 140 MB (a PC link), and a few
 * big videos together (more than the phone can decode at once) ran it out.
 */
@OptIn(UnstableApi::class)
object BufferBudget {
    private val live = AtomicInteger(0)
    /**
     * Every open player's read-ahead memory, until it's released (Media3 can't say what a released
     * player holds: asking throws).
     */
    private val allocators = java.util.concurrent.ConcurrentHashMap<PlayerId, Allocator>()

    /** What all the videos hold now. */
    fun totalAllocated(): Long = allocators.values.sumOf { a -> runCatching { a.totalBytesAllocated.toLong() }.getOrDefault(0L) }

    fun ceiling(): Long = BufferMath.ceiling(Runtime.getRuntime().maxMemory())

    /** A video player starts ([leave] when it's released). */
    fun join() { live.incrementAndGet() }
    fun leave() { live.updateAndGet { maxOf(0, it - 1) } }
    fun players() = live.get()

    /** Each video's share now. */
    fun share(): Long = BufferMath.perPlayer(Runtime.getRuntime().maxMemory(), live.get())

    fun loadControl(): LoadControl = Shared(DefaultLoadControl())

    /** Media3's own read-ahead rules, plus the share. */
    private class Shared(private val d: DefaultLoadControl) : LoadControl {
        override fun onPrepared(playerId: PlayerId) = d.onPrepared(playerId)
        override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
            d.onTracksSelected(parameters, trackGroups, trackSelections)
        override fun onStopped(playerId: PlayerId) = d.onStopped(playerId)
        override fun onReleased(playerId: PlayerId) {
            allocators.remove(playerId)
            d.onReleased(playerId)
        }
        override fun getAllocator(playerId: PlayerId): Allocator = d.getAllocator(playerId)
        override fun getBackBufferDurationUs(playerId: PlayerId) = d.getBackBufferDurationUs(playerId)
        override fun retainBackBufferFromKeyframe(playerId: PlayerId) = d.retainBackBufferFromKeyframe(playerId)
        override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
            if (d.shouldStartPlayback(parameters)) return true
            // Media3 waits for more than our limits let this video read (a big file from the PC,
            // played fast): it plays what it has, which frees room to read more.
            return BufferMath.startAnyway(parameters.bufferedDurationUs, mayLoad(parameters))
        }
        override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long) =
            d.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
            if (!d.shouldContinueLoading(parameters)) return false
            return mayLoad(parameters)
        }

        /** Our own limits: may this video read more now? */
        private fun mayLoad(parameters: LoadControl.Parameters): Boolean {
            val a = d.getAllocator(parameters.playerId)
            allocators[parameters.playerId] = a
            // In playing time: at 2× or 4×, Media3 waits for 2 s of playing time after a pause to load.
            return BufferMath.mayLoad(
                a.totalBytesAllocated.toLong(), BufferMath.playoutUs(parameters.bufferedDurationUs, parameters.playbackSpeed),
                share(), totalAllocated(), ceiling(),
            )
        }
    }
}
