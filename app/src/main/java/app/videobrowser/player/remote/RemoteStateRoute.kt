package app.videobrowser.player.remote

import app.videobrowser.player.desk.DeskCall
import app.videobrowser.player.desk.DeskMath
import app.videobrowser.player.desk.DeskPerDevice
import app.videobrowser.player.desk.DeskRoute
import org.json.JSONObject

/**
 * 📡 `POST /v1/remote/state` (feature `remote`, docs/ROADMAP-5.md §12.3): what VB TV is doing with
 * what this phone told it to play. The answer depends only on the request itself: `204` for any
 * well-formed state, whether its session is this device's, another's or nobody's; `400` for a
 * malformed one; `429` with `Retry-After` past 5 a second. It never touches a scope and is never logged.
 */
class RemoteStateRoute(
    clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val hub: () -> RemoteHub?,
) : DeskRoute, DeskPerDevice {
    override val feature = "remote"
    override val bodyCap = DeskCall.SMALL_BODY
    override val storeOnly = false
    override fun matches(method: String, path: String) = method == "POST" && path == PATH

    private val limit = DeskMath.Window(PER_SECOND, 1_000, clock)

    override fun handle(call: DeskCall): Boolean {
        val body = call.readBody() ?: return false
        val wait = limit.take(call.device.id)
        if (wait > 0) return call.error(429, "rate_limited", listOf("Retry-After" to "$wait"))
        val type = call.header("Content-Type")?.substringBefore(';')?.trim()
        if (!type.equals("application/json", true)) return call.error(400, "bad_request")
        val state = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()?.let { RemoteWire.state(it) }
            ?: return call.error(400, "bad_request")
        runCatching { hub()?.state(call.device, state) }
        return call.send(204)
    }

    override fun deviceIds(): Set<String> = hub()?.deviceIds().orEmpty()
    override fun forgotten(deviceId: String) { hub()?.forgotten(deviceId) }

    companion object {
        const val PATH = "/v1/remote/state"
        const val PER_SECOND = 5

        /** The registry's one (docs/ROADMAP-5.md §1.1). */
        val shared: RemoteStateRoute by lazy { RemoteStateRoute { RemoteHub.current } }
    }
}
