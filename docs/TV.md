# 📺 VB TV: watching on a Fire TV or Android TV

VB TV is a small viewer app for the TV. It is a **client of the phone**, the same way the Windows
app VB Desk is: it pairs with VB Player on your phone over the home Wi-Fi (docs/DESK.md) and
streams from it. The videos stay on the phone. The TV keeps no copy of them.

- Package `app.videobrowser.tv`, Gradle module `:tv`. It is a separate app from VB Player and
  never changes VB Player's package, version, signing or data.
- It runs on Fire OS 7 (Android 9) and Fire OS 8 (Android 11) and newer, and on any Android TV
  running Android 8 or later. It does **not** run on Fire OS 6 or older sticks (Android 7.1), which
  are below the app's minimum of Android 8.
- It has no Google Play Services, so it works on Fire TV.

## 1. Get the APK

Build it from the repository:

```
./gradlew :tv:assembleDebug
# → tv/build/outputs/apk/debug/tv-debug.apk
```

The APK sent to the owner (from 1.2.1) is `:tv:assembleRelease`, signed with VB Player 2's key, so
each one installs over the last. Earlier ones had a debug key that is gone: uninstall those first
(and pair again).

The debug APK is signed with this computer's debug key. A later update installs over it only
if it is signed with the same key, so keep building it on the same computer, or uninstall
VB TV first and pair again.

## 2. Put it on the Fire TV

### Turn on developer options (once)

1. On the Fire TV, go to **Settings → My Fire TV → About**. Select your device's name
   (for example *Fire TV Stick*) **7 times**, until it says you are a developer.
   (On older Fire OS, **Developer options** is already there.)
2. Go back to **Settings → My Fire TV → Developer options**:
   - **ADB debugging**: turn it **on** (only needed for way A below).
   - **Apps from Unknown Sources** (Fire OS 7 and older) or **Install unknown apps** (Fire OS 8):
     allow the app you will install with. That is *Downloader* for way B. Way A needs nothing here.
3. Note the TV's address: **Settings → My Fire TV → About → Network**, for example
   `192.168.1.40`.

### Way A: adb from your computer (recommended)

The APK goes straight from your computer to the TV over your own Wi-Fi. Nothing passes through
a website or a cloud service.

```
adb connect 192.168.1.40:5555      # the TV asks "Allow USB debugging?": choose Allow
adb install -r tv/build/outputs/apk/debug/tv-debug.apk
```

`-r` replaces an earlier VB TV and keeps its pairing. When you are done, you can turn
**ADB debugging** off again.

### Way B: the Downloader app

1. Install **Downloader** (by AFTVnews) from the Amazon Appstore on the TV.
2. Allow it under **Install unknown apps** (step 2 above).
3. Serve the APK from your own computer on the home network, for example
   `python3 -m http.server 8000` in the folder holding `tv-debug.apk`.
4. In Downloader, open `http://<your computer's address>:8000/tv-debug.apk` and choose Install.

Please don't upload the APK to a public file host just to get it onto the TV. Your own computer
on the home Wi-Fi is enough.

### On an Android TV (Google TV, Shield, and others)

Use way A (`adb connect`, after turning on **Developer options → USB/Network debugging**), or
copy the APK over and open it with a file manager once you have allowed *Install unknown apps*
for that file manager.

## 3. Pair the TV with the phone

1. **Phone:** VB Player → **Settings → Use on a PC** → turn it on → **Pair a PC**. The phone shows
   its address (like `192.168.1.20:39418`), a 10-character code and its fingerprint. The TV pairs
   through this same screen.
2. **TV:** open **VB TV** from *Your Apps & Channels* (it has its own banner on the home screen).
   Type the phone's address with the on-screen keyboard and choose **Connect**.
3. The TV shows **both fingerprints**: the phone's and the TV's own. Check that the phone's matches
   what the phone shows. If it doesn't, stop: something else on the network answered.
4. Type the code and choose **Pair**. The phone says *Paired with VB TV xxxx*.

The code lasts 3 minutes and allows 3 tries, and the phone needs to stay on the pairing screen.
Both sides check each other's proof (docs/DESK.md §5.2), so a device in the middle can't pair in
your place.

Both devices have to be on the **same home Wi-Fi**. VB TV only connects to private home-network
addresses (`10.x`, `172.16–31.x`, `192.168.x`), always over mutual TLS pinned to the phone's
fingerprint, and never through a proxy. It never reaches the internet.

## 4. Using it with the remote

| Screen | Keys |
|---|---|
| Home | Arrows move between the **Clips** row and the **Videos** grid. OK plays. |
| Player | OK or play/pause pauses and plays. Left and right step 10 s. Rewind and fast-forward jump 30 s. Back closes it. A clip loops, and a whole video closes at its end. |
| Wall | 1 to 4 tiles, each looping public clips. Up and down add or remove a tile. OK pauses them all. Left or right skips to the next clip. Only the first tile plays sound. |
| PIN pad | Arrows move between the keys and OK presses one. The remote's number keys type too, and its delete key deletes. Back leaves, or cancels while the TV waits for your phone. |
| 🔒 Private | The same Home, Player and Wall as above, over the private area. **🔒 Lock** or Back locks it. |

### Your phone as the remote

With VB TV open on the TV (Home shows *📱 Ready for your phone*), pick videos in VB Player's library, or
clips in Clips, and tap **📺 Play on TV**; in the phone's player it is in ⋯. Pick the TV, and for more
than one item *One after another* or *On the wall, side by side*. The phone then shows a remote: play and
pause, 10 s back and forward, previous and next, the seek bar, 1 to 4 tiles, and Stop. The TV's own
remote keeps working too. Up to 200 items play at once.

VB TV has to be on the screen: a phone can't switch the TV on or bring VB TV forward. Private videos play
only from the phone's open private area while the TV's private area is open too, and they stop when
either one locks.

**Why the Wall stops at 4 tiles:** a TV's video chip can rarely decode more than 2 to 4 videos at
once. Fire TV sticks often manage only 2 in HD. Past that, tiles stay black, so 4 is the cap. The
phone and the Windows app allow more.

Which formats play depends on the TV's own decoders. Most Fire TVs play H.264, and the 4K models
also play HEVC. Nothing is converted on the way. A video the TV can't decode shows a message.

## 5. Private videos

The private area opens on the TV the same way as on a PC (docs/DESK.md §8.8): with **the PIN
typed on the TV and a tap on your phone**. Neither one alone is enough.

1. On Home, choose **🔒 Private**. It is greyed out until the phone says it offers the private
   area; with an older VB Player it reads *🔒 Private (update VB Player)*.
2. Type the PIN on the pad with the remote (the arrows and OK, or the number keys), then **OK**.
   The pad is drawn by VB TV itself and is not a text field, so the TV's keyboard never sees the
   PIN and can't learn it. The digits are dots on the screen, and the TV forgets them as soon as
   they are sent, when you go back, and when the pad leaves the screen.
3. The TV shows **Tap Allow on your phone** with a 60 s countdown. Your phone shows *Open the
   private area? Asked by TV VB TV xxxx*. Unlock the phone and tap **Allow**. Back on the remote
   calls the request off.
4. The private area opens: the same Clips row, Videos grid, player and Wall (1 to 4 tiles) as
   the public library, with **🔒 Lock** in place of Forget phone.

The decoy PIN is answered exactly like the real one, the same prompt on the phone and the same
waits on the TV, and opens the same empty private area the phone shows for it: *No private
videos yet.* The TV can't tell which PIN it was, and shows no hint.

What the TV says when it doesn't open: *Wrong PIN* (with a wait after a few wrong tries, during
which the pad is off), *Not allowed on the phone* (denied, or not answered in time), *Answer the
request on your phone first*, *Too many tries. Try again in N s*, or *Update VB Player on your
phone*. Wrong PINs from the TV appear in the phone's break-in log as *TV VB TV xxxx*, and they
count toward the same wait as wrong PINs typed on the phone.

**It locks by itself**, and wipes everything private from the TV's memory, when:

- you choose **🔒 Lock**, or press Back out of the private area;
- VB TV leaves the screen: the Home button, another app, the screen saver, or the TV turning off;
- nothing was pressed and nothing private played for the phone's lock time (at least 1 minute;
  the phone's ⚙ Lock timer of 5 or 15 minutes gives 5 or 15), or 2 hours have passed;
- the phone locks it: its own lock button, Quick lock, **Lock PCs and TVs now**, a PIN change,
  forgetting the TV, or turning Use on a PC off;
- the TV can't reach the phone any more.

Only what you do counts as use. When the TV reads the private library again by itself (after the
phone says it changed, the older phones' 30 s check, or a check after a picture or video went
missing), it marks the request as background work (`X-VB-Bg: 1`, docs/DESK.md §8.7), so the
phone's lock timer never counts it. The 304 the TV sends to keep the phone in step while you are
using it is not marked.

On a lock the private players stop and are released, the private screens close, the pictures'
pixels are blanked, the library is dropped, and the TV tells the phone (unless the phone started
it). You are back on the public Home.

## 6. What the TV keeps, and what it doesn't

**Kept (in no-backup storage, excluded from every backup):**

- The TV's own key: an EC P-256 key in the TV's Keystore, which can't be copied out, with its
  self-signed certificate. If the Keystore can't hold the certificate, it goes in the file
  `no_backup/identity.crt`. That file holds a public certificate only.
- The paired phone, in `no_backup/phone.json`: its fingerprint, its generic name (`VB-xxxx`), and
  the address and port it was found at.

**Never kept:**

- **Videos:** they stream into the player's memory buffer. There is no Media3 cache, and nothing
  goes under the app's files or cache folders.
- **Thumbnails:** they are held in a memory cache of about 24 MB. Leaving VB TV with Back drops
  them at once; pressing Home keeps them until you come back or Android ends the app.
- **The library:** video names, clips and lengths are held in memory only, and dropped the same
  way. They are fetched again when the library opens after Back, and each time VB TV starts.
- **The private area:** its library and pictures live in their own memory-only cache, apart from
  the public ones, and are wiped as section 5 says. Its videos stream like public ones, with no
  cache. Nothing private is ever in a notification, a media session (there is none), Android
  TV's *Watch Next* or recommendation rows (VB TV publishes none), the recent-apps list, a log,
  or a file. The PIN is never stored, not even in memory once sent.
- **Logs:** VB TV writes no log lines of its own. Media3 logs playback errors, so a network error
  reaches it only as its kind (connection failed or timed out), never the socket's message, which
  would name the phone's and the TV's addresses.
- **Screens:** every screen is `FLAG_SECURE`, so there are no screenshots, no screen recording or
  casting of VB TV, and no picture in the recent-apps list.
- **Backups:** `allowBackup` is off, and the backup and data-extraction rules leave out every
  domain, for the cloud and for device-to-device transfer alike.

The app asks for one permission, **INTERNET**. It removes the network-state and wake-lock
permissions that Media3 would otherwise add.

**To unpair:** on the TV, choose **Forget phone**. On the phone, remove *VB TV xxxx* from the paired
list under **Use on a PC**. Uninstalling VB TV deletes its key.

## 7. For developers

- Shared code: `:tv` compiles `app/src/main/java/app/videobrowser/player/desk/core/` (`DeskMath`,
  `DerCert`) as a source dir. These are the same pure files the phone and VB Desk use, so all three
  agree byte for byte on fingerprints, proofs, mids and code rules. The library JSON is read field
  by field (`TvLibrary`) from the shapes in docs/DESK.md §8.4. Unknown fields are ignored.
- Pieces: `TvIdentity` (Keystore key), `TvTls` (key manager, pinned `X509ExtendedTrustManager`,
  TLS 1.3/1.2 with the ECDHE-ECDSA suites, and a host-name check that re-checks the pin),
  `PhoneLink` (hello, pair, library, thumb and media over `HttpsURLConnection` with
  `Proxy.NO_PROXY`; M3's `unlock`, `lock`, `privateLibrary` and `changes`), `PhoneDataSource`
  (Media3 `DataSource` sending `Range`), `Thumbs` (memory LRU; a private one blanks its pictures
  on wipe), and plain Views screens with focus frames (androidx.tv and Leanback aren't in the
  offline Gradle cache).
- The private area (docs/DESK.md §8.13): `PinActivity` with `PinPad`, `PadKey` and `PinDots`
  (views that draw themselves; the digits in a `PinBuffer` `CharArray`), `TvSession.privateArea`
  (a `PrivateArea`: memory only) with `openPrivate`, `lockPrivate` (the wipe, in the contract's
  order), the idle timer, the screen-off and screen-saver receiver and the `/changes` long poll.
  `SecureActivity` counts started screens and locks when the last one stops or on
  `onUserLeaveHint`; moves inside VB TV use `FLAG_ACTIVITY_NO_USER_ACTION`. `HomeActivity`,
  `PlayerActivity` and `WallActivity` take a `private` extra and are `PrivateScreen`s. Pairing
  sends `"kind":"tv"`.
- Tests: `./gradlew :tv:testDebugUnitTest` covers pinning against a local mutual-TLS server (the
  right fingerprint is accepted, a wrong one never sends a request), pairing proofs both ways,
  `Range` from the DataSource, nothing written under files, cache or no-backup after loading a
  library and thumbnails, the remote's keys, and the grid's D-pad focus order. `TvPrivateTest`
  runs the private area against `M3Phone`, the stand-in phone with the M3 routes: the pad with
  D-pad keys, the PIN zeroed, each `/unlock` answer (real, decoy, wrong, not confirmed, rate
  limited, cancelled), the decoy rendering exactly like an empty real area, every lock trigger
  wiping, and a private player with no media session or title. `NothingOnDiskTest` also checks
  that a whole private session writes nothing.
