package app.videobrowser.player.net

import android.content.Context
import android.net.wifi.WifiManager
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 📡 Media servers on the home network (DLNA / UPnP: a NAS, Plex, Jellyfin, Windows Media
 * Player sharing…): found by asking the network, then browsed folder by folder. Their videos are
 * plain web links, so they play, clip and save like videos from the PC. All calls block: run them
 * off the main thread.
 */
object Dlna {
    /** A media server: its name and where to ask for its folders. */
    data class Server(val name: String, val control: String, val location: String)

    /** A folder ([isFolder]) or a video in one. */
    data class Entry(
        val id: String,
        val title: String,
        val isFolder: Boolean,
        val url: String = "",
        val durationMs: Long = 0,
        val size: Long = -1,
        val width: Int = 0,
        val height: Int = 0,
        val children: Int = -1,
    )

    private const val CD = "urn:schemas-upnp-org:service:ContentDirectory:1"

    /** Asks the network for media servers for [waitMs], each answer's description fetched. */
    fun discover(c: Context, waitMs: Int = 3000): List<Server> {
        val wifi = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifi?.createMulticastLock("vb-dlna")?.apply { setReferenceCounted(false); runCatching { acquire() } }
        val locations = LinkedHashSet<String>()
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 400
                val ask = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $CD\r\n\r\n").toByteArray()
                val group = InetAddress.getByName("239.255.255.250")
                repeat(2) { s.send(DatagramPacket(ask, ask.size, group, 1900)) }
                val until = System.currentTimeMillis() + waitMs
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < until) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                    DlnaXml.location(String(p.data, 0, p.length))?.let { locations += it }
                }
            }
        } finally {
            runCatching { lock?.release() }
        }
        return locations.mapNotNull { loc -> runCatching { describe(loc) }.getOrNull() }.distinctBy { it.control }
    }

    /** A server from its description at [location] (also for one typed in by hand). */
    fun describe(location: String): Server? {
        val xml = get(location)
        return DlnaXml.server(xml, location)
    }

    /**
     * What's in folder [id] ("0" is the top): page after page of [page] entries, until the server's
     * total is reached (or it sends no more), at most [limit] in all.
     */
    fun browse(server: Server, id: String, page: Int = 500, limit: Int = 20_000): List<Entry> =
        DlnaXml.allPages(page, limit) { start, count -> browsePage(server, id, start, count) }

    private fun browsePage(server: Server, id: String, start: Int, count: Int): String {
        val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>
<u:Browse xmlns:u="$CD"><ObjectID>${DlnaXml.escape(id)}</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter><StartingIndex>$start</StartingIndex><RequestedCount>$count</RequestedCount><SortCriteria></SortCriteria></u:Browse>
</s:Body></s:Envelope>"""
        val conn = URL(server.control).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 5000; conn.readTimeout = 15000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty("SOAPACTION", "\"$CD#Browse\"")
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode != 200) throw java.io.IOException("The media server answered ${conn.responseCode}")
            return conn.inputStream.use { String(it.readBytes()) }
        } finally {
            conn.disconnect()
        }
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 4000; conn.readTimeout = 6000
            if (conn.responseCode != 200) throw java.io.IOException("Answered ${conn.responseCode}")
            return conn.inputStream.use { String(it.readBytes()) }
        } finally {
            conn.disconnect()
        }
    }
}

/** 📡 Reading what media servers send. Plain text in and out, so it can be tested. */
object DlnaXml {
    /** The LOCATION of an answer to the network search (null if it has none). */
    fun location(answer: String): String? = answer.lineSequence()
        .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.takeIf { it.startsWith("http") }

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun parse(xml: String) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        isExpandEntityReferences = false
    }.newDocumentBuilder().parse(ByteArrayInputStream(xml.trim().toByteArray(Charsets.UTF_8)))

    private fun Element.all(local: String): List<Element> {
        val list = getElementsByTagNameNS("*", local)
        return (0 until list.length).map { list.item(it) as Element }
    }
    private fun Element.kids(local: String): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filter { it.nodeType == Node.ELEMENT_NODE && (it.localName ?: it.nodeName.substringAfter(':')) == local }.map { it as Element }
    private fun Element.text(local: String) = all(local).firstOrNull()?.textContent?.trim().orEmpty()

    /** A server's name and its folders' address, from its description (null: it has no folders to browse). */
    fun server(xml: String, location: String): Dlna.Server? {
        val root = parse(xml).documentElement
        val base = root.kids("URLBase").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() } ?: location
        val service = root.all("service").firstOrNull { it.text("serviceType").startsWith("urn:schemas-upnp-org:service:ContentDirectory") } ?: return null
        val control = service.text("controlURL").takeIf { it.isNotEmpty() } ?: return null
        val name = root.all("device").firstOrNull()?.kids("friendlyName")?.firstOrNull()?.textContent?.trim().orEmpty()
        return Dlna.Server(name.ifEmpty { URL(location).host }, URL(URL(base), control).toString(), location)
    }

    /** The folders and videos of a Browse answer (pictures and music left out). */
    /** How many children an answer holds and how many the folder has in all (-1: not said). */
    fun counts(soap: String): Pair<Int, Int> {
        val root = parse(soap).documentElement
        return (root.text("NumberReturned").toIntOrNull() ?: -1) to (root.text("TotalMatches").toIntOrNull() ?: -1)
    }

    /**
     * Every page of a folder: [fetch] gets the answer for (start, count). It goes on while the server
     * sends something and its total isn't reached, so a server that sends fewer than asked (some cap
     * at 100 or so) is followed too; at most [limit] children.
     */
    fun allPages(page: Int, limit: Int, fetch: (Int, Int) -> String): List<Dlna.Entry> {
        val out = ArrayList<Dlna.Entry>()
        var start = 0
        while (start < limit) {
            val soap = fetch(start, minOf(page, limit - start))
            val got = entries(soap)
            out += got
            val (returned, total) = counts(soap)
            // Children counted as the server counts them (photos and music too, which aren't listed here).
            val n = if (returned >= 0) returned else got.size
            if (n <= 0) break
            start += n
            if (total in 0..start) break
            // A server that doesn't say its total: a short page is the last.
            if (total < 0 && n < page) break
        }
        return out
    }

    fun entries(soap: String): List<Dlna.Entry> {
        val result = parse(soap).documentElement.text("Result")
        if (result.isEmpty()) return emptyList()
        val didl = parse(result).documentElement
        val out = ArrayList<Dlna.Entry>()
        didl.kids("container").forEach { c ->
            out += Dlna.Entry(c.getAttribute("id"), c.text("title"), isFolder = true, children = c.getAttribute("childCount").toIntOrNull() ?: -1)
        }
        didl.kids("item").forEach { i ->
            val cls = i.text("class")
            val res = i.kids("res").firstOrNull { r ->
                val info = r.getAttribute("protocolInfo")
                info.contains("video", ignoreCase = true) || (info.isEmpty() && cls.contains("videoItem"))
            } ?: return@forEach
            if (!cls.contains("videoItem") && !res.getAttribute("protocolInfo").contains("video", ignoreCase = true)) return@forEach
            val (w, h) = res.getAttribute("resolution").split('x').mapNotNull { it.trim().toIntOrNull() }.let { if (it.size == 2) it[0] to it[1] else 0 to 0 }
            out += Dlna.Entry(
                i.getAttribute("id"), i.text("title"), isFolder = false,
                url = res.textContent.trim(),
                durationMs = duration(res.getAttribute("duration")),
                size = res.getAttribute("size").toLongOrNull() ?: -1,
                width = w, height = h,
            )
        }
        return out
    }

    /** "1:02:03.500" (or "0:00:07") in milliseconds; 0 when not given. */
    fun duration(s: String): Long {
        val parts = s.trim().split(':')
        if (parts.size != 3) return 0
        val h = parts[0].toLongOrNull() ?: return 0
        val m = parts[1].toLongOrNull() ?: return 0
        val sec = parts[2].toDoubleOrNull() ?: return 0
        return h * 3_600_000 + m * 60_000 + (sec * 1000).toLong()
    }
}
