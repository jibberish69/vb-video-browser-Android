package app.videobrowser.player.reel

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/** 🎧 Songs decoded by a real phone: Robolectric's decoder decodes nothing (docs/ROADMAP-5.md §11.7). */
@RunWith(AndroidJUnit4::class)
class AudioDecodeTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val rate = 44_100

    /** Clicks at 120 a minute, from 0.3 s. */
    private val clicks = FloatArray(12 * rate) {
        val s = it / rate.toDouble()
        val since = if (s < 0.3) -1.0 else (s - 0.3) % 0.5
        if (since < 0) 0f else (0.8 * sin(2 * PI * 1000 * since) * exp(-since / 0.01)).toFloat()
    }

    /** As an AAC song in an .m4a file, made by the phone's own encoder. */
    private fun m4a(): File {
        val f = File.createTempFile("clicks", ".m4a", app.cacheDir)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        }
        val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val m = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            e.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); e.start()
            val info = MediaCodec.BufferInfo()
            var at = 0; var track = -1; var fed = false
            while (true) {
                if (!fed) e.dequeueInputBuffer(10_000).takeIf { it >= 0 }?.let { i ->
                    val b = e.getInputBuffer(i)!!.order(ByteOrder.nativeOrder())
                    val n = minOf(b.remaining() / 2, clicks.size - at)
                    val time = at * 1_000_000L / rate
                    repeat(n) { b.putShort((clicks[at++] * 32767).toInt().toShort()) }
                    fed = n == 0
                    e.queueInputBuffer(i, 0, n * 2, time, if (fed) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                }
                val o = e.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = m.addTrack(e.outputFormat); m.start() }
                if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) m.writeSampleData(track, e.getOutputBuffer(o)!!, info)
                    e.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally { runCatching { e.stop() }; e.release(); runCatching { m.stop() }; m.release() }
        return f
    }

    private fun wav(): File = File.createTempFile("clicks", ".wav", app.cacheDir).apply {
        val b = java.nio.ByteBuffer.allocate(44 + clicks.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + clicks.size * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(clicks.size * 2)
        clicks.forEach { b.putShort((it * 32767).toInt().toShort()) }
        writeBytes(b.array())
    }

    private fun check(t: BeatMath.Track, within: Double) {
        assertTrue("sure ${t.confidence}", t.steady)
        assertEquals(120.0, t.bpm, 1.5)
        for (k in 1..20) { val ms = 300 + k * 500.0; assertTrue("$ms", t.beats.any { abs(it - ms) <= within }) }
    }

    @Test fun aWavFileThroughThePhonesDecoder() {
        val f = wav()
        try {
            val out = BeatMath.Listener()
            AudioDecode.platform(app, Uri.fromFile(f).toString(), out) { false }
            check(out.finish(), 20.0)
        } finally { f.delete() }
    }

    @Test fun anAacSong() {
        val f = m4a()
        try {
            val a = AudioDecode.track(app, Uri.fromFile(f).toString(), keep = false) { false }
            // An encoder may start a song up to 2 of its frames late.
            check((a as AudioDecode.Answer.Found).track, 50.0)
        } finally { f.delete() }
    }

    @Test fun whatIsNoSongIsUnusable() {
        val f = File.createTempFile("no", ".mp3", app.cacheDir).apply { writeBytes(ByteArray(50_000) { (it * 7).toByte() }) }
        try {
            assertEquals(AudioDecode.Answer.Unusable, AudioDecode.track(app, Uri.fromFile(f).toString(), keep = false) { false })
            assertEquals(AudioDecode.Answer.Unusable, AudioDecode.track(app, "content://nobody.here/1", keep = false) { false })
        } finally { f.delete() }
    }
}
