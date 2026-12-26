package app.videobrowser.desk

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress

/** 🔒 PhoneClient's private-area calls (docs/DESK.md §8.8 to §8.11) against [StubPhone]. */
class PhoneClientPrivateTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)
    private val phone = StubPhone()
    private val me = DesktopIdentity.create()
    private val anyAddress: (InetAddress) -> Boolean = { true }

    @After fun tearDown() = phone.close()

    private fun client(unlockTimeoutMs: Long = PhoneClient.UNLOCK_TIMEOUT_MS): PhoneClient {
        val p = PhoneClient.Pairing(me, "127.0.0.1", phone.port, anyAddress)
        return PhoneClient(me, p.pair(p.look(), phone.code, "VB Desk on TEST"), anyAddress, unlockTimeoutMs = unlockTimeoutMs)
    }

    private fun pin(s: String) = s.toCharArray()

    @Test fun `pairing says this is a PC`() {
        client().close()
        assertEquals(listOf("pc"), phone.kinds)
    }

    @Test fun `the real and the decoy PIN both open, with the same answer`() {
        client().use { c ->
            val real = c.unlock(pin(phone.realPin))
            assertTrue(real is PhoneClient.Unlock.Open)
            real as PhoneClient.Unlock.Open
            assertEquals(60_000, real.idleMs)
            assertTrue(real.until > System.currentTimeMillis())
            assertTrue(c.lock("user"))
            val decoy = c.unlock(pin(phone.decoyPin))
            assertEquals(PhoneClient.Unlock.Open::class, decoy::class)
            assertEquals(listOf("user"), phone.lockReasons)
        }
    }

    @Test fun `every other answer is told apart`() {
        client().use { c ->
            assertTrue(c.unlock(pin("1111")) is PhoneClient.Unlock.WrongPin)
            phone.wrongRetryS = 7
            assertEquals(7, (c.unlock(pin("1111")) as PhoneClient.Unlock.WrongPin).retryS)
            phone.tap = StubPhone.Tap.DENY
            assertEquals(PhoneClient.Unlock.NotConfirmed, c.unlock(pin(phone.realPin)))
            phone.tap = StubPhone.Tap.NONE
            phone.confirmMs = 300
            assertEquals("not answered in time", PhoneClient.Unlock.NotConfirmed, c.unlock(pin(phone.decoyPin)))
            phone.backoffS = 40
            assertEquals(40, (c.unlock(pin(phone.realPin)) as PhoneClient.Unlock.TooMany).retryS)
            phone.backoffS = 0
            phone.features = listOf("library", "media", "thumb")
        }
        val pending = client()
        phone.tap = StubPhone.Tap.NONE
        phone.confirmMs = 3_000
        val first = Thread { pending.unlock(pin(phone.realPin)) }.apply { start() }
        val until = System.currentTimeMillis() + 3_000
        while (phone.scopes.values.none { it == StubPhone.Scope.PENDING } && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals(PhoneClient.Unlock.Pending, pending.unlock(pin(phone.realPin)))
        // Cancel: the waiting one ends at once.
        val t0 = System.currentTimeMillis()
        assertTrue(pending.lock("cancel"))
        first.join(5_000)
        assertTrue("cancel ended the wait early", System.currentTimeMillis() - t0 < 2_500)
        pending.close()
    }

    @Test fun `an old phone without the private area says update, and one gone says no answer`() {
        client().use { c ->
            phone.m3 = false
            assertEquals(PhoneClient.Unlock.Update, c.unlock(pin(phone.realPin)))
            phone.m3 = true
            phone.close()
            assertEquals(PhoneClient.Unlock.NoAnswer, c.unlock(pin(phone.realPin)))
            assertFalse(c.lock("cancel"))
        }
    }

    @Test fun `the PIN array and the body are zeroed, and the read timeout is 75 s`() {
        assertEquals(75_000L, PhoneClient.UNLOCK_TIMEOUT_MS)
        client().use { c ->
            val bodies = mutableListOf<ByteArray>()
            c.bodyBuffer = { n -> ByteArray(n).also { bodies += it } }
            val p = pin(phone.realPin)
            assertTrue(c.unlock(p) is PhoneClient.Unlock.Open)
            assertTrue(p.all { it == '\u0000' })
            assertEquals(1, bodies.size)
            assertEquals("""{"v":1,"pin":"123456"}""".length, bodies[0].size)
            assertTrue(bodies[0].all { it == 0.toByte() })
            // A PIN that isn't one never leaves the PC, and is zeroed too.
            val bad = pin("12a4")
            val before = phone.unlocks.get()
            assertEquals(PhoneClient.Unlock.TryAgain, c.unlock(bad))
            assertTrue(bad.all { it == '\u0000' })
            assertEquals(before, phone.unlocks.get())
        }
    }

    @Test fun `no answer in time is no answer, and it is never asked again`() {
        phone.unlockSilent = true
        client(unlockTimeoutMs = 600).use { c ->
            val p = pin(phone.realPin)
            val t0 = System.currentTimeMillis()
            assertEquals(PhoneClient.Unlock.NoAnswer, c.unlock(p))
            assertTrue(System.currentTimeMillis() - t0 < 5_000)
            assertTrue(p.all { it == '\u0000' })
            Thread.sleep(500)
            assertEquals("one request, never retried", 1, phone.unlocks.get())
        }
    }

    @Test fun `the PIN never shows up in what the client logs`() {
        val out = ByteArrayOutputStream()
        val oldOut = System.out
        val oldErr = System.err
        val records = mutableListOf<String>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(r: java.util.logging.LogRecord) { synchronized(records) { records += "${r.message} ${r.parameters?.joinToString()}" } }
            override fun flush() {}
            override fun close() {}
        }
        val root = java.util.logging.Logger.getLogger("")
        val oldLevel = root.level
        root.addHandler(handler)
        root.level = java.util.logging.Level.ALL
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(out, true))
        try {
            client().use { c ->
                c.unlock(pin("8642097"))
                c.unlock(pin(phone.realPin))
                c.lock("user")
            }
        } finally {
            System.setOut(oldOut)
            System.setErr(oldErr)
            root.removeHandler(handler)
            root.level = oldLevel
        }
        val all = out.toString(Charsets.UTF_8) + synchronized(records) { records.joinToString("\n") }
        assertFalse(all.contains("8642097"))
        assertFalse(all.contains(phone.realPin))
    }

    @Test fun `changes and the private library follow the scope`() {
        phone.changesWaitMs = 400
        phone.privateLibrary = """{"area":"private","rev":"p1","generated":2,"videos":[
            {"mid":"pT0wq2vX8sY1nC4dE5fG6h","name":"trip.mp4","size":10,"vaultFolder":"Trips"}],
            "playlists":[{"id":"x","name":"Best","videos":["pT0wq2vX8sY1nC4dE5fG6h"]}],"edits":[],"folders":["Trips"]}"""
        client().use { c ->
            assertEquals(PhoneClient.PrivateAnswer.Gone, c.privateLibrary(null))
            assertTrue(c.changes("r1", "", open = false).locked)
            c.unlock(pin(phone.realPin))
            val lib = (c.privateLibrary(null) as PhoneClient.PrivateAnswer.Changed).library
            assertEquals("trip.mp4", lib.videos.single().ref.name)
            assertEquals("Trips", lib.videos.single().vaultFolder)
            assertEquals(listOf("Trips"), lib.folders)
            assertEquals("Best", lib.playlists.single().name)
            assertEquals(PhoneClient.PrivateAnswer.Same, c.privateLibrary("p1"))
            val ch = c.changes("r1", "p1", open = true)
            assertFalse(ch.locked)
            assertEquals("p1", ch.privateRev)
            // The phone locks: the next poll says so at once.
            phone.endAll()
            val t0 = System.currentTimeMillis()
            assertTrue(c.changes("r1", "p1", open = true).locked)
            assertTrue(System.currentTimeMillis() - t0 < 300)
            assertEquals(PhoneClient.PrivateAnswer.Gone, c.privateLibrary("p1"))
        }
    }

    @Test fun `private pictures and bytes come only under the real scope, and a 404 means it ended`() {
        val mid = "pT0wq2vX8sY1nC4dE5fG6h"
        phone.privateFiles[mid] = ByteArray(100) { it.toByte() }
        client().use { c ->
            try { c.privateThumb(mid); fail() } catch (_: PhoneClient.ScopeGone) {}
            assertNull(c.open(mid, null, false))
            c.unlock(pin(phone.decoyPin))
            try { c.privateThumb(mid); fail("not under the decoy") } catch (_: PhoneClient.ScopeGone) {}
            c.lock("user")
            c.unlock(pin(phone.realPin))
            assertNotNull(c.privateThumb(mid))
            c.open(mid, "bytes=0-9", false)!!.use { assertEquals(206, it.status) }
        }
    }

    @Test fun `a lock never waits behind pictures stuck on a quiet phone`() {
        val mid = "Qn3bxyE-wyekfeUpTkrqRB"
        phone.files[mid] = ByteArray(10)
        val hold = java.util.concurrent.CountDownLatch(1)
        phone.thumbHold = hold
        client().use { c ->
            // Two pictures hold both of the client's places for opening connections.
            val stuck = List(2) { Thread { runCatching { c.thumb(mid) } }.apply { isDaemon = true; start() } }
            try {
                val until = System.currentTimeMillis() + 5_000
                while (phone.requests.count { it.startsWith("GET /v1/thumb/") } < 2 && System.currentTimeMillis() < until) Thread.sleep(20)
                assertEquals(2, phone.requests.count { it.startsWith("GET /v1/thumb/") })
                val t0 = System.nanoTime()
                assertTrue(c.lock("quit", timeoutMs = 2_000, tries = 1))
                val ms = (System.nanoTime() - t0) / 1_000_000
                assertTrue("the lock took $ms ms", ms < 2_000)
                assertEquals(listOf("quit"), phone.lockReasons)
            } finally {
                hold.countDown()
                stuck.forEach { it.join(5_000) }
            }
        }
    }
}
