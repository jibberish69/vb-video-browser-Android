package app.videobrowser.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.videobrowser.player.edits.BlendSound
import app.videobrowser.player.edits.FadeSound
import app.videobrowser.player.edits.LevelSound
import app.videobrowser.player.player.EditPlan
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(UnstableApi::class)
class PreviewAudioSeekTest {
    private val format = AudioProcessor.AudioFormat(1000, 2, C.ENCODING_PCM_16BIT)

    private fun samples(processor: LevelSound, frames: Int = 1): List<Int> {
        val input = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        repeat(frames) { input.putShort(12_000.toShort()); input.putShort((-12_000).toShort()) }
        input.flip()
        processor.queueInput(input)
        val output = processor.output.order(ByteOrder.nativeOrder())
        return buildList { while (output.hasRemaining()) add(output.short.toInt()) }
    }

    @Test fun fadesAndBlendsStartAtTheSeekGainAndResetForOrdinaryPlayback() {
        val processors = listOf(
            FadeSound(index = 1, count = 2, lengthMs = 2000, fadeMs = 1000),
            BlendSound { ms -> EditPlan.blendWeight(listOf(2000L, 2000L), 1, ms, 500) },
        )
        for (processor in processors) {
            processor.configure(format)
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
            assertEquals("ordinary playback begins silent", listOf(0, 0), samples(processor))

            processor.flush(AudioProcessor.StreamMetadata(250_000))
            assertEquals("250ms into a 500ms fade is half gain", listOf(6000, -6000), samples(processor))
            val continued = samples(processor, frames = 250)
            assertEquals("sample time advances from the seek position", listOf(12_000, -12_000), continued.takeLast(2))

            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
            assertEquals("a normal restart does not keep the seek offset", listOf(0, 0), samples(processor))
            processor.flush(AudioProcessor.StreamMetadata(400_000))
            processor.reset()
            processor.configure(format)
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
            assertEquals("reset drops the old stream position", listOf(0, 0), samples(processor))
            processor.reset()
        }
    }
}
