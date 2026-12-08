VB Player 4.12 Caption Preview developer handoff

This is the VB Player Android project, separate from the earlier LoopRoom Studio
codebase. The caption continuation starts from verified upstream 4.11 plus its
hotspot/source-cache update:
  Intended upstream parent: 870cec01d64869c2fd55e718d4e4874b27e4c0bf
  Parent tree:              557578d43c2e171f034a2288770d48c7442ae8c4
  Initially recovered:     3a04bbcddf26a91e626050ee67be3429a162e95a
  Initial source tree:      c172e49615cab8a2d9a5c9e5e8694824b04c1e8e
  Review branch: codex/caption-follow-412
  Repository: https://github.com/jibberish69/vb-video-browser-Android
The earlier caption proposal targeted 4.7 commit 68d6d3a90844394fa38be52366fcdfc7afe54265;
its integration has been adapted to the later source. Historical 4.6/4.7 handoffs
are retained. See docs/4.12-CAPTIONS.md for behavior, limits and validation status.

1. Exact build and playback versions
   Android Gradle Plugin 8.7.3; Gradle wrapper 8.14.3; Kotlin 2.0.21.
   AndroidX Media3 ExoPlayer, Transformer, UI and Session 1.9.4.
   libVLC is not used. Java source/bytecode target 17. Compile/target SDK 35;
   minimum SDK 26 (Android 8). Install Android SDK Platform 35 and Build Tools
   34.0.0 (the plugin default), use JDK 17, then set ANDROID_HOME or create your
   own local.properties. No machine-specific SDK path is part of the project.
   The local validation toolchain is Eclipse Temurin 17.0.21.1+2, Platform 35
   revision 2, Build Tools 34.0.0 and Platform Tools 37.0.3.
   First build requires internet access for pinned dependencies.

   Linux/macOS: ./gradlew assemblePreview
   Windows:     gradlew.bat assemblePreview
   Output:      app/build/outputs/apk/preview/app-preview.apk
   Checks:      ./gradlew testDebugUnitTest lintDebug assembleDebugAndroidTest
   Device run:  ./gradlew connectedDebugAndroidTest
   CI also uses -I ci/maven-mirror.gradle to prefer Google's Maven Central mirror.
   A Gradle build, unit test or lint run does not replace the decoded-frame
   caption checks on a device/emulator. Results are recorded separately.

   Other direct runtime dependencies: core-ktx 1.13.1, appcompat 1.7.0,
   recyclerview 1.3.2, Material 1.12.0, biometric 1.1.0, window 1.4.0,
   jcifs-ng 2.1.10 and onnxruntime-android 1.22.0. Tests pin JUnit 4.13.2,
   org.json 20240303, Robolectric 4.14.1, AndroidX test core/runner 1.6.1/1.6.2,
   rules 1.6.1 and ext:junit 1.2.1. Build files are the authoritative manifest.
   The only Gradle module is :app. desktop/ is a separate Windows companion.
   There is no Gradle version catalog in this project.

2. Video launch contract
   PlayerActivity is app.videobrowser.player.player.PlayerActivity.
   External ACTION_VIEW accepts a data URI (content, file, http or https) with
   MIME type video/*. ACTION_SEND accepts an android.net.Uri in EXTRA_STREAM.
   Grant read access when passing a content URI. The app checks private media
   access; an intent cannot unlock the vault.

   Internal PlayerActivity.intent() passes a parcelable ArrayList<VideoRef> in
   "refs". editIntent() uses "edit" (saved edit ID) and optionally "editAt"
   (timeline milliseconds). Clip intents use loopStart, loopEnd, loopTimes,
   loopLabel, and optional zoomS/zoomX/zoomY. "private" requests the private
   screen but still requires a real unlocked private session. Edits with title,
   music, fixed captions or Follow clip captions, and blended joins, route to
   the internal LayerPreviewActivity for composition preview.

3. Network sources
   There is no NetworkBrowserActivity in this codebase. NetActivity is the
   home-network browser. It discovers UPnP/DLNA ContentDirectory media servers
   using SSDP multicast M-SEARCH and browses their directories through the
   ContentDirectory API. Discovery requires a reachable server advertising
   DLNA/UPnP on the local network; a normal SMB-only folder does not advertise it.

   SMB shared folders are added by their host/share address, for example
   smb://nas/Videos or \\nas\Videos, with guest or saved account credentials.
   jcifs-ng negotiates SMB 2.0.2 through SMB 3.1.1 and browses folder contents.
   Playback uses the app's loopback HTTP bridge, which performs SMB range reads.
   Saved SMB passwords are wrapped by Android Keystore. This implementation
   does not enumerate every SMB host/share by scanning the Wi-Fi subnet.

   PcActivity/PcBrowser separately use the Video Browser PC server's HTTP/HTTPS
   JSON API (/api/login, /api/config, /api/list, /api/playlink) for library access
   and renewable playback links. Direct HTTP/HTTPS video links also play.
   desktop/ contains the separate Windows PC vault companion; see its README
   and docs/PC-VAULT.md for encrypted transfers and phone-requested cuts.
   These network capabilities were already present in the recovered 4.11 source.

4. Package and signing
   Version name: 4.12-caption-preview. Version code: 65.
   Namespace and standard application ID: app.videobrowser.player.
   Preview application ID: app.videobrowser.player.captionpreview412.
   Preview launcher label: VB Player Caption Preview.
   Proposed distributable filename: VB-Player-4.12-Caption-Preview.apk.
   The Preview build is debug-key signed and non-debuggable. It installs beside
   the standard app and earlier Preview packages with its own UID, library,
   preferences, vault and key. It does not migrate another package's private
   data or hidden-video classifications. Gallery access can still show gallery
   files another install merely marked hidden. Use copies for Preview testing.

   No production release key has been supplied or used for this continuation.
   Preview uses the local Android debug key. Updating an existing install
   requires that install's original signing key. Do not uninstall a copy that
   holds private videos merely to work around a signing mismatch.
   Release builds can read a separately supplied keystore.properties through
   VBPLAYER_SIGNING. Without one, the existing build falls back to the debug key.
   Signing keys, keystore.properties, local.properties, passwords, build outputs,
   .gradle/ and IDE settings must remain outside a distributable source archive.

The project contains the wrapper, app sources/resources/assets, tests, CI scripts
and desktop companion. Follow clip captions are source-anchored editing data;
older builds do not preserve that extension. Keep a current-format backup and
read docs/4.12-CAPTIONS.md before importing a new edit into an older app.

Validation is revision-specific. Read the accompanying VALIDATION-4.12.txt
delivery report and the draft pull request checks for exact source/APK identity,
observed results and remaining limitations. Test source alone is not test evidence.
