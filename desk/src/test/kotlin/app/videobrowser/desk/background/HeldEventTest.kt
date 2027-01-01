package app.videobrowser.desk.background

import app.videobrowser.desk.PhoneClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** ⏳ How long an event was held (ROADMAP-5 §13, rule S13). */
class HeldEventTest {
    private var mono = 5_000_000_000L
    private var wall = 1_700_000_000_000L
    private fun held() = Mailbox.Held({ mono }, { wall })
    private fun pass(ms: Long, asleep: Boolean = false) { wall += ms; if (!asleep) mono += ms * 1_000_000 }

    @Test fun `two minutes by either clock, and never when the clock was put back`() {
        val h = held(); assertTrue(h.fresh())
        pass(119_000); assertTrue(h.fresh())
        pass(2_000); assertFalse(h.fresh())
        val asleep = held(); pass(3 * 86_400_000L, asleep = true); assertFalse(asleep.fresh())
        val set = held(); mono += 121_000_000_000; assertFalse(set.fresh())
        val back = held(); mono += 1_000_000; wall -= 1; assertFalse(back.fresh())
    }

    @Test fun `it counts from before the poll, through sleep and away from home`() {
        val got = CopyOnWriteArrayList<Boolean>()
        var during = { }
        var home = true
        fun box() = Mailbox(
            poll = { _, _ -> during(); PhoneClient.Answer(200, emptyMap(), """{"run":"r${got.size}","next":2,"events":[{"seq":1,"type":"store.delete","at":1,"body":{}}]}""".toByteArray()) },
            sleep = { pass(3_600_000); home = true }, mayPoll = { home }, holding = ::held,
        ).also { m -> m.own("store.delete") { got += it.held.fresh() } }
        fun step() { val m = box(); m.step(); assertTrue(m.progress.settle()) }
        step()
        // The answer lay in a sleeping laptop.
        during = { pass(86_400_000, asleep = true) }; step()
        // It came, and VB Desk was away from home before its turn.
        during = { }
        var asked = 0
        val m = Mailbox(poll = { _, _ -> PhoneClient.Answer(200, emptyMap(), """{"run":"x","next":2,"events":[{"seq":1,"type":"store.delete","at":1,"body":{}}]}""".toByteArray()) },
            sleep = { pass(3_600_000) }, mayPoll = { ++asked != 3 }, holding = ::held)
        m.own("store.delete") { got += it.held.fresh() }; m.step(); assertTrue(m.progress.settle())
        assertEquals(listOf(true, false, false), got)
    }
}
