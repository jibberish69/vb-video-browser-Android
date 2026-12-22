package app.videobrowser.player

import app.videobrowser.player.ui.FolderSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 📁 A folder's own sort order: which lists have one, and how it's kept. */
class FolderSortTest {
    @Test fun onlyFoldersHaveTheirOwn() {
        for (f in listOf("all", "fav", "recent", "tag:x", "list:1", "smart:new")) assertNull(f, FolderSort.key(f, false))
        assertNotEquals(FolderSort.key("folder:Camera", false), FolderSort.key("folder:Movies", false))
        assertNotEquals("the private area's apart", FolderSort.key("folder:Camera", false), FolderSort.key("folder:Camera", true))
        assertNotEquals(FolderSort.key("folder:A", true), FolderSort.key("vaultfolder:A", true))
    }

    @Test fun setChangedAndForgottenWithoutTheName() {
        val a = FolderSort.key("folder:A=b;c", false)!!; val b = FolderSort.key("vaultfolder:Secret", true)!!
        var t = FolderSort.set("", a, "name")
        t = FolderSort.set(t, b, "largest")
        t = FolderSort.set(t, a, "oldest")
        assertEquals("oldest", FolderSort.get(t, a))
        assertEquals("largest", FolderSort.get(t, b))
        assertFalse(t, t.contains("Secret"))
        t = FolderSort.set(t, a, null)
        assertNull(FolderSort.get(t, a))
        assertEquals("largest", FolderSort.get(t, b))
        assertNull(FolderSort.get("garbage;=;x=", a))
    }
}
