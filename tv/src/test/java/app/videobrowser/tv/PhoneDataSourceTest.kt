package app.videobrowser.tv

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream

/** ▶ The player's reads become `Range` requests for a media id, and get exactly those bytes. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PhoneDataSourceTest {
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"
    private val file = ByteArray(1000) { (it % 251).toByte() }

    private fun phone() = FakePhone { r ->
        val range = r.headers["range"]
        if (r.path != "/v1/media/$mid") return@FakePhone FakePhone.Response(404, """{"error":{"code":"not_found"}}""")
        val m = Regex("""bytes=(\d+)-(\d*)""").matchEntire(range ?: "") ?: return@FakePhone FakePhone.Response(200, file)
        val a = m.groupValues[1].toInt()
        val b = m.groupValues[2].toIntOrNull()?.coerceAtMost(file.size - 1) ?: (file.size - 1)
        FakePhone.Response(206, file.copyOfRange(a, b + 1), mapOf("Content-Range" to "bytes $a-$b/${file.size}"))
    }

    private fun readAll(src: PhoneDataSource): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64)
        while (true) {
            val n = src.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test fun asksForTheRangeThePlayerWants() = phone().use { p ->
        val src = PhoneDataSource(PhoneLink(TvIdentity.software(), p.phone(), FakePhone.loopbackOk))
        val length = src.open(DataSpec.Builder().setUri(PhoneDataSource.uriOf(mid)).setPosition(100).setLength(50).build())
        assertEquals(50, length)
        assertArrayEquals(file.copyOfRange(100, 150), readAll(src))
        src.close()
        assertEquals("bytes=100-149", p.requests.last().headers["range"])

        val rest = src.open(DataSpec.Builder().setUri(PhoneDataSource.uriOf(mid)).setPosition(990).build())
        assertEquals(10, rest)
        assertArrayEquals(file.copyOfRange(990, 1000), readAll(src))
        src.close()
        assertEquals("bytes=990-", p.requests.last().headers["range"])
    }

    @Test fun addressesHoldOnlyAMediaId() {
        val uri = PhoneDataSource.uriOf(mid)
        assertEquals("vbtv://media/$mid", uri.toString())
        assertEquals(mid, PhoneDataSource.midOf(uri))
        assertNull(PhoneDataSource.midOf(android.net.Uri.parse("vbtv://media/holiday.mp4")))
        assertNull(PhoneDataSource.midOf(android.net.Uri.parse("https://media/$mid")))
    }

    @Test fun aLostPhoneReachesMedia3WithoutItsAddress() {
        val gone = FakePhone { FakePhone.Response(404) }
        val phone = gone.phone()
        gone.close()
        val src = PhoneDataSource(PhoneLink(TvIdentity.software(), phone, FakePhone.loopbackOk))
        val e = assertThrows(DataSourceException::class.java) {
            src.open(DataSpec.Builder().setUri(PhoneDataSource.uriOf(mid)).build())
        }
        assertEquals(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, e.reason)
        assertNull(e.cause)
        assertFalse(e.toString().contains("127.0.0.1"))
        assertFalse(e.toString().contains(phone.port.toString()))
    }
}
