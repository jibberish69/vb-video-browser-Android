package app.videobrowser.player.drone

import android.content.Context
import android.net.Uri

/** 🛩 The choices of ⚙ Settings → Drone videos, in their own file (`drone.xml`). Nothing about any video is kept here. */
object DronePrefs {
    /** What to do with the dull start and end of a drone video. */
    enum class Skip { NOT_ASKED, ASK, ALWAYS, NEVER }

    private fun prefs(c: Context) = c.getSharedPreferences("drone", Context.MODE_PRIVATE)

    /** Off until the owner turns it on. */
    fun on(c: Context): Boolean = prefs(c).getBoolean("on", false)
    fun setOn(c: Context, on: Boolean) = prefs(c).edit().putBoolean("on", on).apply()

    fun skip(c: Context): Skip = prefs(c).getString("skip", null)?.let { s -> Skip.entries.firstOrNull { it.name == s } } ?: Skip.NOT_ASKED
    fun setSkip(c: Context, s: Skip) = prefs(c).edit().putString("skip", s.name).apply()

    /** The picked folder with the drone's files. */
    fun folder(c: Context): Uri? = prefs(c).getString("folder", null)?.let(Uri::parse)
    fun setFolder(c: Context, tree: Uri?) = prefs(c).edit().apply { if (tree == null) remove("folder") else putString("folder", tree.toString()) }.apply()
}
