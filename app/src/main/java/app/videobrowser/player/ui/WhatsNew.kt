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
        Line("🔍", "Recent searches: tap the empty search box in the library and your last searches show under it; a tap searches again, ✕ Clear forgets them. Never a number (your PIN is typed there too), never from the private area, and cleared with watch history."),
        Line("⏩", "Double-tap a side of the video: that side ripples, with three arrows and the jump so far (+30 s). Keep tapping to jump further."),
        Line("📁", "Each folder keeps its own sort order: sort inside a folder and only that folder changes. ↩ Same as All videos, in the sort menu, undoes it. Anywhere else, the sort button sets the order for the rest of the library."),
        Line("🖥", "Do more from your PC: with VB Desk 1.5.0, rename videos, delete them, move them into the vault or put them back in the gallery from the PC. Nothing is deleted or moved until you say yes on this phone: a notification asks, and shows which videos."),
        Line("🔁", "Your PC and phone now share where you stopped watching, a turned or mirrored picture, the order of a playlist, folders in the private area, and clips taken off the wall."),
        Line("🔍", "What can other apps see? Private area → ⋮ → 🔍 looks through the phone's gallery for other copies of your private videos: the same file under another name or in another folder, and smaller versions that look the same. Take them out from there. VB Player also looks by itself after each move into the vault, and tells you if another copy is left."),
        Line("☑", "Pick as many videos as you like: hold one, tap more, or ☑ All. If moving to the vault or playing fails, what didn't work stays picked, and VB Player says why. More than 12 can play one after another."),
        Line("📂", "Folders in the private area: tap ＋ New folder at the top, then pick videos and tap 📂 Folder. Open a folder to play or shuffle it; its ⋯ renames or deletes it. The sort button can also show everything in sections by folder."),
        Line("🌙", "Scene changes found overnight in the vault: private area → ⋮ → ✨ Suggested clips has a switch, off until you turn it on. While the phone charges and isn't in use, it looks through private videos, suggests parts to keep as clips, and marks the scene changes in their clip tools. It all stays on this phone and shows only there."),
        Line("✕", "Take clips off the clip wall: a tile's ⋯ has ✕ Take this clip off the wall, or its whole video. The clips stay saved. ↩ on the Wall tab puts them back."),
        Line("💾", "Clip info in a file: pick videos, then ⋯ → 💾 Save clip info to a file. It keeps their clips, marks, tags and timelines (not the videos). ⋮ → 📥 Bring clip info back adds it again later, here or on another phone."),
        Line("🔇", "Videos start muted. Tap the speaker for sound, or turn this off in Settings → ▶ Playback → Start videos muted."),
        Line("📥", "Bring private videos back from encrypted files: 🔒 private area, ⋮ → 🖥 PC vault → Bring videos back. Pick the folder (Google Drive works) where the .vbv files were saved, with the same vault key. Their clips, marks and tags come along."),
        Line("▦", "Clip wall controls: ⏮ on each tile goes back to the clip before (or swipe right; left is the next one). A tile's ⋯ has ▤ Pick a clip from the wall and 🎞 Same video only. The strip at the bottom steps or pauses all tiles at once, and sets ⏱ when tiles move on by themselves: after so many plays or seconds, or never."),
        Line("🔒", "Hidden videos still in the phone's gallery can be taken out of it from inside the private area: the notice at the top, or pick them and tap ⋯. If Android doesn't remove one, VB Player says why."),
        Line("🎵", "Beat reels: select clips, then 🎵 Beat reel from these, and pick a song on your phone. The cuts land on the beat. Settings → 🎵 Weekly reel can make one from your best clips."),
        Line("🗺", "Flight map: library ⋮ → 🗺 Map shows where your drone clips were filmed, from the flight files DJI drones save. It never goes online. Settings → 🗺 Map background adds a map file of your own."),
        Line("🛩", "Smaller copies: 🧹 Clean up → 🛩 Smaller copies finds small copies of videos you also have in full quality, and moves their clips to the original. A copy is only ever deleted to 🗑 Recently deleted, after a close comparison."),
        Line("💾", "Safer private backups on the PC: they no longer show how much private video there is. Update VB Desk too before you turn them on."),
        Line("🔒", "A PC video hidden in VB Player no longer opens from another app's link."),
        Line("💾", "Backups to your PC: Settings → 💾 Backups to your PC. Pick the PC with VB Desk, leave VB Desk running, and your clips, edits and playlists are backed up at night while the phone charges on your home Wi-Fi. Private videos can go too, encrypted: private area → ⋮ → 💾 Include the private area in PC backups. VB Desk keeps 20 GB of the PC's disk for this."),
        Line("⌨", "Mark clips with the keyboard on the PC: in VB Desk's player, I and O set the start and end, S saves the clip, and ? shows every key. The clips are saved on the phone."),
        Line("✨", "Suggested clips: new videos are looked through overnight while the phone charges, and the best parts wait in ✨ Suggested to keep or reject. It starts once you've rated 5 clips. Private videos are only looked at if you turn that on in the private area (🌙 above)."),
        Line("📺", "Your phone is the TV's remote: with VB TV open on the TV, pick videos or clips, then 📺 Play on TV. Pause, skip, jump and 1 to 4 tiles, all from the phone."),
        Line("⬆", "Update from an APK file: Settings → ⬆ Update from an APK file. On a Samsung phone, turn off Auto Blocker first (Settings > Security and privacy > Auto Blocker), install, then turn it back on. VB Player reminds you."),
        Line("⏱", "Clips and timelines save again. When a phone listed a video as shorter than it really plays, VB Player refused clips past that length and said the part ends after the end of the video, and one old timeline like that could stop every save. Now the clip's own end counts as the video's length, and when you save a video file, a part that runs past the real end of the file simply ends there. If a red \"Saved data needs attention\" note was showing, what was saved before it appeared comes back with this update."),
        Line("🔐", "Your private area on the PC and the TV: type your PIN in VB Desk or VB TV, then tap Allow on your phone. Your decoy PIN opens an empty-looking area there too. It locks by itself after your lock time with nothing playing, after 2 hours at most, when you lock on the phone, or when the phone goes off the Wi-Fi. Nothing private is saved on the PC or TV."),
        Line("✂", "The clip tools open straight on marking: A, B and ★ Save clip are all in view, with the strip of pictures under them. ✂ Mark, ▤ Saved and 🧩 Build are at the bottom, and the top is one small row. The compact bar, and setting where a video really starts and ends (✂ Trim the video or keep its Main part), are in the clip tools' ⋮; it no longer asks by itself."),
        Line("📺", "Watch on a TV: Settings → 🖥 Desktop access lets VB TV on a Fire TV or Android TV (and soon the VB Desk app on a PC) stream your public videos and clips over home Wi-Fi. Off until you turn it on; pairing takes a one-time code; private ones only after you unlock them (🔐 above)."),
        Line("☁", "Nothing of VB Player's goes into Google's cloud backup any more. Keep your own backups with 💾 Save a backup."),
        Line("💾", "Save a backup works again: a timeline whose video was recorded as shorter than its parts no longer stops it (or the phone's own saving). It asks to unlock the private area so its records go in, reads the file back to check it, and says what it holds and what it leaves out."),
        Line("🔎", "Found: everything the scene finder found in every video looked through, in one list (Clips → 🔎 Found). Close-ups of the groin or hips, or the action, the newest videos or the longest first. Tap one to play it round and round."),
        Line("▶", "Play these in a row: the close-ups (or the action) shown, one after another, as an edit to check and save as a video. 🏷 Save these as clips keeps them as clips."),
        Line("👍", "More like this / Less like this on each one teaches what you like, like stars on a clip. One turned down with 👎 is left out of ✂ Keep the action and of saved close-ups, and skipped while watching with 🧠 skipping on. Not in the private area."),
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
