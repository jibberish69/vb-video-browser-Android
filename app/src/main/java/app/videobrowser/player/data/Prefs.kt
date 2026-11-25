package app.videobrowser.player.data

import android.content.Context
import android.content.SharedPreferences

/** Settings for this phone. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences("prefs", Context.MODE_PRIVATE)
    }

    val skipChoices = intArrayOf(0, 5, 10, 15, 30, 60)
    val hideChoices = intArrayOf(2000, 3000, 5000, 8000)

    /** Seconds a side double-tap jumps; 0 = off. */
    var skipSecs: Int
        get() = sp.getInt("skipSecs", 10)
        set(v) = sp.edit().putInt("skipSecs", v).apply()

    var hideMs: Int
        get() = sp.getInt("hideMs", 3000)
        set(v) = sp.edit().putInt("hideMs", v).apply()

    /** Fill the tiles (crop edges, no black bars). */
    var fill: Boolean
        get() = sp.getBoolean("fill", false)
        set(v) = sp.edit().putBoolean("fill", v).apply()

    /** When the controls drop away, the videos grow to fill their tiles (cropping a little). */
    var enlargeIdle: Boolean
        get() = sp.getBoolean("enlargeIdle", true)
        set(v) = sp.edit().putBoolean("enlargeIdle", v).apply()

    /** Four videos on an upright screen: 2×2 grid instead of four rows. */
    var gridUpright: Boolean
        get() = sp.getBoolean("gridUpright", false)
        set(v) = sp.edit().putBoolean("gridUpright", v).apply()

    var resume: Boolean
        get() = sp.getBoolean("resume", true)
        set(v) = sp.edit().putBoolean("resume", v).apply()

    var startMuted: Boolean
        get() = sp.getBoolean("startMuted", false)
        set(v) = sp.edit().putBoolean("startMuted", v).apply()

    /** Where the divider sits with two videos, as a share of the screen (0.15..0.85). */
    var split: Float
        get() = sp.getFloat("split", 0.5f)
        set(v) = sp.edit().putFloat("split", v).apply()

    var sort: String
        get() = sp.getString("sort", "newest") ?: "newest"
        set(v) = sp.edit().putString("sort", v).apply()

    var columns: Int
        get() = sp.getInt("columns", 2)
        set(v) = sp.edit().putInt("columns", v).apply()

    var clipMinStars: Int
        get() = sp.getInt("clipMinStars", 0)
        set(v) = sp.edit().putInt("clipMinStars", v).apply()

    var helpSeen: Boolean
        get() = sp.getBoolean("helpSeen", false)
        set(v) = sp.edit().putBoolean("helpSeen", v).apply()
}
