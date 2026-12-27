package app.videobrowser.player.offload

import app.videobrowser.player.desk.DeskCall
import app.videobrowser.player.desk.DeskRoute
import app.videobrowser.player.transfer.core.TransferMath
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * 📦 The store PC's routes for the videos kept only there (docs/DESK.md §8.23), feature `offload`:
 *
 * - `GET /v1/offload/plan`: what it may fetch, what the phone relies on it having, and which
 *   deletions the phone has heard of.
 * - `GET /v1/offload/file/{fileId}`: a planned file's bytes, from any whole MiB on. 404 for anything
 *   else, and for a video that is private now, whatever scope is open; one that becomes private is cut off.
 * - `POST /v1/offload/inventory`: what the PC has. `204`. Its cap is 2 MiB, over the usual 4 KiB, as it
 *   lists up to 4,000 files; it is read as a stream and no further than that.
 *
 * Only the store PC gets them: another paired device is told `409 not_store`. No scope is needed or looked at.
 */
class OffloadRoutes(private val of: () -> OffloadHub) {
    private val hub get() = of()

    private abstract inner class Route(val method: String, override val bodyCap: Long) : DeskRoute {
        override val feature = FEATURE
        override val storeOnly = true
        final override fun handle(call: DeskCall): Boolean {
            hub.events.attach(call.scopes)
            if (call.device.id != hub.pc()?.id) { if (call.contentLength > 0) call.closeAfter(); return call.error(409, "not_store") }
            return answer(call)
        }
        abstract fun answer(call: DeskCall): Boolean
    }

    val plan: DeskRoute = object : Route("GET", 0) {
        override fun matches(method: String, path: String) = method == "GET" && path == PLAN
        override fun answer(call: DeskCall) = call.json(200, hub.plan(call.device))
    }

    val file: DeskRoute = object : Route("GET", 0) {
        override fun matches(method: String, path: String) = (method == "GET" || method == "HEAD") && path.startsWith(FILE)
        override fun answer(call: DeskCall): Boolean {
            val id = call.path.removePrefix(FILE)
            val e = hub.serve(call.device, id) ?: return call.notFound()
            val open = runCatching { OffloadFiles.open(hub.c, e.ref.uri) }.getOrNull() ?: return call.notFound()
            open.use { f ->
                if (f.size != e.ref.size) return call.notFound()
                return call.serveComputed(object : DeskCall.Computed {
                    override val size = e.ref.size
                    override fun accepts(from: Long) = from == 0L || TransferMath.resumable(from, size)
                    override fun open(from: Long): InputStream = Bytes(f, from, size)
                }, "application/octet-stream", keepGoing = { hub.serve(call.device, id)?.ref?.uri == e.ref.uri })
            }
        }
    }

    /** A file from [pos] on, telling the hub that something is moving. */
    private inner class Bytes(private val f: OffloadFiles.Open, private var pos: Long, private val size: Long) : InputStream() {
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= size) return -1
            val n = f.read(pos, b, off, minOf(len.toLong(), size - pos).toInt())
            if (n <= 0) throw IOException("it ended early")
            pos += n
            hub.moving()
            return n
        }
    }

    val inventory: DeskRoute = object : Route("POST", INVENTORY_CAP) {
        override fun matches(method: String, path: String) = method == "POST" && path == INVENTORY
        override fun answer(call: DeskCall): Boolean {
            val o = body(call) ?: return call.error(400, "bad_request")
            val inv = runCatching { OffloadInventory.parse(o) }.getOrNull() ?: return call.error(400, "bad_request")
            // Not kept (the disk is full, say): the PC sends it again.
            return if (hub.inventory(call.device, inv)) call.send(204) else call.error(503, "busy")
        }

        private fun body(call: DeskCall): JSONObject? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (out.size() < call.contentLength) {
                val n = call.body.read(buf); if (n < 0) return null
                out.write(buf, 0, n)
                if (out.size() > INVENTORY_CAP) return null
            }
            return runCatching { JSONObject(out.toString("UTF-8")) }.getOrNull()
        }
    }

    /** The three routes, in the order they go in the registry. */
    val all: List<DeskRoute> get() = listOf(plan, file, inventory)

    companion object {
        const val FEATURE = "offload"
        const val PLAN = "/v1/offload/plan"
        const val FILE = "/v1/offload/file/"
        const val INVENTORY = "/v1/offload/inventory"
        const val INVENTORY_CAP = 2L * 1024 * 1024
    }
}
