package app.videobrowser.player.drone

import app.videobrowser.player.drone.DjiDetect.Place
import app.videobrowser.player.drone.DjiDetect.Shot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🛩 DJI's names, who saved a video, and which files are one flight (docs/ROADMAP-5.md §6.2). */
class DjiDetectTest {
    private val at = 1_797_777_005_000L // 2026-12-20 14:30:05, taken as UTC
    private val album = DjiDetect.name("dji_fly_20261220_143005_42_1765800000000_video.mp4")!!

    @Test fun theThreeNames() {
        assertEquals(DjiDetect.Name(DjiDetect.Kind.NUMBERED, 42, null), DjiDetect.name("DJI_0042.MP4"))
        assertEquals(DjiDetect.Name(DjiDetect.Kind.TIMED, 42, at), DjiDetect.name("DJI_20261220143005_0042_D.MP4"))
        assertEquals(DjiDetect.Name(DjiDetect.Kind.ALBUM, 42, at), album)
        for (n in listOf("DJI_42.MP4", "MyDJI_0042.MP4", "DJI_0042.JPG", "DJI_20269999143005_0042_D.MP4", "dji_fly_20261220_143005_42_1765800000000_photo.mp4", "beach.mp4", "", "dji_".repeat(1000)))
            assertNull(n, DjiDetect.name(n))
    }

    @Test fun orTheAppThatSavedIt() {
        for (p in listOf("dji.go.v5", "dji.go.v4", "dji.pilot")) assertTrue(DjiDetect.isDrone("holiday.mp4", p))
        assertFalse(DjiDetect.isDrone("holiday.mp4", "com.whatsapp"))
        assertFalse(DjiDetect.isDrone("holiday.mp4", null))
        assertTrue(DjiDetect.isDrone("dji_0001.mov", null))
    }

    @Test fun theAlbumsCopyOfATake() {
        val timed = DjiDetect.name("DJI_20261220143005_0042_D.MP4")!!
        assertTrue(DjiDetect.sameTake(album, timed))
        assertFalse(DjiDetect.sameTake(timed, album))
        assertFalse(DjiDetect.sameTake(album, DjiDetect.name("DJI_20261220143006_0042_D.MP4")!!))
        assertFalse(DjiDetect.sameTake(album, DjiDetect.name("DJI_20261220143005_0043_D.MP4")!!))
        val numbered = DjiDetect.name("DJI_0042.MP4")!!
        assertTrue("recorded then, an hour's time zone away", DjiDetect.sameTake(album, numbered, at - 3_600_000 + 1_000))
        assertFalse(DjiDetect.sameTake(album, numbered, at + 60_000))
        assertFalse("another day", DjiDetect.sameTake(album, numbered, at + 24 * 3_600_000L))
        assertFalse("not known", DjiDetect.sameTake(album, numbered))
    }

    private fun shot(name: String, min: Int, modified: Long = 0, folder: String = "DJI") = Shot(name, name, folder, min * 60_000L, modified)

    @Test fun aLongFlightInSeveralFiles() {
        val p = DjiDetect.places(listOf(shot("DJI_20261220143005_0042_D.MP4", 5), shot("DJI_20261220143506_0043_D.MP4", 5), shot("DJI_20261220144006_0044_D.MP4", 1),
            shot("DJI_20261220150000_0045_D.MP4", 1)))
        assertEquals(mapOf("DJI_20261220143005_0042_D.MP4" to Place(true, false), "DJI_20261220143506_0043_D.MP4" to Place(false, false),
            "DJI_20261220144006_0044_D.MP4" to Place(false, true)), p)
    }

    @Test fun byWhenTheFilesWereWritten() {
        val a = shot("DJI_0042.MP4", 5, 1_000_000_000)
        assertEquals(2, DjiDetect.places(listOf(a, shot("DJI_0043.MP4", 5, 1_000_302_000))).size)
        assertTrue("filmed later", DjiDetect.places(listOf(a, shot("DJI_0043.MP4", 5, 1_000_900_000))).isEmpty())
        assertTrue("another folder", DjiDetect.places(listOf(a, shot("DJI_0043.MP4", 5, 1_000_302_000, "Other"))).isEmpty())
        assertTrue("not the next number", DjiDetect.places(listOf(a, shot("DJI_0044.MP4", 5, 1_000_302_000))).isEmpty())
        assertTrue("when isn't known", DjiDetect.places(listOf(a, shot("DJI_0043.MP4", 5, 0))).isEmpty())
    }
}
