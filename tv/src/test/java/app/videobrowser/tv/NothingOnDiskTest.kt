package app.videobrowser.tv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** 🙈 Loading the phone's library and its pictures writes nothing on the TV: it is all in memory. */
@RunWith(RobolectricTestRunner::class)
class NothingOnDiskTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @After fun tearDown() = TvSession.clear()

    private fun files(dir: File?): List<String> =
        dir?.walkTopDown()?.filter { it.isFile }?.map { it.path }?.toList().orEmpty()

    @Test fun libraryAndThumbnailsStayInMemory() {
        val lib = """{"area":"public","rev":"r1","videos":[
            {"mid":"Qn3bxyE-wyekfeUpTkrqRB","name":"holiday.mp4","durationMs":93000,"width":1920,"height":1080,
             "clips":[{"id":"a1","start":1000,"end":5000,"on":true,"name":"Jump"},{"id":"a2","start":0,"end":100,"on":false}]},
            {"mid":"AAAAAAAAAAAAAAAAAAAAAA","name":"beach.mp4","durationMs":5000,"futureField":{"x":1}}]}"""
        // A real 16x9 JPEG, as the phone sends.
        val jpeg = java.util.Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1RV19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2P/wAARCAAJABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDLoooriPpj/9k=",
        )
        val phone = FakePhone { r ->
            when {
                r.path == "/v1/library?area=public" && r.headers["if-none-match"] == "\"r1\"" -> FakePhone.Response(304)
                r.path == "/v1/library?area=public" -> FakePhone.Response(200, lib)
                r.path.startsWith("/v1/thumb/") -> FakePhone.Response(200, jpeg, mapOf("Content-Type" to "image/jpeg"))
                else -> FakePhone.Response(404, """{"error":{"code":"not_found"}}""")
            }
        }
        phone.use {
            val before = files(context.filesDir) + files(context.cacheDir)
            TvSession.use(PhoneLink(TvIdentity.software(), it.phone(), FakePhone.loopbackOk))
            val got = TvSession.refresh()!!
            assertEquals(2, got.videos.size)
            assertEquals(listOf("a1"), got.clips.map { c -> c.id })
            // Asked again: the phone says nothing changed, and the library in memory stays.
            assertEquals("r1", TvSession.refresh()!!.rev)
            val thumbs = TvSession.thumbs!!
            for (v in got.videos) assertNotNull(thumbs.fetch(v.mid))
            assertNotNull(thumbs.fetch(got.clips[0].mid, got.clips[0].start))
            assertNotNull(thumbs.cached(got.videos[0].mid))

            assertEquals(before, files(context.filesDir) + files(context.cacheDir))
            assertTrue("nothing under filesDir", files(context.filesDir).isEmpty())
            assertTrue("nothing under cacheDir", files(context.cacheDir).isEmpty())
            assertTrue("nothing under no-backup storage", files(context.noBackupFilesDir).isEmpty())
            assertTrue("no databases", files(context.getDatabasePath("x").parentFile).isEmpty())
        }
    }

    @Test fun aPrivateSessionWritesNothingEither(): Unit = M3Phone().use { p ->
        val before = Triple(files(context.filesDir), files(context.cacheDir), files(context.noBackupFilesDir))
        TvSession.resetScreens()
        val link = TvSession.use(p.link())
        TvSession.refresh()
        // Unlock with the PIN and the (pretend) tap, browse, look at pictures, play, then lock.
        val open = link.unlock(p.realPin.toCharArray()) as PhoneLink.Unlock.Open
        val area = TvSession.openPrivate(context, link, open)
        val lib = TvSession.refreshPrivate()!!
        assertEquals(1, lib.videos.size)
        assertNotNull(area.thumbs.fetch(lib.videos[0].mid))
        assertNotNull(area.thumbs.fetch(lib.clips[0].mid, lib.clips[0].start))
        val player = org.robolectric.Robolectric.buildActivity(
            PlayerActivity::class.java,
            android.content.Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.MID, lib.videos[0].mid)
                .putExtra(PlayerActivity.START, -1L).putExtra(PlayerActivity.END, -1L).putExtra(HomeActivity.PRIVATE, true),
        ).setup()
        val until = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < until) { Thread.sleep(20); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle() }
        TvSession.lockPrivate(PrivateArea.USER)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        player.pause().stop().destroy()

        assertEquals(before, Triple(files(context.filesDir), files(context.cacheDir), files(context.noBackupFilesDir)))
        assertTrue("nothing under filesDir", files(context.filesDir).isEmpty())
        assertTrue("nothing under cacheDir", files(context.cacheDir).isEmpty())
        assertTrue("nothing under no-backup storage", files(context.noBackupFilesDir).isEmpty())
        assertTrue("no databases", files(context.getDatabasePath("x").parentFile).isEmpty())
        assertTrue("no shared prefs", files(java.io.File(context.applicationInfo.dataDir, "shared_prefs")).isEmpty())
        TvSession.resetScreens()
    }
}
