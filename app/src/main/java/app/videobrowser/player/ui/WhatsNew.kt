package app.videobrowser.player.ui

import android.app.Activity
import android.os.Build
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.text

/** ✨ Once after each update: what's new, in a few lines. Never again for that version. */
object WhatsNew {
    class Line(val glyph: String, val text: String)

    /** What this version adds. */
    val lines = listOf(
        Line("▣", "Open the mini player from the player menu to keep watching while you browse. Swipe a video name for a shortcut, or tap its three dots for quick actions."),
        Line("✂", "Switch clip tools to Compact, split a video at its marks, or choose a preset when saving. In Timeline, use the menu to add a title, timed captions and music."),
        Line("⬇", "Pause the export queue between files, resume it when ready, or move a waiting job earlier. Timeline blends now show the same overlapping join when you play them."),
        Line("📂", "File private videos into named folders. A three-finger touch locks the private area. Settings also offers scheduled backups of the public library."),
        Line("🎬", "Open a video’s Clips and edits menu to find saved edits that use it. In an edit, select a later part to preview the join from the preceding part."),
        Line("🖥", "Under PC vault, check an encrypted .vbv file on the phone. When cutting on the PC, enter seconds or a timecode and see the cut length before rendering."),
        Line("▶", "Where does it really start and end? has ▶ Preview: it plays the first seconds from A, then the last seconds up to B, before you trim."),
        Line("🚨", "A wrong PIN typed at the private area's lock is noted: you're told how many times, and when, the next time it really opens."),
        Line("↗", "⬇ Jobs: long-press a finished video → ↗ Share."),
        Line("🖥", "⋮ → Videos on your PC: sign in to Video Browser running on the PC, pick a library, search, and tap to play over Wi-Fi. Long-press picks several to play together. Clips, marks and edits work on them and stay with the video when its link is renewed."),
        Line("🖥", "Private area → ⋮ → 🖥 PC vault: make a key (backed up as a passphrase-locked file and as recovery words), then send private videos to the PC encrypted: over Wi-Fi to the PC vault program, or as files into a folder. The Windows companion can return a private copy of your cut to the phone."),
        Line("🏷", "Long-press videos → ⋯ → 🏷 Tags: tag whole videos, then tap a tag's chip to see just those. Search also finds a video by its tags and by its clips' names and categories."),
        Line("🧠", "New chips above the library: ✂ Has clips, 🆕 Never opened, ⏳ Over an hour, ✂ Recently trimmed."),
        Line("⏱", "Each video opens at the speed you last played it at (⚙ Settings → Screen to turn off). 🐢 in the clip tools loops A–B in slow motion."),
        Line("⏭", "A video whose Main part you kept as a clip offers ⏭ Skip intro when it opens."),
        Line("✏", "Long-press several videos → ⋯ → ✏ Rename all: one name, numbered. ℹ️ Info lists what was done to a file: trimmed, cut, turned, made smaller, renamed."),
        Line("✂", "✂ Remove now collects: mark several stretches (shaded red on the strip), then ✂ Apply takes them all out as one new file, made once. ↩ takes the last one back."),
        Line("⏳", "A video being trimmed or cut says so on its picture, with how far along it is. When it's done, the new file takes the original's name."),
        Line("📺", "Long-press videos → ⋯ → Same trim for all now has ✂ Really trim the files: a whole series loses its intro and credits for good, one file after another."),
        Line("🧮", "⋮ → Free up space shows how much trimming and cutting have freed so far."),
        Line("✂", "Where does it really start and end? now really trims the video: ✂ Trim the video makes a file of just that part and it takes the original's place by itself (the full video waits 30 days in Recently deleted). ✓ Clip only keeps the file as it is."),
        Line("✂", "Clip tools: next to ✓ Save clip, ✂ Remove takes A–B out of the video instead, from the file for good (made anew, exact to the cut) or only skipped when playing (an edit)."),
        Line("🧽", "⋮ → Free up space: the videos you've watched to the end from now on, haven't opened in three months, or that are simply the biggest. Tick the ones to go and delete them together."),
        Line("🖐", "⚙ Settings → Screen → One-hand mode: the library's search and tools move to the bottom, and the player's bottom row gains ← Back and ♥."),
        Line("✨", "A smoother look: rounded thumbnails that fade in, tiles that give a little under your finger, and the clip and edit tools sliding up."),
        Line("🔊", "🧩 Build: tap a block → ⏩ Speed or 🔊 Volume to make that part faster, slower, quieter, louder or silent."),
        Line("✋", "🧩 Build: hold a block and drag it onto another to move it there; ▶ plays the timeline with its cuts before you save."),
        Line("↩", "Deleted a clip or removed a part by mistake? An ↩ Undo bar shows for five seconds."),
        Line("🎞", "The A and B handles are bigger, and snap onto a scene change with a light buzz once scenes are found."),
        Line("💾", "⚙ Settings → Backup: save your clips, categories, timelines, playlists and history to a file, and restore it after a new phone or a reinstall. Restoring only adds; nothing is taken away."),
        Line("🗂", "Categories: pick 🗂 Category in the clip tools and every clip you save next gets it. Clips tab → 🗂 Combine by category gathers a category's clips from every video into one timeline (or one for each)."),
        Line("✨", "Where does it really start and end? now has ✨ Suggest: it finds the scene changes and places A after the intro and B before the credits."),
        Line("✂", "Long-press videos → ⋯: set start and end one video after another, or the same trim for all (a series' intro and credits)."),
        Line("▦", "Small tiles (four on an upright phone) swap the seek bar, too short to use, for ▶, sound, ✕ close and ⋯ across the row, with skip buttons below and a thin line for how far along."),
        Line("🔒", "The private area shows its videos at once when you come back to it, instead of an empty screen while it looks through the phone."),
        Line("⏪", "Hold a nudge button (−1 s, +0.1…) in the clip tools to set your own step. Inside a clip (🔍 closed up) they're finer: ±0.5 s and ±0.05."),
        Line("☑", "Each clip has a ☑ switch: off, it's left out of videos made from your clips (and loops and the wall) but stays listed, to turn back on."),
        Line("🧩", "The clip tools have a third tab, 🧩 Build: a timeline above the video's clips. ＋ adds a clip at the end (again to repeat it, in any order); tap a block to duplicate, move or remove it; ⬇ saves it."),
        Line("🔒", "The private area sorts its videos by where they came from: ⬇ Downloaded, 🧩 Made in VB Player, 📦 From the gallery, 👁 Hidden in place."),
        Line("✏", "⬇ Jobs: hold a saved video to rename it, move it (into the private area, or from it to the phone's gallery) or delete it."),
        Line("✂", "The first time a video opens, drag A past the intro and B before the credits: ✓ Keep saves it as its “Main part” clip, and the clip tools close up on it for scenes and clips. Skip, or ⚙ Settings → Clips to turn it off."),
        Line("🙂", "The private area opens with your face first (a fingerprint works too); if that fails, the PIN box comes up by itself. ⚙ Settings → Private area turns it off."),
        Line("✂", "Clips without a name of your own are called by resolution, length and their video's first letters: “720p 01:23 Beach”. Each clip has ⬇ save and 🎬 edit buttons instead of stars (⚙ Settings → Clips brings ★ ratings back)."),
        Line("⬇", "⬇ Jobs shows what each waiting save is made of (tap the strip for its parts), and ✏ renames the file before it's saved (or cancels it). A private one shows 🔓 outside the private area."),
        Line("📱", "On a tablet, or the phone held sideways, a video picked in the library plays on the right with the list on the left. Back gives the list the whole screen; ⚙ Settings turns it off."),
        Line("🔀", "Timelines and edits can blend one part into the next: 🔀 between parts → Blend 0.5 s or 1 s."),
        Line("⏭", "A queue: long-press videos → ⋯ → ⏭ Play next or ➕ Add to the queue. When the video playing ends, the next one starts; ⋯ → Up next shows, reorders and clears it."),
        Line("🌙", "Night sound (⋯ or ⚙ Settings): quiet talking louder, loud bangs softer, for late at night or the phone's speaker."),
        Line("🗑", "Deleted videos wait 30 days in ⋮ → Recently deleted (Android 11+): ↩ Restore brings them back with their clips and history."),
        Line("🗜", "⋮ → Shrink big videos: smaller copies of your biggest videos, then ↩ Replace the original."),
        Line("🔄", "A video's ⋯ → Turn the file for good, and a clip's ⋯ → Trim the video file: copied as they are, in seconds, nothing lost."),
        Line("✨", "Highlight reel: 📍 Marks → ✨, or a video's ⋯ in the library. A few seconds around each mark, one after another, in 🧩 Timeline."),
        Line("🧩", "With 2–4 videos playing, ⋯ → Save the grid as one video: side by side, from where they are, with the sound you pick."),
        Line("⚡", "Saving a video is now Same as source unless you pick otherwise: copied as it is, in seconds, at the videos' own quality. Each part starts at a keyframe, up to about a second early (the save box says how much)."),
        Line("📃", "Playlists: long-press videos, then ⋯ → Add to a playlist. Each has a chip above your videos; ▶ plays them whole, one after another, or 🔀 shuffled."),
        Line("🔎", "Filters next to sort: only short or long videos, wide or upright ones, HD or 4K, or the ones you haven't started. ✕ on the 🔎 chip shows them all."),
        Line("🤏", "Pinch the videos with two fingers for bigger or smaller tiles."),
        Line("📍", "Marks: ⋯ → Mark this moment. They show as ticks on the bar; ⋯ → Marks jumps to one."),
        Line("🙈", "Hold a folder's chip (WhatsApp, Downloads…) to leave it out of the library. ⚙ Settings → Library brings it back."),
        Line("🧹", "⋮ → Find videos kept twice: the same video saved more than once, to delete the extra copies."),
        Line("📊", "⋮ → Watch stats: today, this week, in all, and what you watch most."),
        Line("🧩", "A Continue watching widget for the home screen (hold the home screen → Widgets → VB Player)."),
        Line("🎓", "Tutorial mode (⚙ Settings → Help and tips): a 🎓 button opens How do I…?, step-by-step guides that show you each tap."),
        Line("🏠", "Hold VB Player's icon for ▶ Continue, ▦ Clip wall and ✂ Clips. ⚙ Settings: 🎨 an accent from your wallpaper (Android 12+) and 📳 a light buzz on taps."),
    )

    fun versionCode(activity: Activity): Long = runCatching {
        val p = activity.packageManager.getPackageInfo(activity.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
    }.getOrDefault(0)

    fun versionName(activity: Activity): String =
        runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull() ?: ""

    /** Shows it if this version's hasn't been shown; [showMe]: the screen's tips, if asked for. */
    fun showOnce(activity: Activity, showMe: () -> Unit): AlertDialog? {
        val now = versionCode(activity)
        if (Prefs.seenVersion >= now) return null
        Prefs.seenVersion = now
        return show(activity, showMe)
    }

    fun show(activity: Activity, showMe: () -> Unit): AlertDialog {
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(22), activity.dp(8), activity.dp(22), 0)
            for (l in lines) addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                addView(activity.text(l.glyph, 20f).apply { setPadding(0, 0, activity.dp(12), 0) }, lp(activity.dp(40), WRAP))
                addView(activity.text(l.text, 15f, R.color.text).apply { setLineSpacing(0f, 1.15f) }, lp(0, WRAP, 1f))
            }, lp(MATCH, WRAP).apply { bottomMargin = activity.dp(14) })
            named("whatsnew")
        }
        return AlertDialog.Builder(activity)
            .setTitle("✨ New in VB Player ${versionName(activity)}")
            .setView(ScrollView(activity).apply { addView(list) })
            .setPositiveButton("Got it", null)
            .setNeutralButton("Show me the buttons") { _, _ -> showMe() }
            .show()
    }
}
