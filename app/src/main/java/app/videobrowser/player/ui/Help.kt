package app.videobrowser.player.ui

import android.content.Context
import android.text.Html
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.text

/** The "❓ How to" guide: short, plain words. */
object Help {
    private const val GUIDE = """
<b>Playing</b><br>
• Tap a tile to play it. It picks up where you left off.<br>
• Tap the video to pause or play. The controls drop away after a few seconds and the videos grow to fill the screen; tap to bring the controls back.<br>
• <b>Double-tap the right side</b> to jump ahead, the <b>left side</b> to jump back. Keep tapping to jump further. Set each amount in ⚙ Settings.<br>
• <b>Swipe left or right</b> to move back or ahead, <b>up or down on the right</b> for volume, <b>on the left</b> for brightness.<br>
• <b>Touch and hold</b> to play fast (2×) until you let go.<br>
• <b>Pinch</b> to zoom into a video, drag to move around, double-tap the middle to zoom in or back out.<br>
• Part of the picture cut off (⤢ Fill, or grown while the controls are away)? <b>Drag it</b> to see the rest, no zooming needed: sideways when its sides are cut off, up or down when its top and bottom are. The controls stay away while you do.<br>
• Tap the time to switch between the length and the time left. ⋯ has the speed, a ⏾ sleep timer, 📊 playback stats, 📺 show on a TV and ↗ share or save (Google Drive and other apps).<br>
• ⋯ → <b>💬 Subtitles</b>: the video's own, or a subtitle file from the phone (.srt, .vtt, .ass). Out of step? <b>⏱ Timing</b> moves them earlier or later. ⋯ → <b>🔈 Sound track</b> picks another language when a video has several. Both are remembered for the video.<br>
• ⋯ → <b>🔊 Volume boost</b>: up to 200 % for quiet videos. ⚙ Settings can also let the volume swipe go on past the top.<br>
• ⋯ → <b>⬚ Picture</b>: force its shape (16:9, 4:3, 21:9, square, stretch), turn it a quarter at a time (for a video filmed sideways), or mirror it. Remembered for the video.<br>
• ⋯ → <b>📷 Save this frame</b> keeps the picture, full size, in Pictures/VB Player. Zoomed in, <b>Save what's showing</b> keeps just that part.<br>
• ⋯ → <b>🧒 Lock the screen</b> for kids: the video plays on, but touches and Back do nothing. Hold 🔒 at the top for a moment to unlock. ⚙ Settings can also pin the screen.<br>
• ⚙ Settings → <b>Keep playing the sound when you leave</b>: the video's sound plays on, with play, pause and skip in the notification, on the lock screen and on your headphones.<br>
• ⚙ Settings has every option: gestures and amounts, start speed, repeat, precise jumps, picture-in-picture, hardware or software decoding, screen rotation, privacy.<br><br>

<b>Up to four videos at once</b><br>
• In the library, <b>long-press</b> a tile, tap up to three more, then press <b>▦ Play together</b>.<br>
• Or, while a video plays, tap <b>＋</b> to add another. With four playing, a new one replaces the last.<br>
• Each video zooms, jumps (⏪ ⏩ or double-tap its sides), pauses and changes speed on its own. Only one plays sound: tap the speaker on the one you want to hear.<br>
• With two videos, drag the bar between them to give one more room. Double-tap the bar to even them up.<br>
• ⤢ Fill crops the edges so there are no black bars. ⇅ moves a video one place. ✕ closes it.<br>
• Upright, three or four videos stack in rows. Sideways, four make a 2×2 grid. For 2×2 while upright, use ⋯ → Show as a 2×2 grid.<br><br>

<b>Info and deleting</b><br>
• Long-press a video, then ⋯ → <b>ⓘ Info</b> for where it is, its size, length, picture, sound and bit rate. In the player: ⋯ → ⓘ Info.<br>
• ⋯ → <b>🗑 Delete from the phone</b> deletes the file (after asking), with its clips and history. Android may ask once more to allow it.<br><br>

<b>Clips</b><br>
• In the player tap <b>✂</b>. Set <b>A</b> where the clip starts and <b>B</b> where it ends (or ⟦⟧ Quick: A now, B five seconds later). Nudge them with −1 s, −0.1 s, +0.1 s, +1 s.<br>
• <b>🔁 Loop A–B</b> repeats that part until you tap ✕. <b>★ Save clip</b> keeps it, with your zoom, stars and repeat count. Save as many parts of a video as you like: A–B, C–D, and so on.<br>
• <b>🔁 Loop all saved clips</b> plays them in order, then starts again, until you tap ✕ on the loop. The video remembers this and opens that way next time; ⋯ → ▶ Play normally stops it.<br>
• <b>⏬ Play next</b> (⋯) queues another video after this one. Each plays its own clips (or the whole video if it has none), then the next, round and round. ⏭ goes to the next clip.<br>
• In the library, long-press videos, then ⋯ → <b>🔁 Loop their clips</b> to play them like that one after another.<br>
• <b>✂ My clips</b> (in the library) shows every clip. Tap one to loop it.<br>
• <b>▦ Clip wall</b> fills up to four tiles with your clips. Each tile repeats its clip until you tap ⏭. To have them move on by themselves, turn off ⋯ → Repeat each clip.<br><br>

<b>🎬 Edits: cut out the boring parts</b><br>
• In the player, ⋯ → <b>🎬 Cut out boring parts</b>. Set <b>A</b> where a boring stretch starts and <b>B</b> where it ends, then <b>✂ Cut A–B</b>. It plays on without that stretch, as one video. Cut as many as you like; <b>↶ Undo</b> takes a change back.<br>
• <b>⟦ Start here</b> and <b>End here ⟧</b> trim the part playing, such as an intro or an ending.<br>
• An edit can mix videos: <b>⏬ Add a video</b> puts one at the end (its clips, or all of it). Move parts with ↑ ↓, and give each one its own speed and zoom (zoom in, then ⋯ on the part → Keep the current zoom).<br>
• A clips loop can become an edit too: ⋯ → <b>🎬 Save this loop as an edit</b>. In My clips, ⋯ on a clip → 🎬 Add to an edit.<br>
• Edits save as you go, in <b>🎬 My edits</b> (⋮ in the library). They play straight from your videos, so they take no space and the videos stay as they are. One seek bar covers the whole edit.<br>
• <b>⬇ Save as a video file</b> (⋯ on an edit in My edits, or ⋯ in the player) makes a real MP4 of the edit, up to 1080p, in Movies/VB Player, to share, put on Google Drive or play on a TV. It runs in the background with a notification, and takes a few minutes.<br>
• Edits with private videos stay in the private area (⋮ → 🎬 Private edits), and their video files are kept privately inside VB Player.<br><br>

<b>🔒 Private area</b><br>
• Tap <b>🔒 Private</b> next to Favorites and give your PIN (or fingerprint). The first time, it asks you to choose a PIN. You can also type the PIN in the library's search box, and ⚙ Settings can hide the button. With fingerprint unlock on (⚙ Settings, after your PIN), long-press the empty search box and touch the sensor. Any fingerprint set up on the phone can then open it.<br>
• <b>Find hidden videos</b> looks through the phone for videos other apps have hidden (in hidden folders, or renamed). It needs “All files access”, and only reads your files.<br>
• To hide videos yourself, long-press them in the library, then ⋯ → 🔒 Hide in VB Player. They leave the main library, Recent, Favorites and My clips, and only show in the private area. ⋯ → 🔓 there brings them back. Clips you make from private videos stay private too.<br>
• No screenshots in the private area, and leaving the app locks it again.<br>
• Videos a hide app has encrypted, or keeps inside its own storage, can only be played by that app.<br><br>

<b>Videos from your PC</b><br>
• In Video Browser on your phone, use <b>↗ Play in another app</b> and choose VB Player. The PC must be on and you must be on the home Wi-Fi.<br>
• If VB Player isn't in that list, use ⋮ → <b>Open a link</b> and paste a play link from Video Browser.<br>
• Formats this phone can't play (often WMV) still need Video Browser, which converts them on the PC.<br>
"""

    fun show(context: Context) {
        val tv = context.text("", 15f, R.color.text).apply {
            text = Html.fromHtml(GUIDE.trimIndent(), Html.FROM_HTML_MODE_COMPACT)
            setPadding(dp(22), dp(12), dp(22), dp(8))
            setLineSpacing(0f, 1.15f)
        }
        AlertDialog.Builder(context)
            .setTitle("❓ How to")
            .setView(ScrollView(context).apply { addView(tv) })
            .setPositiveButton("Got it", null)
            .show()
    }
}
