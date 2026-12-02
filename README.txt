VB Player 4.7 developer handoff

This is the VB Player Android project, continued from Robert's VB-Player-4.3.1.apk.
It is a separate codebase from the earlier LoopRoom Studio project.
Repository: https://github.com/jibberish69/vb-video-browser-Android
Review branch: codex/clip-workflow-47, based on the tested 4.6 pull request #3.

1. Exact build and playback versions
   Android Gradle Plugin 8.7.3; Gradle wrapper 8.14.3; Kotlin 2.0.21.
   AndroidX Media3 (ExoPlayer, Transformer, UI, Session) 1.9.4.
   libVLC is not used. Java source/bytecode target 17. Compile/target SDK 35;
   minimum SDK 26 (Android 8). Install Android SDK platform 35 and Build Tools
   34.0.0 (the plugin default), use JDK 17, then set ANDROID_HOME or create your
   own local.properties.
   First build requires internet access for the pinned dependencies.

   Linux/macOS: ./gradlew assemblePreview
   Windows:    gradlew.bat assemblePreview
   Output:     app/build/outputs/apk/preview/app-preview.apk
   Checks:     ./gradlew testDebugUnitTest lintDebug assembleDebugAndroidTest
   CI also uses -I ci/maven-mirror.gradle to prefer Google's Maven Central mirror.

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
   screen but still requires a real unlocked private session. Layered edits and
   blended joins open the internal LayerPreviewActivity for composition preview.

3. Network sources
   This project has PcActivity/PcBrowser, not NetworkBrowserActivity. The user
   enters a Video Browser PC server address and signs in. PcBrowser uses that
   server's HTTP/HTTPS JSON API (/api/login, /api/config, /api/list, /api/playlink)
   to list libraries and obtain renewable playback links. It does not discover
   SMB shares or UPnP/DLNA servers. Direct HTTP/HTTPS video links also play.
   desktop/ contains the separate Windows PC vault companion; see its README
   and docs/PC-VAULT.md for encrypted transfers and phone-requested cuts.

4. Package and signing
   Version name 4.7, version code 57.
   Standard application ID: app.videobrowser.player.
   Preview application ID: app.videobrowser.player.preview47.
   The Preview build is debug-key signed, non-debuggable, and installs beside
   the standard app and 4.6 Preview with a separate library and vault. No production release
   signing key is included or used for the Preview artifact. Updating any
   existing install requires its original signing key. Do not uninstall a copy
   that holds private videos merely to work around a signing mismatch.
   Release builds can read a separately supplied keystore.properties through
   VBPLAYER_SIGNING. Without it, the existing build falls back to the debug key.

The source archive includes the Gradle wrapper, app sources/resources/assets,
desktop companion, tests and CI scripts. Generated builds/caches, local SDK
paths, signing keys and passwords are excluded. See docs/4.6-REVIEW.md for the
scope of that continuation. See docs/4.7-IMPROVEMENTS.md for this version's
timeline, saved-edit library and precise selection improvements.
