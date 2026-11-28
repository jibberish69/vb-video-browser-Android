# VB Player

A video player for Android phones, built around the parts of **Video Browser** that work best on a phone: up to 12 videos at once, zoom on each video separately, double-tap the sides to jump, controls that get out of the way, and A–B clips with a clip wall.

It plays the videos **stored on the phone**, so it works away from home and without the PC. It also opens links from **Video Browser on the PC** (its "↗ Play in another app" button) while the phone is on the home Wi-Fi.

- Package: `app.videobrowser.player` (installs next to the Video Browser app, `app.videobrowser.home`)
- Android 8.0 (API 26) and newer
- Kotlin, AndroidX Media3 ExoPlayer 1.5.1, no other player libraries

## Install on the phone

1. Copy `VB Player 1.0.apk` to the phone (Google Drive, a USB cable, or download it).
2. Open it. Android asks to allow installing from that app (Files, Drive or Chrome) the first time; allow it.
3. Open VB Player and allow access to videos. On Android 14 you can pick "Allow all" or only some videos.

## What it does

**Library**
- Every video on the phone as picture tiles: length, resolution, size, date, a red bar showing where you stopped, ✂ clip count and ♥.
- Lists: All videos, ♥ Favorites, 🔒 Private, 🕘 Recently watched, 🔥 Most viewed, and one chip per folder.
- **Tabs along the bottom: Videos, Clips, Edits.** Videos is home, so Back from Clips or Edits returns to it. (The private area's own lists have no tabs.)
- Search, sort (newest, oldest, name, largest, smallest, longest, shortest, most viewed, shuffle) and three tile sizes.
- **🗂 Sections** (the sort button): by date (Today, Yesterday, This week, This month, then each month by name) or by folder (links from the PC together), each headed with how many videos it has; inside a section the sort holds. Not on Recently watched or Most viewed, which keep the order watched. **☰ List**: a compact list, a small picture with the name and details beside it (▦ goes back to pictures).
- **👆 Flip through a video from its tile**: drag a finger sideways across a video's picture; where along the picture is where in the video (in sixtieths), with the time at the top. Pictures come from one reader kept open for the drag, the newest asked for first, the last few kept. Letting go puts the thumbnail back; a tap, a long press and scrolling work as before. (Not for links from the PC.)
- **🎨 Look** (⚙ Settings): Dark, Light or True black (OLED: black is off), an accent colour (red, blue, green, purple, orange, pink) and Normal, Large or Larger text (on top of the phone's own size). Screens already open take the new look when they come back. The player stays dark in every theme.
- ⋮ menu: Open a file, Open a link, Video Browser on your PC, ⚙ Settings, ❓ Help and tutorials.

**Player**
- Picks up where you left off (Settings can turn this off). Near the end counts as finished.
- Tap the video to pause or play. The controls drop away after 3 seconds (2, 3, 5 or 8 in Settings) and the videos **grow to fill their tiles** (up to 40 % bigger, cropping a little off the edges; a single video only when that fills the screen, as when held sideways). A tap brings the controls back and the pictures shrink back smoothly. Settings can turn the growing off.
- **Double-tap the right or left third** to jump ahead or back (off, 5, 10, 15, 30 s or 1 min in Settings). Keep tapping the same side to add more; a bubble shows the total ("+30 s").
- **Pinch to zoom** (up to 8×), drag to move around, double-tap the middle for 2.5× or back. Each video zooms on its own.
- **Drag a cut-off picture** to see the rest of it, without zooming in: when Fill crops it, or it has grown while the controls are away, a drag along the way it's cut off (sideways when its sides are, up and down when its top and bottom are) moves it, as far as its edges. With the controls away, dragging leaves them away (they would shrink the picture back); a tap, a hold or a swipe brings them back. Drags the other way keep their swipes (seek, brightness, volume). Where you moved it is kept when the controls come and go.
- Speed 0.25× to 2×, Fill (crop edges, no black bars), rotation lock, favorite ♥.

- **⋯ opens a grouped panel** over the video instead of one long list: ✂ Clips and edits, ▶ Playback, 🖼 Picture, ▦ Videos on screen, ↗ Share and more, ❓ Help. The group names along the top jump to a group, and each row shows how it's set now (Speed 1.5×, Subtitles On, Sleep timer 12 min left). It is part of the player's own window, so the private area's screenshot block covers it. Two columns when the phone is held sideways.
- **When a video or clip ends, it plays again** (⚙ Settings → Playback → "When a video or clip ends": Play it again, or Stop). A clip keeps going round until you stop it; with Stop, it plays its "Plays N×" and stops at B.

**Up to 12 videos at once**
- In the library, long-press a tile, tap up to eleven more, then ▦ Play (🔒 Hide sits beside it). Or tap ＋ in the player: tap one video in the list to add it, or long-press to pick several, then ＋ Add N (as many as there's room for). With 12 playing, a new one replaces the last. ＋ stays on the first video even when the tiles are small, and with several videos ⋯ starts with ▦ Videos on screen (add, move, only this, close).
- On a clip wall, ＋ adds the videos picked (each loops its clips, or plays whole if it has none); ⋯ → Add a tile with another clip adds one more clip tile.
- Sideways: two side by side, three across, four in a **2×2 grid**.
- **Five to twelve** make the grid that gives each picture the most room (sideways 3+2, 3×3, 4×3; upright two across), a short last row centred. Small tiles show compact controls (sound and ⋯).
- How many really play at once depends on the phone: each video needs a decoder; when the hardware ones run out VB Player falls back to software ones (slower), and a tile that still can't start says so. All the videos share one read-ahead budget (40 % of the memory Android gives VB Player, split between them; each may keep 3 s ready past its share, up to twice it), and all of them together never hold more than half of VB Player's memory. That ceiling is what stops the crash when a second big video was added: when the phone can't decode them all as fast as they play, what's been read piles up while the sound plays on, and without it reading never stopped (reproduced on the emulator with two 1080p 60 Mbit/s videos, four at once). VB Player also asks Android for its larger memory allowance for video apps.
- Upright: two share the screen at a divider you can drag (double-tap it to even them); **three or four stack in rows**, each the full width. ⋯ → "Show as a 2×2 grid" switches four to 2×2 while upright (and back).
- Each video zooms, jumps (⏪ ⏩ beside play when the tile is wide enough, or double-tap its sides), pauses, and changes speed on its own.
- One video plays sound at a time: tap the speaker on the one you want to hear.
- moves a video one place, keeps only that one, ✕ closes it. Buttons that don't fit a small tile are in ⋯.

**Gestures and controls**
- Double-tap the left side to jump back and the right side to jump ahead (each amount set separately in ⚙ Settings, 3 s to 90 s or off); keep tapping to add up. The −/+ and ⏪ ⏩ buttons use the same amounts.
- Swipe sideways to move back or ahead (across the whole width moves the whole of a short video, at most 2 minutes), up/down on the right half for volume, on the left half for brightness. On a picture cut off that way (or zoomed in), the drag moves the picture instead. Touch and hold plays fast (1.5× to 4×, or off) until you let go. Double-tap the middle: zoom, play/pause, or nothing. Pinch zoom up to 4×, 8× or 16×.
- ⋯ in the player: speed (0.25× to 3×), 🌙 sleep timer, 📊 playback stats (decoder in use, hardware or software, picture size, frame rate, bit rate, dropped frames), 📺 show on a TV (Android's Cast screen, for a Chromecast or a TV with Google Cast / Android TV), ↗ share or save (the share sheet, e.g. Save to Drive).

**Watching**
- **💬 Subtitles** (⋯): off, the video's own subtitle tracks, or a subtitle file from the phone (SubRip .srt, WebVTT .vtt, SubStation .ssa/.ass, in UTF-8, UTF-16 or the older Windows encoding). Files are shown by VB Player at the video's time plus a shift, so **⏱ Timing** can move them earlier or later (±0.1 s, ±1 s). The choice and the shift are remembered per video, and follow clips loops, edits and the clip wall. Subtitles sit on the picture, sized from it (never below 13 sp), and move up only as far as needed to clear the controls. ⚙ Settings: size, look (outlined white, white on a dark box, outlined yellow, or Android's caption settings), and subtitles or sound in the phone's language.
- **🔈 Sound track** (⋯) when a video has several: language, channels and codec.
- **🔊 Volume boost** (⋯): 125 % to 200 % (+6 dB) with Android's loudness effect on that video's sound. ⚙ Gestures can let the volume swipe carry on past the phone's top volume into the boost.
- **🖼 Picture** (⋯): the shape (as filmed, 16:9, 4:3, 21:9, 1:1, or stretched over the tile), a quarter turn clockwise at a time, and mirroring. Remembered per video; zoom, subtitles, saved frames and saved edits all follow it.
- **📷 Save this frame** (⋯): the video's own frame at full size, as a JPEG in Pictures/VB Player named after the video and the time; zoomed in, **Save what's showing** keeps that part. Not in the private area.
- **🧒 Kids' lock** (⋯): the videos play on, but touches and Back are ignored; hold 🔒 at the top for 1.5 seconds to unlock. ⚙ Screen can add Android's screen pinning (no Home or Recents until unpinned).
- **🎧 Keep playing the sound when you leave** (⚙ Playback, off by default): leaving the player, the video with sound plays on, sound only (its picture isn't decoded), and the others pause. A media session gives it controls in the notification, on the lock screen and on headphones and Bluetooth; tapping the notification goes back to the player. Never for the private area (the controls would show the video's name).

**⚙ Settings**
- The group names along the top jump to a group; **Search settings** shows only the settings with your words; **Reset settings to defaults** (at the bottom) puts gestures, playback, subtitles, screen and clips back as VB Player came, leaving privacy, the private area and everything saved alone.
- Gestures (above); playback: resume, start muted, start speed, play again or stop at the end (videos and clips), precise or quick jumps, picture-in-picture when leaving the app, video decoding (automatic, hardware only, software first); screen: controls timeout, rotation (turns with the phone, follows the video, always sideways or upright), time left, grow and fill, 2×2; clips: Quick clip length, clip wall repeat; privacy: don't keep watch history, block screenshots everywhere, allow screenshots in the private area (off unless turned on), and the private area.

**❓ Help, tips and tutorials**
- **👋 Welcome cards** the first time VB Player opens: five cards to swipe through (or skip), with a drawing of where to touch a video.
- **❓ Help** (⋮ in the library, ⋯ in the player, ⚙ Settings): a short page per topic with a search box. A "?" on a screen (clip tools, edit tools, Edits, the private area) opens that screen's page.
- **💡 What the buttons do**: tap **?** on a screen (library, private area, clip tools, edit tools; in the player next to ♡ on the first video, or ⋯ → 💡 What the buttons do) for a ring around each button with a sentence about it. Tips don't pop up by themselves unless ⚙ Settings → Help and tips → Show tips by themselves is on (then once per screen).
- **✨ What's new**: once after each update, a short card of what changed ("Show me the buttons" runs the library's tips). Also in ⚙ Settings → Help and tips. A new install gets the welcome cards instead.
- **👆 Practice the gestures** (Help, the last welcome card, or ⋯ → Help in the player): VB Player's own short practice video with a card that asks for one gesture at a time (tap, double-tap each side, the three swipes, hold, pinch, drag, back to the whole picture) and ticks each off when you do it. Gestures turned off in Settings are left out. The practice video leaves nothing in your history.
- **👣 Show me how** (Help): step-by-step walkthroughs that ring the next button to press and move on by themselves when it's done, across screens: save a clip, cut out a boring part, start a clip wall, hide a video, add subtitles from a file. Skip a step or stop at any time.
- Long-press any button to see its name.

**Clips (✂)**
- **Two tabs**: ✂ Mark a clip (below) and **▤ Saved clips**: every clip of the video, each with a short timeline of its own stretch (a tenth of it either side, lightly shaded) showing that clip's own frames (exact frames for short clips, not the nearest key frame), A and B to drag to fine-tune it (the video above jumps to the exact frame; let go and it's saved, and the timeline follows the clip as it is now), ▶, 🔁, ★ and ⋯. Pictures already made show at once when the list is redrawn, and the timelines on screen get theirs first. Editing a clip (⋯ → 🎬 Edit this clip) shows it the same way, following it as it's trimmed. The panel takes a bit more of the screen on that tab so several clips show at once; the rest scroll.
- **🎞 The strip**: the video's pictures in a row, with A and B as handles to drag (the picture follows, paused on the exact frame when you let go). A tap on the strip goes there; saved clips show as marks under it; 🔍 closes up on the clip for fine changes. The pictures are made on the phone in the background and kept in memory only.
- Set A and B (or ⚡ Quick: A now, B five seconds later), nudge them by ±1 s or ±0.1 s (the picture jumps to the exact frame), 🔁 Loop A–B to repeat that part until you stop it, then ★ Save clip with stars, a repeat count and the current zoom. Save as many as you like (A–B, C–D, ...): they're your bookmarks for that video, kept on the phone.
- Each saved clip: ▶ play (its repeat count), 🔁 loop, ★ stars, and ⋯ (trim by loading A and B, turn off, use the current zoom, delete).
- A saved clip's ⋯ → **⬇ Save this clip as a video file** makes just that clip into an MP4.
- A saved clip's ⋯ → **🎬 Edit this clip** opens just that clip in the edit tools (the strip close up on it): trim it, ✂ Cut A–B out of it, **▣ Keep A–B** only, or **★ As a clip** to split a smaller clip off it (saved with the video's clips); ⬇ Save as a video makes it a file of its own. For a 20-minute video whose first 4 minutes are a clip: edit that clip, then cut or split it further.
- **▤ Pick a clip to play**: tap **✂ N** on a video's picture in the library (or the selection's ⋯, or ⋯ in the player) for a list of its clips; the clips playlist starts at the one picked and goes round them all. "The whole video" is there too.
- **⬇ Save the clips as a video file**: every saved clip of a video, one after another (each once, with its zoom), made into a new MP4 like an edit: ⬇ Save as a video in the clip tools, ⋯ → ⬇ Save these clips as a video file while clips loop, or ⬇ Save as one video in the Clips tab (the clips shown, stars and search applied, in play-in-order order). It's kept in 🎬 Edits too, once Save is pressed; private clips make a private file.
- **🔁 Loop all saved clips** (in ✂, the player's ⋯, a clip's ⋯ in the Clips tab, or long-press videos in the library → ⋯ → 🔁 Loop their clips): plays the video's clips in time order (each as many times as its "Plays N×"), then starts again at the first, until you tap ✕ on the loop or ⋯ → ▶ Play normally. Each clip keeps its saved zoom. The video remembers: next time it opens, it plays its clips again, until you play it normally. Clips that are turned off are left out.
- **⏬ Play next** (player ⋯): queue another video after this one. Each queued video plays its clips (or the whole video, if it has none), then the next; after the last, back to the first. ⏭ goes to the next clip.
- **the Clips tab**: every clip from every video, filtered by stars and search. Tap one to loop it at its saved zoom.
- **🏷 Clip tags**: a clip's ⋯ → 🏷 Tags… ticks tags already used or types new ones (commas between; tidied to lower case, # dropped). Each tag is a chip over the Clips tab (with how many clips have it): tap it to see only those. Search takes **#tag** for a whole tag (a plain word also matches inside tags), and the clip wall and ▶ in order follow the tag chosen. Tags are kept with the clips; private clips' tags stay with the private area.
- **Pick several clips**: long-press a clip in the Clips tab, then tap more (⋯ still has everything for one). The bar at the bottom: ★ stars for all of them, 🏷 tags (ticked: the tags all of them have; unticking one takes it off all of them; each keeps its own others), 🧩 add them to the end of a timeline in the order picked (or a new one, which opens), 🗑 delete them.
- **▦ Clip wall**: four tiles of your clips (⚙ Settings → Clips: 1, 2, 4, 6, 9 or 12; ＋ adds more), shuffled, avoiding videos already on screen. Each tile repeats its clip until you tap ⏭, which moves it on to another. To have the tiles move on by themselves when a clip ends, turn off ⋯ → Repeat each clip (or in ⚙ Settings). "▶ Play these in order" plays them one after another in one tile.
- **🔒 Show private clips** (Clips tab): after the PIN or a fingerprint, the private videos' clips show with the others (marked 🔒), play in the private player, and join the clip wall and play-in-order. No screenshots while they show; leaving VB Player locks them away again. (The button isn't there if ⚙ Settings hides the 🔒 Private button.)
- **✏ Type the times**: tap the A or B time in the clip tools to type both, like 2:48.8 or 1:02:03.5 (the picture goes to A). A saved clip's ⋯ → ✏ Edit start and end times (in the clip tools or the Clips tab) changes it in place, keeping its stars, zoom and plays; times that don't make sense are explained, not saved.

**🎬 Edits: cut out the boring parts**
- An edit plays parts of one or more videos one after another **as one video**: one seek bar and one time over the whole edit, swipes and jumps move along it, and it loops (or stops at the end, ⋯ → 🔁 Loop the edit). It plays straight from the videos: nothing is copied or re-encoded, the videos aren't changed, and edits take no space.
- **Make one** from the video playing: ⋯ → 🎬 Cut out boring parts. **1 · Trim** comes first: the video's pictures in a strip, with the edit's start and end as handles to drag (or [ Start here / End here ] at the place playing), and **⬇ Save as a video** right beside it. Then **2 · Cut out parts inside**: set **A** where a boring stretch starts and **B** where it ends (nudge them ±1 s or ±0.1 s to the exact frame), then **✂ Cut A–B**: it plays on right after the cut. Cut as many stretches as you like. **[ Start here** and **End here ]** trim the part playing (an intro, an ending). **↩ Undo** takes changes back one by one. The edit is saved at the first change, as “Name (edit)”.
- **Or** from a clips loop (⋯ → 🎬 Save this loop as an edit: exactly what it plays, with each clip's zoom), or a clip at a time from the Clips tab (⋯ → 🎬 Add to an edit).
- **Parts from several videos**: ⏬ Add a video (in the edit tools or ⋯) puts one at the end, as its clips or, if it has none, whole. Move parts earlier or later (↑ ↓), give each its own **speed** (0.25× to 4×) and **zoom** (zoom in, then ⋯ on the part → Keep the current zoom), or remove one.
- **the Edits tab** (library ⋮, or 🎬 Edits in the Clips tab): play, rename, copy, loop on or off, save as a video file, delete. Edits with a private video are private: they show only in the private area (⋮ → 🎬 Private edits) and don't play from outside it. Deleting a video takes its parts out of every edit.
- **⬇ Save as a video file** (an edit's ⋯ in the Edits tab, or the player's ⋯ while it plays): makes a new MP4 from the edit with the phone's own video encoder (Media3 Transformer): each part at its speed (the sound keeps its pitch) and with its zoom, all at one picture size (the first part's, fitted in the size chosen), H.264 video and AAC sound, which every phone, TV and Google Drive plays. The dialog asks the **picture size** (as filmed up to 4K, 1080p, 720p or 480p; never bigger than filmed) and **quality** (High, Standard or Smaller file: 0.15, 0.08 or 0.04 bits a pixel at 30 a second, asked of the encoder), shows about how big the file will be, and keeps the choice for next time. It runs in the background with a progress notification (Cancel there, or ⋯ → Stop in the Edits tab) and takes a few minutes. The file goes in the phone's **Movies/VB Player**, so it shows in the library and the gallery, and ↗ Share or save sends it to Drive.
- An edit with a private video is saved **privately**: inside VB Player only (not in the gallery, other apps or Google's cloud backup), shown in the private area under “Made in VB Player”. Its notification doesn't name it and stays off the lock screen. ↗ Share or save there copies it out when you choose. Uninstalling VB Player deletes these, like the rest of its private data.

**🔒 Private area**
- Open it with the **🔒 Private** button next to Favorites (PIN or fingerprint; the first tap sets up the PIN), by typing the PIN in the library's search box, or from Settings. Settings can hide the button so only the PIN in search opens it. With **fingerprint unlock** on, long-press the empty search box and touch the sensor (the PIN still works). Turning it on in Settings asks for the PIN first, because any fingerprint set up on the phone can then open the private area.
- **Find hidden videos** looks through the phone for videos other apps have hidden: files in folders whose names start with a dot, in folders with a `.nomedia` file, files whose names start with a dot, and videos renamed to another extension (recognised by their first bytes). It needs Android's "All files access", asked for only when you tap it; it only reads. Or add a specific folder with the system folder picker.
- **🔒 Hide → Move into the vault**: long-press videos in the library (tap more to pick several), then **🔒 Hide** on the bar at the bottom (also ⋯ → 🔒 Hide in VB Player). Videos from the phone's gallery move into VB Player's own storage (copied, checked, then removed from the gallery, with Android's OK for videos other apps made), so WhatsApp, Photos, the Files app and share sheets can't see them; their clips, edits and history stay with them. They leave the main library, Recent, Favorites, Clips and the clip wall, and show only in the private area under “Moved out of the gallery” (there, **🔓 Unhide** on the same bar puts them back in the gallery, in the folder they came from where Android allows, else Movies/VB Player). In the vault they live only in VB Player: uninstalling it or clearing its storage deletes them, and they stay out of Google's cloud backup. “Only hide in VB Player” keeps the old way (the file stays in the gallery). Clips made from private videos are private too. A player left open in the background, or brought back by Android after setting it aside, closes the videos hidden meanwhile (and the clip wall skips their clips); with nothing left, it closes.
- Private videos keep their own favorites, history and clips (✂ Private clips, private clip wall). Screenshots and the recent-apps preview are blocked, and leaving the app locks the area.
- Not possible: videos a hide app has encrypted, or keeps inside its own app storage. Android lets no other app read those.
- The PIN is stored only as a salted hash. Forgetting it means clearing VB Player's storage in Android settings (which also clears clips and history).

**Info and deleting**
- Long-press a video, then ⋯ → **ℹ️ Info**: full path, size, length, picture size and frame rate, video and sound codecs, bit rate, date, and your history with it. Also in the player's ⋯ menu.
- **🏠 Home shelves**: above the videos, ▶ Continue watching (started, not finished: the frame where you stopped, how far along, minutes left), ✂ Recent clips, 🧩 Timelines and edits (tap: play; hold: change it in the Timeline) and ♥ Favorites, each a row that scrolls sideways; they scroll away with the videos and show over All videos only. The private area has its own.
- **🎬 Find scenes** (clip tools, under the strip): looks through the video for where the picture changes (a small picture every half second, compared with the one before; where the change stands out, narrowed down to the exact frame), shows each change as a tick on the strip and lists the scenes: tap one to set A and B around it (the strip closes up on it), or ★ All as clips. In the background with progress and ⏹ Stop; remembered for the video until VB Player closes.
- **🎯 Precise scrubbing**: dragging the seek bar shows a picture of that moment above the finger, with the time; drag up off the bar and it moves at half, a quarter or a tenth the speed (said under the picture, the time to the hundredth). Paused, ◀| and |▶ step one frame back or ahead (hold: a second), across an edit's parts too.
- **⏱ Lock timer** (⚙ Settings → Private area): the private area stays open 1, 5 or 15 minutes after leaving VB Player (at once, as before, by default). Turning the screen off locks it at once whatever the timer, and so does 🔒 Lock.
- **🖼 Save as a GIF** (the same dialog, for clips and edits up to 15 s): a looping, silent GIF any app shows, 480, 360 or 240 pixels on its longer side (High, Standard, Smaller file) at about 14, 10 or 8 pictures a second. Each picture is taken from the video as VB Player shows it (zoom, shape, turn, mirror, speed, fades) and gets its own 256 colours. It goes in Pictures/VB Player; a private one stays in the private area's 📷 Pictures, where it moves. Follows in ⬇ Jobs like a video.
- **🔗 Play in sync** (player ⋯ → Playback, two to twelve whole videos): the tile last touched leads; every 0.2 s the others take its play or pause, its speed and its place, each kept as far apart as it was when sync began (**from the start**: all at 0). A drift up to 0.35 s is taken up by playing up to 8 % faster or slower; more, or any while paused, by jumping to the exact frame. It ends when it's turned off or fewer than two of its videos are left.
- **📉 Smart multi-video**: every 2 s the player adds up the pictures the videos' decoders dropped. Two looks in a row at 8 or more a second, with two or more videos playing, and it asks to ⏸ pause the ones not being watched (the one with sound, or the one touched last); ⚙ Settings → Playback → "When the phone can't keep up" can make it pause them by itself, or do nothing. Adding more videos than the phone's H.264 decoders take at once says so, once.
- **🧩 Timeline** tab: a sequence built from the saved clips. Tap a clip (below) to add it at the end, or hold it to add it 2, 3, 5 or 10 times; above, drag ≡ to put clips in any order, − / + for how many times each plays in a row, ✕ to take one out (the same clip side by side becomes one block, its plays added up). ▶ Play plays it (🔁 Loop on: round and round); ⬇ Save makes it a video file, followed in ⬇ Jobs. It's saved as it's built, as an edit whose parts repeat, so it's also in the Edits tab (an edit's ⋯ → 🧩 Change it in the Timeline opens it here). Tap its name to open another, start a new one, or delete it. **✂ Trim in place**: tap a clip in the timeline to drag its A and B on a strip of its pictures (every play of it there changes; ticked, the saved clip too). **🌗 Fade**: none, quick (0.4 s) or gentle (1 s) fades through black and quiet between clips, when it plays and in the saved video (picture and sound) or GIF. **The strip** at the top shows the whole timeline, each play as wide as it lasts; tap one to play from there.
- **🔒 Private mode**: once the private area is open, the tab bar shows there too (marked 🔒 Private mode, with Lock): Videos, Clips, Timeline, Edits and Jobs are the private area's own, and moving between them keeps it open. In private mode the Timeline is built from private clips only, and stays private. Lock closes every private screen and goes back to the main library; leaving VB Player locks it as before. The fingerprint prompt also takes face unlock, and a recognised face opens it at once (no Confirm tap).
- **⬇ Jobs** tab (beside Videos, Clips and Edits; it counts what's being saved): the clips or edit being saved as a video file now, with how far it is and about how long is left, the ones waiting their turn, and how recent ones went (saved, cancelled, or why not). **⏹ Cancel** stops the one being made (after asking) or takes a waiting one off the list; ⏹ Cancel all stops every one; ▶ Play opens a finished one. Private jobs show without their names there; 🔒 Private → ⋮ → ⬇ Private jobs shows them in full.
- **📷 Pictures from private videos**: a private video's ⋯ → 📷 Save this frame (kept private) keeps the picture in VB Player's own storage, out of the gallery and Google's cloud backup. 🔒 Private → ⋮ → 📷 Pictures shows them; swipe between them, 🗑 Delete, or ⬇ To the gallery to copy one out when you choose. (The phone's own screenshots in the private area are a separate setting: ⚙ Settings → Private area.)
- **✏ Rename** a video: long-press it, then ⋯ → ✏ Rename (or ✏ Rename in its Info, or the player's ⋯). The file itself is renamed, keeping its type (.mp4 and so on); its clips, edits, history and private mark stay with it. Android asks first for a video another app made. A video in the vault keeps the new name when it goes back to the gallery. Videos on the PC are renamed in Video Browser; ones another app hid, in that app.
- **✏ Name a clip**: its ⋯ → ✏ Rename (the clip tools' Saved clips, or the Clips tab). The name shows instead of its times (on the clip wall too), and the Clips tab's search finds it. Edits are renamed with ✏ in the edit tools or ⋯ → ✏ Rename in the Edits tab.
- ⋯ → **🗑 Delete from the phone** (library, private area, or the player's menu) deletes the file after asking, with its clips and history. For videos in the phone's library Android shows its own "allow" screen unless VB Player has All files access. Links from the PC are never deleted.

**Videos from the PC**
- In the Video Browser app, "↗ Play in another app" → VB Player. If VB Player isn't in that list (it depends on how Video Browser hands the link over, which hasn't been tried yet), use ⋮ → Open a link and paste a play link. The PC must be on and the phone on the home Wi-Fi; Video Browser's play links last 12 hours.
- Plain `http://` is allowed because Video Browser serves the home network without HTTPS.

**🔐 Private videos in Astra VB Player and Clip Cutter**
- In 🔒 Private, long-press a video, then ⋯ → **🔐 Open in Astra VB Player** or **✂ Open in Clip Cutter** (or ⋯ in the private player). Only these two apps, each checked by the certificate it's signed with; a build signed with another key is asked about once ("Trust this Clip Cutter?").
- The app gets a read-only link to that one video for 12 hours (`content://app.videobrowser.player.vault/…`, from a provider no other app can reach). No share sheet, no copy in the phone's storage, nothing in the media library. ⚙ Settings → Private area → ⏹ Stop sharing now ends every link at once.
- A trusted app hands results back with `app.videobrowser.player.action.SAVE_TO_VAULT`: VB Player copies the video into its own storage (🔒 Private → “Saved from other apps”), never the gallery. How the two apps receive, play and return videos while keeping them out of Android's sight: [docs/vault-sharing.md](docs/vault-sharing.md).
- Hidden videos still in the gallery (hidden before 2.5, with “Only hide in VB Player”, or when Android wasn't allowed to remove them) are counted in a notice at the top of the private area, with **🔒 Move into the vault**. Videos found by Find hidden videos, made in VB Player, or saved from other apps aren't in the gallery. A copy sent through WhatsApp or another app before hiding is that app's own: delete it there.

**If it closes by itself**
- VB Player keeps a report of the error inside the app (the phone, Android version, the part of VB Player and the last few steps, such as how many videos were showing). Addresses and file paths in the error are left out. The next time the library opens it offers **Share the report**, **Copy it** or **Delete it**, once. Nothing is sent unless it's shared.

## What it doesn't do (yet)

- It does **not** convert formats for playing. Whatever the phone's own decoders can't play (often WMV, some AVI) shows a clear message; use Video Browser, which converts on the PC. (Saving an edit as a video file needs the phone to decode its videos too.)
- Clips, favorites and history are kept **on the phone** in VB Player's own storage. They are not synced with Video Browser's clips on the PC. Uninstalling VB Player deletes them.
- Phones have a limited number of hardware video decoders. Twelve videos (or a few 4K ones) at once may be more than a phone can decode; VB Player tries software decoders next, and a tile that still can't start says so; close one or pick smaller files.

## Build

Needs JDK 17+ and the Android SDK (platform 35, build-tools 35).

```
./gradlew assembleRelease        # app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest      # unit tests + Robolectric screen tests
./gradlew lintDebug
```

**Signing.** The key is never in this repository. Release builds read a `keystore.properties` file (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) from the path in the `VBPLAYER_SIGNING` environment variable, or from `keystore.properties` next to `settings.gradle.kts` (git-ignored). Without one, release builds fall back to the debug key. Android only installs an update over an existing install when it is signed with the same key, so keep using the key that signed 1.0.

## Tests

- `LogicTest`: tile layouts (1 to 4, upright and sideways, divider), tap sides, side-tap jump totals, zoom (pinch keeps the point under the fingers, no empty edges, saved zoom round trip), clip wall order, an edit's timeline at its parts' speeds, cuts within and across parts, trims, export size, zoom crop and file names, formats.
- `StoreTest`: resume, clips, favorites, clearing history, the JSON file round trip, edits (saved, private when a video is, deleted videos leave them, moved videos are followed), each video's subtitles and picture look.
- `SubtitlesTest`: reading SubRip, WebVTT and SSA files in each encoding, telling them apart by what's inside, track names.
- `ScreensTest` (Robolectric): opens every screen with a stand-in media library, checks behaviour (sound on one tile, replacing the fourth video, side double-taps, clip wall picks four different videos, open-with links), and saves a picture of each screen to `app/build/screens/`.

Robolectric cannot decode video, so the screen pictures show a white box where the picture goes. Real playback has to be checked on a phone.

## Code map (`app/src/main/java/app/videobrowser/player/`)

| File | Role |
|---|---|
| `ui/MainActivity.kt` | Home: permissions, the library, the ⋮ menu (open a file or link, Video Browser, settings, help). |
| `ui/LibraryPanel.kt` | The library grid; also used over the player to add a video (pick mode). |
| `ui/ThumbLoader.kt` | Thumbnails from Android's media index; real frames for clips. |
| `ui/SettingsActivity.kt`, `ui/Help.kt` | ⚙ Settings (search, shortcuts, reset) and ❓ Help by topic. |
| `ui/Welcome.kt`, `ui/Coach.kt` | 👋 welcome cards; 💡 tips and 👣 walkthroughs (a ring around a named button, and a bubble). |
| `ui/NavBar.kt`, `player/MorePanel.kt`, `player/Practice.kt` | The library's tabs, the player's grouped ⋯ panel, and the 👆 gesture practice card. |
| `player/PlayerActivity.kt` | One to twelve tiles, adding and closing, sound, controls that drop away, audio focus, clip wall. |
| `player/VideoTile.kt` | One video: its ExoPlayer, zoom, gestures, controls, loops, resume. |
| `player/TileGrid.kt` | Lays out the tiles and the draggable divider without moving playing videos between parents. |
| `player/Logic.kt` | The plain math: layouts, tap sides, jump totals, zoom, clip wall order. |
| `clips/ClipPanel.kt`, `clips/ClipsActivity.kt` | ✂ clip tools in the player, and the Clips tab. |
| `edits/EditPanel.kt`, `edits/EditsActivity.kt` | 🎬 edit tools in the player (A–B cut, trims, parts, undo), and the Edits tab. |
| `player/Subtitles.kt` | 💬 Reading subtitle files with Media3's parsers (and their encodings), and naming sound and subtitle tracks. |
| `player/Frames.kt`, `player/KidsLock.kt`, `player/PlaybackService.kt` | 📷 Saving a frame; 🧒 the kids' lock; 🎧 the media playback service for sound in the background. |
| `edits/Exporter.kt`, `edits/ExportService.kt`, `edits/Exports.kt`, `edits/ExportStarter.kt`, `edits/VideoFiles.kt` | ⬇ Saving an edit as an MP4: the Transformer composition, the foreground service and its notifications, the queue, the permissions asked first, and where the file goes (Movies/VB Player, or private storage). |
| `data/` | `MediaRepo` (videos on the phone), `Store` (per-video JSON: resume, views, ♥, clips; and the edits), `Prefs` (settings), models. |
