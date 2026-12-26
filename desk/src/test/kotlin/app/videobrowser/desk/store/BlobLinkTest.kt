package app.videobrowser.desk.store

import app.videobrowser.desk.DesktopIdentity
import app.videobrowser.desk.J
import app.videobrowser.desk.J.arr
import app.videobrowser.desk.J.long
import app.videobrowser.desk.J.str
import app.videobrowser.desk.PhoneClient
import app.videobrowser.desk.StubPhone
import app.videobrowser.desk.background.Mailbox
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.transfer.core.TransferMath
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 🔁 BlobLink against a [StubPhone] that plays the phone's side of §1.4 and §1.5: `/v1/sealed`
 * (1 MiB resume points only), `/v1/stored`, `/v1/verify/{reqId}` and `/v1/put/{reqId}`.
 */
class BlobLinkTest {
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val dir = Files.createTempDirectory("vbdesk-link")
    private val store = BlobStore.open(dir, freeSpace = { Long.MAX_VALUE })
    private val segId = "0123456789abcdef0123456789abcdef"
    private val bytes = ByteArray(3 * 1024 * 1024 + 777) { (it * 13).toByte() }
    /** How many more `/stored` reports the phone refuses (a PC whose copy the phone doesn't trust). */
    private val refuse = AtomicInteger(0)
    /** How many more `/stored` reports get a 503 (the phone busy, the report never confirmed). */
    private val busy = AtomicInteger(0)
    /** The phone recorded only this much as sent: a resume past it is a 416 (its record was lost, or the file changed). */
    @Volatile private var resumableUpTo = Long.MAX_VALUE
    /** Cut the next `/sealed` body after this many bytes (the window closed mid-file). */
    @Volatile private var cutAfter = -1
    private val storedBodies = CopyOnWriteArrayList<String>()
    private val verifyBodies = CopyOnWriteArrayList<String>()
    private val puts = ConcurrentHashMap<String, StubPhone.Call>()

    init {
        phone.paired += me.fingerprintHex
        phone.extra += { c ->
            when {
                c.path == "/v1/sealed/$segId" -> {
                    val range = c.header("Range")
                    val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLongOrNull() ?: 0
                    if (range != null && (from % TransferMath.SLICE != 0L || from > resumableUpTo)) StubPhone.Reply(416, headers = listOf("Content-Range" to "bytes */${bytes.size}"))
                    else {
                        val all = bytes.copyOfRange(from.toInt(), bytes.size)
                        val cut = cutAfter.also { cutAfter = -1 }
                        if (cut >= 0) {
                            // Headers promise the rest, the body stops: the connection closes mid-file.
                            StubPhone.Reply(if (range != null) 206 else 200, all.copyOf(cut), close = true)
                        } else StubPhone.Reply(if (range != null) 206 else 200, all, listOf("Content-Type" to "application/octet-stream"))
                    }
                }
                c.path.startsWith("/v1/sealed/") -> StubPhone.Reply.error(404, "not_found")
                c.path == "/v1/stored" -> {
                    storedBodies += c.text
                    val o = J.parse(c.text)!!
                    val ok = o.long("size") == bytes.size.toLong() && TransferMath.sameHex(o.str("sha256"), wholeHash(bytes))
                    if (busy.getAndDecrement() > 0) StubPhone.Reply.error(503, "busy")
                    else if (refuse.getAndDecrement() > 0 || !ok) StubPhone.Reply.error(409, "conflict") else StubPhone.Reply.json(200, """{"ok":true}""")
                }
                c.path.startsWith("/v1/verify/") -> { verifyBodies += c.text; StubPhone.Reply(204) }
                c.path.startsWith("/v1/put/") -> { puts[c.path.removePrefix("/v1/put/")] = c; StubPhone.Reply(204) }
                else -> null
            }
        }
    }

    @After fun tearDown() { phone.close(); store.close(); dir.toFile().deleteRecursively() }

    private fun client() = PhoneClient(me, phone.phone(), { _: InetAddress -> true })

    private fun wholeHash(b: ByteArray): String = TransferMath.listHashHex((0 until TransferMath.slices(b.size.toLong())).map { i ->
        val r = TransferMath.slice(i, b.size.toLong())
        MessageDigest.getInstance("SHA-256").digest(b.copyOfRange(r.first.toInt(), r.last.toInt() + 1))
    })

    private fun link(c: PhoneClient) = BlobLink(c, store) { s, id -> if (s == "backup" && TransferMath.validId(id)) "backup/seg/$id.seg" else null }

    private fun event(type: String, body: String) = Mailbox.Event(1, type, 0, J.parse(body)!!)

    @Test fun `a pull is stored, read back and reported, then verified by the phone`() = client().use { c ->
        val r = link(c).pull("/v1/sealed/$segId?store=backup", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId)
        assertTrue(r is BlobLink.Pulled.Verified)
        assertArrayEquals(bytes, Files.readAllBytes(store.path("backup/seg/$segId.seg")))
        val sent = J.parse(storedBodies.single())!!
        assertEquals("backup", sent.str("store"))
        assertEquals(segId, sent.str("fileId"))
        assertEquals(wholeHash(bytes), sent.str("sha256"))
        // Every request was a background one.
        assertTrue(phone.calls.all { it.header("X-VB-Bg") == "1" })
    }

    @Test fun `a file stored but never confirmed is reported again, not pulled again`() = client().use { c ->
        val rel = "backup/seg/$segId.seg"
        busy.set(1)
        val l = link(c)
        val first = l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId)
        assertTrue(first is BlobLink.Pulled.Failed)
        assertEquals(1, phone.calls.count { it.path.startsWith("/v1/sealed/") })
        // The next window: the copy in place is read back and reported; no byte is fetched again.
        val r = l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId)
        assertTrue(r is BlobLink.Pulled.Verified)
        assertEquals(1, phone.calls.count { it.path.startsWith("/v1/sealed/") })
        assertEquals(wholeHash(bytes), J.parse(storedBodies.last())!!.str("sha256"))
        assertArrayEquals(bytes, Files.readAllBytes(store.path(rel)))
    }

    @Test fun `a file in place that the phone refuses is pulled again`() = client().use { c ->
        val rel = "backup/seg/$segId.seg"
        busy.set(1)
        val l = link(c)
        l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId)
        refuse.set(1)
        val r = l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId)
        assertTrue(r is BlobLink.Pulled.Verified)
        assertEquals(2, phone.calls.count { it.path.startsWith("/v1/sealed/") })
    }

    @Test fun `a pull cut by a closing window resumes from its last whole MiB`() = client().use { c ->
        cutAfter = 2 * 1024 * 1024 + 4000
        val l = link(c)
        runCatching { l.pull("/v1/sealed/$segId?store=backup", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId) }
        assertEquals(2L * 1024 * 1024, store.partSize("backup/seg/$segId.seg"))
        val r = l.pull("/v1/sealed/$segId?store=backup", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId)
        assertTrue(r is BlobLink.Pulled.Verified)
        assertEquals("bytes=2097152-", phone.calls.last { it.path.startsWith("/v1/sealed/") }.header("Range"))
        assertArrayEquals(bytes, Files.readAllBytes(store.path("backup/seg/$segId.seg")))
    }

    @Test fun `a resume the phone refuses with 416 drops the part and pulls from 0`() = client().use { c ->
        val rel = "backup/seg/$segId.seg"
        cutAfter = 2 * 1024 * 1024 + 4000
        val l = link(c)
        runCatching { l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId) }
        assertEquals(2L * 1024 * 1024, store.partSize(rel))
        // What was there no longer matches: the .part holds bytes the phone won't vouch for.
        Files.write(store.path(rel).resolveSibling("$segId.seg${BlobStore.PART}"), ByteArray(2 * 1024 * 1024) { 7 })
        // The phone lost its record of what it sent: it can't resume from 2 MiB.
        resumableUpTo = 0
        val gets = phone.calls.count { it.path.startsWith("/v1/sealed/") }
        val r = l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId)
        assertTrue("$r", r is BlobLink.Pulled.Verified)
        val asked = phone.calls.filter { it.path.startsWith("/v1/sealed/") }.drop(gets)
        assertEquals(listOf("bytes=2097152-", null), asked.map { it.header("Range") })
        assertArrayEquals(bytes, Files.readAllBytes(store.path(rel)))
        assertEquals(0L, store.partSize(rel))
        assertEquals("one report, for the whole file pulled again", wholeHash(bytes), J.parse(storedBodies.single())!!.str("sha256"))
    }

    @Test fun `a 416 from 0 is a plain failure, and the restart isn't counted as a pull`() = client().use { c ->
        val rel = "backup/seg/$segId.seg"
        cutAfter = 1024 * 1024 + 10
        val l = link(c)
        runCatching { l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId) }
        assertEquals(1L * 1024 * 1024, store.partSize(rel))
        resumableUpTo = 0
        // Refused twice, then right: three pulls after the restart, all of them from 0.
        refuse.set(2)
        val gets = phone.calls.count { it.path.startsWith("/v1/sealed/") }
        assertTrue(l.pull("/v1/sealed/$segId?store=backup", rel, bytes.size.toLong(), "backup", segId) is BlobLink.Pulled.Verified)
        assertEquals(listOf("bytes=1048576-", null, null, null), phone.calls.filter { it.path.startsWith("/v1/sealed/") }.drop(gets).map { it.header("Range") })
        // An id whose every range is refused, and that 416s even from 0, fails without looping.
        val other = "ffffffffffffffffffffffffffffffff"
        phone.extra.add(0) { call -> if (call.path == "/v1/sealed/$other") StubPhone.Reply(416, headers = listOf("Content-Range" to "bytes */0")) else null }
        val r = l.pull("/v1/sealed/$other", "backup/seg/$other.seg", 10, "backup", other)
        assertTrue(r is BlobLink.Pulled.Failed && r.status == 416)
    }

    @Test fun `a 409 deletes the copy and pulls again, at most 3 times`() = client().use { c ->
        refuse.set(2)
        assertTrue(link(c).pull("/v1/sealed/$segId", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId) is BlobLink.Pulled.Verified)
        assertEquals(3, storedBodies.size)
        refuse.set(5)
        storedBodies.clear()
        val gets = phone.calls.count { it.path.startsWith("/v1/sealed/") }
        assertEquals(BlobLink.Pulled.Refused, link(c).pull("/v1/sealed/$segId", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId))
        // The copy already in place is reported first (refused, so deleted), then 3 pulls, each refused.
        assertEquals(4, storedBodies.size)
        assertEquals(gets + 3, phone.calls.count { it.path.startsWith("/v1/sealed/") })
        assertTrue(!store.exists("backup/seg/$segId.seg"))
    }

    @Test fun `a full PC says pc_full and stores nothing`() {
        val small = BlobStore.open(dir.resolve("small"), freeSpace = { 1000 })
        try {
            client().use { c ->
                val r = BlobLink(c, small) { _, _ -> "seg/x" }.pull("/v1/sealed/$segId", "seg/x", bytes.size.toLong(), "backup", segId)
                assertEquals(BlobLink.Pulled.Full, r)
                assertEquals("pc_full", J.parse(storedBodies.single())!!.str("error"))
                assertTrue(phone.calls.none { it.path.startsWith("/v1/sealed/") })
            }
        } finally { small.close() }
    }

    @Test fun `an id the phone didn't hand out is a plain failure`() = client().use { c ->
        val r = link(c).pull("/v1/sealed/ffffffffffffffffffffffffffffffff", "backup/seg/x.seg", 10, "backup", "ffffffffffffffffffffffffffffffff")
        assertEquals(404, (r as BlobLink.Pulled.Failed).status)
        assertTrue(storedBodies.isEmpty())
    }

    @Test fun `a challenge is answered from disk, and a file not here can't pass it`() = client().use { c ->
        val l = link(c)
        l.pull("/v1/sealed/$segId", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId)
        val nonce = byteArrayOf(1, 2, 3, 4)
        val reqId = DeskMath.b64u(ByteArray(16) { 5 })
        val ev = event("verify", """{"reqId":"$reqId","fileId":"$segId","store":"backup","nonce":"${DeskMath.b64u(nonce)}","ranges":[[0,1048575],[3145728,${bytes.size - 1}]]}""")
        assertEquals(204, l.verify(ev))
        val ans = J.parse(verifyBodies.single())!!
        assertEquals(wholeHash(bytes), ans.str("sha256"))
        val hashes = ans.arr("ranges").map { (it as JsonPrimitive).content }
        assertEquals(TransferMath.challengeHash(nonce, bytes.copyOfRange(0, 1048576)), hashes[0])
        assertEquals(TransferMath.challengeHash(nonce, bytes.copyOfRange(3145728, bytes.size)), hashes[1])
        // The phone's id for another file: nothing to hash, nothing that could match.
        val other = event("verify", """{"reqId":"$reqId","fileId":"ffffffffffffffffffffffffffffffff","store":"backup","nonce":"AQID","ranges":[[0,10]]}""")
        l.verify(other)
        val miss = J.parse(verifyBodies.last())!!
        assertEquals("", miss.str("sha256"))
        // A malformed request id is never used in a path.
        assertEquals(0, l.verify(event("verify", """{"reqId":"../../x","fileId":"$segId","store":"backup","nonce":"AQID","ranges":[]}""")))
    }

    @Test fun `a fetch is answered with exactly the asked bytes and the file's total`() = client().use { c ->
        val l = link(c)
        l.pull("/v1/sealed/$segId", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId)
        val reqId = DeskMath.b64u(ByteArray(16) { 7 })
        assertEquals(204, l.fetch(event("fetch", """{"reqId":"$reqId","fileId":"$segId","start":1048576,"end":2097151,"store":"backup"}""")))
        val put = puts.getValue(reqId)
        assertArrayEquals(bytes.copyOfRange(1048576, 2097152), put.body)
        assertEquals("${bytes.size}", put.header("X-VB-Total"))
        assertNull(put.header("X-VB-Error"))
        // The last range ends where the file does.
        val req2 = DeskMath.b64u(ByteArray(16) { 8 })
        l.fetch(event("fetch", """{"reqId":"$req2","fileId":"$segId","start":3145728,"end":${3145728 + 8388607},"store":"backup"}"""))
        assertArrayEquals(bytes.copyOfRange(3145728, bytes.size), puts.getValue(req2).body)
    }

    /** How many of this process's open files are [f] (Linux only; -1 elsewhere). */
    private fun openHandles(f: java.nio.file.Path): Int {
        val fds = java.io.File("/proc/self/fd").listFiles() ?: return -1
        val want = f.toRealPath()
        return fds.count { fd -> runCatching { Files.readSymbolicLink(fd.toPath()) == want }.getOrDefault(false) }
    }

    @Test fun `a fetch the phone hangs up on mid-body lets the file go`() = client().use { c ->
        val l = link(c)
        l.pull("/v1/sealed/$segId", "backup/seg/$segId.seg", bytes.size.toLong(), "backup", segId)
        val file = dir.resolve("backup/seg/$segId.seg")
        org.junit.Assume.assumeTrue(openHandles(file) == 0)
        // The phone answers from the headers alone (its reader gave up) and closes the connection.
        phone.early += { req, _ -> if (req.path.startsWith("/v1/put/")) StubPhone.Reply.error(409, "conflict", close = true) else null }
        repeat(3) { i ->
            val reqId = DeskMath.b64u(ByteArray(16) { (20 + i).toByte() })
            l.fetch(event("fetch", """{"reqId":"$reqId","fileId":"$segId","start":0,"end":${TransferMath.CHUNK_REQ - 1},"store":"backup"}"""))
        }
        assertEquals(0, openHandles(file))
        store.delete("backup/seg/$segId.seg")
        assertTrue(Files.notExists(file))
    }

    @Test fun `a fetch for a missing file says so and sends no bytes`() = client().use { c ->
        val reqId = DeskMath.b64u(ByteArray(16) { 9 })
        link(c).fetch(event("fetch", """{"reqId":"$reqId","fileId":"$segId","start":0,"end":100,"store":"backup"}"""))
        val put = puts.getValue(reqId)
        assertEquals("missing", put.header("X-VB-Error"))
        assertEquals(0, put.body.size)
        assertEquals("0", put.header("Content-Length"))
        // More than 8 MiB at once is never sent.
        val big = DeskMath.b64u(ByteArray(16) { 10 })
        link(c).fetch(event("fetch", """{"reqId":"$big","fileId":"$segId","start":0,"end":${8L * 1024 * 1024},"store":"backup"}"""))
        assertEquals("missing", puts.getValue(big).header("X-VB-Error"))
        val unknown = JsonObject(mapOf("reqId" to JsonPrimitive("x")))
        assertEquals(0, link(c).fetch(Mailbox.Event(1, "fetch", 0, unknown)))
    }
}
