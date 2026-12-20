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
 * - The last user to leave stops it.
 *
 * The private-area scopes live here too, so they're the same whichever user started the server.
 * Plain Kotlin around [make], so tests drive it with servers on this computer.
 */
class DeskServerHolder(
    val scopes: DeskScopes,
    private val make: (DeskScopes) -> DeskServer,
) {
    enum class User { SERVICE, WINDOW, TRANSFER }

    private val users = HashSet<User>()
    private var server: DeskServer? = null
    private var bound: InetAddress? = null
    private var boundPrefix = 0

    /** The running server, or null. */
    @Synchronized fun current(): DeskServer? = server?.takeIf { it.running }

    @Synchronized fun holds(user: User): Boolean = user in users

    /** Who holds it now (tests and the notification). */
    @Synchronized fun users(): Set<User> = users.toSet()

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
                users += user
                running.switchTo(modeFor(users))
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
            // A move that failed: nobody has a server now, and only [user] stops holding one.
            users -= user
            throw e
        }
        users += user
        server = s; bound = bind; boundPrefix = prefix
        return s
    }

    /** [user] joins the running server as it is (never moving it), or gets null when none runs. */
    @Synchronized
    fun join(user: User): DeskServer? {
        val running = server?.takeIf { it.running } ?: return null
        users += user
        running.switchTo(modeFor(users))
        return running
    }

    /**
     * [user] is done. The last one out stops the server; [User.SERVICE] leaving while another
     * still needs it gives the server back to store-only, without its confirmer and its locks.
     */
    @Synchronized
    fun release(user: User) {
        if (!users.remove(user)) return
        val s = server ?: return
        if (users.isEmpty()) {
            s.stop()
            server = null; bound = null
            return
        }
        if (user == User.SERVICE) {
            s.onActive = null
            s.confirmer = DeskServer.Confirmer.None
        }
        s.switchTo(modeFor(users))
    }

    /** Tests only: everyone leaves. */
    @Synchronized internal fun clearForTest() {
        server?.stop(); server = null; bound = null; users.clear()
    }

    companion object {
        @Volatile private var shared: DeskServerHolder? = null

        /** The phone's one holder (process-wide: the service and the jobs run in the same process). */
        fun get(context: Context): DeskServerHolder = shared ?: synchronized(this) {
            shared ?: run {
                val app = context.applicationContext
                val scopes = DeskScopes(clock = android.os.SystemClock::elapsedRealtime, lockAfterMs = { if (Prefs.ready) Prefs.lockAfterMs else 0L })
                DeskServerHolder(scopes) { sc ->
                    DeskServer(DeskIdentity.get(app), DeskPairing.get(app), PhoneLibrary(app), scopes = sc, storePc = { StoreWindow.storePcId(app) })
                }.also { shared = it }
            }
        }

        /** Tests only: the next [get] makes a new one. */
        internal fun resetForTest() { synchronized(this) { shared?.clearForTest(); shared = null } }
    }
}
