package app.videobrowser.player.ui

import android.app.Activity
import android.content.Context
import android.text.Editable
import android.text.Html
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import app.videobrowser.player.R
import app.videobrowser.player.util.MATCH
import app.videobrowser.player.util.WRAP
import app.videobrowser.player.util.color
import app.videobrowser.player.util.dp
import app.videobrowser.player.util.lp
import app.videobrowser.player.util.named
import app.videobrowser.player.util.pill
import app.videobrowser.player.util.text

/**
 * ❓ Help: short pages by topic, with a search box, and the tutorials (the welcome cards, the
 * gesture practice, and the step-by-step walkthroughs). A "?" on a screen opens that screen's page.
 */
object Help {
    class Topic(val id: String, val glyph: String, val title: String, val body: String) {
        /** Its words without the markup, lower case, to search. */
        val words: String by lazy { (title + " " + body.replace(Regex("<[^>]+>"), " ")).lowercase() }
    }

    val topics = listOf(
        Topic("start", "🎞", "Getting started", """
• Tap a video to play it. It picks up where you left off.<br>
• The tabs at the bottom: <b>Videos</b>, <b>Clips</b> (the parts you saved), <b>Wall</b> (the clip wall and playlists), <b>Timeline</b>, <b>Edits</b> (videos with the boring parts cut out) and <b>Jobs</b>.<br>
• Above your videos: <b>▶ Continue watching</b> (from where you left off), <b>✂ Recent clips</b>, <b>🧩 Timelines and edits</b> (hold one to change it in the Timeline) and <b>♥ Favorites</b>. They scroll away with the videos.<br>
• Above the videos: search, sort, the size of the tiles, and <b>All videos</b>, <b>Favorites</b>, <b>Private</b>, <b>Recent</b> and your folders.<br>
• The sort button also has <b>🗂 Sections</b> (by date: Today, Yesterday, This week, then by month; or by folder) and <b>☰ List</b>, a compact list with a small picture and the details beside it. Sort by name, date, size (largest or smallest) or length (longest or shortest). Inside a folder, the order you choose is kept for that folder only; <b>↩ Same as All videos</b> undoes it.<br>
• <b>🔎</b> next to sort shows only some videos: by length (under 1 min to over 30 min), shape (wide, upright, square), quality (HD, Full HD, 4K) or how far watched (not started, started, seen). It's remembered; ✕ on the 🔎 chip shows them all again.<br>
• <b>🤏 Pinch the videos</b> with two fingers: spread them for bigger tiles, bring them together for smaller ones (1 to 4 across).<br>
• <b>👆 Drag a finger sideways across a video's picture</b> to flip through it without opening it: the time shows at the top; let go and the picture comes back.<br>
• <b>Long-press</b> a video to pick it, tap more to pick several, then <b>🔒 Hide</b>, <b>▦ Play</b> (together), or ⋯ for favorites, info and deleting.<br>
• <b>🙈 Hold a folder's chip</b> (WhatsApp, Downloads…) to leave it out of the library. Its videos stay on the phone; ⚙ Settings → Library shows it again.<br>
• ⋮ → <b>🧹 Find videos kept twice</b> finds the same video saved more than once (the same size and the same bytes). Each keeps its oldest copy (tap another to keep that one); 🗑 deletes the others, and their clips, marks and history move to the copy kept.<br>
• ⋮ → <b>📊 Watch stats</b>: time watched today, each of the last seven days and in all, the videos and folders you watch most, and what you've saved. The private area's videos are never counted there.<br>
• <b>🧩 On the home screen</b>: hold an empty spot → Widgets → VB Player → <b>Continue watching</b>. It shows the last three videos you stopped part way, with the time left; tap one to carry on. Private videos never show there.<br>
• <b>🏠 Hold VB Player's icon</b> on the home screen: ▶ Continue (the last video you stopped part way, never a private one), ▦ Clip wall and ✂ Clips. Drag one out to keep it on the home screen.<br>
• ⋮ has Open a file, Open a link, ⚙ Settings and this help.<br>
• When a video ends it plays again. ⚙ Settings → Playback can make it stop instead.
"""),
        Topic("gestures", "👆", "Gestures on the video", """
• <b>Tap</b> to pause or play. The controls drop away after a few seconds; a tap brings them back.<br>
• <b>Double-tap the right side</b> to jump ahead, the <b>left side</b> to jump back. Keep tapping to jump further.<br>
• <b>Swipe left or right</b> to move back or ahead.<br>
• <b>Swipe up or down on the right</b> for volume, <b>on the left</b> for brightness.<br>
• <b>Touch and hold</b> to play fast until you let go.<br>
• <b>Pinch</b> to zoom in, <b>drag</b> to move around, <b>double-tap the middle</b> to zoom in or back out.<br>
• <b>🎯 Auto-frame</b> (⋯, experimental): the picture fills the tile and follows faces and movement, about once a second. Pinching or moving the picture takes over. It follows the action in videos on the phone; a PC or network video just fills the tile.<br>
• <b>🎯 The seek bar</b>: drag it and a picture of that moment shows above your finger. Drag up off the bar to move slower (half, a quarter, a tenth as fast) for the exact moment. Paused, <b>◀|</b> and <b>|▶</b> step one frame back or ahead (hold: a second); the time shows to the hundredth.<br>
• ⚙ Settings → Gestures sets every amount, and turns any of them off.<br>
• <b>Practice the gestures</b> (below, under Tutorials) lets you try each one on a practice video.
"""),
        Topic("more", "⋯", "The ⋯ menu in the player", """
• <b>⋯</b> on a video opens everything else for it, in groups: <b>Clips and edits</b>, <b>Playback</b>, <b>Picture</b>, <b>Videos on screen</b>, <b>Share and more</b>.<br>
• The names along the top jump to a group. Each row shows how it's set now (Speed 1.5×, Subtitles On).<br>
• <b>📍 Mark this moment</b> (Clips and edits) drops a mark where the video is: marks show as yellow ticks on the bar. <b>📍 Marks</b> lists them: tap one to go there, ✕ deletes it, ⏮ and ⏭ go to the one before or after. <b>✨ Highlight reel</b> there makes a timeline of a few seconds around each mark.<br>
• Long-press any button in the player to see its name.
"""),
        Topic("picture", "🖼", "Zoom and picture", """
• <b>Pinch</b> to zoom into a video (each video zooms on its own), drag to move, and tap the zoom number to go back.<br>
• Part of the picture cut off (Fill is on, or it grew while the controls were away)? <b>Drag it</b> to see the rest, no zooming needed. The controls stay away while you do.<br>
• ⋯ → <b>Fill the tiles</b> crops the edges so there are no black bars.<br>
• ⋯ → <b>🖼 Shape, turn, mirror</b>: force the shape (16:9, 4:3, 21:9, square, stretch), turn it a quarter at a time (for a video filmed sideways), or mirror it. Remembered for the video.<br>
• ⋯ → <b>📷 Save this frame</b> keeps the picture, full size, in Pictures/VB Player. Zoomed in, <b>Save what's showing</b> keeps just that part.<br>
• ⋯ → <b>🔄 Lock the rotation</b> keeps the screen as it is when you turn the phone.
"""),
        Topic("sound", "💬", "Speed, subtitles and sound", """
• ⋯ → <b>⏱ Speed</b>: 0.25× to 3×.<br>
• ⋯ → <b>💬 Subtitles</b>: the video's own, or a subtitle file from the phone (.srt, .vtt, .ass). Out of step? <b>⏱ Timing</b> there moves them earlier or later.<br>
• ⋯ → <b>🔈 Sound track</b> picks another language when a video has several.<br>
• ⋯ → <b>🔊 Volume boost</b>: up to 200 % for quiet videos.<br>
• Subtitles, the sound track and the picture's shape are remembered for each video.<br>
• Videos start muted (⚙ Settings → Playback → Start videos muted). Only one video plays sound: tap the speaker on the one you want to hear.
"""),
        Topic("several", "▦", "Up to 12 videos at once", """
• In the library, <b>long-press</b> a video, tap more (or <b>☑ All</b>), then <b>▦ Play</b>. Up to 12 play side by side; with more picked, play the first 12 or all of them one after another. They stay picked until they have played.<br>
• Or, while a video plays, tap <b>＋</b> to add another, up to 12. With 12 playing, a new one replaces the last.<br>
• Each video zooms, jumps, pauses and changes speed on its own.<br>
• With two videos, drag the bar between them to give one more room. Double-tap the bar to even them up.<br>
• ⋯ → <b>Videos on screen</b>: move a video one place, show only this one, or close it.<br>
• <b>🔗 Play in sync</b> (⋯ → Playback, with two or more videos): play, pause, jump or change the speed of any one and the others follow, for several angles of the same moment or a before and after. <b>Play in sync from the start</b> starts them all at the beginning; <b>as they are now</b> keeps each where it is, so line them up first. The one you touched last leads.<br>
• <b>📉 When the phone can't keep up</b> (the videos stutter), VB Player offers to pause the ones you're not watching; ⚙ Settings → Playback can have it do that by itself, or never.<br>
• Upright, three or four videos stack in rows. Sideways, four make a 2×2 grid. For 2×2 while upright: ⋯ → Picture → Four videos as a 2×2 grid. Five or more make the grid that gives each picture the most room (3×3, 3×4, …).<br>
• <b>📱📱 Upright videos pair up</b>: with three or more videos, two upright (phone) videos share one place, side by side, instead of each sitting in a wide box with black sides. When one you add turns out upright, it moves next to an upright one that is on its own. It only happens when the pair shows more picture; ⚙ Settings → Two upright videos share a place turns it off.<br>
• How many play smoothly together depends on the phone: each video needs one of its video decoders, and after those run out VB Player uses slower software ones. A tile that can't start says so; close one, or pick smaller videos. Videos share the memory VB Player has for reading ahead, so more videos each read less far ahead.
"""),
        Topic("clips", "✂", "Clips: save the best parts", """
• In the player tap <b>✂</b>. Set <b>A</b> where the clip starts and <b>B</b> where it ends (or ⚡ Quick: A now, B a few seconds later). Nudge them with −1 s, −0.1 s, +0.1 s, +1 s.<br>
• <b>🔁 Loop A–B</b> repeats that part until you tap ✕. <b>★ Save clip</b> keeps it, with your zoom and stars.<br>
• Save as many parts of a video as you like: A–B, C–D, and so on.<br>
• <b>🎬 Find scenes</b> (under the strip): VB Player looks through the video for where the picture changes, marks each change on the strip, and lists the scenes. Tap a scene to set A and B around it, or <b>★ All as clips</b> to save every scene as a clip.<br>
• <b>✏ Type the times</b>: tap the A or B time in the clip tools to type both (like 2:48.8). For a saved clip, ⋯ → ✏ Edit start and end times (also in the Clips tab).<br>
• <b>✏ Name a clip</b>: its ⋯ → ✏ Rename (in the clip tools' Saved clips, or the Clips tab). The name shows instead of its times, and the Clips tab's search finds it.<br>
• A clip plays again when it ends, until you stop it (⚙ Settings → Playback can make it stop after its "Plays N×").<br>
• The <b>Clips</b> tab in the library shows every clip. Tap one to loop it.<br>
• <b>🏷 Categories</b>: tap 🏷 on a clip in the Clips tab (or its ⋯ → 🏷 Tags…). The ⚡ quick list comes first (bj, anal, missionary, doggy and more): one tap puts a category on, another takes it off, saved at once. Type a custom one and tap ➕ Add; it joins the quick list unless you untick that. <b>✎ Quick list</b> changes the list and its order (Defaults puts the starting list back). The categories show as chips over the Clips tab: tap one to see only its clips. Search finds <b>#doggy</b> too, and so does the clip wall<br>• <b>🏷 Sort clips</b> (Clips tab): the clips without a category play one at a time, a big button for each quick category. One tap sorts the clip and the next one plays. ⏭ Skip leaves it for later, ↩ Undo takes the last one back, ➕ Several gives it more than one or a new one, ✎ Buttons changes the list<br>
• <b>Right after saving</b> a clip in the player, the quick categories show under the clip tools: tap one to put it on the clip just saved<br>

• <b>Several at once</b>: long-press a clip in the Clips tab to pick it, then tap more. The bar at the bottom gives them all ★ stars, 🏷 tags, 🧩 a place at the end of a timeline (in the order picked), or 🗑 deletes them.
• The clip tools have three tabs, in a bar at the bottom (in landscape, beside the title). <b>✂ Mark</b>: A, B, ★ Save clip and the strip of pictures, all in view. <b>▤ Saved</b>: every clip of the video, each with a short timeline of its own pictures; drag its A or B to fine-tune it (the video above shows the exact frame, and the timeline follows the clip), ▶ plays it, ⋯ has more. <b>🧩 Build</b>: a timeline from the clips.<br>
• <b>⋮</b> in the clip tools: the <b>compact bar</b> (A, B, loop and Save in one row; ⤢ brings the full tools back), <b>where the video really starts and ends</b> (✂ Trim the video, or ✓ Clip only to keep it as the “Main part” clip; Skip goes back with A and B as they were) and the selection tools.<br>
• A video with clips shows <b>✂ N</b> on its picture in the library: tap it to pick one of its clips to play (the clips playlist goes on from there), all of them, or the whole video. In the player: ⋯ → <b>▤ Pick a clip to play</b>.<br>
• A saved clip's ⋯ → <b>🎬 Edit this clip</b> opens just that clip in the edit tools: trim it, <b>✂ Cut A–B</b> out of it, <b>▣ Keep A–B</b> only, or <b>★ As a clip</b> to split a smaller clip off it; <b>⬇ Save as a video</b> makes it a file of its own.<br>
"""),
        Topic("loops", "🔁", "Clip loops and the clip wall", """
• <b>🔁 Loop all saved clips</b> (in ✂, or ⋯ → Clips and edits) plays a video's clips in order, then starts again. The video remembers this and opens that way next time; ⋯ → ▶ Play normally stops it.<br>
• ⋯ → <b>⏬ Play next</b> queues another video after this one. Each plays its clips (or all of it, if it has none), round and round. ⏭ goes to the next clip.<br>
• <b>The queue</b>: in the library, long-press videos, then ⋯ → <b>⏭ Play next</b> (before the rest) or <b>➕ Add to the queue</b> (after them). When the video playing ends, the next one in the queue starts. In the player, ⋯ → <b>⏭ Up next</b> shows them, moves one up, takes one off or clears them all.<br>
• In the library, long-press videos, then ⋯ → <b>🔁 Loop their clips</b> to play them like that one after another.<br>
• <b>▦ Clip wall</b> (Clips tab) fills four tiles with your clips (⚙ Settings → Clips: from 1 to 12; ＋ adds more). Each tile repeats its clip until you tap ⏭; ⏮ goes back. More on it: ❓ The Wall tab.
"""),
        Topic("wall", "▦", "The Wall tab", """
• <b>▦ Wall</b> (the tab at the bottom) starts the clip wall: <b>🔀 Shuffled</b> or <b>▶ In order</b>, and <b>▦ N at once</b> sets how many clips play together (1 to 12).<br>
• <b>🏷 One category</b>: tap a category (bj, doggy, …) for a wall of only those clips.<br>
• <b>📱📱 Upright pairs</b> turns on or off two upright videos sharing one place side by side.<br>
• Each <b>📃 playlist</b> has <b>▦ Wall</b> (a wall of only its videos' clips), <b>⊞ Grid</b> (its videos side by side, up to 12), <b>▶</b> (one after another) and <b>🔀</b> (shuffled).<br>
• <b>✕ Take off the wall</b>: a tile's ⋯ → <b>Take this clip off the wall</b>, or <b>this whole video</b>; or ✕ in ⋯ → ▤ Pick a clip from the wall. The clips stay saved and still loop with their videos. <b>↩ Taken off the wall</b> here (or in a tile's ⋯) puts them back. On a playlist's wall, ➖ takes the video out of the playlist. ✕ on a tile only closes that tile.<br>
• A playlist's wall remembers how many tiles it had: the next time it starts with that many (the number shows on its ▦ Wall button).<br>
• <b>Clip by clip</b>: on a tile, <b>⏭</b> or a swipe to the left shows another clip; <b>⏮</b> or a swipe to the right goes back to the one before, as far as the tile has been (⚙ Settings can turn the swipes off). On a very small tile, ⏮ is in ⋯.<br>
• <b>▤ Pick a clip from the wall…</b> (a tile's ⋯): the list of the wall's clips, with a search over names and #tags. The one you tap plays in that tile. (When clips play in order, they go on from it.)<br>
• <b>🎞 Same video only</b> (a tile's ⋯, when its video has more clips): ⏮ and ⏭ step through that video's clips, in order, round and round.<br>
• <b>All tiles</b>: the strip under the tiles (it shows with the controls) has ⏮, ▶ or ⏸, and ⏭ for the whole wall. 📌 Pinned tiles keep their clip.<br>
• <b>⏱ Moving on</b>: the button at the end of that strip (also a tile's ⋯, and ⚙ Settings → Clips) sets when tiles change clips by themselves: never (🔁 each clip repeats), after 1, 2, 3 or 5 plays, or after 10, 20, 30 or 60 seconds. A paused or 📌 pinned tile stays.<br>
• <b>While the wall plays</b>, a tile's ⋯ also has <b>📌 Pin this tile</b> (it keeps its clip, round and round, while the others move on) and <b>🏷 Show a category or playlist…</b> (switch what the wall plays without leaving it; pinned tiles stay).<br>
• In 🔒 private mode, the Wall tab shows the private area's clips and playlists.
"""),
        Topic("playlists", "📃", "Playlists", """
• Long-press videos in the library, then ⋯ → <b>📃 Add to a playlist…</b>: pick one, or <b>＋ New playlist</b> and give it a name.<br>
• Each playlist has its own chip above your videos, next to Favorites. It shows its videos in its own order.<br>
• <b>▶ Play</b> plays them whole, one after another, in one tile, then starts again. <b>🔀 Shuffle</b> plays them in a random order. The chip on the video shows which one is playing; ✕ leaves the playlist and plays that video normally.<br>
• In a playlist, long-press videos, then ⋯ to <b>⬆ move them to the top</b>, <b>⬇ to the bottom</b> or <b>➖ take them out</b>. The ⋯ next to ▶ renames or deletes the playlist (its videos stay).<br>
• A playlist made in the private area, or with a private video in it, shows only there.
"""),
        Topic("timeline", "🧩", "Timeline: your clips in any order", """
• The <b>🧩 Timeline</b> tab builds a sequence from your saved clips. Tap a clip below to add it at the end (hold it to add it 2, 3, 5 or 10 times). Tap <b>▶</b> on its picture to watch it first, above the timeline; <b>➕ Add</b> there adds it.<br>
• Drag the <b>═</b> bar to give the clips below more room (it's kept), or tap <b>⤢</b> for nearly all of it and <b>⤡</b> to go back.<br>
• Above, each clip in the timeline: drag <b>≡</b> to move it, <b>−</b> / <b>+</b> for how many times it plays in a row, <b>✕</b> to take it out. The same clip twice in a row becomes one, played twice.<br>
• Tap a clip's picture in the timeline to watch just that clip; <b>✂ Trim</b> there trims it.<br>
• <b>✂ Trim</b>: tap a clip in the timeline to drag its A and B on a strip of its pictures. The video above shows the picture at the mark you drag; <b>−1s −0.1 +0.1 +1s</b> nudge A or B, <b>👁</b> shows its picture, and <b>▶ Play A–B</b> plays the result. Every play of it in this timeline changes; tick <b>Change the saved clip too</b> to change the clip itself.<br>
• <b>🌗 Fade</b>: none, quick or gentle fades through black (and quiet) between clips, when it plays and in the saved video or GIF.<br>
• The strip at the top is the whole timeline, each play as wide as it lasts: tap a part to play from there.<br>
• <b>▶ Play</b> plays it (🔁 Loop on: round and round); <b>⬇ Save</b> makes it a video file or a GIF (follow it in ⬇ Jobs).<br>
• It's saved as you build it, as an edit (so it's in the Edits tab too, and an edit's ⋯ → 🧩 Change it in the Timeline opens it here). Tap its name for another timeline, a new one, or to delete it.<br>
• In private mode it's built from the private area's clips, and stays private.
"""),
        Topic("edits", "🎬", "Edits: cut out the boring parts", """
• In the player, ⋯ → <b>🎬 Cut out boring parts</b>. <b>1 · Trim</b> first: drag the left handle on the strip of pictures to where the new video should start and the right one to where it should end (or play to the place and tap <b>[ Start here</b> or <b>End here ]</b>). <b>⬇ Save as a video</b> then makes a new video file of it.<br>
• <b>2 · Cut out parts inside</b>: set <b>A</b> where a boring stretch starts and <b>B</b> where it ends, then <b>✂ Cut A–B</b>. It plays on without that stretch, as one video. Cut as many as you like; <b>↩ Undo</b> brings the last one back.<br>
• An edit can mix videos: <b>⏬ Add a video</b> puts one at the end. Move parts with ↑ ↓, and give each one its own speed and zoom.<br>
• A clips loop can become an edit too: ⋯ → <b>🎬 Save this loop as an edit</b>.<br>
• Edits save as you go, in the <b>Edits</b> tab. They play straight from your videos, so they take no space and the videos stay as they are.
"""),
        Topic("export", "⬇", "Save an edit as a video file", """
• ⋯ on an edit in the Edits tab, or ⋯ → Clips and edits in the player: <b>⬇ Save the edit as a video file</b>.<br>
• It makes a real MP4 of the edit in Movies/VB Player, to share, put on Google Drive or play on a TV. <b>⚡ Same as source</b> is the default: the videos are copied as they are, so it's quick and looks exactly the same. Several parts each start at a keyframe of their video, up to about a second before the start you chose (the dialog says how much); pick another <b>quality</b> (High, Standard, Smaller file) and a <b>picture size</b> (as filmed, up to 4K; 1080p; 720p; 480p) for exact starts. A speed, zoom, turn or fade means it's made anew at the videos' own size and quality. The dialog says about how big the file will be.<br>
• <b>🖼 GIF</b>: a clip or edit up to 15 seconds can be saved as a GIF instead: a small, silent picture that loops, which any app shows. It goes in Pictures/VB Player (private ones in the private area's 📷 Pictures).<br>
• It runs in the background with a notification (Cancel is there) and takes a few minutes.<br>
• The <b>⬇ Jobs</b> tab shows the one being made (how far, about how long left), the ones waiting, and how recent ones went: <b>⏹ Cancel</b> any of them, or ▶ Play a finished one. <b>▶ Preview</b> on a waiting job plays its parts in turn right in its card (tap a part in its list to watch only that one). On a finished one, <b>✂ Mark parts to remove</b> opens it with the clip tools set to mark what goes: set A and B, tap ✂ Mark A–B to remove, repeat, then ✂ Apply. Marks are kept with the video, so you can stop and carry on later; <b>Marking:</b> switches back to marking clips. Private ones show there without their names; 🔒 Private → ⋮ → ⬇ Private jobs shows them in full.<br>
• Edits with private videos are saved privately, inside VB Player.
"""),
        Topic("private", "🔒", "Private area", """
• Tap <b>🔒 Private</b> next to Favorites and give your PIN (or fingerprint or face). The first time, you choose a PIN.<br>
• <b>⏱ Lock timer</b> (⚙ Settings → Private area): stay open for 1, 5 or 15 minutes after leaving VB Player, instead of locking at once. Turning the screen off still locks it at once.<br>
• <b>📴 Quick lock</b>: while the private area shows, turn the phone face down (or shake it, or either: ⚙ Settings → Private area) and it locks, closes and goes to the phone's home screen.<br>
• <b>🎭 Decoy PIN</b> (⚙ Settings → Private area): a second PIN that opens the private area looking empty, for when someone makes you open it. Nothing is changed or deleted; your real PIN or fingerprint opens it as it is.<br>
• <b>💾 Storage</b> (⋮): how much room the private area takes and how much is free on the phone, the videos biggest first (🗑 to delete one), and the same video kept twice, with <b>Delete the extra copies</b>.<br>
• <b>Private mode</b>: once it's open, the tabs at the bottom (Videos, Clips, Wall, Timeline, Edits, Jobs) are the private area's own, so you can go between them without unlocking again. <b>Lock</b> on the bar closes it and goes back to the main library; leaving VB Player locks it too. You can also type the PIN in the library's search box, and ⚙ Settings can hide the button.<br>
• To hide videos, long-press them in the library, then <b>🔒 Hide</b> → <b>Move into the vault</b>. Videos from the phone's gallery move into VB Player's own storage, so WhatsApp, Photos, the Files app and other apps can't see them (Android may ask you to allow removing them from the gallery). They leave the library, Recent, Favorites and Clips, and only show here, with their clips and history. <b>🔓 Unhide</b> here puts a video back in the gallery.<br>
• <b>🔍 WhatsApp or Messages still shows one?</b> No other app can open the vault's files, so it's another copy. ⋮ → <b>🔍 What can other apps see?</b> finds copies in the phone's gallery (another name, another folder, or a smaller version that looks the same) and takes them out. Copies online (Google Photos) and in chats have to be deleted there.<br>
• <b>☑ Many at once</b>: long-press one, tap more or <b>☑ All</b>, then <b>🔒 Hide</b>. Any that can't be moved stay where they were and stay picked, and VB Player says why. With too little room, it offers to move as many as fit.<br>
• <b>📂 Folders</b>: tap <b>＋ New folder</b> at the top of the private area. Pick videos, then <b>📂 Folder</b> puts them in one. Tap a folder to open it: <b>▶ Play</b>, <b>🔀 Shuffle</b>, and ⋯ to rename or delete it (its videos stay). <b>🗃 In no folder</b> shows what's left to sort. The sort button orders the videos, or shows them in sections by folder.<br>
• <b>🌙 Scene changes found overnight</b>: ⋮ → <b>✨ Suggested clips</b> has a switch, off until you turn it on. While the phone charges and isn't in use (locked too), VB Player looks through private videos, suggests parts to keep as clips, and marks the scene changes in their clip tools. It stays in VB Player's own storage and shows only in the private area.<br>
• <b>💾 Clip info in a file</b>: pick videos, then ⋯ → <b>Save clip info to a file</b>; ⋮ → <b>📥 Bring clip info back</b> adds it again. The file isn't locked: it has the videos' names, clip times, marks and tags.<br>
• In the vault, videos live only in VB Player: uninstalling VB Player or clearing its storage deletes them. Unhide the ones you want to keep first.<br>
• <b>⋮ → Find hidden videos</b> looks through the phone for videos other apps have hidden. It needs “All files access”; looking only reads your files. With it on, Android also no longer asks before VB Player deletes videos or takes them out of the gallery.<br>
• No screenshots in the private area (⚙ Settings → Private area can allow them), and leaving the app locks it again.<br>
• <b>📷 Save this frame</b> works in a private video too (its ⋯): the picture stays in VB Player, never the gallery. See them in ⋮ → <b>📷 Pictures</b>; one can be copied to the gallery from there if you choose.<br>
• A video you hide stops playing anywhere outside the private area.<br>
• Videos hidden before the vault, or with “Only hide in VB Player”, are still in the gallery: a notice here says how many, with <b>🔒 Move into the vault</b>. If the vault has the copies already and only the gallery's are left, it says <b>🔒 Take them out of the gallery</b> (also under ⋯ for videos you pick here): tap Allow when Android asks. Videos found by Find hidden videos, made in VB Player, or saved here from other apps aren't in the gallery.<br>
• A video you sent through WhatsApp (or another app) before hiding it has its own copy there: delete that one in that app.<br>
• <b>🔐 Open in Astra VB Player</b> or <b>✂ Open in Clip Cutter</b> (long-press a video here, then ⋯; or ⋯ in the player): only these apps, checked by their signing key, and only that video, for 12 hours. Nothing goes in the gallery or a share sheet. A clip cut there comes back here, under “Saved from other apps”. ⚙ Settings → Private area → Stop sharing now ends every link at once.<br>
• Videos a hide app has encrypted, or keeps inside its own storage, can only be played by that app.
"""),
        Topic("extras", "🧒", "Kids' lock, sleep timer, TV, background sound", """
• ⋯ → <b>🧒 Lock the screen</b>: the video plays on, but touches and Back do nothing. Hold 🔒 at the top for a moment to unlock. ⚙ Settings can also pin the screen.<br>
• ⋯ → <b>🌙 Sleep timer</b> pauses everything after a while.<br>
• ⋯ → <b>📺 Show on a TV</b> opens Android's Cast screen, for a Chromecast or a TV with Google Cast.<br>
• ⚙ Settings → <b>Keep playing the sound when you leave</b>: the sound plays on, with play and pause in the notification, on the lock screen and on your headphones.<br>
• ⋯ → <b>📊 Playback stats</b> shows the decoder, picture size, frame rate and dropped frames.
"""),
        Topic("files", "ℹ️", "Info, renaming, sharing and deleting", """
• ⋯ → <b>ℹ️ Info</b> (in the player, or after a long-press in the library): where the video is, its size, length, picture, sound and bit rate.<br>
• ⋯ → <b>✏ Rename</b> (or ✏ Rename in Info) renames the file, keeping its type. Its clips, edits and history stay with it. Android may ask once to allow it for a video another app made.<br>
• ⋯ → <b>↗ Share or save</b> sends the video to another app, such as Google Drive.<br>
• ⋯ → <b>🗑 Delete from the phone</b> deletes the file (after asking), with its clips and history. Android may ask once more to allow it.
"""),
        Topic("pc", "🖥", "Videos from your PC", """
• In Video Browser on your phone, use <b>↗ Play in another app</b> and choose VB Player. The PC must be on and you must be on the home Wi-Fi.<br>
• If VB Player isn't in that list, use ⋮ → <b>Open a link</b> in the library and paste a play link from Video Browser.<br>
• Formats this phone can't play (often WMV) still need Video Browser, which converts them on the PC.
"""),
        Topic("catalog", "🔎", "Find the action and close-ups", """
• In the player, ⋯ → <b>🔎 Find the action and close-ups</b> looks through the video: a picture every second or so, checked on this phone for bodies.<br>
• The first time, VB Player fetches the detector it uses (12 MB, once). No picture leaves the phone.<br>
• When it's done (and later, from ⋯ → <b>🔎 What's in this video</b>) you see how much is action, how much is breaks between, and the close-ups of the groin or hips it found.<br>
• <b>✂ Keep the action</b> makes an edit with the breaks taken out. Check it, then ⋯ → Save the edit as a video file.<br>
• <b>🎯 Keep only the close-ups</b> makes an edit of just the close-ups, the same way.<br>
• <b>⏭ Skip the breaks while watching</b>: videos that were looked through play straight through the action, jumping over breaks of 4 seconds or more. Seek back into a break and it plays; it's only skipped when playing runs into it.<br>
• <b>🏷 Save the close-ups as clips</b> saves each close-up as a clip in the categories <b>close-up</b> and <b>groin</b> or <b>hips</b>, so the Clips tab and the wall can show just those.<br>
• Once a video has been looked through, a band under its seek bar shows where things are: the action in orange, close-ups in pink, breaks left bare.<br>
• <b>On its own</b>: ⚙ Settings → Clips → <b>🔎 Look through new videos while charging</b> looks through new videos a few at a time while the phone charges, once the detector has been fetched. One you start by hand always goes first.<br>
• Several at once: in the library, long-press videos, then ⋯ → <b>🔎 Find the action and close-ups in these</b>. They're looked through one after another, then <b>🏷 Save all close-ups as clips</b> does every close-up found.<br>
• <b>🔎 Found</b> (Clips tab, or 🔎 See them when a look-through is done) lists what was found in every video looked through: close-ups of the groin or hips, or the action, the newest videos or the longest first. Tap one to play it round and round; <b>▶ Play these in a row</b> makes an edit of those shown to check and save; <b>🏷 Save these as clips</b> keeps them as clips.<br>
• <b>👍 More like this / 👎 Less like this</b> on one teaches 🧠 what you like, like stars on a clip. One turned down with 👎 is left out of ✂ Keep the action and of saved close-ups, and (with 🧠 Skip these while watching on) jumped over as its video plays. Tap it again to take it back. Not in the private area: nothing is learned there.<br>
• It looks at bodies, not at what's happening, so it can miss things or mark a break as action. Keep the action is an edit you can still change before saving.
"""),
        Topic("network", "📡", "Network videos (NAS, DLNA, shared folders)", """
• Library ⋯ → <b>📡 Network videos</b> plays videos from the home network, without copying them to the phone.<br>
• <b>📡 Media servers (DLNA)</b>: tap <b>🔎 Look for media servers</b>. A NAS, Plex, Jellyfin, Emby or Windows media sharing on the same Wi-Fi shows up; tap it, then its folders.<br>
• <b>🗂 Shared folders (SMB)</b>: tap <b>＋ Add a shared folder</b> and type its address, like <b>\\NAS\Videos</b> or <b>\\192.168.1.5\Films</b>, with the user name and password the NAS or PC uses (or tick Guest). The password stays locked on this phone. Long-press a folder to change or remove it.<br>
• Tap a video to play it; long-press several, then <b>▦ Play together</b> to watch them side by side.<br>
• Clips, marks and the clip wall work as for the phone's videos. The phone has to be on the same Wi-Fi to play them.<br>
• 🎯 Auto-frame and scene finding look at videos on the phone only; a network video just fills the tile.
"""),
        Topic("settings", "⚙", "Settings and tips", """
• ⚙ Settings (⋮ in the library) has every option. The names along the top jump to a group, and the search box finds a setting by its words.<br>
• <b>Reset settings to defaults</b> (at the bottom) puts the gestures, playback, subtitle, screen and clip settings back. Your videos, clips, edits and the private area stay as they are.<br>
• Tap <b>?</b> on any screen to see what its buttons do (in the player: next to ♡ on the first video, or ⋯ → 💡 What the buttons do). Tips don't show by themselves unless ⚙ Settings → Help and tips → <b>Show tips by themselves</b> is on.<br>
• After an update, <b>✨ What's new</b> shows once. It's also in ⚙ Settings → Help and tips.<br>
• <b>🎨 Look</b> (⚙ Settings): Dark, Light or True black (for OLED screens), six accent colours, and Large or Larger text. The player stays dark, so its controls show over the video.<br>
• If VB Player ever closes by itself, the next time the library opens it offers a <b>report</b> of what went wrong: <b>Share the report</b> or <b>Copy it</b> to send it to whoever helps you with VB Player. It says which phone and which part of VB Player, not which videos. Nothing is sent unless you share it.
"""),
    )

    fun topic(id: String): Topic? = topics.firstOrNull { it.id == id }

    /** The topics that have all of [query]'s words, the ones with them in the title first. */
    fun search(query: String): List<Topic> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return topics
        return topics.filter { t -> words.all { it in t.words } }
            .sortedByDescending { t -> words.count { it in t.title.lowercase() } }
    }

    /**
     * Opens help: all topics, or straight at [topicId] (a screen's "?"). [tutorials] off where
     * they can't start (the private area, where nothing leaves the screen).
     */
    fun show(context: Context, topicId: String? = null, tutorials: Boolean = true): AlertDialog {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(8)) }
        val search = EditText(context).apply {
            hint = "Search help"
            setSingleLine()
            textSize = 15f
            setTextColor(context.color(R.color.text))
            setHintTextColor(context.color(R.color.muted))
            setBackgroundColor(context.color(R.color.surface2))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("❓ Help")
            .setView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(search, lp(MATCH, WRAP).apply { setMargins(dp(16), dp(8), dp(16), dp(4)) })
                addView(ScrollView(context).apply { addView(box) }, lp(MATCH, 0, 1f))
            })
            .setPositiveButton("Close", null)
            .create()
        val activity = context as? Activity

        fun row(glyph: String, label: String, name: String, onClick: () -> Unit) = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            val out = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
            setBackgroundResource(out.resourceId)
            addView(context.text(glyph, 18f).apply { gravity = Gravity.CENTER }, lp(dp(36), WRAP))
            addView(context.text(label, 15f), lp(0, WRAP, 1f))
            contentDescription = label
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            named(name)
        }

        fun heading(t: String) = context.text(t, 14f, R.color.accent, bold = true).apply { setPadding(0, dp(12), 0, dp(2)) }

        lateinit var showList: (String) -> Unit
        fun showTopic(t: Topic) {
            box.removeAllViews()
            search.visibility = View.GONE
            box.addView(context.pill("← All topics") { search.visibility = View.VISIBLE; showList(search.text.toString()) }.named("help:back"), lp(WRAP, WRAP))
            box.addView(context.text("${t.glyph} ${t.title}", 17f, R.color.text, bold = true).apply { setPadding(0, dp(10), 0, dp(6)) })
            box.addView(context.text("", 15f).apply {
                text = Html.fromHtml(t.body.trim(), Html.FROM_HTML_MODE_COMPACT)
                setLineSpacing(0f, 1.15f)
            })
        }
        showList = { q ->
            box.removeAllViews()
            val found = search(q)
            if (q.isBlank() && tutorials && activity != null) {
                box.addView(heading("🎓 Tutorials"))
                box.addView(row("🎓", "How do I…? (step by step)", "help:howto") { dialog.dismiss(); Walkthroughs.chooser(activity) })
                box.addView(row("👋", "Welcome: what VB Player does", "help:welcome") { dialog.dismiss(); Welcome.show(activity) })
                box.addView(row("👆", "Practice the gestures", "help:practice") { dialog.dismiss(); Tutorials.practice(activity) })
                for (g in Walkthroughs.guides) {
                    box.addView(row("👣", "Show me how: ${g.title}", "help:guide:${g.id}") { dialog.dismiss(); Walkthroughs.start(activity, g.id) })
                }
                box.addView(heading("📖 Topics"))
            }
            for (t in found) box.addView(row(t.glyph, t.title, "help:${t.id}") { showTopic(t) })
            if (found.isEmpty()) box.addView(context.text("No help page has those words.", 14f, R.color.muted).apply { setPadding(0, dp(16), 0, 0) })
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = showList(s?.toString() ?: "")
        })
        val t = topicId?.let { topic(it) }
        if (t != null) showTopic(t) else showList("")
        dialog.show()
        return dialog
    }
}
