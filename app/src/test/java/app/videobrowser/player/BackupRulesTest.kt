package app.videobrowser.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** ☁ Nothing of VB Player's goes to Google's cloud backup, on any Android version. */
class BackupRulesTest {
    private fun doc(name: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File(System.getProperty("user.dir"), "src/main/res/xml/$name.xml"))

    private val all = setOf("root", "file", "database", "sharedpref", "external")

    private fun excluded(parent: org.w3c.dom.Element): Set<String> {
        val ex = parent.getElementsByTagName("exclude")
        return (0 until ex.length).map { ex.item(it) as org.w3c.dom.Element }
            .filter { it.getAttribute("path") == "." }.map { it.getAttribute("domain") }.toSet()
    }

    @Test fun cloudBackupLeavesEverythingOut() {
        val rules = doc("data_extraction_rules").documentElement
        val cloud = rules.getElementsByTagName("cloud-backup").item(0) as org.w3c.dom.Element
        assertEquals(all, excluded(cloud))
        assertEquals(0, cloud.getElementsByTagName("include").length)
        val old = doc("backup_rules").documentElement
        assertEquals(all, excluded(old))
        assertTrue(old.getElementsByTagName("include").length == 0)
    }
}
