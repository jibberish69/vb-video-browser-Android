package app.videobrowser.player

import app.videobrowser.player.net.Bridge
import app.videobrowser.player.net.BridgeMath
import app.videobrowser.player.net.DlnaXml
import app.videobrowser.player.net.NetMath
import app.videobrowser.player.net.ShareMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/** 📡 Network videos: media server answers, shared-folder addresses, and the bridge the player reads through. */
class NetTest {
    @Test fun aMediaServerIsFoundAndItsFoldersAndVideosRead() {
        val answer = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLocation: http://192.168.1.20:8200/rootDesc.xml\r\nST: urn:schemas-upnp-org:service:ContentDirectory:1\r\n\r\n"
        assertEquals("http://192.168.1.20:8200/rootDesc.xml", DlnaXml.location(answer))
        assertNull(DlnaXml.location("HTTP/1.1 200 OK\r\n\r\n"))
        val desc = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major></specVersion>
<device><deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType><friendlyName>Living room NAS</friendlyName>
<serviceList>
<service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><controlURL>/ctl/ConnectionMgr</controlURL></service>
<service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>/ctl/ContentDir</controlURL></service>
</serviceList></device></root>"""
        val s = DlnaXml.server(desc, "http://192.168.1.20:8200/rootDesc.xml")!!
        assertEquals("Living room NAS", s.name)
        assertEquals("http://192.168.1.20:8200/ctl/ContentDir", s.control)
        val didl = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
<container id="64$1" parentID="64" childCount="12"><dc:title>Films</dc:title><upnp:class>object.container.storageFolder</upnp:class></container>
<item id="64$2"><dc:title>Beach day</dc:title><upnp:class>object.item.videoItem</upnp:class><res size="1048576" duration="0:01:02.500" resolution="1920x1080" protocolInfo="http-get:*:video/mp4:*">http://192.168.1.20:8200/MediaItems/22.mp4</res></item>
<item id="64$3"><dc:title>Song</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class><res protocolInfo="http-get:*:audio/mpeg:*">http://192.168.1.20:8200/MediaItems/23.mp3</res></item>
</DIDL-Lite>"""
        val soap = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1"><Result>${DlnaXml.escape(didl)}</Result><NumberReturned>3</NumberReturned></u:BrowseResponse></s:Body></s:Envelope>"""
        val got = DlnaXml.entries(soap)
        assertEquals(listOf("Films", "Beach day"), got.map { it.title })
        assertTrue(got[0].isFolder); assertEquals(12, got[0].children)
        val v = got[1]
        assertEquals("http://192.168.1.20:8200/MediaItems/22.mp4", v.url)
        assertEquals(62_500L, v.durationMs); assertEquals(1_048_576L, v.size); assertEquals(1080, v.height)
        assertEquals(3_723_000L, DlnaXml.duration("1:02:03"))
        // 📄 A big folder, page by page: this server sends at most 100 at a time (fewer than asked) and says there are 250.
        fun page(start: Int, n: Int, total: Int?) = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1"><Result>${DlnaXml.escape(
            "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
                (start until start + n).joinToString("") { "<item id=\"v$it\"><dc:title>Clip $it</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo=\"http-get:*:video/mp4:*\">http://nas/$it.mp4</res></item>" } +
                "</DIDL-Lite>")}</Result><NumberReturned>$n</NumberReturned>${total?.let { "<TotalMatches>$it</TotalMatches>" } ?: ""}</u:BrowseResponse></s:Body></s:Envelope>"""
        val asked = ArrayList<Int>()
        val all = DlnaXml.allPages(500, 20_000) { start, _ -> asked += start; page(start, minOf(100, 250 - start), 250) }
        assertEquals(250, all.size)
        assertEquals("Clip 249", all.last().title)
        assertEquals(listOf(0, 100, 200), asked)
        // One that doesn't say its total: a short page is the last.
        asked.clear()
        val some = DlnaXml.allPages(50, 20_000) { start, _ -> asked += start; page(start, if (start < 100) 50 else 20, null) }
        assertEquals(120, some.size); assertEquals(listOf(0, 50, 100), asked)
        // And never more than the limit.
        assertEquals(300, DlnaXml.allPages(100, 300) { start, count -> page(start, count, 10_000) }.size)
        assertEquals(0L, DlnaXml.duration("soon"))
    }

    @Test fun sharedFolderAddressesAreReadAsTyped() {
        assertEquals(Triple("NAS", "Videos", "Films/2024"), ShareMath.address("\\\\NAS\\Videos\\Films\\2024"))
        assertEquals(Triple("nas", "Videos", ""), ShareMath.address("smb://nas/Videos/"))
        assertEquals(Triple("192.168.1.5", "share", ""), ShareMath.address("192.168.1.5/share"))
        assertNull(ShareMath.address("\\\\NAS"))
        assertEquals("Films", ShareMath.up("Films/2024"))
        assertEquals("", ShareMath.up("Films"))
        assertEquals("bob" to "HOME", NetMath.user("HOME\\bob"))
        assertEquals("bob" to "", NetMath.user(" bob "))
        assertTrue(BridgeMath.isVideo("Trip.MKV")); assertFalse(BridgeMath.isVideo("notes.txt"))
    }

    @Test fun theBridgeHandsOutWholeFilesAndPartsOnlyWithItsSecret() {
        assertEquals(0L to 99L, BridgeMath.range(null, 100))
        assertEquals(10L to 99L, BridgeMath.range("bytes=10-", 100))
        assertEquals(0L to 0L, BridgeMath.range("bytes=0-0", 100))
        assertEquals(90L to 99L, BridgeMath.range("bytes=-10", 100))
        assertEquals(10L to 99L, BridgeMath.range("bytes=10-500", 100))
        assertNull(BridgeMath.range("bytes=100-", 100))
        val data = ByteArray(300_000) { (it * 7).toByte() }
        val bridge = Bridge("secret") { source, path ->
            if (source != "s1" || path != "Films/A b.mp4") null else object : Bridge.Source {
                override val size = data.size.toLong()
                override fun read(pos: Long, buf: ByteArray, len: Int): Int {
                    if (pos >= size) return -1
                    val n = minOf(len.toLong(), size - pos).toInt()
                    System.arraycopy(data, pos.toInt(), buf, 0, n); return n
                }
                override fun close() {}
            }
        }
        bridge.start(0)
        try {
            val link = bridge.link("s1", "Films/A b.mp4")
            assertTrue(link, link.startsWith("http://127.0.0.1:${bridge.port}/net/secret/s1/Films/A%20b.mp4"))
            fun get(url: String, range: String? = null): Pair<Int, ByteArray> {
                val c = URL(url).openConnection() as HttpURLConnection
                range?.let { c.setRequestProperty("Range", it) }
                return try { c.responseCode to (if (c.responseCode < 300) c.inputStream.readBytes() else ByteArray(0)) } finally { c.disconnect() }
            }
            val (code, whole) = get(link)
            assertEquals(200, code); assertArrayEquals(data, whole)
            val (pc, part) = get(link, "bytes=1000-1999")
            assertEquals(206, pc); assertArrayEquals(data.copyOfRange(1000, 2000), part)
            assertEquals(404, get(link.replace("/secret/", "/guess/")).first)
            assertEquals(404, get(link.replace("A%20b", "other")).first)
        } finally {
            bridge.stop()
        }
    }
}
