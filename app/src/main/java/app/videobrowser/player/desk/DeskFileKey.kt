package app.videobrowser.player.desk

import android.content.Context
import app.videobrowser.player.pcvault.VaultCrypto
import app.videobrowser.player.pcvault.VaultKey
import org.json.JSONObject
import java.util.WeakHashMap

/**
 * 🔑 `POST /v1/filekey` (docs/ROADMAP-5.md §9.3): the key of one **new** file, for a private video a
 * PC is about to make and seal. The phone picks the file's id, remembers it as a render id of this
 * device and scope epoch ([RenderIds]), and gives the key made from the vault key for that id alone.
 * The vault key itself never leaves the phone.
 *
 * - The request has no body: a PC can never name an id. One that comes with a body gets the bytes of
 *   an unknown route, from its headers alone.
 * - REAL: a key from the vault key, or `409 no_vault_key` when there is none (or it can't be opened).
 * - DECOY: the same answers in the same cases, with a key from [DecoyKey] that opens nothing here.
 * - NONE and PENDING: an unknown route's 404.
 *
 * Nothing about it is ever logged.
 */
class DeskFileKey(
    private val context: () -> Context,
    private val ids: RenderIds,
    /** A clock that never jumps, for the limit. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : DeskRoute, DeskPerDevice {
    override val feature = "filekey"
    override val bodyCap = 0L
    override val storeOnly = false
    override fun matches(method: String, path: String) = method == "POST" && path == PATH

    /** When each device was last given a key (or told there is none), the last [LIMIT] times. */
    private val asked = HashMap<String, ArrayDeque<Long>>()

    override fun deviceIds(): Set<String> = synchronized(asked) { asked.keys.toSet() }
    override fun forgotten(deviceId: String) { synchronized(asked) { asked.remove(deviceId) } }

    private fun wait(deviceId: String): Long = synchronized(asked) {
        val now = clock()
        val q = asked.getOrPut(deviceId) { ArrayDeque() }
        while (q.isNotEmpty() && now - q.first() >= WINDOW_MS) q.removeFirst()
        if (q.size >= LIMIT) return (q.first() + WINDOW_MS - now).coerceAtLeast(1)
        q.addLast(now)
        0
    }

    override fun tooLarge(call: DeskCall): Boolean { call.closeAfter(); call.notFound(); return false }

    override fun handle(call: DeskCall): Boolean {
        val scope = call.scope()?.takeIf { it.state == ScopeState.REAL || it.state == ScopeState.DECOY } ?: return call.notFound()
        val wait = wait(call.device.id)
        if (wait > 0) return call.error(429, "rate_limited", listOf("Retry-After" to "${(wait + 999) / 1000}"))
        call.scopes.touch(call.device.fp, DeskScopes.background(call.header(DeskScopes.BG_HEADER)))
        val ctx = context()
        // Both keys are opened whichever PIN it was, so both take the same time.
        val vault = VaultKey.get(ctx)
        val decoy = DecoyKey.get(ctx)
        try {
            if (vault == null) return call.error(409, "no_vault_key")
            val id = VaultCrypto.randomBytes(16)
            val hex = VaultCrypto.hex(id)
            // The scope may have ended meanwhile: then no key at all.
            if (!ids.issue(call.scopes, call.device, scope.epoch, hex)) return call.notFound()
            val key = VaultCrypto.fileKey(if (scope.state == ScopeState.REAL) vault else decoy, id)
            try {
                // A sealed copy the owner keeps on the PC needs the vault key: replacing it asks first from now on.
                if (scope.state == ScopeState.REAL) VaultKey.recordExported(ctx, vault)
                return call.json(200, JSONObject().put("fileId", hex).put("key", DeskMath.b64u(key)))
            } finally { key.fill(0) }
        } finally { vault?.fill(0); decoy.fill(0) }
    }

    companion object {
        const val PATH = "/v1/filekey"
        const val LIMIT = 60
        const val WINDOW_MS = 60_000L

        /** The phone's one, for the registry (docs/ROADMAP-5.md §1.1). */
        val shared: DeskFileKey by lazy { DeskFileKey({ DeskRoutes.appContext }, RenderIds.shared) }
    }
}

/**
 * The file ids handed out by [DeskFileKey], each for one device and one scope epoch: gone the moment
 * that scope ends, and never written anywhere. Only these may come back as a private import.
 */
class RenderIds {
    private val bound = WeakHashMap<DeskScopes, ScopeBound<String, Boolean>>()

    private fun of(scopes: DeskScopes) = synchronized(bound) { bound.getOrPut(scopes) { ScopeBound(scopes) } }

    /** False when that scope isn't open any more. */
    internal fun issue(scopes: DeskScopes, device: DeskPairing.Device, epoch: Long, fileId: String): Boolean =
        of(scopes).put(device.fp, epoch, fileId, true)

    /** Was [fileId] given to [device] in its scope of [epoch], and is that scope still open? */
    fun live(scopes: DeskScopes, device: DeskPairing.Device, epoch: Long, fileId: String): Boolean =
        of(scopes).get(device.fp, epoch, fileId) == true

    companion object { val shared = RenderIds() }
}
