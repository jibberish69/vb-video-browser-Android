package app.videobrowser.player.update

import android.annotation.SuppressLint
import android.content.Context

/**
 * ⬆ That an update was started through VB Player, and from which version: what the reminder to turn
 * Auto Blocker back on goes by ([AfterUpdate]). In a preferences file of its own, never in a backup.
 */
@SuppressLint("ApplySharedPref") // Android ends the app as it updates it: written at once, not soon.
class UpdateState(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** [from]: the versionCode the update started from. [session]: Android's install session for it. */
    data class Record(val from: Long, val session: Int)

    val record: Record?
        get() = if (sp.contains(FROM)) Record(sp.getLong(FROM, 0), sp.getInt(SESSION, NO_SESSION)) else null

    fun started(from: Long, session: Int) { sp.edit().putLong(FROM, from).putInt(SESSION, session).commit() }

    fun clear() { sp.edit().clear().commit() }

    /** An install that ended: its record goes, but never a newer one's. */
    fun ended(session: Int) { if (record?.session == session) clear() }

    companion object {
        const val FILE = "update"
        const val NO_SESSION = -1
        private const val FROM = "from"
        private const val SESSION = "session"
    }
}
