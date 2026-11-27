# Private videos from VB Player: guide for Astra VB Player and Clip Cutter

VB Player (package `app.videobrowser.player`, version 2.4 and later) can open a video from its
private area (🔒 Private, "the vault") in **Astra VB Player** (`com.robert.astra.vbplayer`) or in
**Clip Cutter** (`com.robert.clipcutter`), and nowhere else. It gives the app a link to that one
video, for reading only. Nothing is copied to the phone's shared storage, and nothing goes into
Android's media library.

This guide is for whoever builds those two apps. It says what VB Player sends, how to play or read
it, what to do so Android and other apps never see it, and how to hand a result (a cut clip, say)
back into VB Player's private area.

## 1. What VB Player sends

The person picks a private video in VB Player, then ⋯ → **🔐 Open in Astra VB Player** or
**✂ Open in Clip Cutter**. VB Player then starts your app with this intent:

| Part | Value |
| --- | --- |
| Action | `android.intent.action.VIEW` |
| Package | your package only (an explicit intent, no share sheet) |
| Data | `content://app.videobrowser.player.vault/v/<48 hex characters>` |
| Type | the video's own type, such as `video/mp4` |
| Flags | `FLAG_GRANT_READ_URI_PERMISSION` (read only; the same URI is in `clipData`) |
| `app.videobrowser.player.extra.VAULT` | `true`: this is a private video |
| `android.intent.extra.TITLE` | the video's file name, such as `Holiday.mp4` |
| `app.videobrowser.player.extra.EXPIRES` | when the link stops working, in milliseconds since 1970 |

Your existing `VIEW` filters for `video/*` already match it. Astra's filter needs the `content`
scheme, and it already has it.

About the link:

- It names **one video**, for **your package only**. VB Player's provider refuses other apps,
  even ones holding the URI.
- It is **read only**: `openFileDescriptor(uri, "r")`, `openAssetFileDescriptor`,
  `openInputStream`. The file descriptor is seekable, so players and editors can seek in it.
- `query()` gives `OpenableColumns.DISPLAY_NAME` and `OpenableColumns.SIZE`.
- It works for **12 hours**. Within that time it also stops when the person taps
  **Stop sharing** in VB Player (Settings → Private area). After either, reads throw
  `FileNotFoundException` or `SecurityException`. Catch those and tell the person to open the
  video again from VB Player.
- It works even when VB Player is closed; Android starts VB Player to serve it.
- It can't be kept for later. `takePersistableUriPermission` is not offered, and your access also
  ends when the activity that received it goes away. **Don't store the URI.** To use the video
  again, the person opens it from VB Player again.

## 2. Make sure it came from VB Player

Only the app that owns an authority can grant its URIs, so check the owner and its signing key:

```kotlin
object VbPlayerVault {
    const val PACKAGE = "app.videobrowser.player"
    const val AUTHORITY = "$PACKAGE.vault"
    const val EXTRA_VAULT = "$PACKAGE.extra.VAULT"
    const val EXTRA_EXPIRES = "$PACKAGE.extra.EXPIRES"
    const val ACTION_SAVE = "$PACKAGE.action.SAVE_TO_VAULT"
    /** SHA-256 of VB Player's signing certificate. */
    const val CERT_SHA256 = "83c5a064db43a9a9facbb854ae43aafa914142d33f229813c46c4afdfbd7e275"

    fun isVaultVideo(context: Context, intent: Intent): Boolean {
        val uri = intent.data ?: return false
        if (uri.scheme != "content" || uri.authority != AUTHORITY) return false
        val owner = context.packageManager.resolveContentProvider(AUTHORITY, 0)?.packageName
        return owner == PACKAGE && signedWith(context, PACKAGE, CERT_SHA256)
    }

    fun signedWith(context: Context, pkg: String, sha256: String): Boolean = runCatching {
        val pm = context.packageManager
        val certs = if (Build.VERSION.SDK_INT >= 28) {
            val s = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo!!
            if (s.hasMultipleSigners()) s.apkContentsSigners.toList() else listOf(s.signingCertificateHistory.last())
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures!!.toList()
        }
        certs.isNotEmpty() && certs.all { c ->
            MessageDigest.getInstance("SHA-256").digest(c.toByteArray()).joinToString("") { "%02x".format(it) } == sha256
        }
    }.getOrDefault(false)
}
```

Add this to your manifest. On Android 11 and later it lets you look up VB Player's signing key,
and send results back to it:

```xml
<queries>
    <package android:name="app.videobrowser.player" />
</queries>
```

If the check fails (another app's URI, or `EXTRA_VAULT` without a verified sender), handle the
intent as you would any other video. Don't apply the private rules to an app you can't verify.

## 3. Play or read it straight from the link

- **Media3 (ExoPlayer):** `MediaItem.fromUri(uri)`. `DefaultDataSource` reads `content://` URIs
  itself.
- **Media3 Transformer** (Clip Cutter's cutting): use the same `MediaItem` as input.
- **`MediaMetadataRetriever`** (frames, length): `setDataSource(context, uri)`.
- **Length and size:** `query()` for `DISPLAY_NAME` and `SIZE`. Read the duration from the player
  or the retriever.

For a long job that may outlive the screen (a background export), copy the video into **internal
storage** first, read the copy, and delete it when done. Use `cacheDir` or `noBackupFilesDir`:
other apps can't read these, and Android doesn't index them.

## 4. Keep Android and other apps from seeing it

A vault video must leave no trace outside your app's internal storage, and nothing visible on
screen once the person has left. For every video where `isVaultVideo(...)` is true:

1. **Never put it in shared storage.** That means no Movies, DCIM, Pictures, Download, and no
   `getExternalFilesDir` (apps with All files access can read that). Temporary copies go in
   `cacheDir` or `noBackupFilesDir` and are deleted when you're done.
2. **Never tell the media library.** No `MediaStore` insert, no `MediaScannerConnection.scanFile`,
   no `DownloadManager`.
3. **Block screenshots.** Add `FLAG_SECURE` to every window that shows it, before the first frame:
   `window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)`. This also blanks screen recording,
   screen casting, and the Recents thumbnail.
4. **Nothing outside your window:**
   - no media notification, `MediaSession`, lock-screen or headset controls
   - no background playback or picture-in-picture
   - no Chromecast or TV casting
   - progress notifications (exports) must not name the video and should use
     `VISIBILITY_SECRET`
5. **Don't remember it in the open.** Keep no watch history, resume point, thumbnail or "recent"
   entry for it, or keep them only in internal storage. Never put its file name in anything
   another app can read. Exclude it from Android backup (`allowBackup` or
   `dataExtractionRules`/`fullBackupContent`).
6. **Don't pass it on.** No share sheet, no `FileProvider` URI to it or to anything made from it,
   no clipboard, no "open with". Results go back to VB Player (section 5), never to Movies.
7. **Don't upload it.** Both apps have the INTERNET permission. Vault videos and anything made
   from them must never be sent over the network.
8. **Don't log it.** Keep the URI and the file name out of `Log` and out of crash reports.
9. **Close it when the person leaves.** In `onStop`, pause, release the player and `finish()`,
   so a video isn't waiting on screen for the next person who picks up the phone. Don't ask for
   your own PIN: VB Player already asked for its own before showing the video.

## 5. Hand a result back into VB Player's private area

A clip cut from a vault video, a saved frame, or an exported edit goes back into VB Player's
vault. It must not go to Movies:

```kotlin
// 1. Make the output in internal storage, e.g. File(cacheDir, "vault-out/Holiday clip.mp4").
// 2. Your own FileProvider (exported="false", grantUriPermissions="true") for that folder.
val out = FileProvider.getUriForFile(context, "$packageName.files", file)
val save = Intent(VbPlayerVault.ACTION_SAVE)
    .setPackage(VbPlayerVault.PACKAGE)
    .setDataAndType(out, "video/mp4")
    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    .apply { clipData = ClipData.newRawUri(file.name, out) }

private val saveToVault = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
    if (r.resultCode == Activity.RESULT_OK) file.delete() // VB Player has its own copy now
    else Toast.makeText(this, "Not saved in VB Player. The clip stays in this app only.", Toast.LENGTH_LONG).show()
}
saveToVault.launch(save)
```

VB Player:

- Checks that the URI's provider belongs to your package, signed with the key it trusts (section 6).
- Copies the file into its own private storage. It shows under 🔒 Private → **Saved from other
  apps**, and is never in the gallery.
- Returns `RESULT_OK`, with `Intent.EXTRA_TITLE` set to the name it was saved under, so you can
  delete your copy. On `RESULT_CANCELED`, keep your copy in internal storage.
- Uses the `DISPLAY_NAME` your provider reports as the file name (FileProvider reports the file's
  name), so name the file the way the person should see it.
- Doesn't ask for its PIN, because adding a video doesn't show the vault.

`ActivityNotFoundException` means VB Player is older than 2.4. Keep the file in internal storage
and say so.

## 6. Signing keys

VB Player trusts each app by its package **and** the SHA-256 of the key it's signed with:

| App | Package | Key VB Player knows |
| --- | --- | --- |
| Astra VB Player | `com.robert.astra.vbplayer` | `b4f16cbc325e3769092caa4ac8029b8523b31175c1ffb0ce0935c8ca6507b4ae` (CN=Astra Media) |
| Clip Cutter | `com.robert.clipcutter` | `369ebc05510d274c5417aa56951c4336b578b959083eceeb7cb9ee2841a744c4` (Android debug key) |

- **Clip Cutter 1.4 is signed with a debug key.** Each machine or cloud session makes its own
  debug key, so the next build will likely have a different one. VB Player then asks the person
  once ("Trust this Clip Cutter?") before sending it anything.
- To fix that for good:
  1. Make a release keystore.
  2. Keep it out of the repository.
  3. Sign every build with it.
  4. Send the SHA-256 (from `apksigner verify --print-certs app.apk`) so it can be built into VB
     Player.
- Android won't install an update signed with a different key over the old one; the person has to
  uninstall first. Switch keys once, early.
- Astra's own exchange (the signature permission `READ_ASTRA_MEDIA`) only works between apps
  signed with the **same** key. VB Player and Clip Cutter are each signed with a different key, so
  that exchange can't connect them. This vault link doesn't need it.

## 7. Astra VB Player: where in its code

Astra is built from VB Player's code, so these are its own files:

- `player/PlayerActivity.kt`, `handleIntent`, the `ACTION_VIEW` branch: it plays the link in the
  ordinary player, which keeps history (`Store`), allows screenshots, and can show the
  background-sound notification and picture-in-picture. For a verified vault video, run the screen
  as private instead:
  - `isPrivate = true` behaviour: `FLAG_SECURE`, no session (`syncSession` already skips
    private), no picture-in-picture (already skipped for private)
  - no `Store` record for it
  - finish in `onStop`
  - don't start its own `Privacy.Guard` PIN prompt for it
- If it forwards the intent to another of its own activities, add
  `FLAG_GRANT_READ_URI_PERMISSION` to the forwarded intent. Otherwise the read access may end
  with the first activity.
- ⋯ items that write to shared storage must be hidden for vault videos, or must hand the result
  back with section 5:
  - 📷 Save this frame (Pictures)
  - ⬇ Save as a video file (Movies)
  - ↗ Share or save
- Clips saved from a vault video belong in its private area, or shouldn't be saved at all.

## 8. Clip Cutter: where in its code

- `MainActivity` is `singleTask`. A second video sent while it's open arrives in `onNewIntent`,
  so handle the vault check there too.
- `ExportService`:
  - When the source is a vault video, export into `cacheDir`, then hand the result back (section
    5). Never write to Movies or `MediaStore` for it.
  - Copy the source into `cacheDir` before a background export, because the read access ends
    with the activity.
  - Keep the progress notification nameless and `VISIBILITY_SECRET`.
- Frames for its timeline: keep them in memory only for vault videos.

## 9. Checks before you ship

1. A video opened from VB Player's vault plays, and seeking works.
2. Screenshots come out black, and Recents shows a blank card.
3. After use, `adb shell content query --uri content://media/external/video/media --projection _display_name`
   doesn't list the video or anything made from it. The same for `.../images/media` if you
   save frames.
4. After VB Player → Settings → Private area → **Stop sharing**, reading fails and your app says
   so without crashing. The same after 12 hours.
5. A result handed back shows in VB Player under 🔒 Private → Saved from other apps, and not in
   the gallery. Your copy is gone.
6. Leaving your app closes the vault video. Coming back doesn't show it again.
