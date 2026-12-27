# 🖥 VB Desk

The Windows app for VB Player: your phone's videos on a PC, a player, and a wall of 1 to 12 tiles
looping your clips, plus the phone's **private area** once you open it with your PIN and a tap on
the phone. The phone stays the only place your library lives; VB Desk talks to it over the home
Wi-Fi with pinned mutual TLS (the protocol and threat model are in
[`docs/DESK.md`](../docs/DESK.md), the plan in [`docs/DESK-PLAN.md`](../docs/DESK-PLAN.md)).

## On Windows

1. Install **VLC 3.x, 64-bit** from videolan.org (the usual installer). VB Desk plays through it;
   without it, VB Desk still opens and says VLC is missing.
2. Install a **JDK 17 or newer** (for example Temurin 17, 64-bit).
3. From the repository's root folder:

   ```
   ./gradlew -p desk run          # start VB Desk
   ./gradlew -p desk packageMsi   # build an installer in desk/build/compose/binaries/main/msi/
   ```

   (`gradlew.bat -p desk run` in a Windows command prompt.)

### Without building it

The `VB-Desk-1.5.0-windows.zip` build holds one jar with the Windows parts and
`Start VB Desk.bat` (from `desk/windows/`). Install VLC 3.x and Java 17 or newer (both 64-bit),
unzip, and double-click `Start VB Desk.bat`. The jar is built on any machine with
`./gradlew -p desk -Pvbdesk.windows packageUberJarForCurrentOS` (its file name says the build
machine's OS, but with `-Pvbdesk.windows` the parts inside are the Windows x64 ones).

## Pairing

On the phone: VB Player → Settings → 🖥 Desktop access → turn it on → 🤝 Pair a PC. It shows an
address, a code and its fingerprint. In VB Desk, type the address, check that the fingerprint
VB Desk shows is the one on the phone, then type the code. VB Desk's own fingerprint is shown too,
and the phone shows it once paired.

## What you can do in it

- **🎞 Videos**: search, filter (favorites, with clips, started, never played, length, tag), open a folder or a playlist, sort. Tick ☐ on several to play them
  one after another or **side by side** (up to 12), make them favorites, tag them, or put them in a playlist. A
  playlist's videos can be put in another order. In the private area, videos can be put in folders.
- **On the phone**: rename a video, delete it, move it into the vault, or put it back in the gallery. The phone asks
  there first, and nothing changes until you say yes (a rename may be made at once, where Android lets VB Player do it).
- **✂ Clips**: every clip of every video. Play one over and over in its video, name, tag, rate, turn off, save as a
  video, or delete it, one or many at once.
- **The player**: next and back through the list, speed, volume, full screen (F or F11), turn, mirror and shape for
  the picture (kept on the phone), the place you stopped at (kept on the phone too), 📷 save a picture (to Pictures\VB Desk; not in the private area), marking with the keyboard.
- **▦ Wall**: clips on up to 12 tiles, each with back, pause, next, 📌 stay on this clip, sound, ▤ pick a clip,
  ⤢ open it big and ✕ off the wall, for now or for good (then it is off the phone's wall too; the clip stays).
- **🎬 Saves**: clips, edits and side-by-side videos saved as new files, here or on the phone, and ▶ Play for an edit.
- **⋯**: ⚙ Settings, ❓ Help and keys, 😴 Stop everything in 15 to 90 minutes.

Changes go to the phone, which keeps everything; while it's away they wait here. Files, folders, playlist order,
kept pictures and places need VB Player 2 4.27.0 or newer on the phone; with an older one VB Desk says so. Not yet
possible from the PC: changing a timeline, and sending a PC's own videos to the phone.

## 🔒 The private area

The **🔒 Private** tab → **Unlock** shows a digit pad (click the digits or type them; it's not a
text field, and it's cleared when the window loses focus). Type the phone's PIN and press OK.
VB Desk then shows "Tap Allow on your phone" with a 60 s countdown and a Cancel button; the phone
shows "Open the private area?" and you tap **Allow** there (the phone must be unlocked). Both are
needed every time: the PIN alone or the tap alone opens nothing.

Once open, the private videos, their clips, playlists and folders show with the same grid,
player and wall (1 to 12 tiles) as the public ones. A decoy PIN opens the same empty private
area the phone shows for it, and VB Desk looks exactly the same either way: it can't tell, and
never tries.

It locks (everything private is wiped from memory, and the phone told) on:

- the 🔒 Lock button;
- no use for the phone's lock time (at least a minute; clicks, keys and private playback count),
  and after 2 hours whatever happens;
- Windows locked, a user switch, sleep, signing out or shutting down;
- closing VB Desk, forgetting the phone or changing its address;
- the phone locking it (its own lock, a PIN change, Desktop access stopped, ...), or the phone
  no longer answering.

While it's open, the window is kept out of screenshots, screen recording and screen sharing
(`WDA_EXCLUDEFROMCAPTURE`, on Windows 10 2004 and later; the window shows black in captures on
older Windows, and a banner says so if neither works). The window title is always "VB Desk".

Nothing private is ever written to the PC's disk: the private library, names and pictures stay in
one object in memory, the pictures' bytes are zeroed when it locks, and private videos reach
libVLC only through callbacks (never a link). The PIN is held in a char array that's zeroed as
soon as the request is made, and is never stored or logged. While it's open, VLC's own cover-art
cache can't be written (libVLC would otherwise save a video's embedded cover there), and the
Find box above the private videos reads keys itself instead of being a text field, so nothing
typed reaches an IME, text suggestions or the clipboard.

## ✂ Marking clips with the keyboard

Mark clips with the keyboard in the player (I, O, S, J/K/L, arrows; press ? for all keys). Changes are
saved to the phone, and wait on the PC while the phone can't be reached.

## 💾 Backups

The **💾 Backups** tab lists the phone's backups by date. On the phone, pick this PC in Settings → 💾
Backups to your PC, then leave VB Desk running (⋯ → Keep running in the tray): the backup is made at
night, while the phone charges on the home Wi-Fi. VB Desk keeps a fixed 20 GB in the backups folder from
the first backup on, so until private videos pass that, the folder's size doesn't show whether there is a private area. The folder can be
changed there; one that syncs to the internet (OneDrive, Dropbox, Google Drive, iCloud) is refused.
**Restore another phone's backups** is for a lost phone.

## What it keeps on the PC

In `%APPDATA%\VB Desk` (`~/.config/vbdesk` on a non-Windows development machine):

- `identity.p12`: this PC's key and certificate (EC P-256), with its password in
  `identity.pw.dpapi`, sealed by Windows DPAPI for your Windows user. If DPAPI can't be used,
  VB Desk says so and saves nothing, rather than saving the password unsealed.
- `phones.json.dpapi`: the paired phone's fingerprint, name and address, sealed the same way.

- `pending-ops.json.dpapi`: public clip changes the phone hasn't taken yet, sealed the same way; gone
  once they are sent.

The backups are in their own folder, `%LOCALAPPDATA%\VB Desk\Store\<phone>` unless you change it. The
newest public records (`backup\records\latest.json`) are plain there, video names included, so they open
without a key; everything private is encrypted with a key the PC never has.

Nothing else about any video is written to disk: the library, the names and the pictures stay in
memory. libVLC gets the phone's bytes through callbacks, never a link, runs without a media
library, recent list or log, and the window title never names a video. The JVM writes no crash
dump or hs_err file.

## Tests

```
./gradlew -p desk test
```

Plain JVM tests, headless (no window, no libVLC): pairing proofs against the DeskMath test
vectors, PhoneClient against a local mutual-TLS stand-in for the phone (including a phone with the
wrong fingerprint), the loopback links (token, Range passed through, refusals), the wall's queue,
and the identity and phone list on disk. For the private area: every `/v1/unlock` answer (real
and decoy PIN alike, wrong PIN, refused, no tap in time, no answer, too many tries), the PIN and
request body zeroed and never logged, the mirror wiped on `locked:true`, a 404, a Windows session
lock (a fake of Windows' messages), idle and quit, private videos unreadable after the lock, no
file written under the app's folder, the home folder or the temp folder, capture blocking (a fake
`SetWindowDisplayAffinity`), the session watch's rules and the PIN pad. CI runs them on Linux and Windows
(`.github/workflows/vb-desk.yml`).

This build is apart from the Android one: the root `settings.gradle.kts` doesn't include it. It
compiles a few of the phone's own plain files as they are (`data/Models.kt`, `player/Logic.kt`,
`util/Format.kt`, `net/HttpCore.kt`, `net/Bridge.kt`, `desk/core/*`), with two small stubs for
Android's `Parcelable` and `@Parcelize`.

## Still to check by hand

- On a real Windows PC: the private window black in a screenshot (Win+Shift+S) and in screen
  sharing, and the lock on Win+L, on sleep and on a user switch.

- libVLC's cover-art cache: play a private MP4 with an embedded cover (`yt-dlp
  --embed-thumbnail`, or one with artist and album tags) in the private player and on the
  private wall. While it plays, `%APPDATA%\vlc\art` must be an empty file (VLC's folder is
  `%APPDATA%\vlc\art.vbdesk-held` meanwhile), and after 🔒 Lock the folder must be back with
  nothing new in it. Do the same with an MKV with an attached picture.

- The M2 gate: CPU with 9 wall tiles on a real Windows PC. Starting it with the environment
  variable `VBDESK_VLC=links` plays through the loopback links instead of callbacks, to compare
  the two (with a system proxy set in Windows, check then that nothing reaches the proxy).

## Manual checks on Windows

These can't run headless on the Linux build host. Each desk lane adds its rows here when it lands
(the full list is in [`docs/ROADMAP-5.md`](../docs/ROADMAP-5.md) §14.9) and runs them on a real
Windows 10 or 11 PC before it is merged.

Videos kept only on the PC (📦 Only here):

- A video of over 4 GB moves here, plays on the phone with seeking, and comes back. Its file opens in Windows' own player.
- Pull the plug (or the USB drive) while one is moving, and right after it is said to be stored: it is whole, or still on the phone.
- Unplug the drive **while VB Desk runs**: within 10 minutes the tab says where the videos were last seen, and the phone says they can't be reached, not that they're lost. Plug it in, Look again: all there, and a new video still moves.
- Pull the drive out and put it back **within a few seconds**, while VB Desk runs and again while a video is moving: within 10 minutes (or after Look again) all videos are there, the next one moves, and no second folder was made.
- Start VB Desk with the folder on a write-protected drive: a video still plays on the phone.
- Put an older copy of the folder in its place: the newer videos aren't called missing, and no new ones come. Put the newer one back: all there.
- Give a video up on the phone while its drive is unplugged, then plug it in: it is there, and said to be here again.
- Give the drive another letter, then choose the folder in Backups, Change folder: all there.
- Rename a file in Explorer: it has its name back within 10 minutes. Delete one: said to be missing, on the phone too. Put it back from the Recycle Bin.
- Start VB Desk twice, with `Start VB Desk.bat` and from the Start menu, in every mix: there is one window, and it comes to the front, also when it was minimized or only in the tray. End VB Desk in Task Manager: it starts again at once.
- With Start with Windows on, sign in: one icon in the tray and no window. Starting VB Desk then opens that one's window.
- Show the file picks out the right one, also when the folder's name has spaces.
- Delete a video of over 20 GB from the PC on the phone: it goes, at the latest when the phone asks again.
- With a laptop: ask on the phone to delete one, close the lid at once, and open it the next day away from home: nothing is deleted there.
- Delete one from the phone while Windows' player has it open: it goes the next time the phone is reached.

| Check | Lane |
|---|---|
| The tray icon and its menu ("Open VB Desk", "Quit VB Desk"); closing with "Keep running in the tray" on hides to the tray, off quits | 1D |
| "Start with Windows" on and off: the `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` value `VB Desk`, a moved exe path rewritten, and a start with `--background` staying hidden | 1D |
| No Windows Firewall prompt (VB Desk opens no listening socket) | 1D |
| `GetBestRoute` and `GetIpNetTable` through JNA give the right gateway MAC | 1D |
| After a DHCP address change, the /24 sweep finds the phone and VB Desk moves to it | 1D |
| Nothing is sent on another network (away from home) | 1D |
| DPAPI sealing of the identity, `pending-ops.json.dpapi` and `home-network.json.dpapi` | 1D |
| A store folder under OneDrive is refused | 1D |
| Windows lock, sleep and session switch end the private scope; `SetWindowDisplayAffinity` blocks screenshots of private screens | 1E |
| Private playback in a minimized window stops counting as use; Ctrl+L locks the private area | 1E, Z1 |
| Change folder: one inside OneDrive (and Dropbox, Google Drive, iCloud where installed) is refused; a store folder that becomes synced later pauses backups at the next start and the next window | 2B |
| DPAPI sealing of `backup\index.bin.dpapi` (1 MiB), `phone.json.dpapi` and `adopted.json.dpapi`, and reading them after a restart | 2B |
| The filler reaches 80 files of 256 MiB (20 GiB); how long it takes, whether the PC stays usable, and that quitting halfway leaves no half segment | 2B |
| Explorer shows the same created and modified date on every `.seg` file | 2B |
| A real overnight backup with VB Desk in the tray; closing the window mid-segment, then the next window resuming | 2B |
| Change folder on the same disk moves everything, with no "file in use" error, right after a backup or while filler is being made; onto another disk it says the older backups stay | 2B |
| "Move these backups to this phone" renames the folder, and the merge works when the new phone already has one | 2B |
| A full disk shows the out-of-space message, and it clears once space is free | 2B |
| The folder picker and the dialogs look right and can be used from the keyboard | 2B |
| A second VB Desk using the same folder is told it's in use | 2B |
| Keyboard marking: every key of the ? table works with real key presses, also after clicking a button or the seek bar, and on a non-US layout (? , .) | 2C |
| ← steps back at once for about 30 frames at 1080p; past that it seeks and stays paused on the right frame; → goes on from there | 2C |
| I and O give the frame on screen: check against a video with a burnt-in frame counter, at 1×, 2× and 4×, after a seek and after a step (30, 60 and variable fps) | 2C |
| A paused seek and Shift+I / Shift+O show the new picture; a still scene and the last frame don't miscount | 2C |
| After the video ends: L plays again, ←, J and the seek bar still work, Enter loops when B is the end | 2C |
| A 4K HEVC file and one over 60 Mbps: the 2× cap, memory use (256 MB of frames), no stutter from keeping them | 2C |
| The filmstrip fills while the video plays without making it stall | 2C |
| Private marking: Ctrl+L sends what's queued; Windows lock, sleep and idle drop it with no message; unlocking again shows no old A/B or undo | 2C |
| `pending-ops.json.dpapi` holds unsent public changes across a crash and is gone once sent | 1D, 2C |
| A real phone with VB Player 2 4.27.0: rename, delete, move into the vault and back from the PC, with its screen off, on, locked and with VB Player open; "✕ Take it back" takes the phone's question away | 1.5 |
| The tabs (Videos, Clips, Wall, Private, Backups and the rest) fit at the smallest window size and at 150 % scaling | Z2 |
