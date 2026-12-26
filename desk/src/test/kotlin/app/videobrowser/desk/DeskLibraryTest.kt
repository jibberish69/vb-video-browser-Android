package app.videobrowser.desk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 📚 Reading the phone's public library: unknown fields skipped, bad entries dropped. */
class DeskLibraryTest {
    @Test fun `reads videos, clips, looks and playlists`() {
        val lib = DeskLibrary.parse("""{"area":"public","rev":"XV","generated":7,"extra":{"x":1},
          "videos":[{"mid":"Qn3bxyE-wyekfeUpTkrqRB","name":"holiday.mp4","durationMs":93000,"width":1920,"height":1080,
            "size":1048576,"modified":5,"folder":"Camera","fav":true,"pos":12,"views":2,"tags":["beach"],
            "look":{"shape":"","turn":90,"mirror":true},"marks":[12000,48000],"removals":[[0,2000]],
            "clips":[{"id":"a1","start":1000,"end":5000,"repeat":1,"rating":3,"on":true,"created":9,"name":"Jump","tags":["funny"],"zoom":{"s":1.5,"x":0.5,"y":0.4}},
                     {"id":"bad","start":5000,"end":5000}]}],
          "playlists":[{"id":"p","name":"Summer","videos":["Qn3bxyE-wyekfeUpTkrqRB","bad mid"]}]}""")!!
        assertEquals("XV", lib.rev)
        val v = lib.videos.single()
        assertEquals("holiday.mp4|1048576", v.ref.key)
        assertEquals("vbdesk:Qn3bxyE-wyekfeUpTkrqRB", v.ref.uri)
        assertEquals("Qn3bxyE-wyekfeUpTkrqRB", lib.midOf(v.ref))
        assertEquals(90, v.look.turn)
        assertTrue(v.fav)
        assertEquals(listOf(12000L, 48000L), v.marks)
        assertEquals("Jump", v.clips.single().name)
        assertEquals(1.5f, v.clips.single().zoom!!.s)
        assertEquals(listOf("Qn3bxyE-wyekfeUpTkrqRB"), lib.playlists.single().mids)
    }

    @Test fun `bad mids are dropped and other answers are not libraries`() {
        val lib = DeskLibrary.parse("""{"area":"public","rev":"r","videos":[
            {"mid":"short","name":"a"},{"mid":"../../../../etc/passwd/x","name":"b"},{"name":"c"},
            {"mid":"Qn3bxyE-wyekfeUpTkrqR=","name":"d"},"text",{"mid":"Qn3bxyE-wyekfeUpTkrqRB","name":7}]}""")!!
        assertEquals(1, lib.videos.size)
        assertEquals("", lib.videos.single().ref.name)
        assertNull(DeskLibrary.parse("""{"area":"private","videos":[]}"""))
        assertNull(DeskLibrary.parse("not json"))
        assertNull(DeskLibrary.parse("[1,2]"))
        assertNull(lib.midOf(app.videobrowser.player.data.VideoRef("content://media/1", "x")))
    }

    @Test fun `reads removals and playlist times, for ops that expect them`() {
        val lib = DeskLibrary.parse("""{"area":"public","rev":"r","videos":[{"mid":"Qn3bxyE-wyekfeUpTkrqRB","name":"a",
            "removals":[[0,2000],[5000,4000],[1],"x",[3000,3500]],"clips":[{"id":"c1","start":1,"end":9}]}],
          "playlists":[{"id":"p","name":"S","created":3,"updated":17,"videos":[]}]}""")!!
        val v = lib.videos.single()
        assertEquals(listOf(0L to 2000L, 3000L to 3500L), v.removals)
        assertEquals(9L, v.clip("c1")!!.end)
        assertNull(v.clip("nope"))
        assertEquals(17L, lib.playlistById["p"]!!.updated)
        assertEquals(3L, lib.playlists.single().created)
    }
}
