package app.videobrowser.player.util

import android.app.Activity
import android.content.Context
import android.os.Build
import android.content.ContextWrapper
import android.content.res.Configuration
import androidx.core.content.ContextCompat
import app.videobrowser.player.R

/**
 * 🎨 How VB Player looks: dark (as it always was), light, or true black (for OLED screens, where
 * black pixels are off); an accent colour; and larger text. Screens take it on as they open (an open
 * one is made again when it changes). The player itself stays dark whatever the theme: its controls
 * sit over the video.
 */
object Looks {
    const val DARK = "dark"
    const val LIGHT = "light"
    const val BLACK = "black"
    val themes = listOf(DARK to "Dark", LIGHT to "Light", BLACK to "True black (OLED)")

    /** Accent colours: name, label, colour. */
    /** The accent colours (🎨 From your wallpaper on Android 12 and newer: Android's own colours for the phone). */
    val accents: List<Triple<String, String, Int>> get() = fixedAccents + if (Build.VERSION.SDK_INT >= 31) listOf(Triple(WALLPAPER, "🎨 From your wallpaper", 0)) else emptyList()
    const val WALLPAPER = "wallpaper"

    private val fixedAccents = listOf(
        Triple("red", "Red", 0xFFE5383B.toInt()),
        Triple("blue", "Blue", 0xFF3B82F6.toInt()),
        Triple("green", "Green", 0xFF22A06B.toInt()),
        Triple("purple", "Purple", 0xFF8B5CF6.toInt()),
        Triple("orange", "Orange", 0xFFF97316.toInt()),
        Triple("pink", "Pink", 0xFFEC4899.toInt()),
    )

    /** Text sizes: how much bigger than the phone's own setting. */
    val textScales = listOf(1.0f to "Normal", 1.15f to "Large", 1.3f to "Larger")

    /** Screens that stay dark whatever the theme (the player). */
    interface AlwaysDark

    private val light = mapOf(
        R.color.bg to 0xFFF6F7F9.toInt(),
        R.color.surface to 0xFFFFFFFF.toInt(),
        R.color.surface2 to 0xFFE3E6EB.toInt(),
        R.color.text to 0xFF15181D.toInt(),
        R.color.muted to 0xFF5D6573.toInt(),
        R.color.gold to 0xFFB7860B.toInt(),
        R.color.icon_bg to 0xFFFFFFFF.toInt(),
    )

    private val black = mapOf(
        R.color.bg to 0xFF000000.toInt(),
        R.color.surface to 0xFF0C0D10.toInt(),
        R.color.surface2 to 0xFF1A1C21.toInt(),
        R.color.icon_bg to 0xFF000000.toInt(),
    )

    /** Changes each time the look is changed, so open screens know to be made again. */
    @Volatile var version = 0
        private set

    /** A layout setting changed (🖐 one-hand mode): open screens are made again, as for a new look. */
    fun layoutChanged() { version++ }

    private fun prefs(context: Context) = context.getSharedPreferences("prefs", 0)

    fun theme(context: Context): String = prefs(context).getString("theme", DARK)?.takeIf { t -> themes.any { it.first == t } } ?: DARK
    fun accent(context: Context): String = prefs(context).getString("accent", "red")?.takeIf { a -> accents.any { it.first == a } } ?: "red"
    fun textScale(context: Context): Float = prefs(context).getFloat("textScale", 1f).coerceIn(1f, 1.3f)

    fun set(context: Context, theme: String? = null, accent: String? = null, textScale: Float? = null) {
        prefs(context).edit().apply {
            theme?.let { putString("theme", it) }
            accent?.let { putString("accent", it) }
            textScale?.let { putFloat("textScale", it) }
        }.apply()
        version++
    }

    fun accentColor(context: Context): Int {
        val a = accent(context)
        if (a == WALLPAPER && Build.VERSION.SDK_INT >= 31) return context.getColor(if (isLight(context)) android.R.color.system_accent1_600 else android.R.color.system_accent1_300)
        return accents.first { it.first == a }.third
    }

    /** The screen a context belongs to (views and dialogs are made with it, or a wrapper around it). */
    private fun activityOf(context: Context): Activity? {
        var c: Context? = context
        while (c != null) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }

    /** The theme this context shows in: the player, and anything not on a screen, is dark. */
    fun themeOf(context: Context): String {
        val a = activityOf(context) ?: return DARK
        return if (a is AlwaysDark) DARK else theme(context)
    }

    /** One of VB Player's colours, as the current look has it. */
    fun color(context: Context, id: Int): Int {
        if (id == R.color.accent) return accentColor(context)
        val over = when (themeOf(context)) {
            LIGHT -> light[id]
            BLACK -> black[id]
            else -> null
        }
        return over ?: ContextCompat.getColor(context, id)
    }

    fun isLight(context: Context) = themeOf(context) == LIGHT

    /** The Android theme for a screen (before it's made). */
    fun styleFor(activity: Activity): Int? = when {
        activity is AlwaysDark -> null
        theme(activity) == LIGHT -> R.style.Theme_VBPlayer_Light
        theme(activity) == BLACK -> R.style.Theme_VBPlayer_Black
        else -> null
    }

    fun accentStyle(context: Context): Int = when (accent(context)) {
        "blue" -> R.style.Accent_Blue
        "green" -> R.style.Accent_Green
        "purple" -> R.style.Accent_Purple
        "orange" -> R.style.Accent_Orange
        "pink" -> R.style.Accent_Pink
        WALLPAPER -> R.style.Accent_Wallpaper
        else -> R.style.Accent_Red
    }

    /** Larger text: the phone's own size, times the one chosen here. */
    fun fontConfig(base: Context): Configuration? {
        val k = textScale(base)
        if (k <= 1f) return null
        return Configuration().apply { fontScale = base.resources.configuration.fontScale * k }
    }
}
