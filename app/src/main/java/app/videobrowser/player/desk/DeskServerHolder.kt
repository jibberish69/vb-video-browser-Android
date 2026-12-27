package app.videobrowser.player.desk

import android.content.Context
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.jobs.StoreWindow
import java.net.InetAddress

/**
 * 🖥 One desk server, one port (docs/ROADMAP-5.md §1.6.3). Desktop access ([User.SERVICE]), the
 * night window for the store PC ([User.WINDOW]) and a transfer the owner started
 * ([User.TRANSFER]) all share the server held here, so they never bind 39418 twice:
 *
 * - The first user starts it on the address it gives; later users just join it.
 * - While [User.SERVICE] holds it the server answers everything ([DeskServer.Mode.FULL]);
 *   otherwise only the store PC's routes ([DeskServer.Mode.STORE_ONLY]). Desktop access turned on
 *   while a window is open takes over the running server, on the same socket; turned off while a
 *   window still needs it, the server goes back to store-only (every private scope ends first).
 * - Only [User.SERVICE] moves it to another address (the Wi-Fi changed); the others take it where it is.
 * - Holds are counted: two windows or transfers of one kind are two holds, and the last hold
 *   released stops it. [User.SERVICE] is one service and holds it once, however often it asks.
 * - While [User.SERVICE] doesn't hold it, nobody else watches the network, so the holder does
 *   ([watch]): the Wi-Fi it listens on lost, or the phone sharing its connection, and the server
 *   stops at once (docs/DESK.md §4.2). The windows and transfers still open see it ([cuts]) and stop.
 *
 * The private-area scopes live here too, so they're the same whichever user started the server.
 * Plain Kotlin around [make], so tests drive it with servers on this computer.
 */
class DeskServerHolder(
    val scopes: DeskScopes,
    /**
     * Watches the network a server listens on ([bound], [prefix]) while Desktop access doesn't,
     * and calls [lost] (on any thread, maybe at once) when that Wi-Fi is gone or the phone shares
     * its connection. Returns what stops the watching, or null when it can't watch.
     */
    private val watch: (bound: InetAddress, prefix: Int, lost: () -> Unit) -> AutoCloseable? = { _, _, _ -> null },
    private val make: (DeskScopes) -> DeskServer,
) {
    enum class User { SERVICE, WINDOW, TRANSFER }

    /** How many holds each user has (none: not in the map). */
    private val holds = HashMap<User, Int>()
    private var server: DeskServer? = null
    private var bound: InetAddress? = null
    private var boundPrefix = 0
    /** The server [watching] is for, what stops watching it, and its own mark (a closed watch's late call is ignored). */
    private var watched: DeskServer? = null
    private var watching: AutoCloseable? = null
    private var watchMark: Any? = null
    private var cutCount = 0

    /** The running server, or null. */
    @Synchronized fun current(): DeskServer? = server?.takeIf { it.running }

    @Synchronized fun holds(user: User): Boolean = user in holds

    /** Who holds it now (tests and the notification). */
    @Synchronized fun users(): Set<User> = holds.keys.toSet()

    /** How many holds [user] has. */
    @Synchronized fun count(user: User): Int = holds[user] ?: 0

    /** How often the server was stopped because its network went ([watch]): a window open across one has lost it. */
    @Synchronized fun cuts(): Int = cutCount

    private val users: Set<User> get() = holds.keys

    private fun add(user: User) { holds[user] = if (user == User.SERVICE) 1 else (holds[user] ?: 0) + 1 }

    private fun modeFor(u: Set<User>) = if (User.SERVICE in u) DeskServer.Mode.FULL else DeskServer.Mode.STORE_ONLY

    /**
     * [user] needs the server. A running one is shared as it is (its mode follows who holds it),
     * except that [User.SERVICE] asking for another address moves it there. Otherwise a new one
     * is started on [bind] ([prefix] bits) and [port]. Throws what [DeskServer.start] throws
     * (`BindException` when the port is taken); [user] then holds nothing.
     */
    @Synchronized
    fun acquire(user: User, bind: InetAddress, prefix: Int, port: Int = DeskMath.PORT): DeskServer {
        val running = server?.takeIf { it.running }
        if (running != null) {
            val move = user == User.SERVICE && (bind != bound || prefix != boundPrefix)
            if (!move) {
                add(user)
                running.switchTo(modeFor(users))
                rewatch()
                return running
            }
            running.stop()
        }
        server = null; bound = null
        val next = users + user
        val s = make(scopes)
        s.switchTo(modeFor(next))
        try {
            s.start(bind, port, prefix)
        } catch (e: Exception) {
            // A move that failed: nobody has a server now, and [User.SERVICE] stops holding one
            // (anyone else asking had nothing added).
            if (user == User.SERVICE) holds.remove(User.SERVICE)
            rewatch()
            throw e
        }
        add(user)
        server = s; bound = bind; boundPrefix = prefix
        rewatch()
        return s
    }

    /** [user] joins the running server as it is (never moving it), or gets null when none runs. */
    @Synchronized
    fun join(user: User): DeskServer? {
        val running = server?.takeIf { it.running } ?: return null
        add(user)
        running.switchTo(modeFor(users))
        rewatch()
        return running
    }

    /**
     * One hold of [user] is done. The last hold out stops the server; [User.SERVICE] leaving while
     * another still needs it gives the server back to store-only, without its confirmer and its locks.
     */
    @Synchronized
    fun release(user: User) {
        val n = holds[user] ?: return
        if (n > 1) holds[user] = n - 1 else holds.remove(user)
        if (user in holds) return
        val s = server ?: return
        if (holds.isEmpty()) {
            s.stop()
            server = null; bound = null
            rewatch()
            return
        }
        if (user == User.SERVICE) {
            s.onActive = null
            s.confirmer = DeskServer.Confirmer.None
        }
        s.switchTo(modeFor(users))
        rewatch()
    }

    /** Watches the running server's network while someone holds it and [User.SERVICE] doesn't. */
    private fun rewatch() {
        val s = server?.takeIf { it.running }
        val at = bound
        if (s == null || at == null || holds.isEmpty() || User.SERVICE in holds) { unwatch(); return }
        if (watched === s) return
        unwatch()
        val mark = Any()
        watched = s; watchMark = mark
        val w = runCatching { watch(at, boundPrefix) { lost(s, mark) } }.getOrNull()
        // Lost at once (while starting to watch): the server is gone already, and so is the watching.
        if (watchMark === mark) watching = w else runCatching { w?.close() }
    }

    private fun unwatch() {
        val w = watching
        watching = null; watched = null; watchMark = null
        runCatching { w?.close() }
    }

    /** [s]'s network is gone (or shared): it stops, unless Desktop access has it now (it moves it itself). */
    @Synchronized
    private fun lost(s: DeskServer, mark: Any) {
        if (watchMark !== mark || server !== s || User.SERVICE in holds) return
        s.stop()
        server = null; bound = null
        cutCount++
        unwatch()
    }

    /** Tests only: everyone leaves. */
    @Synchronized internal fun clearForTest() {
        unwatch()
        server?.stop(); server = null; bound = null; holds.clear()
    }

    companion object {
        @Volatile private var shared: DeskServerHolder? = null

        /** The phone's one holder (process-wide: the service and the jobs run in the same process). */
        fun get(context: Context): DeskServerHolder = shared ?: synchronized(this) {
            shared ?: run {
                val app = context.applicationContext
                val scopes = DeskScopes(clock = android.os.SystemClock::elapsedRealtime, lockAfterMs = { if (Prefs.ready) Prefs.lockAfterMs else 0L })
                DeskServerHolder(scopes, watch = { at, _, lost -> StoreWindow.watch(app, at, lost) }) { sc ->
                    // 🎭 Made whether or not a decoy PIN is set, so that nothing tells the two apart later.
                    DecoyKey.ensure(app)
                    DeskServer(DeskIdentity.get(app), DeskPairing.get(app), PhoneLibrary(app), scopes = sc, storePc = { StoreWindow.storePcId(app) })
                }.also { shared = it }
            }
        }

        /** Tests only: the next [get] makes a new one. */
        internal fun resetForTest() { synchronized(this) { shared?.clearForTest(); shared = null } }

        /** Tests only: [get] gives [h] from now on. */
        internal fun installForTest(h: DeskServerHolder) { synchronized(this) { shared?.clearForTest(); shared = h } }
    }
}
