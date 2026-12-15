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

**Why the Wall stops at 4 tiles:** a TV's video chip can rarely decode more than 2 to 4 videos at
once. Fire TV sticks often manage only 2 in HD. Past that, tiles stay black, so 4 is the cap. The
phone and the Windows app allow more.

Which formats play depends on the TV's own decoders. Most Fire TVs play H.264, and the 4K models
also play HEVC. Nothing is converted on the way. A video the TV can't decode shows a message.

## 5. Private videos

**Not on the TV yet.** VB TV shows the phone's **public** library only. The phone answers the TV
exactly as it answers a paired PC: private videos, clips, edits and playlists aren't sent, and
asking for one gets the same "not found" as a video that doesn't exist (docs/DESK.md §7).

The Home screen has a greyed-out **🔒 Private (coming soon)** entry. It will open with the phone's
milestone M3. That will need the PIN typed on the TV **and** a confirming tap on the phone, and
the decoy PIN will show the same empty private area as on the phone. VB TV has no other way into
private content.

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
  `Proxy.NO_PROXY`), `PhoneDataSource` (Media3 `DataSource` sending `Range`), `Thumbs` (memory LRU),
  and plain Views screens with focus frames (androidx.tv and Leanback aren't in the offline Gradle
  cache).
- Tests: `./gradlew :tv:testDebugUnitTest` covers pinning against a local mutual-TLS server (the
  right fingerprint is accepted, a wrong one never sends a request), pairing proofs both ways,
  `Range` from the DataSource, nothing written under files, cache or no-backup after loading a
  library and thumbnails, the remote's keys, and the grid's D-pad focus order.
