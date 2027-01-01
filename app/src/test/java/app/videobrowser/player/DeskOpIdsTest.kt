package app.videobrowser.player

import app.videobrowser.player.data.PinKind
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskOpIds
import app.videobrowser.player.desk.DeskOps
import app.videobrowser.player.desk.DeskScopes
import app.videobrowser.player.desk.EndReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 🧺 The replay entries of `/v1/ops` (docs/ROADMAP-5.md §1.2 step 3): by device, area and scope epoch; 2,000 for 24 h. */
class DeskOpIdsTest {
    private var now = 5_000L
    private val ids = DeskOpIds({ now })
    private val pub = DeskOpIds.Key("fp1", "dev1", DeskOpIds.PUBLIC, 0)
    private val priv = DeskOpIds.Key("fp1", "dev1", DeskOpIds.PRIVATE, 42)

    private fun all(k: DeskOpIds.Key, vararg id: String) = ids.known(k, id.toList()) as DeskOpIds.Known.All

    @Test fun aBatchIsKnownWholeInPartOrNotAtAll() {
        ids.put(pub, listOf("a" to "{\"id\":\"a\"}", "b" to "{\"id\":\"b\",\"clipId\":\"x\"}"), "REV1")
        val k = all(pub, "a", "b")
        assertEquals(listOf("{\"id\":\"a\"}", "{\"id\":\"b\",\"clipId\":\"x\"}"), k.entries.map { it.result })
        assertEquals("REV1", k.rev)
        assertEquals("in the batch's order", listOf("{\"id\":\"b\",\"clipId\":\"x\"}", "{\"id\":\"a\"}"), all(pub, "b", "a").entries.map { it.result })
        assertTrue(ids.known(pub, listOf("a", "c")) is DeskOpIds.Known.Some)
        assertTrue(ids.known(pub, listOf("c")) is DeskOpIds.Known.None)
        ids.put(pub, listOf("c" to "{\"id\":\"c\"}"), "REV2")
        assertEquals("the newest batch's rev", "REV2", all(pub, "a", "c").rev)
    }

    @Test fun eachDeviceAreaAndScopeIsApart() {
        ids.put(pub, listOf("a" to "A"), null)
        assertTrue(ids.known(priv, listOf("a")) is DeskOpIds.Known.None)
        assertTrue(ids.known(pub.copy(deviceId = "dev2"), listOf("a")) is DeskOpIds.Known.None)
        assertTrue(ids.known(pub.copy(fp = "fp2"), listOf("a")) is DeskOpIds.Known.None)
        ids.put(priv, listOf("p" to "P"), null)
        assertTrue(ids.known(priv.copy(epoch = 43), listOf("p")) is DeskOpIds.Known.None)
        assertEquals(null, all(pub, "a").rev)
    }

    @Test fun aScopesEndDropsItsPrivateEntriesOnly() {
        ids.put(pub, listOf("a" to "A"), null)
        ids.put(priv, listOf("p" to "P"), null)
        ids.put(priv.copy(fp = "fp2"), listOf("q" to "Q"), null)
        ids.dropPrivate("fp1")
        assertTrue(ids.known(priv, listOf("p")) is DeskOpIds.Known.None)
        assertTrue("public stays", ids.known(pub, listOf("a")) is DeskOpIds.Known.All)
        assertTrue("another device's stays", ids.known(priv.copy(fp = "fp2"), listOf("q")) is DeskOpIds.Known.All)
        ids.put(priv, listOf("p" to "P"), null)
        ids.put(priv.copy(epoch = 7), listOf("o" to "O"), null)
        ids.dropPrivate("fp1", keepEpoch = 42)
        assertTrue(ids.known(priv, listOf("p")) is DeskOpIds.Known.All)
        assertTrue(ids.known(priv.copy(epoch = 7), listOf("o")) is DeskOpIds.Known.None)
        ids.dropDevice("fp1")
        assertTrue(ids.keys().all { it.fp == "fp2" })
    }

    @Test fun aScopeEndingBetweenTheLookAndThePutKeepsNothing() {
        val scopes = DeskScopes({ now })
        scopes.endedListeners += { fp, ended, _ -> ids.dropEpoch(fp, ended) }
        val p = scopes.begin("fp1", "dev1", PinKind.REAL)!!
        assertTrue(scopes.confirm(p.token))
        val epoch = scopes.epochOf("fp1", "dev1")!!
        val key = priv.copy(epoch = epoch)
        var looks = 0
        // Open when looked at, then the owner locks the phone at once: its end listener runs before the put.
        val kept = ids.putWhileOpen(key, listOf("p" to "P"), null) {
            val open = scopes.isOpen("fp1", epoch)
            if (++looks == 1) scopes.end("fp1", EndReason.PHONE_LOCK)
            open
        }
        assertFalse(kept)
        assertTrue("nothing kept under a dead epoch", ids.keys().isEmpty())
        // Not open at all: nothing is put. Open throughout: kept.
        assertFalse(ids.putWhileOpen(key, listOf("q" to "Q"), null) { false })
        assertTrue(ids.keys().isEmpty())
        assertTrue(ids.putWhileOpen(key, listOf("r" to "R"), null) { true })
        assertTrue(ids.known(key, listOf("r")) is DeskOpIds.Known.All)
    }

    @Test fun aScopesEndDropsOnlyThatEpoch() {
        ids.put(priv, listOf("p" to "P"), null)
        ids.put(priv.copy(epoch = 43), listOf("n" to "N"), null)
        ids.put(pub, listOf("a" to "A"), null)
        ids.put(priv.copy(fp = "fp2"), listOf("q" to "Q"), null)
        ids.dropEpoch("fp1", 42)
        assertEquals(setOf(priv.copy(epoch = 43), pub, priv.copy(fp = "fp2")), ids.keys())
        ids.drop(pub)
        assertEquals(setOf(priv.copy(epoch = 43), priv.copy(fp = "fp2")), ids.keys())
    }

    @Test fun answersAreKeptForADayAndTwoThousandAtMost() {
        ids.put(pub, listOf("old" to "O"), null)
        now += DeskOpIds.TTL_MS - 1
        ids.put(pub, listOf("new" to "N"), null)
        assertTrue(ids.known(pub, listOf("old")) is DeskOpIds.Known.All)
        now += 1
        assertTrue("a day later: gone", ids.known(pub, listOf("old")) is DeskOpIds.Known.None)
        assertTrue(ids.known(pub, listOf("new")) is DeskOpIds.Known.All)
        ids.put(pub, List(DeskOpIds.MAX_IDS) { "k$it" to "R" }, null)
        assertEquals(DeskOpIds.MAX_IDS, ids.size(pub))
        assertTrue("the oldest went first", ids.known(pub, listOf("new")) is DeskOpIds.Known.None)
        assertTrue(ids.known(pub, listOf("k0", "k1999")) is DeskOpIds.Known.All)
        now += DeskOpIds.TTL_MS
        assertEquals(0, ids.size(pub))
        assertTrue("nothing left: the key goes too", ids.keys().isEmpty())
    }

    @Test fun opIdsAreSixteenBytesInB64u() {
        assertTrue(DeskOps.validOpId(DeskMath.b64u(ByteArray(16) { it.toByte() })))
        assertTrue(DeskOps.validOpId("q3Jk0x8mW1u2Yt5bVv7cAQ"))
        assertFalse(DeskOps.validOpId(DeskMath.b64u(ByteArray(15))))
        assertFalse(DeskOps.validOpId(DeskMath.b64u(ByteArray(17))))
        assertFalse(DeskOps.validOpId("q3Jk0x8mW1u2Yt5bVv7c+A"))
        assertFalse(DeskOps.validOpId("q3Jk0x8mW1u2Yt5bVv7cA="))
        assertFalse(DeskOps.validOpId(""))
    }
}
