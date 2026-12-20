package app.videobrowser.desk

import app.videobrowser.player.desk.DeskMath
import java.io.IOException

/**
 * 🔒 The phone's private routes for one open private area (docs/DESK.md §8.10, ROADMAP-5 §1.9),
 * for every feature that reads or writes private things: the private player, and the work nobody
 * watches (private picture indexing, a private render, a filmstrip read ahead).
 *
 * - **Only while [mirror] is alive.** Every request is refused here, before anything reaches the
 *   phone, once the area has locked; an answer that comes after the lock is dropped unread.
 * - **A 404 means the scope ended on the phone** (docs/DESK.md §8.13): [gone] wipes. A route
 *   where a 404 can mean something else says so with `goneOn404 = false`.
 * - **Foreground or background.** A request the owner is waiting for (the private player, a
 *   picture on screen) counts as use on the phone, and [used] keeps the PC's record of that in
 *   step. A request with `background = true` carries `X-VB-Bg: 1`: the phone's idle timer skips
 *   it, and so does this PC's (it never calls [used], and nothing here touches the PC's own idle
 *   timer). Background work therefore never keeps the private area open: it runs only while the
 *   owner is actually at the PC.
 *
 * Made by [PrivateArea.privateClient] for the scope that is open now; a new scope gets a new one.
 */
class PrivateClient internal constructor(
    private val c: PhoneClient,
    /** The private area's memory for this scope: when it's wiped, this client is dead too. */
    val mirror: PrivateMirror,
    /** A foreground request the phone counted as use (a 2xx or a 304). */
    private val used: () -> Unit,
    /** The phone said the scope has ended (a 404 on a private route): wipe. */
    private val gone: () -> Unit,
) {
    /** Thrown for a request made after the area locked (it never reached the phone). */
    class Locked : IOException("Locked")

    val alive: Boolean get() = mirror.alive

    /**
     * Any private route: [method] on [path] with [body], as [PhoneClient.call] sends it. With
     * [background], it carries `X-VB-Bg: 1` and never counts as use.
     */
    fun call(
        method: String,
        path: String,
        body: ByteArray? = null,
        background: Boolean,
        headers: List<Pair<String, String>> = emptyList(),
        contentType: String = "application/json",
        timeoutMs: Long = 30_000,
        goneOn404: Boolean = true,
    ): PhoneClient.Answer {
        if (!alive) throw Locked()
        val a = c.call(method, path, body, headers, contentType, timeoutMs, background = background)
        if (!alive) throw Locked()
        settle(a.status, background, goneOn404)
        return a
    }

    /** A private body as a stream ([PhoneClient.stream]); the caller closes it. */
    fun stream(path: String, range: String? = null, background: Boolean, goneOn404: Boolean = true): PhoneClient.Stream {
        if (!alive) throw Locked()
        val s = c.stream(path, range, background = background)
        if (!alive) { s.close(); throw Locked() }
        settle(s.status, background, goneOn404)
        return s
    }

    private fun settle(status: Int, background: Boolean, goneOn404: Boolean) {
        when {
            status == 404 && goneOn404 -> gone()
            !background && (status in 200..299 || status == 304) -> used()
        }
    }

    /**
     * Where the private players read (docs/DESK.md §8.13: through [PhoneMedia] callbacks, never a
     * link): `/v1/media` as the owner watches it, so each read counts as use on the phone.
     */
    val playback: LoopbackProxy.Upstream = LoopbackProxy.Upstream { mid, range, head ->
        if (!alive) throw Locked()
        val a = c.open(mid, range, head)
        if (!alive) { a?.close(); throw Locked() }
        if (a == null) { gone(); return@Upstream null }
        used()
        a
    }

    /**
     * Where tools nobody watches read private media (ffmpeg through [PrivateArea.links], a
     * filmstrip read ahead): `/v1/media` with `X-VB-Bg: 1`, never counted as use anywhere.
     */
    val background: LoopbackProxy.Upstream = LoopbackProxy.Upstream { mid, range, head -> media(mid, range, head) }

    private fun media(mid: String, range: String?, head: Boolean): LoopbackProxy.Answer? {
        if (!DeskMath.validMid(mid)) return null
        if (!alive) throw Locked()
        val path = "/v1/media/$mid"
        if (head) {
            val a = c.call("HEAD", path, background = true)
            if (!alive) throw Locked()
            if (a.status == 404) { gone(); return null }
            return LoopbackProxy.Answer(a.status, KEPT.mapNotNull { k -> a.header(k)?.let { k to it } }, java.io.ByteArrayInputStream(ByteArray(0)))
        }
        val s = c.stream(path, range, background = true)
        if (!alive) { s.close(); throw Locked() }
        if (s.status == 404) { s.close(); gone(); return null }
        return LoopbackProxy.Answer(s.status, KEPT.mapNotNull { k -> s.header(k)?.let { k to it } }, s.body)
    }

    private companion object {
        val KEPT = listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges")
    }
}
