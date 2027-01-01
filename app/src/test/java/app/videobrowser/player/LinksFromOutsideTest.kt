package app.videobrowser.player

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.data.EditPart
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy
import app.videobrowser.player.data.Store
import app.videobrowser.player.data.VideoRef
import app.videobrowser.player.player.LinkCheck
import app.videobrowser.player.player.PlayerActivity
import app.videobrowser.player.player.VideoTile
import app.videobrowser.player.ui.FlightMapActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** 🔒 Every way another app can name a video to the player: a hidden one never opens, the others do, each at its place. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LinksFromOutsideTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val open = ArrayList<ActivityController<PlayerActivity>>()

    /** A stand-in for the PC: /play/<token>/<name>, the size told by the token ("s123"), or not ("none"), or not yet ("wait"). */
    private val pc = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val asks = CopyOnWriteArrayList<String>()
    private val go = CountDownLatch(1)

    @Before fun setUp() {
        Store.resetForTest(); Prefs.init(app); Store.init(app); Privacy.resetForTest(); ShadowToast.reset()
        Thread {
            runCatching {
                while (true) { val s = pc.accept(); Thread { runCatching { s.use {
                    val head = s.getInputStream().bufferedReader().let { r -> generateSequence { r.readLine()?.takeIf { it.isNotEmpty() } }.toList() }
                    val path = head[0].split(' ')[1]
                    if (head.any { it.equals("Range: bytes=0-0", ignoreCase = true) }) asks += path
                    val token = path.split('/')[2]
                    if (token.startsWith("wait")) go.await()
                    val size = Regex("s(\\d+)").find(token)?.groupValues?.get(1)
                    s.getOutputStream().write((if (size == null) "HTTP/1.1 404 No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/$size\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx").toByteArray())
                } } }.apply { isDaemon = true; start() } }
            }
        }.apply { isDaemon = true; start() }
        Store.setPrivate(listOf(ref("old", "Secret.mp4", 777)), true)
    }
    @After fun tearDown() {
        go.countDown()
        open.forEach { runCatching { it.pause().stop().destroy() } }; open.clear()
        pc.close(); LinkCheck.longestMs = 10_000; Privacy.resetForTest(); Store.resetForTest()
    }

    private fun link(token: String, name: String) = "http://127.0.0.1:${pc.localPort}/play/$token/$name"
    private fun ref(token: String, name: String, size: Long = -1) = VideoRef(link(token, name), name, size)
    private val secret get() = ref("s777", "Secret.mp4")
    private val one get() = ref("s111", "One.mp4")
    private val two get() = ref("s222", "Two.mp4")

    private fun outside(vararg refs: VideoRef, put: Intent.() -> Unit = {}): Intent =
        Intent(app, PlayerActivity::class.java).putParcelableArrayListExtra(PlayerActivity.EXTRA_REFS, arrayListOf(*refs)).apply(put)
    private fun start(i: Intent, saved: Bundle? = null): PlayerActivity =
        Robolectric.buildActivity(PlayerActivity::class.java, i).also { open += it }.let { if (saved != null) it.setup(saved) else it.setup() }.get()
    private fun idle() { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
    private fun until(what: String, f: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!f() && System.currentTimeMillis() < end) idle()
        assertTrue(what, f())
    }
    private fun PlayerActivity.names() = tiles.flatMap { it.videosInPlay() }.map { it.name }
    /** Settled: [names] play and nothing else, and nobody has said a word of anything hidden. */
    private fun plays(what: String, a: PlayerActivity, vararg names: String) {
        until("$what: ${a.names()}") { if (names.isEmpty()) a.isFinishing else a.names() == names.toList() }
        repeat(20) { idle(); assertFalse("$what: ${a.names()}", a.names().any { "ecret" in it }) }
        assertEquals(what, names.toList(), a.names())
        assertFalse(what, ShadowToast.getTextOfLatestToast().orEmpty().contains("private", ignoreCase = true))
        ShadowToast.reset()
    }

    /** All ways are tried, and all that fail are named. */
    private fun <K, V> each(ways: Map<K, V>, f: (K, V) -> Unit) {
        val failed = ways.mapNotNull { (k, v) -> try { f(k, v); null } catch (e: AssertionError) { "$k: ${e.message}" } }
        assertTrue(failed.joinToString("\n"), failed.isEmpty())
    }

    private fun draft(vararg at: Long): Intent.() -> Unit = {
        putExtra(PlayerActivity.EXTRA_DRAFT_NAME, "Mine"); putExtra(PlayerActivity.EXTRA_DRAFT_STARTS, at); putExtra(PlayerActivity.EXTRA_DRAFT_ENDS, LongArray(at.size) { at[it] + 1_000 })
    }
    private val many = mapOf<String, Intent.() -> Unit>(
        "several at once" to {},
        "a playlist" to { putExtra(PlayerActivity.EXTRA_LIST, "My list") },
        "a loop of clips" to { putExtra(PlayerActivity.EXTRA_LOOP_CLIPS, true) },
        "an edit not saved" to draft(5_000, 10_000, 20_000),
        "whole" to { putExtra(PlayerActivity.EXTRA_WHOLE, true) },
    )

    @Test fun ofSeveralTheHiddenOneIsLeftOutAndTheRestStayInOrder() {
        each(many) { what, put ->
            plays(what, start(outside(one, secret, two, put = put)), "One.mp4", "Two.mp4")
            val a = open.last().get()
            assertEquals("$what: known by their real sizes", listOf(111L, 222L), a.tiles.flatMap { it.videosInPlay() }.map { it.size })
            if (what == "an edit not saved") assertEquals("each part its own time", listOf(5_000L, 20_000L), a.tiles.single().editParts.map { it.start })
            if (what == "a playlist" || what == "a loop of clips") assertEquals(1, a.tiles.size)
        }
    }

    @Test fun aWrongSizeOrNameDoesNotHelp() {
        each(many) { what, put -> for ((lie, r) in mapOf("size" to secret.copy(size = 5), "name" to secret.copy(name = "Cats.mp4"), "both" to secret.copy(name = "Cats.mp4", size = 5),
            "letters" to secret.copy(uri = secret.uri.replace("http:", "HTTP:"), size = 5)))
            plays("$what, $lie", start(outside(one.copy(size = 111), r, two.copy(size = 222), put = put)), "One.mp4", "Two.mp4") }
    }

    @Test fun aMomentOrAClipIsOfItsOwnVideoOnly() {
        each(mapOf<String, Intent.() -> Unit>("a moment" to { putExtra(FlightMapActivity.EXTRA_AT, 5_000L) }, "a clip" to { putExtra(PlayerActivity.EXTRA_LOOP_END, 4_000L) })) { what, put ->
            plays(what, start(outside(secret.copy(size = 5), two, put = put)))
            plays(what, start(outside(one, put = put)), "One.mp4")
        }
    }

    @Test fun upNextIsLookedAtToo() {
        val a = start(outside(one) { putParcelableArrayListExtra(PlayerActivity.EXTRA_UP_NEXT, arrayListOf(secret, two, secret.copy(size = 9))) })
        plays("one", a, "One.mp4")
        assertEquals(listOf("Two.mp4"), a.upNextForTest().map { it.name })
    }

    @Test fun openWithAndShare() {
        val ways = listOf(secret.uri, secret.uri.replace("http:", "HTTP:")).flatMap { u -> listOf(
            "open with $u" to Intent(Intent.ACTION_VIEW, Uri.parse(u)), "share $u" to Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse(u)).setType("video/mp4")) }.toMap()
        each(ways) { what, i -> plays(what, start(i.setClass(app, PlayerActivity::class.java))) }
        plays("a public one", start(Intent(Intent.ACTION_VIEW, Uri.parse(two.uri)).setClass(app, PlayerActivity::class.java)), "Two.mp4")
    }

    /** Files and addresses that are VB Player's own, or a hidden video's under another name. */
    @Test fun otherAddressesAreLookedAtToo() {
        val own = File(app.filesDir, "made.mp4").apply { writeBytes(ByteArray(10)) }
        val shared = File(android.os.Environment.getExternalStorageDirectory(), "Hidden.mp4").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096)) }
        Store.setPrivate(listOf(VideoRef("content://media/external/video/media/9", "Hidden.mp4", 4096)), true)
        val stored = VideoRef("content://media/external/video/media/10", "Kept secret.mp4", 5).asStored("ab".repeat(16)); Store.setPrivate(listOf(stored), true)
        each(listOf(Uri.fromFile(own).toString(), "content://${app.packageName}.files/x/made.mp4", "content://0@${app.packageName}.files/x/made.mp4", Uri.fromFile(shared).toString(), stored.uri, "vbstore:" + "cd".repeat(16)).associateWith { it }) { u, _ ->
            plays(u, start(outside(one, VideoRef(u, "Cats.mp4", 3), two) { putExtra(PlayerActivity.EXTRA_LIST, "x") }), "One.mp4", "Two.mp4") }
        ShadowToast.reset()
        val a = start(Intent(Intent.ACTION_VIEW, Uri.parse("content://0@${app.packageName}.files/x/made.mp4")).setClass(app, PlayerActivity::class.java))
        assertTrue(a.isFinishing && a.tiles.isEmpty())
    }

    @Test fun aLinkNobodyKnowsTheSizeOf() {
        val live = ref("none", "Live.mp4")
        plays("as such", start(outside(one, live) { putExtra(PlayerActivity.EXTRA_LIST, "x") }), "One.mp4", "Live.mp4")
        plays("not under a hidden video's name", start(outside(one, ref("none", "Secret.mp4"), live.copy(name = "secret.MP4")) { putExtra(PlayerActivity.EXTRA_LIST, "x") }), "One.mp4")
        LinkCheck.longestMs = 700
        plays("no answer in time", start(outside(one, ref("wait", "Slow.mp4"), two) { putExtra(PlayerActivity.EXTRA_LIST, "x") }), "One.mp4", "Two.mp4")
    }

    /** Hidden while it was being looked up. */
    @Test fun askedAgainBeforeItOpens() {
        val a = start(outside(ref("waits333", "Later.mp4"), two) { putExtra(PlayerActivity.EXTRA_LIST, "x") })
        until("asked") { asks.any { "waits333" in it } }
        assertTrue(a.names().isEmpty())
        Store.setPrivate(listOf(ref("x", "Later.mp4", 333)), true)
        go.countDown()
        plays("the other", a, "Two.mp4")
    }

    /** Not wanted any more, or something else chosen, while it was being looked up. */
    @Test fun aLaterChoiceStays() {
        val a = start(outside(ref("waits333", "Later.mp4"), two))
        a.tiles.single().open(one.copy(size = 111))
        val b = start(outside(ref("waits333", "Later.mp4"), two))
        b.onClose(b.tiles.single())
        go.countDown()
        repeat(60) { idle() }
        assertEquals(listOf("One.mp4"), a.names()); assertTrue(b.isFinishing && b.tiles.isEmpty())
    }

    @Test fun leftWhileItIsLookedUp() {
        val i = outside(ref("waits333", "Later.mp4"), two); start(i)
        val c = open.last(); val saved = Bundle()
        c.pause().stop().saveInstanceState(saved)
        go.countDown()
        until("open") { c.get().tiles.size == 2 }
        assertTrue("paused", c.get().tiles.none { it.player.playWhenReady })
        // Recreated from before it was: it's all asked for again.
        plays("recreated", start(i, saved), "Later.mp4", "Two.mp4")
    }

    /** What VB Player opens itself, sizes known: at once, without asking anybody. */
    @Test fun itsOwnOpenAtOnce() {
        val a = one.copy(size = 111); val b = two.copy(size = 222)
        val c = Store.addClip(a, 1_000, 2_000, 1, 0, null)
        val ways = mapOf(
            "videos" to PlayerActivity.intent(app, listOf(a, b)), "a playlist" to PlayerActivity.listIntent(app, listOf(a, b), "x"),
            "clips" to PlayerActivity.loopIntent(app, listOf(a, b)).putExtra(PlayerActivity.EXTRA_START_CLIP, c.id),
            "a draft" to PlayerActivity.draftIntent(app, "x", listOf(EditPart(a, 1_000, 2_000), EditPart(b, 3_000, 4_000))),
        )
        for ((what, i) in ways) {
            asks.clear()
            val p = start(i)
            assertEquals(what, listOf("One.mp4", "Two.mp4"), p.names().distinct())
            assertTrue(what, asks.isEmpty())
            // Recreated: from what was on screen, as before (an edit not saved: the video it was at).
            val saved = Bundle(); open.last().pause().stop().saveInstanceState(saved)
            assertEquals("$what, recreated", if (what == "a draft") listOf("One.mp4") else listOf("One.mp4", "Two.mp4"), start(i, saved).names().distinct())
            assertTrue(what, asks.isEmpty())
        }
        val clip = start(PlayerActivity.partIntent(app, a, 1_000, 2_000, "x")).tiles.single()
        assertEquals(2_000L, clip.loop!!.end); assertEquals(VideoTile.Mode.NORMAL, clip.mode); assertTrue(asks.isEmpty())
        // One of its own without a size is asked about.
        plays("its own, size not known", start(PlayerActivity.listIntent(app, listOf(one, secret), "x")), "One.mp4")
    }

    @Test fun sayingPrivateIsNotEnough() {
        for ((what, put) in many) {
            val a = start(outside(secret, one, two) { put(); putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
            assertTrue(what, a.isFinishing && a.tiles.isEmpty())
            Privacy.unlock(true)
            val d = start(outside(secret, one, two) { put(); putExtra(PlayerActivity.EXTRA_PRIVATE, true) })
            assertTrue("$what, decoy", d.isFinishing && d.tiles.isEmpty())
            Privacy.resetForTest()
        }
    }
}
