package app.videobrowser.player.desk

/**
 * 🖥 One route of the desk server beyond the M1 to M3 ones (docs/ROADMAP-5.md §1.1): each lives in
 * its own file and is listed once in [DeskRoutes.all], so new features never edit `DeskServer.kt`.
 *
 * The server asks a route only for a paired device, and only for paths that aren't its own
 * (`/v1/hello`, `/v1/pair`, `/v1/unlock`, `/v1/lock`, `/v1/library`, `/v1/changes`,
 * `/v1/media/…`, `/v1/thumb/…` always stay the server's). Whatever no route matches is answered
 * exactly as before: an unknown path is the same `404 not_found`, byte for byte.
 *
 * **Body rules** (replacing docs/DESK.md §4.3's "only three routes have bodies"): a request with
 * `Transfer-Encoding` gets 400; a GET or HEAD with a body gets 400; any other method needs
 * `Content-Length` (411; 400 when it isn't a number). A body over [bodyCap] goes to [tooLarge]
 * (413 and the connection closed, unless the route answers otherwise from the headers alone).
 * A route with a cap over 4 KiB MUST say in docs/ROADMAP-5.md why, and MUST read its body as a
 * stream ([DeskCall.body]), never into one array. Whatever body a route leaves unread closes the
 * connection after its answer, so it is never taken for the next request.
 */
interface DeskRoute {
    /** Goes in `hello.features` (the same for every paired device, whatever its PIN state). */
    val feature: String
    /** The most body bytes this route takes; 0: no body allowed. */
    val bodyCap: Long
    /** Also served in `Mode.STORE_ONLY` (§1.6.3). */
    val storeOnly: Boolean
    /** Is this route the one for [method] and [path] (percent-decoded, without the query)? */
    fun matches(method: String, path: String): Boolean
    /**
     * Answers [call] through its helpers (headers and body still unread). True: the connection
     * may be used again; false: it's closed after the answer.
     */
    fun handle(call: DeskCall): Boolean
    /**
     * The request says its body is over [bodyCap]: nothing of it has been read. 413 by default,
     * the connection closed; a route may answer as it must instead (`/filekey`: the same 404 as
     * an unknown route).
     */
    fun tooLarge(call: DeskCall): Boolean {
        call.error(413, "too_large")
        return false
    }
}

/** Every route of the registry, in the order their features go in `hello` (§1.1). One line per route file. */
object DeskRoutes {
    /** The app's context, for the routes that need one: set as the app starts, before any server. */
    lateinit var appContext: android.content.Context

    val all: List<DeskRoute> by lazy {
        listOf(
            DeskOps.route,
            DeskEvents.shared,
            DeskUpload.shared,
            DeskSealed.shared.sealed,
            DeskSealed.shared.stored,
            DeskSealed.shared.verify,
            app.videobrowser.player.remote.RemoteStateRoute.shared,
            *app.videobrowser.player.backup.BackupRoutes(app.videobrowser.player.backup.BackupHub.get(appContext)).all.toTypedArray(),
            *DeskJobs.shared.all.toTypedArray(),
            DeskImport.shared,
            DeskFileKey.shared,
            RendersCheck.shared,
            DeskAsks.shared,
        )
    }

    /** The features of `hello` for a paired device: the M3 list, then each route's own, once each, in registry order. */
    fun features(routes: List<DeskRoute>): List<String> =
        (M3_FEATURES + routes.map { it.feature } + if (routes.any { it is DeskOps }) listOf(OPS2) else emptyList()).distinct()

    /**
     * `/v1/ops` also takes a video's look and place, a clip off the wall, the private area's folders,
     * and a playlist's order (4.27.0).
     */
    const val OPS2 = "ops2"

    /** What the M1 to M3 server has always said. */
    val M3_FEATURES = listOf("library", "media", "thumb", "changes", "private")

    /** The server's own paths, never handed to a route. */
    fun builtIn(path: String): Boolean =
        path in BUILT_IN || path.startsWith("/v1/media/") || path.startsWith("/v1/thumb/")

    private val BUILT_IN = setOf("/v1/hello", "/v1/pair", "/v1/unlock", "/v1/lock", "/v1/library", "/v1/changes")
}
