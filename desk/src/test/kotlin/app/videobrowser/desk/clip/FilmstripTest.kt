package app.videobrowser.desk.clip

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.StubPhone
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** 🎞 The strip's 40 pictures: background requests, coarse first, nothing left after the wipe. */
class FilmstripTest {
    private val mid = "Qn3bxyE-wyekfeUpTkrqRB"

    @Test fun `40 pictures as background requests, 160 wide`() {
        StubPhone().use { phone ->
            phone.files[mid] = ByteArray(10)
            val me = DesktopIdentity.create()
            phone.paired += me.fingerprintHex
            PhoneClient(me, phone.phone(), { true }).use { c ->
                val s = Filmstrip(80_000, { at -> Filmstrip.thumb(mid, at) { c.call("GET", it, background = true) } }, { ImageBitmap(2, 2) })
                runBlocking { s.load() }
                assertEquals(40, s.size)
                val calls = phone.calls.filter { it.path == "/v1/thumb/$mid" }
                assertEquals(40, calls.size)
                assertTrue(calls.all { it.header("X-VB-Bg") == "1" && it.query("w") == "160" })
                assertEquals((0 until 40).map { 1_000L + it * 2_000 }.toSet(), calls.map { it.query("atMs")!!.toLong() }.toSet())
            }
        }
    }

    @Test fun `spread out first, every place once`() {
        assertEquals(listOf(0, 32, 16, 8, 24), Filmstrip.order(40).take(5))
        assertEquals((0 until 40).toList(), Filmstrip.order(40).sorted())
    }

    @Test fun `a phone that's away isn't asked forty times`() {
        var asked = 0
        val s = Filmstrip(80_000, { asked++; throw IOException("away") }, { null })
        runBlocking { s.load() }
        assertEquals(Filmstrip.MAX_FAILURES, asked)
    }

    @Test fun `the jpegs are zeroed, and the wipe erases the pictures and one still on its way`() {
        val jpegs = ArrayList<ByteArray>()
        val images = ArrayList<ImageBitmap>()
        lateinit var s: Filmstrip
        s = Filmstrip(80_000, {
            if (jpegs.size == 3) s.wipe()
            ByteArray(8) { 1 }.also { b -> jpegs += b }
        }, { ImageBitmap(2, 2).also { i -> i.asSkiaBitmap().erase(-1); images += i } })
        runBlocking { s.load() }
        assertEquals(4, images.size)
        assertTrue(jpegs.all { b -> b.all { it == 0.toByte() } })
        assertTrue(images.all { i -> i.asSkiaBitmap().readPixels()!!.all { it == 0.toByte() } })
        assertEquals(0, s.size)
        assertNull(s[0])
    }
}
