# VB Desk plan

Winner: shared-core

# VB Desk plan: phone as hub, Kotlin desktop client sharing the phone's own logic

## 0. Checks against the code (verified)
- `net/Bridge.kt:35-36` binds only to `127.0.0.1` and checks a static token in the path. It must not be exposed to the LAN. A second, separate listener is needed.
- `player/Logic.kt` imports only `data.*` and `kotlin.math`. `data/Models.kt` depends on Android only through `android.os.Parcelable` and `@Parcelize`, and `VideoRef.uri` is a `String`. `edits/EditRenderPlan.kt` and `util/Format.kt` use only the JDK. So the shared code builds for the JVM with two tiny stub declarations, and no KMP is needed at first.
- In Store, private-aware queries take a `private: Boolean` but read the global `Privacy.decoy` (Store.kt:347, 643, 714, 769, 776, 784) and `Privacy.unlocked` (:824, :829). `Privacy.unlocked`'s getter has a side effect (it auto-locks through `SystemClock`). A desktop session therefore cannot reuse the global state, and it needs an explicit viewer parameter.
- `Exports.start(context, edit, options)`, `startGrid` and `startFile` (Exports.kt:281-324) and `addListener` (:218) exist, so phone-side rendering needs only an adapter.
- **Pre-existing cloud leak found:** `allowBackup="true"`. `backup_rules.xml` and `data_extraction_rules.xml` exclude only `private-videos/` and `pcvault.xml`. So `files/videos.json` goes into Google cloud backup, with private names|sizes, `privateKeys`, private clips, edits and playlists. So do `files/catalog/` and the `netshares` / `video_browser` prefs (the SMB password is wrapped; the Bridge token and the session cookie are not). This breaks "nothing uploaded to any cloud" even before any desktop work, so the fix goes into M1.

## 1. Architecture (winner: shared-core, with ideas taken from the other two)
**The phone stays the single source of truth.** A new opt-in `desk` server on the phone runs alongside Bridge; Bridge itself is unchanged. A Windows app, VB Desk (Compose Desktop + vlcj/libVLC), compiles the same Kotlin source files as the phone: Models, Logic, StoreCodec, EditRenderPlan, TimelineCommands, captions, FoundMath. Every write goes back through Store APIs on the phone, so the private, decoy and healEdits rules and `SaveEditResult.Rejected` still apply.

- **Phone, `app/.../desk/`:**
  - `HttpCore` is extracted from Bridge (parsing, `BridgeMath.range`, 206/416/HEAD, the `Source` interface) and gains keep-alive.
  - `DeskServer`:
    - TLS only. The key is an EC P-256 key in AndroidKeyStore with a self-signed certificate. Client auth is required, against pinned fingerprints.
    - Binds only to the Wi-Fi interface address on port 39418.
    - Refuses peers that are not RFC1918, link-local or ULA, and refuses to run on cellular or hotspot.
    - Connection caps.
  - `DeskService` runs as a foreground service (type `connectedDevice`, to be confirmed; the manifest already uses mediaPlayback and dataSync|mediaProcessing). It shows a notification with Stop, and holds WifiLock and wake locks only while a PC is connected.
  - `DeskApi` routes requests to Store on the main Handler. It takes a snapshot copy there and encodes it off-thread.
  - `FdSource` covers ContentResolver fds and the private-videos/ files.
  - `DeskThumbs` keeps private thumbnails in memory only.
- **Wire API `/v1`, over pinned mutual TLS:**
  - `hello`, `library?area=`, `changes?since=rev` (long poll that carries `locked`), `media/{mid}` (Range), `thumb/{mid}`.
  - `unlock`, `lock`, `ops` (batch with baseRev, 409 on conflict), `jobs`, `filekey`, `catalog`.
  - `mid` = base64url(HMAC(pairingKey, VideoRef.key)) truncated, so no names appear in URLs or logs.
- **Desktop `desk/`:** a separate Gradle build, so the Android build cannot break.
  - `PhoneClient` (java.net.http, pinned).
  - `LoopbackProxy` on 127.0.0.1 with a per-run token, so libVLC and ffmpeg see only localhost URLs.
  - `LibraryMirror`, rebuilt from StoreCodec snapshots.
  - The screens, a `render` package, and a `secure` package (DPAPI, `WDA_EXCLUDEFROMCAPTURE`, WTS session-lock hook).
  - The existing Python `desktop/` vault keeps working and shares the vault folder format.
- **Sharing strategy:** before M4, `desk/build.gradle.kts` adds `../app/src/main/java/.../data/Models.kt`, `player/Logic.kt`, `util/Format.kt`, `net/BridgeMath` (and later `edits/EditRenderPlan` and others) as srcDirs. It adds `desk/src/stubs/` holding `android.os.Parcelable` (an empty interface) and `kotlinx.parcelize.Parcelize` (an annotation). The app files do not change. StoreCodec is extracted from `object Store` into `data/StoreCodec.kt`, with a delegate, once it is needed (M3). A proper `:core` KMP module can come later, as a pure refactor.

## 2. Privacy model
- **Opt-in and visible.** Desktop access is off by default. Turning it on requires an unlocked phone. The foreground notification has Stop. There is no DLNA. NSD is optional and uses the generic name `VB-xxxx` only.
- **Pairing.**
  - The phone shows host:port and a 10-character one-time code (3 minutes, 3 attempts) as text and as a QR code.
  - The desktop sends proof = HMAC(code, "vbdesk pair v1"‖serverFp‖clientFp‖nonce), computed over the fingerprints actually seen in TLS, so a relaying MITM fails.
  - The phone sends a reciprocal proof.
  - Paired devices are stored wrapped with `VaultKey.wrap`-style Keystore wrapping in noBackup storage. Revoking a device closes its sockets. All comparisons are constant time, and failures are rate limited per IP.
  - The desktop client key is a PKCS12 file protected with DPAPI.
- **Scope per desktop session: PUBLIC, REAL or DECOY.**
  - A new `Privacy.classify(pin)` returns REAL, DECOY or WRONG with no side effects, sharing the attempt counter and backoff.
  - Store gains `Viewer(private, decoy)` overloads. The existing no-argument versions delegate with the global state, so the phone's behaviour is unchanged, and tests prove it.
  - A desktop unlock **never** flips the phone's `Privacy.unlocked`.
  - DECOY gives responses identical in status, shape and size class to an empty real private area. Private mids return the same 404 as unknown mids.
  - Rev bumps caused only by private changes are suppressed for non-REAL sessions (taken from pc-app), so they cannot reveal that private content exists.
- **Revocation.**
  - A REAL scope ends on idle (`Prefs.lockAfterMs`, with a 1-minute minimum on the desktop and a 2-hour hard cap), on desktop Lock, on Windows lock or sleep, or on Wi-Fi loss.
  - It also ends when the phone runs `Privacy.lock()`: `lockHook` is chained so that manual lock, QuickLock and NavBar lock revoke it, kill private streams and push `locked`.
  - Phone screen-off does not revoke it. That is a setting, off by default.
  - Private jobs started remotely are cancelled when their scope is revoked.
- **No plaintext leaks.**
  - Private responses send `Cache-Control: no-store`.
  - On the desktop, private data stays in RAM only: names, thumbnails and the snapshot. libVLC runs without a media library or recent list. Private windows are excluded from capture. Nothing goes to Recent or jump lists.
  - Public metadata caching on disk is optional.
  - Residual risk is the pagefile and hiberfile, so the docs recommend BitLocker.
- **Renders.**
  - On the phone, private renders use the existing `stillPrivate`, `authorizationError` and `keepPrivate` path.
  - On the PC, private output goes to stdout as fMP4 and is sealed as VBV1 using a per-file key from `/filekey`. The phone computes HKDF(K, fileId, "vbv1 file") only for a REAL scope and only if pcvault K exists, so K never leaves the phone.
  - Plaintext MP4 of private content requires an explicit per-job confirmation, matching `allow_plaintext`.
  - Any temp files go in a leased, reaped workspace (ported from `private_workspace`).
- **Keys.** The APK signing key plays no part. There are no CI secrets, no telemetry and no update checks. The optional MSI firewall rule limits the app to the local subnet.

## 3. Desktop UI tech
Compose Desktop on JVM 17 with vlcj 4 and bundled libVLC 3.0.x. libVLC plays HEVC, MKV and AVI, which fixes the browser's codec gap.
- **Tiles:** a CallbackVideoSurface sized to the tile, outputting RV32, so overlays (marks, captions, controls) are drawn in Compose. A single full-screen tile uses a heavyweight `EmbeddedMediaPlayerComponent`.
- **Same tabs as the phone:** Videos (LibraryMath and ShelfMath), Clips, Wall (WallQueue and WallMath, unchanged), Timeline, Edits, Jobs and Found, plus a lock button for the private area.
- **Input mapping:** pinch becomes Ctrl+wheel, swipe becomes wheel or arrow keys, M adds a mark, and [ and ] jump between marks or set A/B.

## 4. Rendering options (one Jobs tab, target chosen per job, using ExportStarter options)
1. **On the phone:** `POST /v1/jobs` calls `Exports.start`, `startFile` or `startGrid` on the main thread. Progress comes from `Exports.addListener` through `/changes`, and pause, resume, cancel and move are supported. Results land where they do today. A public result can be downloaded as MP4; a private one only as sealed .vbv.
2. **On the PC:** `FfmpegPlan` turns the shared `EditRenderPlan` into a filtergraph:
   - trim/atrim, setpts and atempo, crop and scale for zoom, and volume;
   - xfade and acrossfade for fade and blend;
   - ASS captions from CaptionResolver, and amix for music;
   - xstack for a grid, palettegen for GIF.
   Inputs stream from LoopbackProxy URLs (`-protocol_whitelist http,tcp`). The safety rules are ported from `pcvault_render.py`. Public output is saved as MP4 to a chosen folder; private output is sealed .vbv. Either can optionally be sent back to the phone through an import that is verified before publishing.

The existing `/vbv/1/cut` flow is left untouched.

## 5. Milestones
**M1 (one small PR, phone only, JVM/Robolectric-testable): the safe server core with a read-only public API.**
Files:
- `app/src/main/res/xml/backup_rules.xml` and `data_extraction_rules.xml`: exclude `videos.json`, `videos.json.tmp`, `catalog/`, `netshares.xml`, `video_browser.xml` and the new `desk.xml` from cloud-backup. Device-to-device transfer is kept, subject to the owner's answer to question 1.
- `net/HttpCore.kt` (new): request parsing, range, 206/416/HEAD and the streaming loop moved out of Bridge. `net/Bridge.kt` delegates to it, keeping its loopback binding and link format.
- `desk/DeskMath.kt` (new, pure): the peer-IP allowlist (RFC1918, link-local, ULA; refuses CGNAT and public addresses), `mid` = HMAC truncation, constant-time equality, the pairing proof, and the response-size cap.
- `desk/DeskSnapshot.kt` (new): builds the PUBLIC library JSON with Codec field shapes. It leaves out every key in `privateKeys`, every private edit or playlist (`isPrivateEdit` / `isPrivatePlaylist`) and every hidden-in-place video, and attaches mids.
- `desk/DeskIdentity.kt` (AndroidKeyStore EC certificate), `desk/DeskPairing.kt` (code, proof, device list wrapped with VaultKey.wrap), and `desk/DeskServer.kt` (TLS, Wi-Fi bind, allowlist, routes: `/v1/hello`, `/v1/pair`, `/v1/library?area=public`, `/v1/media/{mid}`, `/v1/thumb/{mid}`). Any private mid returns 404.
- `desk/DeskService.kt` plus a minimal Settings toggle and pairing dialog. The manifest gets the service and its FGS type.

Tests:
- `app/src/test/.../DeskMathTest.kt`: allowlist, mid stability, constant-time behaviour, and that a relayed-fingerprint proof is rejected.
- `HttpCoreTest`: the existing NetTest still passes, plus range, 416 and HEAD.
- `DeskSnapshotTest` (Robolectric Store): no private key, edit or playlist leaks, including hidden-in-place videos and decoy state.
- `BackupRulesTest`: parses the XML.

Manual check: turn the toggle on, then from a PC run `openssl s_client` or a small test client with a paired certificate against `/v1/library` and see that only public items are listed.

**M2: VB Desk skeleton.** A `desk/` Gradle build that shares Models, Logic, Format and BridgeMath through srcDirs and stubs. It provides pairing, PhoneClient, LoopbackProxy, the Videos grid, a single player and a 1-12 tile Wall over public clips. Gate: benchmark vlcj tile CPU with 9 tiles.

**M3: Private area.** `Privacy.classify`, Store `Viewer` overloads (tests prove the phone's no-argument behaviour is unchanged), `/unlock` and `/lock`, the lockHook chain, rev suppression, DECOY parity tests, desktop memory-only mirror, capture exclusion and Windows lock hook.

**M4: Two-way metadata.** Move StoreCodec into a shared file. `/ops` for clips, marks, removals and playlists, with baseRev and 409. Clip panel with TrimBar from `/thumb` filmstrips, the Clips tab actions, and CLIPS mode.

**M5: Timeline and Edits.** Share EditRenderPlan, TimelineCommands, EditLibrary and the caption classes. Timeline builder, EDIT mode, and a `trySaveEdit` op that surfaces Rejected reasons. Round-trip tests including clipCaptions v1.

**M6: Render on the phone from the desktop.** `/v1/jobs` adapter over Exports, a Jobs tab, download of public results, and cancel on revoke.

**M7: Render on the PC.** FfmpegPlan, local queue, MP4 output, sealed .vbv via `/filekey`, an interop test with the Python VaultStore, and optional import to the phone.

**M8: Parity polish and packaging.** Found/catalog with Taste ops, sync mode, look, subtitles, MSI with firewall rule, optional NSD. Optionally promote the shared files to a real `:core` KMP module. Write docs/DESK.md with the protocol and threat model.

## 6. Open questions for the owner
1. Excluding `videos.json` from Google cloud backup stops cloud restore of clips, marks and edits, including public ones. Is that acceptable, or should public metadata stay in backup with private data split into a separate excluded file?
2. Should phone screen-off or QuickLock also end desktop private sessions? The default proposed is that screen-off does not and manual or QuickLock does.
3. Should every desktop private unlock also need a confirmation tap on the phone, or is the PIN on the PC enough?
4. Private renders on the PC need pcvault K on the phone. Should private PC renders be disabled when no PC-vault key exists, or should a separate desk-only key be created?
5. Should sealed private PC renders go into the existing Python PC-vault folder, which means sharing catalog.sqlite3 and render.lock, or into VB Desk's own folder?
6. Can the PC run Java 17 and bundle libVLC (about 150 MB installer), or is a lighter install required?
7. Should hidden-in-place private videos (plaintext in shared storage) be streamable to the desktop at all, or only vault files?
8. Is there a cap on the number of concurrent wall tiles to protect phone battery and heat? The proposed default is 9, configurable.