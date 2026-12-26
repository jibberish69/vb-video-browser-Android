package app.videobrowser.player.desk

import app.videobrowser.player.data.Store
import org.json.JSONArray
import org.json.JSONObject

/**
 * 🔒 `POST /v1/renders/check` (docs/ROADMAP-5.md §0.5, §9.3): which of the videos a PC once saved
 * from, named by the media ids it had for them then, are private now, so the owner can delete those
 * saves there. Only inside the private area; the decoy's answer is the one of an area with nothing
 * private in it. It answers only about ids this device was given: another's are never found. A video
 * renamed since is found by the id it had then too ([PastNames]).
 *
 * Its body cap is 64 KiB, as it carries up to a few thousand ids; it is read as a stream.
 */
class RendersCheck(private val past: () -> PastNames = { PastNames.get(DeskRoutes.appContext) }) : DeskRoute {
    override val feature = "jobs"
    override val bodyCap = 64L * 1024
    override val storeOnly = false
    override fun matches(method: String, path: String) = method == "POST" && path == PATH

    override fun handle(call: DeskCall): Boolean {
        val scope = call.scope()?.takeIf { it.state == ScopeState.REAL || it.state == ScopeState.DECOY }
            ?: run { call.closeAfter(); return call.notFound() }
        val mids = (DeskJson.read(call.body)?.get("mids") as? List<*>)?.takeIf { l -> l.all { it is String && DeskMath.validMid(it) } }
            ?: run { call.closeAfter(); return call.error(400, "bad_request") }
        if (!Store.loaded) return call.error(503, "busy", listOf("Retry-After" to "5"))
        call.scopes.touch(call.device.fp, DeskScopes.background(call.header(DeskScopes.BG_HEADER)))
        // Worked out alike under the decoy, and left out only then.
        val names = past()
        val now = HashSet<String>()
        for (v in Store.all(Store.Viewer(private = true, decoy = false))) { now += call.midOf(v.ref); now += names.of(v.ref.key, call.device.id) }
        val hidden = mids.distinct().filter { it in now && scope.state == ScopeState.REAL }
        return call.json(200, JSONObject().put("private", JSONArray(hidden)))
    }

    companion object {
        const val PATH = "/v1/renders/check"
        val shared: RendersCheck by lazy { RendersCheck() }
    }
}
