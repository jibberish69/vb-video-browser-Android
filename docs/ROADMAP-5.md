# VB Player roadmap 5: backups, PC power and automation

This page is one buildable spec for the eleven things the owner asked for, numbered as the owner
numbered them. Each item says what the owner sees, where it runs, what it adds to the protocol in
`docs/DESK.md` (same style: exact routes, JSON, statuses, `features` in `hello`), what is kept
where, the privacy rules (REAL, DECOY, public), what happens when things fail, any new
dependency, the tests that prove it, and its size (S, M, L or XL, defined in §14.1). §14 gives the
build order in waves and lanes. §15 lists what is risky or not possible, and the fallback for each.
§16 lists what this page decided and the questions left to the owner. §17 records the review points
this revision changed or did not take, one line each.

The words MUST, MUST NOT, SHOULD and MAY mean what they mean in RFC 2119. Every rule of
`docs/DESK.md` still holds unless this page says otherwise. Where they meet, `docs/DESK.md` wins.

| Owner's item | Section |
|---|---|
| Shared pieces (routes, `/ops`, mailbox, transfers, background runner, VB Desk in the background, PC media) | §1, §2 |
| 1. Automatic encrypted backups to the PC | §3 |
| 2. Keyboard clip marking on VB Desk | §4 |
| 3. Overnight clip suggestions | §5 |
| 4. Drone footage | §6 |
| 5. Cache-copy matching | §7 |
| 6. Rules for new videos | §8 |
| 7. Render on the PC | §9 |
| 8. Picture search | §10 |
| 9. Beat-synced highlight reels | §11 |
| 10. Phone as TV remote | §12 |
| 11. Free up phone space | §13 |
| Rules every item keeps (parity, "became private", background work and scopes) | §0.4, §0.5, §1.9 |
| Build order, risks, decisions, review notes | §14, §15, §16, §17 |

## 0. Ground rules

### 0.1 Owner decisions (final)

1. **The phone is the hub.** Its Store is the only source of truth. Every write from a PC or a TV
   goes through Store APIs on the phone. The phone is the only TLS server: VB Desk and VB TV never
   listen on a port (§1.3 explains how the phone still gets bytes from the PC).
2. **Private content never leaves the home LAN.** It is never plaintext on a PC's or TV's disk.
   The only private bytes a PC may store are sealed `.vbv` files (`docs/PC-VAULT.md` §2), here
   also packed end to end into fixed-size segments (§1.5.2).
3. **The decoy PIN stays indistinguishable.** Whatever a device or the phone shows under DECOY is
   what it shows under REAL with an empty private area: the same prompts, statuses, shapes and
   timing class.
4. **Nothing of VB goes to Google cloud backup.** The backup and data-extraction rules already
   leave out every domain; `BackupRulesTest` MUST keep passing. New files go under `filesDir` or
   `noBackupFilesDir` and are covered by the same rules.
5. **All clients use pinned mutual TLS** exactly as `docs/DESK.md` §3 to §6 say.

### 0.2 Facts checked in the code (this branch)

These shaped the design. Each was read in the source, not assumed.

| Fact | Where | What it means here |
|---|---|---|
| The app has **no WorkManager**. Background work uses `JobScheduler` directly: `AutoScan` (job 45110, charging and battery not low, **no idle requirement**, every 6 h) and `ScheduledBackup` (job 45109). `androidx.work` is not in the Gradle caches. | `catalog/AutoScan.kt:49`, `data/ScheduledBackup.kt` | The shared runner (§1.6) stays on `JobScheduler`. No new library. `AutoScan` keeps its own job and constraints. |
| `ScheduledBackup` already writes the **public** records (`Store.backupText(withPrivate = false)`) as JSON into a folder the owner picked. | `data/ScheduledBackup.kt` | Item 1 reuses that text for the public part. |
| The PC-vault key `K` is made, shown and used **only inside the REAL private area**, never under the decoy PIN (`PrivateActivity` menu, `PcVaultActivity.realSession()`). `VaultKey.get` needs no user authentication, so a background job can read it. | `pcvault/VaultKey.kt`, `ui/PrivateActivity.kt:267` | Everything private that goes to a PC is sealed with `K`. Turning it on lives in the REAL private area. |
| `.vbv` sealing is deterministic for a given `fileId` and plaintext: nonces come from `fileId[0..7]` and the chunk counter, and the meta's nonce is `fileId[0..7]·0xFFFFFFFF`. `seal(vaultKey, …)` derives the file key inside (`fileKey` = HKDF "vbv1 file"); there is no form that takes a file key. Chunks are 1 MiB; `MAX_META` is 4 MiB. | `pcvault/VaultCrypto.kt:32–96`, `docs/PC-VAULT.md` §2 | The phone can recompute any ciphertext chunk to check a PC's copy without keeping it (§1.5). The other side of the same fact: a `fileId` MUST never seal two different plaintexts (§1.5.1, §9.3). The PC needs file-key forms of seal and open (§9.3). |
| `DeskServer` is one 778-line file. It takes request bodies only for `/pair`, `/unlock` and `/lock`, at most 4 KiB. | `desk/DeskServer.kt` | Wave 1 starts by splitting routes out (§1.1), so lanes don't all edit one file. |
| `SceneFinder` is a singleton with one `current` scan; `find()` cancels whatever is running; results come back on the main thread; there is no `stop` hook; it keeps the cuts **in memory only** and not the per-step change values. `Catalog` keeps detector looks in `filesDir/catalog/`, named by an unsalted `sha(name|size)`. | `clips/SceneFinder.kt:19–88`, `catalog/Catalog.kt:51` | Item 3 needs a synchronous, stoppable scan that keeps its diffs (§5.2). Private derived files need a salted name (§0.5). |
| `Taste` never learns from the private area, from incognito, or from the practice video. 👍/👎 verdicts in Found feed it. | `catalog/Taste.kt` | Item 3's reject is a 👎 verdict, public only. |
| The detector model is fetched once from a pinned URL and checked against a SHA-256 and a size. ONNX Runtime for Android 1.22.0 is already a dependency. | `catalog/CatalogModel.kt`, `app/build.gradle.kts` | Items 7 and 8 copy that pattern on the PC. |
| A "Main part" is a clip named "Main part"; one per video. | `clips/ClipPanel.kt:1271` | Item 4 sets it from flight data. |
| Deleting or overwriting another app's gallery video needs `MediaStore.createDeleteRequest` / `createWriteRequest`, which shows a system dialog. The app has no `MANAGE_MEDIA` and no `ACCESS_MEDIA_LOCATION`. | `ui/VideoActions.kt`, `data/Trash.kt`, manifest | Background jobs can never delete or replace a gallery file on their own (§15). Locations in videos are hidden from the app until it asks for `ACCESS_MEDIA_LOCATION`. |
| **The private area is not on VB Desk or VB TV yet.** The phone serves M3 (`/unlock`, `/lock`, `library?area=private`, private mids), but `desk/` has no `PrivateMirror`, PIN pad, `SessionWatch` or `CaptureGuard`, and VB TV's Home still says "not on the TV yet". | `desk/src`, `tv/src` (no `area=private` anywhere) | The private halves of items 2, 7, 8 and 10 need the M3 clients first. They are lanes in wave 1 (§14). |
| `VideoRef.isRemote` means "the uri starts with `http://` or `https://`". The library comes from `MediaRepo` (MediaStore) and `HiddenRepo`. About 16 files open media by `uri` (`ThumbLoader`, `ScrubPreview`, `VideoTile`, `Frames`, `TrimBar`, `DragFrames`, `ClipPreview`, `Exporter`, `GifMaker`, `GridMaker`, `Copier`, `Catalog`, `SceneFinder`, `AutoFrame`, `HiddenRepo`, `PhoneLibrary`). Deleting a video calls `Store.forget`, which drops its clips. | `data/Models.kt:22`, `ui/VideoActions.kt:307` | Item 11's videos kept only on the PC need their own source in the library, one way to open them everywhere, and a delete path that never forgets (§13.5, step 3.0 in §14.6). |
| Every Store setter takes `synchronized(this)` on its own, then `changed()` runs the listeners **at once on the caller's thread**. `addClip(ref, start, end, repeat, rating, zoom)` has no name, tags or `on`. No desk route writes to Store today. | `data/Store.kt:170, 428` | `/v1/ops` needs a real batch (`Store.batch`, §1.2). |
| The library JSON a device reads holds `pos`, `views`, `last` and `speed` per video, and `Store.savePosition` changes `pos` every few seconds while anything plays on the phone. | `desk/DeskSnapshot.kt:201`, `data/Store.kt:288` | The library `rev` can't be the precondition for an edit (§1.2). |
| `Exports` (in `edits/Exports.kt`) starts `ExportService` with `ContextCompat.startForegroundService` (lines 247, 302, 312, 330), shows Toasts and returns `Boolean`. `ExportService` is `dataSync|mediaProcessing`; `DeskService` is `connectedDevice`. | `edits/Exports.kt`, manifest | Re-encodes can't start from a background job (§8.3); `/v1/jobs` needs a toast-free start that returns a job id (§9.2). |
| `ExportPlan.Options(size: Int = 1080, quality: Int = SOURCE, gif: Boolean = false)`, qualities `SOURCE`, `HIGH`, `STANDARD`, `SMALL`. `Edit.fadeMs` and `Edit.blend` are on `Edit`; `EditPart.volume`; `musicVolume` defaults to 0.3. | `player/Logic.kt:727`, `data/Models.kt:78–121` | The `/v1/jobs` wire form (§9.2); reel settings (§11.2). |
| `VaultKey.set` and `VaultKey.forget` replace or drop `K`; `VaultKey.generation` names the current one. | `pcvault/VaultKey.kt:59–97` | Everything sealed under `K` records its generation (§16, decision 2). |
| The private-area menu adds the PC-vault entry only when `!Privacy.decoy`, so the decoy menu is already one entry shorter than REAL with an empty private area. | `ui/PrivateActivity.kt:267` | A parity gap; §0.4 rule 2 fixes it and every new entry follows the same rule. |
| VB Desk already has `LoopbackProxy.kt` (public playback), `Sealer.kt` (DPAPI) and the player screen inside `Screens.kt`; `Vlc.FrameSink` draws callback frames at `maxW`. Its `shared` list holds `Models.kt`, `Logic.kt`, `Format.kt`, `HttpCore.kt`, `Bridge.kt`, `DeskMath.kt`, `DerCert.kt`, and not `VaultCrypto.kt`. | `desk/src/main/kotlin/…`, `desk/build.gradle.kts:19` | Lanes that touch these are named in §14. |
| ffmpeg 6.1 and ffprobe are installed on this Linux build host (`/usr/bin`). | | ffmpeg graphs are run for real in tests (§9.8). |
| VB Desk compiles a fixed list of the phone's plain files (`shared` in `desk/build.gradle.kts`). VB TV compiles `desk/core/`. | `desk/build.gradle.kts`, `tv/build.gradle.kts` | New pure code the PC needs goes in new `core` folders and is added to that list. |

### 0.3 Words

- **Store PC:** the one paired PC the owner chose to keep backups and moved-off videos (items 1
  and 11). A phone has at most one. Any paired PC can still do everything else.
- **Window:** a time when the phone's desk server is up and the store PC can reach it (§1.6.3).
- **Private event:** a mailbox event (§1.3) that names a private mid or a private job, or carries
  text typed in the private area. Sent only to a device whose scope is REAL.
- **Sealed event:** a mailbox event that names only opaque file or segment ids and ciphertext
  ranges (§1.3). Sent with no scope, never shown in a client's UI, never logged.
- **Became private:** a video's key enters `privateKeys`: hidden in place, moved into the vault, or
  taken by a private rule (§8.4). §0.5 says what follows.
- **Scope epoch:** a number the phone gives each scope of a device when it starts; anything bound to
  a scope (render ids, replay entries, private events) is dropped when that epoch ends.
- **Derived data:** files the phone computes from a video (scene cuts, picture prints, flight
  samples, picture vectors, suggestions, rule and copy-pair memory). Rebuildable, never backed up.

### 0.4 Rules every item keeps

1. **Public figures are public only.** Every count, picker, gate and progress figure shown outside
   the REAL private area (on the phone, on VB Desk or on VB TV) is computed with
   `Viewer(false, false)` over public records only. That covers item 3's "rated at least 5 clips"
   gate (§5.1), item 6's pickers of apps and folders (§8.1), VB Desk's "videos looked at" counter
   (§10.1, its private part reset on every lock) and every list in Settings. Each such screen gets a
   parity test: the same output with and without private videos on the phone.
2. **The private menu is the same under DECOY.** Every entry of the private area's menu, on the
   phone and on VB Desk, is there under DECOY too, backed by decoy state that lives only for the
   decoy session (memory, dropped on lock, as the decoy area keeps nothing today). PC-vault entries
   open the "make a key" screen; rule lists show an empty list whose edits go to decoy memory;
   "Free up space" says "Nothing to free"; "Include in PC backups" leads to the key screen, as it
   does under REAL without a key. This also fixes today's gap at `PrivateActivity.kt:267` (§0.2).
   `PrivateMenuParityTest` checks that the menu's items are identical under DECOY and REAL-empty.
3. **Becoming private cleans up after itself** (§0.5).
4. **Background work never keeps a scope open** (§1.9).

### 0.5 When a video becomes private (`PrivacyShift`)

A Store listener (new `P/data/PrivacyShift.kt`, §14) runs whenever keys enter `privateKeys`. It
never shows anything outside the REAL private area. In order:

1. **Derived data on the phone.** Public derived files are named by `sha(name|size)`, which is
   unsalted, so a known file name can be confirmed from them. For a video that became private,
   every public derived file (`scenes/`, `phash/`, `flight/`, `index/…/pub/`, the suggestion inbox,
   item 6's applied pairs in `rules.xml`, item 5's "Not the same" pairs in `copies.xml`) is moved to
   private derived storage or deleted. Private derived files live under a `priv/` subfolder and are
   named by `HMAC(Dk, key)`, where `Dk` is a random 32-byte key in
   `noBackupFilesDir/derived.key`, wrapped with a Keystore AES-GCM key (alias `vb_derived_wrap`).
   Private rules' applied pairs and private copy pairs are kept apart from the public files.
   Becoming public again moves them back.
2. **DJI siblings** (`.SRT`, `.LRF`) and an app's cache copy of the same video are listed inside
   the REAL private area with **Move into the vault** or **Delete**, through the consent queue
   (§6.11, §8.3). `CopyFinder` runs on that video at once, not overnight.
3. **A public copy on the store PC** (item 11): the phone queues a sealed re-pull and then
   `store.delete` of the plain copy once the sealed one is verified (§13.6). Until that is done, a
   warning shows inside the REAL private area only.
4. **Backups:** the PC keeps only the newest public records file in plain form (§3.2), and the
   next commit rewrites it without the video, so no plain history of it stays on the PC.
5. **PC renders of it:** VB Desk keeps a list of the public renders it saved, by source mid. Inside
   a REAL scope it asks the phone which of those sources are now private (`POST /v1/renders/check`,
   §9.3) and offers to delete those files, inside the REAL private area only.

`BecamePrivateTest` (phone with `StubPhone`-side store): hide a video that was offloaded, backed up
and rendered on the PC; after the next window, no file on the PC holds its name or its plaintext
bytes (apart from a render the owner chose to keep from inside REAL), and no public derived file
on the phone names it.

## 1. Shared foundations

Most items need the same few pieces. They are built once, first (§14, waves 0 and 1).

### 1.1 Routes split out of `DeskServer` (F1, size S)

`DeskServer.kt` keeps the sockets, TLS, caps, pairing and the M1 to M3 routes. A new
`desk/DeskRoutes.kt` holds a registry:

```kotlin
interface DeskRoute {
    val feature: String                       // goes in hello.features
    val bodyCap: Long                          // 0: no body allowed
    val storeOnly: Boolean                     // also served in Mode.STORE_ONLY (§1.6.3)
    fun matches(method: String, path: String): Boolean
    /** Called with the request, the paired device and its scope; answers through [reply]. */
    fun handle(call: DeskCall): Boolean
}
object DeskRoutes { val all: List<DeskRoute> = listOf(/* one line per route file */) }
```

- `DeskCall` gives the request, a bounded body stream, the device, `scopes.state(fp, id)` with its
  scope epoch, the device's mid maps and the error helpers of §8.2 of `docs/DESK.md`. Wave 0 builds
  it with the four abilities later routes need, each with its own test, so no later lane has to
  edit `DeskServer.kt` for them:
  1. **Headers first:** the route can answer (and close) after reading only the request line and
     headers, without reading any body byte (`/put` checks its `reqId` this way).
  2. **Streamed request bodies handed to another thread:** the body stream can be passed to a
     waiting reader on another thread, with TCP backpressure, and the answer sent when that reader
     is done or gives up (`/put`).
  3. **Long polls:** a call can be parked for up to 25 s without holding a pool thread busy, and a
     second park for the same key releases the first with an empty answer (`/events`).
  4. **Streamed Range responses:** a route can stream a response it computes on the fly, honouring
     `Range` at offsets it accepts, with `416` otherwise (`/sealed`, `/jobs/{id}/result`).
- `hello.features` becomes the M3 list plus every registered route's `feature`, deduplicated, in
  registry order. It is the same for every paired device, whatever the PIN state or roles.
- **Body rules** (replacing `docs/DESK.md` §4.3's "only three routes have bodies"): a route takes a
  body only if its `bodyCap > 0`. `Content-Length` is still required (411) and
  `Transfer-Encoding` still gets 400. Over the cap: 413, connection closed. A route with a cap over
  4 KiB MUST say in this page why, and MUST read the body as a stream, never into one array.
- Unknown routes stay 404 `not_found`, byte-identical to today.

### 1.2 Two-way metadata: `POST /v1/ops` (F2, this is M4, size L)

Item 2 needs it, and items 3, 5 and 9 reuse its Store functions on the phone.

**Feature:** `ops`. **Body cap:** 256 KiB (a keyboard session sends many small batches; a bulk
rename of a playlist with 2,000 entries fits).

```
POST /v1/ops
Content-Type: application/json

{"v":1,"area":"public",
 "ops":[
  {"id":"q3Jk0x8mW1u2Yt5bVv7cAa","op":"clip.add","mid":"Qn3bxyE-wyekfeUpTkrqRB",
   "start":1000,"end":5000,"repeat":1,"rating":0,"name":"","tags":[],"zoom":null},
  {"id":"Vb81…","op":"clip.set","mid":"Qn3bxyE-wyekfeUpTkrqRB","clipId":"a1b2c3d4",
   "expect":{"start":20000,"end":26000},"end":26400},
  {"id":"Hh2Lw9…","op":"mark.add","mid":"Qn3bxyE-wyekfeUpTkrqRB","atMs":12000}]}
```

- `area` is `public` or `private`.
- `id` is a client-made op id: 16 random bytes, `b64u`, 22 characters.
- At most 500 ops per batch.
- **No global `baseRev`.** The area's library `rev` changes whenever anything in the library JSON
  changes, including `pos`, `views`, `last` and `speed` (§0.2), which the phone rewrites every few
  seconds while it plays a video, and whenever any other device writes. A keyboard session would
  get a 409 on nearly every batch and re-fetch up to 32 MiB each time. Instead each op that changes
  or removes something says what it expects of **its own target**:
  - `clip.set` and `clip.delete` carry `expect`: the clip's `start` and `end` plus every field the
    op changes, as the client last read them.
  - `playlist.set` and `playlist.delete` carry `expect: {"updated": <ms>}` from the library.
  - `mark.*`, `removal.*`, `video.set` and the `*.add` ops need no `expect`: they are deltas.
    `mark.add` of a mark that exists, `mark.delete` or `removal.delete` of one that doesn't, and
    `video.set` to the value already there succeed and change nothing.
  - The library `rev` stays only for cache checks (`docs/DESK.md` §8.4).

**Ops** (all times in ms of the video; field shapes are `Store.Codec`'s; the Store functions are
the ones the phone's own screens call today, and `StoreOps` adds a `Viewer` check around each):

| `op` | Fields | Store call on the phone | Result fields |
|---|---|---|---|
| `clip.add` | `mid, start, end`, optional `repeat, rating, name, tags, zoom, on` | new `Store.addClip(ref, clip: Clip)` overload that takes the whole clip in one write | `clipId` |
| `clip.set` | `mid, clipId, expect`, any of `start, end, repeat, rating, name, tags, zoom, on` | `Store.updateClip` | |
| `clip.delete` | `mid, clipId, expect` | `Store.deleteClip` | |
| `mark.add` / `mark.delete` | `mid, atMs` | `Store.addMark` / `Store.removeMark` | |
| `removal.add` / `removal.delete` | `mid, first, last` | `Store.setRemovals` with the list changed | |
| `video.set` | `mid`, any of `fav, tags` | `Store.setFavorite`, `Store.setTags` | |
| `playlist.add` | `name, mids` (at least one mid) | `Store.newPlaylist(name, videos, private)` | `playlistId` |
| `playlist.set` | `playlistId, expect`, any of `name, mids` | `Store.renamePlaylist`, `addToPlaylist`, `removeFromPlaylist` | |
| `playlist.delete` | `playlistId, expect` | `Store.deletePlaylist` | |

`edit.save` (through `trySaveEdit`, with `SaveEditResult.Rejected` reasons) is reserved for M5
and is not part of this roadmap.

**What the phone does**, in this order:

1. Not paired: 401. Body rules: 400, 411, 413. Store not loaded: `503 busy`.
2. `area=private` and the scope is not REAL or DECOY: `404 not_found`, byte-identical to an
   unknown route (so a public-only device learns nothing).
3. **Replay check first.** Replay entries are kept in memory per **(device, area, scope epoch)**:
   the last 2,000 op ids for 24 h with their results, and for the private area only until that
   scope ends (a `DeskScopes` listener drops every private entry of the device then). If every op
   id in the batch is already there, answer `200` with the stored results. A client that lost an
   answer can resend safely. A batch where only some ids are known: `400 bad_request`. A private
   batch resent after a lock, under a new scope, is therefore treated as new, and under DECOY gets
   the same answer as under REAL-empty.
4. **The rest runs on the main thread**, because the phone's own listeners assume it: the desk
   thread posts the batch to the main `Handler` and waits on a latch for at most 2 s. On timeout:
   `503 busy` and nothing is applied (the posted work checks a cancelled flag first).
5. **Check every op** against the current Store, with the device's mid map for the area. A mid
   not in the map (or now private for a public batch, or `inBin`): per-op `not_found`. A bad value
   (end ≤ start, a clip shorter than 0.2 s, more than 8 tags, a name over 200 characters):
   per-op `invalid`. A time past the video's known length is never refused (the phone's known
   length can be short, 4.21.1). `clip.set` checks only the fields it sets. If any op fails, **nothing is applied**:
   `422` with `{"error":{"code":"op_failed","message":"Not applied"},"failed":3,"opCode":"not_found"}`
   (index of the first failing op).
6. **Check every `expect`.** If any target no longer matches, **nothing is applied**:
   `409` with `{"error":{"code":"conflict","message":"Changed on the phone"},"conflicts":["Vb81…"]}`,
   listing only the op ids whose target changed.
7. **Apply all ops inside `Store.batch { … }`** (new, in `Store.kt`, lane 1A): it holds the Store
   monitor across the whole batch (the monitor is re-entrant, so the setters' own
   `synchronized(this)` still works), queues `changed()` instead of running listeners per setter,
   and fires it once at the end, on main. Readers on other threads (the desk pool encoding a
   snapshot, `AutoScan`, `Catalog`, the export worker) take the same monitor, so they see the
   Store before or after the batch, never half of it. Answer:

```
200 OK
{"rev":"Yx0…","results":[{"id":"q3Jk0x8mW1u2Yt5bVv7cAa","clipId":"a1b2c3d4"},{"id":"Vb81…"},{"id":"Hh2Lw9…"}]}
```

`rev` is the area's new library rev, for the client's cache. `/changes` waiters of other devices
wake as usual.

As built (lane 1A): a setter that fails after some ops were made answers
`500 {"error":{"code":"internal","message":"Not all made"}}` and keeps what was made, so the same
batch sent again is a 400 (some ids known) and the client reads the library again. A private batch
whose scope ends while it waits for the main thread makes nothing and gets the unknown-route 404.

**Store, on the phone.** Writes from a device go through new `Viewer` forms
(`Store.applyOps(v: Viewer, ops)` in a new `data/StoreOps.kt` that calls Store's own setters inside
`Store.batch`), so the private checks, decoy rules and `healEdits` still run. Public batches use
`Viewer(false, false)`; private ones `Viewer(true, scope == DECOY)`.

**Privacy:**

- A public batch can never touch a private video, edit or playlist: every mid comes from the
  device's public map, and `Store.isPrivateNow` is checked again in step 5. A playlist that holds a
  private video is not in the public map, so it can't be changed or deleted from there.
- **DECOY parity:** under DECOY the private mid map is empty, so every private op that names a
  mid or a playlist fails `not_found`, exactly as it does under REAL with an empty private area. The
  one op that could otherwise create something without a mid, `playlist.add`, requires at least one
  mid in both areas. So DECOY and REAL-empty give the same bytes for every batch (tested).
- Op ids, results and values are never logged in release builds.

**Failures:** the client keeps a queue of ops not yet acknowledged (memory only for private, see
item 2). On 409 it fetches the area's library, and for each conflicting op either re-applies the
owner's intent to the target as it now is (a changed clip end is set again) or drops it when the
target is gone ("1 change couldn't be made: the clip was deleted on the phone"), then resends the
whole batch with new op ids for the changed ops. On an I/O error it resends the same batch (same op
ids). On 422 it drops the batch and fetches again.

**Tests** (`DeskOpsTest`, Robolectric Store, fake clock): every op; atomicity (a failing third op
leaves ops one and two unapplied); a reader thread that snapshots in a loop during a 500-op batch
never sees a partial result; listeners fire once per batch, on main; the 2 s latch timeout gives 503
and applies nothing; the phone saves a playback position mid-session and the next batch still
applies; another device changes a different clip and the batch still applies; a changed target gives
409 listing only its op id; replay of a fully known batch gives the stored results; partly known
gives 400; REAL batch, then lock, then DECOY, then the same batch again gives the same bytes as
REAL-empty; a public batch naming a private mid gets the same per-op `not_found` as an unknown mid;
DECOY versus REAL-empty byte parity for 20 random batches; a private batch under NONE or PENDING is
byte-identical to an unknown route; `Privacy.unlocked` and `Privacy.decoy` untouched; the phone's
own screens see the change (a listener test).

### 1.3 The mailbox: `GET /v1/events` (F3, size M)

The phone is the only server, but several items need the phone to ask a PC or a TV for
something: "back up now", "send me bytes 0 to 8 MiB of file X", "turn this text into a vector",
"play this clip". A device keeps one long poll open on the mailbox, and the phone answers it with
whatever it has queued for that device.

**Feature:** `events`.

```
GET /v1/events?run=<run>&after=<seq>
```

```
200 OK
{"run":"k2V9xQe1aYc",
 "events":[
  {"seq":41,"type":"backup.due","at":1765800000000,"body":{"setId":"…","keep":7}},
  {"seq":42,"type":"fetch","at":1765800000100,"body":{"reqId":"…","fileId":"…","start":0,"end":8388607}}],
 "next":42}
```

- `run` is 8 random bytes (`b64u`) made when the desk server starts. A client that sends another
  `run` (or none) gets every queued event and the current `run`, and resets its own `after`.
- `after` is the last `seq` the client handled. The phone drops queued events with `seq ≤ after`.
- Answers at once when there are events after `after`. Otherwise it waits **at most 25 s**, then
  answers with `"events":[]`. One waiting `/events` per device; a second releases the first.
- **Queue:** in memory, per device, at most 256 events. An event expires after its own lifetime
  (given per type below; default 120 s). Over 256, the oldest non-sticky event is dropped.
- **Three classes of event.**
  - **Public** events name only public things.
  - **Private** events (a private mid, a private job, text typed in the private area) are queued
    only when that device's scope is REAL at that moment, and every private event of a device is
    dropped the moment its scope ends (`DeskScopes` listeners). A device under NONE, PENDING or
    DECOY therefore never sees one. Under DECOY the phone has nothing private to send anyway, so
    the mailbox looks like REAL-empty.
  - **Sealed** events carry only opaque file or segment ids and ciphertext ranges, never a mid or
    a name. They are queued with no scope (nightly backups, verify challenges, private restore and
    streaming a private offloaded video all run while the PC is locked). A client MUST NOT show
    them in its UI and MUST NOT log them, in any build.
  - What the store PC can still learn from sealed events: **when** sealed files are read, and
    which ones. For a private video kept only on the PC that is access timing, said in §15. §13.3
    reduces it: such a file is always fetched from its start in fixed runs that ignore the seek
    position, and each window adds cover fetches of random runs of other sealed files.
- **Who's online:** the phone counts a device as online while it has a `/events` waiter open, or
  had one in the last 30 s. Items 1, 8 and 10 use that.
- `/events` never `touch`es a scope (as `/changes`, `docs/DESK.md` §8.11).

**Event types** (each item defines its body):

| Type | From item | Lifetime | Class |
|---|---|---|---|
| `backup.due`, `backup.list` | 1 | while the window is open | public |
| `fetch` | 1, 7, 11 | 60 s to start | sealed for a sealed file or segment; public otherwise |
| `verify` | 1, 11 | 60 s | sealed for a sealed file or segment; public otherwise |
| `store.delete` | 11 | sticky until done | sealed (ids only) |
| `job.update` | 7 | 120 s | private when the job is private |
| `embed.text` | 8 | 10 s | private when typed in the REAL private area (§10.3) |
| `remote.play`, `remote.ctl`, `remote.stop` | 10 | 30 s | private while the session holds a private item; sent only to the session's own TV (§12.4) |

**Tests** (`DeskEventsTest`): long poll timing with a fake clock; `run` reset; `after` drops;
256 cap; expiry; a second waiter releases the first; private events queued only under REAL and
purged on every scope end reason; sealed events queued with no scope and carrying no mid or name;
DECOY and NONE see the same bytes as REAL-empty; online tracking.

### 1.4 Bytes from the PC to the phone: `POST /v1/put/{reqId}` (F4, size M)

When the phone needs bytes that only the PC has (restoring a backup, playing a video kept only on
the PC, importing a PC render), it queues a `fetch` event, and the PC answers by posting the bytes.
So the phone stays the only server and the PC never listens.

`fetch` event body:

```json
{"reqId":"cX8…22 chars","fileId":"<32 hex>","start":0,"end":8388607,"store":"backup"}
```

- `reqId`: 16 random bytes, `b64u`. Valid for this device only, once, for 60 s until the first
  body byte arrives.
- `start`/`end`: inclusive byte range of the file **as the PC stores it** (for a `.vbv`, the
  ciphertext). The phone asks for at most 8 MiB at a time (`TransferMath.CHUNK_REQ`).
- `store`: `backup`, `offload` or `render`: which folder of the PC (§3.4) the file is in. For
  sealed private data `fileId` names a **segment** (§1.5.2) or a sealed records file, not a video.

The PC answers:

```
POST /v1/put/cX8…
Content-Length: 8388608
X-VB-Total: 734003200

<bytes>
```

- `X-VB-Total` is the whole file's size on the PC.
- **Body cap:** exactly `end - start + 1`, or less only when the file ends sooner (then it MUST
  end exactly at `X-VB-Total`). Anything else: 413 or 400, connection closed.
- The phone checks the `reqId` **before reading any body byte**. Unknown, expired, used, or another
  device's: `404 not_found` and the connection is closed without reading the body.
- The body is handed to the phone's waiting reader as a stream (TCP gives backpressure). When the
  reader has taken it all: `204 No Content`. If the reader gave up meanwhile: `409 conflict`.
- A PC that can't send (file missing, disk error) posts `Content-Length: 0` with header
  `X-VB-Error: missing` or `X-VB-Error: io`; the phone answers 204 and fails that fetch.

**Feature:** `put`. **Body cap:** 8 MiB, streamed (this is the reason it is over 4 KiB).

**Tests** (`DeskUploadTest`): body never read for a bad `reqId`; wrong device; reuse; expiry;
short and long bodies; `X-VB-Error`; reader gone gives 409; a private `fetch` disappears when the
scope ends, and its `reqId` then gets 404.

### 1.5 Sending and checking whole files (F5, size L)

Items 1 and 11 move big files between the phone and the store PC and must be sure the PC's copy is
whole before anything on the phone relies on it. They share one pure core and one check.

**Pure core:** `app/src/main/java/app/videobrowser/player/transfer/core/TransferMath.kt` and
`PackMath.kt`, no Android imports, added to VB Desk's `shared` list:

- `sealedRange(plainSize, metaLen, chunkSize)`: where each `.vbv` chunk starts and ends
  (`VaultCrypto.sealedSize` gives the total).
- `chunkOf(offset)`, so a pull can resume from any chunk boundary.
- `pickChallenges(sizeOrChunks, random)`: 8 ranges, or all if 8 or fewer; for sealed data each
  range is 1 MiB on a segment's 1 MiB grid; for a plain file 8 random 1 MiB ranges.
- `challengeHash(nonce, bytes) = SHA-256(nonce || bytes)`, hex.
- `listHash(sliceHashes) = SHA-256(h0 || h1 || …)`, where `hi` is the SHA-256 of the file's i-th
  1 MiB slice (the last one shorter). This is the **whole-file hash** used everywhere below
  (`sentSha`, `/stored`, bring-back), so a resumed send only needs the hashes of slices already
  sent, kept on disk, not a re-read of the prefix.
- Constant-time hex comparison.

#### 1.5.1 One `fileId`, one plaintext

Sealing is deterministic (§0.2), so sealing **different** plaintext under the same `fileId` reuses
GCM nonces under one key: the PC, holding both, gets the XOR of the two plaintexts and can forge
that file's tags. This can happen when a private file changes in place with the same size and
modified time (an app that keeps the time, coarse time steps, a restore), and the phone resumes or
resends it under the `fileId` it had. So:

- While sealing a file the first time, the phone records the SHA-256 of each 1 MiB **plaintext**
  chunk, and of each ciphertext slice, in a side file
  `noBackupFilesDir/transfer/chunks/<HMAC(Dk, fileId)>.bin` (32 + 32 bytes per MiB; about 640 KB for
  10 GB), wrapped like the backup index.
- **Every** later seal under that `fileId` (a resume, a resend after a failed check, a re-pack,
  a verify challenge) hashes each plaintext chunk before sealing it and compares it with the
  record. On a mismatch it stops at once, before any byte of that chunk goes out, gives the file a
  **new random `fileId`**, and queues `store.delete` for the old partial or whole copy.
- A verify challenge re-seals only to hash, and sends no ciphertext, so a mismatch there leaks
  nothing; it marks the file changed (new `fileId` next plan).
- Reuse across nights (`reuse:true`) still relies on size and modified time, plus the rolling
  challenges; any challenge failure is treated as "changed", never as "resend under the same id".

#### 1.5.2 Segments: sealed data is stored in fixed-size pieces

So that the PC's disk shows only a rounded total, not how many private videos there are or how big
each is (§3.5), sealed private videos are not stored one file per video. They are packed into
**segments**: files of exactly 256 MiB (`PackMath.SEGMENT`), named by a random 16-byte `segId`.

- `PackMath.pack(files, segments)`: lays the sealed files (each a whole `.vbv`, as `VaultCrypto`
  makes it) end to end across segments; a big file spans several, small ones share one; the last
  segment is filled to 256 MiB with **padding** from AES-CTR under `HKDF(K, segId, "vbv1 pad")`, so
  the phone can recompute it for a challenge and it looks like ciphertext.
- **The mask.** A `.vbv` starts with 28 clear bytes, which would show how many files there are and
  how long each is. So the phone masks the whole segment, files and padding, as it streams:
  `maskKey = HKDF-SHA256(K, salt = segId, info = "vbv1 mask")`, and every byte is XORed with the
  AES-256-CTR keystream of `maskKey`, whose 16-byte block counter is the byte's offset in the segment
  divided by 16 (`PackMath.mask`). Without `K` a segment can't be told from random bytes, which is
  what the PC's filler is. Slice hashes, `listHash`, `/stored` and `/verify` are all over the masked
  bytes, as the PC holds them. A restore takes the mask off each piece it fetches, from its offset
  on. The mask only hides: what a restore uses is proved by the `.vbv` inside, as before.
- **Why a counter from 0 is safe:** a key belongs to one `segId`, and a `segId` to one content for
  good. Ids are 16 random bytes and never used again; where everything lies in a segment is fixed,
  and saved, before the PC is offered it; and §1.5.1 lets one `fileId` seal only one plaintext. So
  sending again, resuming and answering a challenge make the very same bytes. Re-packing puts the
  same ciphertext under a new `segId`, so under a new key. If a source changed, the stream stops
  before the changed chunk and its videos get a new `segId`.
- The phone keeps where each sealed file lives (`fileId → [(segId, offset, length)]`) in its index
  and, for backups, inside the sealed records file (§3.2), so a new phone with `K` can find it.
- Segments are immutable once verified. A segment whose live share falls under 50 % (its videos
  were deleted or brought back) is **re-packed**: its live pieces go into new segments in a later
  window, and the old segment is deleted once nothing kept refers to it. Re-packing from the phone's
  own plaintext reseals under the same `fileId` with the §1.5.1 check, which gives identical
  ciphertext; re-packing an offloaded file (no plaintext on the phone) relays the ciphertext the PC
  already has through `fetch`/`put`, unchanged.
- Private renders (§9.3) and the sealed records file are single files, not segments: a render is
  deleted as soon as its import is verified, and the records file is padded to a size bucket.

**Phone to PC** (the PC pulls; nothing new for public videos):

- A **public** file streams from `GET /v1/media/{mid}` (Range, `docs/DESK.md` §8.5).
- **Sealed** data streams from a new `GET /v1/sealed/{id}?store=backup|offload` (feature `sealed`),
  where `id` is a `segId` or a sealed records file's `fileId`. The phone builds the bytes on the fly
  from `VaultCrypto` chunks and padding, masked. `Range` is honoured on 1 MiB boundaries only
  (`bytes=<n·1 MiB>-`), otherwise `416`; that is all a resume needs. `404 not_found` for any id the
  phone did not hand to **this** device in a plan (items 1 and 11). Sealed ids are only ever handed
  out in a plan the phone made, so the route gives nothing to a device that only guesses.
  As built (lane 1B): a resume past the slices the phone recorded as sent is also `416` (the PC
  then pulls from 0), and a segment whose record on the phone is damaged is `404` with the failure
  `changed`, so the item lane gives it a new id.
- While it streams, the phone records each 1 MiB slice's hash (§1.5.1) and computes `sentSha`
  with `listHash`.

**The check** (`verify`), before anything is counted as stored:

1. The PC writes the file to `<name>.part`, flushes it to disk (`FileChannel.force(true)`),
   renames it, then **reads it back from disk** and computes its `listHash`.
2. It reports `POST /v1/stored` (feature `sealed`, body cap 4 KiB):
   `{"store":"backup","fileId":"<hex>","size":268435456,"sha256":"<hex>"}`.
   The phone compares `size` and `sha256` with `sentSha` in constant time: `200 {"ok":true}` or
   `409 conflict` (the PC deletes the file and pulls it again, at most 3 times; each pull is a
   re-seal under §1.5.1).
3. Then a **challenge**, so a PC can't pass by remembering a hash: the phone queues
   `verify {"reqId","fileId","store","nonce":"<b64u 16>","ranges":[[a,b],…]}` and the PC answers
   `POST /v1/verify/{reqId}` with `{"sha256":"<listHash, read again>","ranges":["<hex>",…]}`
   (body cap 4 KiB). The phone computes each range's hash from **its own source**: for a plain
   file by reading those bytes; for sealed data by sealing just the chunks those ranges cover again
   (deterministic, §0.2) or recomputing the padding. For an offloaded file the phone has no source,
   so it checks against the slice hashes it recorded at send time. All equal: verified. Answer
   `204`. Unknown `reqId`: 404 as in §1.4. The failure reasons are `mismatch` (a wrong hash),
   `unreachable` (an offloaded file's slices couldn't be pulled back: ask again later, never a bad
   copy), `changed`, `pc_full` and `failed`.
4. A file is **verified** only after steps 2 and 3. Items 1 and 11 say what each needs on top.

**PC side:** `desk/src/main/kotlin/app/videobrowser/desk/store/BlobStore.kt`: `.part`, force,
rename, read-back hash, range hashes, delete, free-space check (refuse below 2 GiB free plus the
file's size), and a folder lock so two VB Desk processes can't share one store.

**Tests:** `TransferMathTest` and `PackMathTest` (plain JVM, run by both builds): chunk ranges
against `VaultCrypto.sealedSize` for 0 bytes, one byte, exactly one chunk, many chunks; resume
offsets; challenge picks are in range and distinct; `listHash` of a resumed send equals that of a
whole one; packing many small and one huge file fills segments exactly, padding recomputes
byte-identically. `SealedRouteTest` (phone): the bytes of a resumed pull equal the whole one; a
range not on a 1 MiB boundary is 416; an id not in this device's plan is 404; a file changed in
place with the same size and time stops the stream before the changed chunk and gets a new
`fileId` (an instrumented cipher asserts no (key, nonce) pair ever seals two different
plaintexts). `BlobStoreTest` (desk): a crash between write and rename leaves no visible file;
read-back catches a flipped byte; a full disk refuses. `VerifyTest` (phone and a stub PC): a PC
that stored a truncated file, a PC that lies about the whole hash, and a PC that answers the
challenge from a cache all fail.

### 1.6 The background runner on the phone (F6, size M)

Items 1, 3, 4, 5, 6, 9 and 11 run work while the owner isn't using the phone. They share one
runner on `JobScheduler`, the way `AutoScan` and `ScheduledBackup` already work. **No WorkManager**
(it isn't in the caches, and the app's own jobs already do what it would).

#### 1.6.1 Pieces

`app/src/main/java/app/videobrowser/player/jobs/`:

- `NightTask.kt`: the interface.

  ```kotlin
  interface NightTask {
      val id: String                       // "backup", "suggest", "flight", "copies", "rules", "reel", "offload"
      val needs: Set<Need>                 // CHARGING, IDLE, UNMETERED, HOME_WIFI, STORE_PC
      fun due(c: Context, now: Long): Boolean
      /** Does a slice of work. Stops soon after [stop] turns true. Returns whether more is left. */
      fun run(c: Context, stop: () -> Boolean): Boolean
  }
  ```
- `NightRunner.kt`: two `JobInfo`s.
  - **Quiet job** (id 45111): `setRequiresCharging(true)`, `setRequiresBatteryNotLow(true)`,
    `setRequiresDeviceIdle(true)`, periodic 3 h, persisted. For new CPU work (suggestions, flight
    data, copies, reels, rule analysis).
  - **Home job** (id 45112): `setRequiresCharging(true)`,
    `setRequiredNetworkType(NETWORK_TYPE_UNMETERED)`, periodic 1 h, persisted. For transfers.
    It does **not** ask for idle, because idle can wait for hours and a backup should happen the
    same night.
  - Each run takes the due tasks whose `needs` hold, in a fixed order, and gives each a slice.
    It stops all tasks when `onStopJob` comes, and asks to be rescheduled when one says more is
    left.
- `NightJob.kt`: the `JobService` (one class, both ids).
- `NightState.kt`: per task, last run, last result and a short status, in its own prefs file
  `night.xml`. No names, no counts of private things. The private backup chain keeps its state
  elsewhere (§3.4).
- `HOME_WIFI` means `DeskServer`'s own rules hold: the active network is Wi-Fi with a private
  IPv4 address and no hotspot (`docs/DESK.md` §4.2). `UNMETERED` alone is not enough (a paid
  hotspot can be unmetered).
- `STORE_PC` means a store PC is paired and was seen in the last 30 days.

**`AutoScan` is left as it is**, on its own job 45110 with its current constraints (charging and
battery not low, no idle). Folding it into the quiet job would add an idle requirement and make
scans rarer, which is a behaviour change nobody asked for.

#### 1.6.2 Time limits, and transfers the owner starts

A regular job gets about 10 minutes before Android stops it (less on some phones). So every task
works in slices, keeps its own checkpoint, and is safe to stop at any byte. Nothing **automatic**
in this roadmap relies on a job running longer.

Transfers the owner taps (**Back up now**, **Restore**, **Bring back**, a **Keep only on my PC**
batch) can be many GB and must not stop when the owner leaves the screen:

- **Android 14 and later:** a **user-initiated data transfer job**
  (`JobInfo.Builder.setUserInitiated(true)`, `setRequiredNetworkType(NETWORK_TYPE_UNMETERED)`,
  `setEstimatedNetworkBytes`, permission `RUN_USER_INITIATED_JOBS`), scheduled from the tap while
  the app is visible, with its notification set through `setNotification` in `onStartJob`. The job
  runs the desk server in `Mode.STORE_ONLY` as the window does (§1.6.3). New `UserTransferJob.kt`.
  Each task has its own job id (45113 to 45128, one per place in the task list); a second tap
  while that transfer runs returns `RUNNING` and starts nothing.
- **Android 13 and older:** `DeskService` (already a `connectedDevice` foreground service), started
  from the tap in the foreground, for the length of the transfer.
- **Playing a video kept only on the PC** needs the phone's server up for `put`: the player starts
  `DeskService` from the foreground for the length of the playback (§13.3).

Heavy media work (re-encoding) is not a transfer and is never started from a job (§8.3).

#### 1.6.3 The window for the store PC

Transfers need the desk server, and Android won't let an app start a foreground service from a
background job on Android 12 and later. So:

- When **Desktop access is on** (`DeskService` running), the server is already up. The home job
  only queues `backup.due` (or the item 11 work) in the store PC's mailbox.
- When it is **off**, the home job starts a `DeskServer` **inside the job**, in a new
  `Mode.STORE_ONLY` that serves only `hello`, `events`, `put`, `sealed`, `stored`, `verify` and
  the `backup/*` and `offload/*` routes, and only to the store PC's fingerprint (every other paired
  device gets `401 not_paired`, as if unpaired). It holds a WifiLock and a partial wake lock while
  the window is open, and stops when the work is done, after 9 minutes, or on `onStopJob`.
- **One server, one port.** `StoreWindow` and `DeskService` share a `DeskServerHolder`. If the owner
  turns Desktop access on while a window is open, `DeskService` takes over the running server and
  switches it to the full mode (same socket on 39418, same mailbox), instead of binding a second
  one; the window then ends without stopping it. If a window opens while `DeskService` runs, it
  only uses that server.
- The phone does **not** announce itself on the network (no NSD). The PC finds it by itself, and
  only on the home network (§1.7).
- Settings → Backups says plainly: "At night, while charging on your home Wi-Fi, VB Player opens
  for your store PC for a few minutes."

**Tests** (`NightRunnerTest`, Robolectric `ShadowJobScheduler`): both jobs scheduled with the
constraints above; `AutoScan`'s job unchanged; a task runs only when its needs hold; `onStopJob`
stops it within one slice; reschedule when more is left; `HOME_WIFI` false on a hotspot and on a
public address; `STORE_ONLY` serves only its routes and only to the store PC (`DeskServerTest`
extended); `DeskService` starting during a window takes over the same server; a user-initiated job
is scheduled on API 34 and `DeskService` used on API 33 (`UserTransferTest`).

### 1.7 VB Desk in the background (F7, size M)

Items 1 and 11 need VB Desk running when nobody is looking.

- Settings in VB Desk: **Keep running in the tray** and **Start with Windows** (a value under
  `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`, off by default, through JNA's
  `Advapi32Util`; JNA already comes with vlcj). Compose Desktop's `Tray` API gives the icon.
- **Home network only.** When VB Desk last reached the phone it records the network it was on:
  the default gateway's MAC address (from `GetIpNetTable2` through JNA) and the adapter's network
  id. VB Desk probes or searches for the phone **only while the PC is on that same network**. On
  any other network (a café, a hotel) it sends nothing at all and shows "Away from home".
- **Finding the phone**, on the home network only: every 60 s, `GET /v1/hello` at the last host and
  port (a refused connection costs nothing). If that fails for 10 minutes, a **sweep** of the
  PC's own /24 on TCP 39418: at most 254 short connects, 16 at a time, 1 s timeout each, and a host
  is accepted only if TLS shows the pinned fingerprint. No mDNS, so VB Desk opens **no listening
  socket** (an mDNS browser binds UDP 5353, which would break "VB Desk never listens" and bring a
  Windows Firewall prompt) and needs no new library. A DHCP reservation for the phone is suggested
  in the help text. Networks larger than a /24 fall back to the last address only.
- **The synced-folder check runs again** at every start and at the start of every window, not
  only when the folder is picked (§3.4). If the store folder is now inside a synced folder, VB Desk
  pauses backups and offload and shows "Your store folder is now synced to the internet".
- `desk/.../background/Mailbox.kt`: keeps one `/v1/events` poll open while connected and hands
  events to the item that owns their type.
- Nothing about the user is sent anywhere outside the LAN. VB Desk's only internet requests in
  this whole roadmap are the two optional one-time downloads of §9.4 and §10.4.

**Tests** (`BackgroundTest` with `StubPhone`): reconnect after the phone drops; a sweep answer
with the wrong fingerprint is ignored; on another network (a different gateway MAC) nothing is
sent; the mailbox resumes with the right `after`; the Run value is written only when the setting is
on; a folder that becomes synced pauses the store.

### 1.8 PC media access (F8, size M)

Items 7 and 8 both read videos on the PC with ffmpeg. They share:

- `desk/.../media/Ffmpeg.kt`: finds and checks ffmpeg (§9.4) and starts every ffmpeg process.
- `desk/.../media/FrameGrabber.kt`: frames from **a video already on the PC** (item 11), in **one
  process per video and one sequential pass** (`-skip_frame nokey` and a `select` filter for the
  wanted times), raw RGB read from stdout into memory. Never a file. Frames of videos on the phone
  are made on the phone (§10.2).

**How every ffmpeg process is started** (`Ffmpeg.run`, one place, tested):

- **Clean environment:** `ProcessBuilder.environment()` is cleared of `http_proxy`,
  `HTTP_PROXY`, `https_proxy`, `HTTPS_PROXY`, `ALL_PROXY`, `all_proxy`, and `no_proxy=*` is set, so
  ffmpeg's http protocol never goes through a local proxy (Fiddler, an antivirus web shield, a
  company proxy) with private plaintext.
- **Inputs only through `LoopbackProxy`**, including public files already on the PC, so `file` is
  not needed: `-protocol_whitelist http,tcp` (plus `pipe` for output) and nothing else.
- **Forced, whitelisted formats:** each input has `-f` set to the demuxer VB Desk expects (`mov`
  for MP4 and MOV, `matroska` for MKV and WebM, the audio demuxer for music), and
  `-format_whitelist mov,mp4,m4a,matroska,webm,mp3,ogg,flac,wav`. A gallery "video" that is really
  an HLS playlist, a concat list or anything else is refused, so a file someone sent the owner can't
  make ffmpeg read local files or fetch internet URLs.
- **Fixed argv:** the command line holds only fixed flags, `-filter_complex_script` (ffmpeg 6) or
  `-/filter_complex` (ffmpeg 7 and later) pointing at a loopback URL, and loopback input URLs. The
  filter graph, trim times, `drawtext` text and the ASS captions document are served from
  `LoopbackProxy` memory (`http://127.0.0.1:<port>/<run token>/graph.txt`, `…/caps.ass`,
  `subtitles=` reading that URL), so no private text, name or mid is in argv. (Windows process
  auditing, Sysmon and endpoint protection tools can record command lines and upload them.) Loopback
  paths use per-job random ids, never mids.
- **Which binary:** private work runs only with VB Desk's own pinned copy (§9.4), whose SHA-256 is
  checked again at each launch. Public work may use a copy on `PATH` or one the owner set.
- ffmpeg's stderr is read into a bounded in-memory buffer and dropped. Release builds log only
  the exit code.

**Tests** (`FfmpegRunTest`): a crafted `.m3u8` and a concat list given as inputs are refused; with
`http_proxy` set to a stub proxy, no request reaches it; the recorded argv of a private edit with
captions and music holds no caption text and no mid; a changed pinned binary is refused for
private work.

### 1.9 Background work never keeps a scope open

A REAL scope ends after its idle limit (1 to 15 minutes, `docs/DESK.md` §8.7). Some private work
on a PC runs for a long time without input (private picture indexing, a private PC render,
filmstrip prefetch). That work MUST NOT keep the scope alive:

- Such requests carry `X-VB-Bg: 1`, and the phone's `touch` skips any request with it (an
  amendment to `docs/DESK.md` §8.7's touch rules, made by lane Z1).
- VB Desk's and VB TV's own idle timers count only the owner's input and playback the owner
  watches, never background fetches.
- So private indexing and private PC renders run only while the owner is actually at the PC. A
  render that outlives the scope is killed (§9.3). Inside the REAL area VB Desk says so: "Private
  work stops when the private area locks. Stay at the PC, or render on the phone."

**Test** (`BackgroundScopeTest`, phone and `StubPhone`): a worker streaming private frames for 5
minutes with no input still locks at `idleMs`, on both sides.

## 2. The hello features this roadmap adds

All are added to every paired device's `hello`, whatever its PIN state, scope or role, so
`features` tells nothing about the phone's contents.

| Feature | Routes | Section |
|---|---|---|
| `ops` | `POST /v1/ops` | §1.2 |
| `events` | `GET /v1/events` | §1.3 |
| `put` | `POST /v1/put/{reqId}` | §1.4 |
| `sealed` | `GET /v1/sealed/{id}`, `POST /v1/stored`, `POST /v1/verify/{reqId}` | §1.5 |
| `backup` | `GET /v1/backup/plan`, `POST /v1/backup/commit`, `POST /v1/backup/inventory` | §3 |
| `offload` | `GET /v1/offload/plan`, `POST /v1/offload/inventory` | §13 |
| `filekey` | `POST /v1/filekey` | §9 |
| `jobs` | `GET/POST /v1/jobs`, `POST /v1/jobs/{id}/cancel`, `GET /v1/jobs/{id}/result`, `POST /v1/jobs/import`, `POST /v1/renders/check` | §9 |
| `index` | `GET /v1/index/todo`, `GET /v1/index/frame/{mid}`, `POST /v1/index/put`, `POST /v1/index/vocab`, `POST /v1/index/text/{reqId}` | §10 |
| `flight` | `POST /v1/flight/put` | §6.3 |
| `remote` | `POST /v1/remote/state` | §12 |

A client MUST check for a feature before using it, and say "Update VB Player on your phone"
when it is missing (`docs/DESK.md` §8.1).

New error codes (fixed English messages, as `docs/DESK.md` §8.2):

| Status | `code` | Message | When |
|---|---|---|---|
| 409 | `conflict` | "Changed on the phone" | `/ops` when an op's `expect` no longer holds; `/stored` hash mismatch; `/put` reader gone |
| 422 | `op_failed` | "Not applied" | `/ops` op check failed |
| 409 | `no_vault_key` | "No vault key" | `/filekey` under REAL **or DECOY** when the phone has no `K` (§9.3) |
| 409 | `not_store` | "Not the store PC" | a `backup/*` or `offload/*` route from a paired PC that isn't the store PC |
| 507 | `phone_full` | "Not enough space" | a restore or bring-back that wouldn't fit on the phone |

`not_store` is safe to send: it says nothing private, only which PC the owner picked.

## 3. Item 1: automatic encrypted backups to the PC (size L)

### 3.1 What the owner sees

- **Settings → 💾 Backups to your PC.** Pick the store PC from the paired PCs, and "Keep the last
  3 / 7 / 14 / 30 backups" (default 7). A status line: "Last backup: Sun 20 Dec, 03:12 to VB Desk
  on DESKTOP-1", or "No backup for 3 nights: your PC wasn't reachable". **Back up now** and
  **Restore from your PC**. The status line, the notification and Back up now are about the
  **public part only** (§3.3), which takes seconds, so nothing here changes with what is in the
  private area.
- Backups happen on their own **at night, while the phone charges on the home Wi-Fi**, when VB Desk
  is running on the store PC (in the tray, §1.7). Nothing to tap.
- **Inside the REAL private area**, menu → **💾 Include the private area in PC backups**. It needs
  the PC-vault key (made there today) and a checked key backup (`VaultKey.backedUp`); without them
  the menu leads to the key screen first. Once on, the same screen shows "Last private backup",
  progress ("12 of 40 GB sent"), failures, and **Back up the private area now**. Under DECOY the
  entry is there too (§0.4 rule 2) and leads to the key screen, as under REAL without a key.
- **On the PC,** VB Desk → Backups lists backups by date ("Sun 20 Dec, 03:12"), with **Delete**
  and the folder they are in. It shows no sizes per backup and no counts. **Restore another
  phone's backups** is there for a lost phone (§3.6).
- After 3 nights without a public backup the phone posts a notification "VB Player couldn't back up
  for 3 nights" (no other detail). One per week at most.

### 3.2 What a backup is

One **set** per night, named by a random `setId` (12 bytes, `b64u`):

| Part | What | On the PC |
|---|---|---|
| Newest public records | `Store.backupText(withPrivate = false)`, the same JSON the existing scheduled backup and Settings restore use, now including item 11's stored refs | **one** plain file, `backup\records\latest.json`, replaced at each commit. It is the only plain records file on the PC: it opens with no key, which matters most when the phone is lost, and older plain versions are not kept, so a video that became private (or was deleted) leaves no plain history on the PC (§0.5). |
| Sealed records (every set, always) | this set's public records (so older versions can be restored), and, when the private area is included, new `Store.privateBackupText()`: the records whose key is in `privateKeys`, `privateKeys` itself, private edits and playlists, the private area's folders, clip captions, and for each private video where its sealed copy lives (`fileId` and segment pieces). **Never** the PIN or decoy hashes, `wrongPinTimes`/`wrongPinFrom`, or the vault key. It records `VaultKey.generation`. | one `.vbv` per set (meta `{"name":"records","kind":"vb-records","v":1}`), padded to a size bucket (4 MiB × 2ⁿ: the plain records beside it show how big its public half is, so a smaller bucket would say when private records are in it). Sealed with `K` when the phone has one, otherwise with `Bk`, a random key the phone keeps wrapped in its Keystore. So every set has one, of a bucket size, whether private backups are on or off. |
| Private videos (only when included) | every local, readable private video: vault files and hidden-in-place ones, each a whole `.vbv` with meta from `PcVaultExport.meta(ref)`, so the Python PC vault and the phone's existing `.vbv` import can open them once taken out of the segments | packed into 256 MiB segments (§1.5.2) |

Public videos are not copied: they are the gallery's own files. Item 11 is how a public video is
kept on the PC.

Unchanged private videos are **not sent again**: the phone keeps a backup index (§3.4), and a
private chain refers to segments the PC already holds.

Older public versions open with `K`, or on the same phone with `Bk`; on a new phone without `K`
only the newest plain file can be restored. The setup text says so.

### 3.3 Protocol (feature `backup`, plus §1.3 to §1.5)

All `backup/*` routes answer only the store PC. Another paired PC gets `409 not_store`; an
unpaired one 401. None of them needs a scope: the PC only ever gets public JSON and sealed bytes.
Every event of a private part is a sealed event (§1.3).

**Two parts, committed apart.** A set's **public part** (the newest public records and the sealed
records file) is small and commits in the same window. The **private chain** (segments) can take
many windows for a large vault; it has its own `chainId`, resumes across windows, and commits on
its own. The sealed records file of a set lists the pieces of the **last committed** chain only, so
a set never refers to a segment that isn't verified.

**Start.** When a window opens (§1.6.3) and the last good public part is over 20 h old, or a private
chain is open, the phone makes a plan and queues `backup.due {"setId":"…","keep":7}` (lifetime:
while the window is open).

**`GET /v1/backup/plan?setId=<id>`:**

```json
{"setId":"T0pX…","created":1765800000000,"keep":7,
 "records":{"fileId":"<32 hex>","size":48211,"sha256":"<hex>"},
 "sealedRecords":{"fileId":"<32 hex>","size":262144},
 "chain":{"chainId":"Lm2…","segments":[{"segId":"<32 hex>","reuse":false},
                                       {"segId":"<32 hex>","reuse":true}]}}
```

- `chain` is absent when the private area isn't included.
- `reuse:true` means the phone has a verified record that this PC holds that segment. The PC checks
  that it really has it; if not, it pulls it like a new one.
- 404 for an unknown or old `setId`.

**`GET /v1/backup/records?setId=<id>`:** the public records bytes (`application/json`, at most
32 MiB, `Range` allowed). Then `POST /v1/stored` and `verify` (§1.5) with `"store":"backup"`.

**Sealed records and segments:** `GET /v1/sealed/{id}?store=backup`, then `stored` and `verify`
for each new one. For reused segments the phone sends only a `verify` with 2 ranges each, up to 16
reused segments a night in turn, so over a few weeks every kept segment is checked again.

**`POST /v1/backup/commit`:** `{"setId":"T0pX…","part":"public"}` or
`{"setId":"T0pX…","part":"private","chainId":"Lm2…"}` (cap 4 KiB).

- `200 {"ok":true,"keep":7}` when every file of that part is verified. For `public` the PC
  replaces `latest.json`, writes the set descriptor and applies `keep` (§3.4); the phone writes
  "Last backup …". For `private` the PC writes the chain descriptor; the phone writes "Last private
  backup …" in its private state.
- `409 conflict` when something is not verified yet (the PC carries on pulling).

**`POST /v1/backup/inventory`:** the PC sends it after each commit and whenever it connects:

```json
{"sets":[{"setId":"T0pX…","created":1765800000000,
          "records":{"fileId":"<32 hex>","size":48211,"sha256":"<hex>"},
          "sealedRecords":"<32 hex>"}],
 "freeBytes":512000000000}
```

`204`. For a restore onto another phone the same body carries
`"adopted":{"label":"Pixel 7","last":1765800000000}` (§3.6).

**Restore.** The phone queues `backup.list` (the PC answers with `inventory`), shows the sets by
date, and fetches what the owner picks with `fetch` events and `POST /v1/put` (§1.4).

- **From Settings (public only):** the newest set restores `latest.json`, checked against the
  inventory's hash, through the existing restore path, which already reconciles references with
  the current library. An older date opens that set's sealed records file with `K` or `Bk` and
  restores only its public records (any private part in it is left untouched); if the phone can open neither, it says "This backup needs the
  PC-vault key", the same words whatever the private area holds.
- **From the REAL private area:** fetch the set's sealed records file, open it with `K`, then
  fetch the pieces of each private video from their segments and open them with `K`. The PC never
  holds a key for any of these (§3.5), so it can't forge them; the GCM tags and the slice hashes in
  the sealed records prove every byte.

### 3.4 What is kept where

**Phone:**

- `noBackupFilesDir/backup/index.bin`: per private video, `HMAC(Dk, VideoRef.key)` → `{fileId,
  plainSize, modified, pieces, verifiedAt, kGeneration}`, plus the segments with their live share.
  No names. Wrapped with a Keystore AES-GCM key (alias `vb_backup_wrap`), as `devices.bin` is.
  Per-file chunk hashes in `noBackupFilesDir/transfer/chunks/` (§1.5.1). Dropped when the store PC
  changes.
- `noBackupFilesDir/backup/bk.bin`: `Bk`, wrapped the same way.
- `noBackupFilesDir/backup/private.bin` (wrapped): the private chain's state, last private backup,
  progress and failures. Read only inside the REAL private area.
- `night.xml`: the **public part's** last good time and last failure kind (`unreachable`,
  `pc_full`, `failed`), and the inventory's dates. Nothing about the private chain.
- `backup.xml` (its own prefs file): the store PC's fingerprint and `keep`. The "include the
  private area" flag is kept in the PC-vault prefs (`pcvault.xml`), which are only read and changed
  in the REAL private area.
- The public records text of the current plan is held in memory until commit or the window ends.
  `K` is read into an array for each night task and zeroed when the task's slice ends.

**PC**, in the store folder (default `%LOCALAPPDATA%\VB Desk\Store\<first 16 hex of the phone fp>\`,
changeable in VB Desk):

- `phone.json` (DPAPI-sealed): the phone's label as paired and the last date it was seen, used only
  to show the folder in **Restore another phone's backups**.
- `backup\records\latest.json`, `backup\sealed\<fileId>.vbv` (sealed records files),
  `backup\seg\<segId>.seg`, `backup\sets\<setId>.json` (descriptor: `setId`, `created`, `keep`,
  the hash of `latest.json` at that commit, the sealed records id, and the id of the chain committed
  before it), `backup\chains\<chainId>.json` (its segment ids). No names anywhere outside
  `latest.json`.
- **Retention:** after a public commit, keep the newest `keep` sets; delete older descriptors and
  the sealed records files they list; delete chains no kept set refers to, then segments no kept
  chain lists. Sets and chains never committed are deleted after 48 h (their segments too, unless
  a kept chain lists them). Item 11's `offload\` folder is never touched by this.
- **Refused folders:** VB Desk MUST NOT use a store folder inside a cloud-synced folder, because
  sealed private files would then leave the home LAN (decision 2). It checks the `OneDrive`,
  `OneDriveConsumer` and `OneDriveCommercial` environment folders, Dropbox's `info.json` paths,
  Google Drive for desktop's mounted drive, and iCloud Drive's folder, and refuses with "This
  folder is synced to the internet. Choose a folder on this PC." The check runs again at every
  start and every window (§1.7). This is best effort (§15).

### 3.5 Privacy

- **The PC never gets `K`, nor a file key for any backup, offload or records file, nor the name of a
  private video.** The only file keys a PC ever gets are for render ids the phone chose itself, for
  one scope (§9.3).
- **What the PC's disk shows:** the dates of sets; one sealed records file per set in a fixed size
  bucket, whether private backups are on or off; once private backups are on, 256 MiB segments, so
  the **rounded total** of private video and when it grows. Not how many private videos, not their
  sizes. **Owner's decision (§16, Q1): fixed filler.** From the day backups are first set up, the
  store PC always holds at least 20 GiB of segments (80 × 256 MiB, `BackupStore.FILLER_SEGMENTS` in VB Desk),
  whether or not a private area is used: filler segments are padding (§1.5.2) under a random
  `segId`, under a key that is thrown away. Real ones are masked (§1.5.2), so both are random bytes to
  anyone without `K`. Filler segments are replaced by real segments as private video is
  added, so the disk shows a constant 20 GiB until private video passes that; only above 20 GiB
  does the rounded total grow. Filler is never re-packed or verified more often than real segments.
  In a folder that ever had backups from VB Player 4.22.0, some or all filler has invented headers
  like theirs (§3.9, 13).
- **Limit: filler hides nothing from someone in the owner's signed-in Windows session.** VB Desk must
  know which segments are filler, and keeps that list and each chain's segments in
  `backup\index.bin.dpapi`. DPAPI opens it for any program run as that Windows user. Such a person
  can tell filler from real segments, and so get the total of private video in steps of 256 MiB,
  below 20 GiB too, and that there is a private area. They still get no names, no count and no size
  of any one video. Filler protects against someone with the disk, or another Windows account,
  without that session. A Windows password and locking the PC are what protects the total.
- Backups never need the PIN and never open a scope. They never read `Privacy.unlocked` or
  `Privacy.decoy`.
- **Decoy parity on the phone:** the Settings status line, the notification, Back up now and every
  failure message reflect the public part only, so a phone with 50 GB of private segments still to
  send shows exactly what a phone with no private area shows. Sizes, counts and progress of private
  things are only ever shown inside the REAL private area. The decoy private area has the same entry
  (§0.4), and its Back up now leaves the same sets on the PC as an empty real area's (§3.9, 14).
  Restoring from Settings restores public records only; the private part can only be
  restored from the REAL private area.
- **Decoy parity at the PC:** the Backups screen shows dates only. The Store screen shows the
  folder, its total size and the free space, and no count or size of sealed files.

### 3.6 Failures

| What | What happens |
|---|---|
| PC off, asleep or VB Desk not running | Nothing to do; the home job tries again each hour while charging. After 3 nights without a public commit, the notification. |
| Phone's address changed | VB Desk finds it again with its home-network sweep (§1.7). |
| The window closes mid-file | The next window makes a new plan; verified files are reused; a half-pulled segment resumes from its last whole MiB after the chunk-hash check (§1.5.1). |
| A private video changes or is deleted during a pull | The chunk-hash check stops the stream before the changed chunk; the chain doesn't commit; the next plan gives the video a new `fileId` and the segments that held its old copy are re-packed later. |
| `stored` hash differs, or a challenge fails | The PC deletes the file and pulls again, at most 3 times a night; then that part fails with `failed` (the public part's failure in Settings, the private chain's only in the REAL area). |
| PC disk full | The PC posts `stored` with `{"error":"pc_full"}`. For the public part: "Your PC is out of space for backups" in Settings. For the private chain: said only in the REAL area, while public parts still commit. |
| `K` replaced or forgotten | Refused while a kept private chain depends on it (§16, decision 2). |
| Phone lost | On the new phone: pair the PC and pick it as the store PC. On VB Desk, **Backups → Restore another phone's backups**: VB Desk lists its other phone folders by label and last date only; the owner picks one and confirms **on the PC**. VB Desk then sends that folder's inventory to the new phone with `adopted`, and serves `fetch` for it. Restore public records from Settings (the newest needs no key). For the private part: set a PIN, open the private area, put the vault key back from its 34 words or `.vbkey` file, then Restore there. After a good restore VB Desk offers **Move these backups to this phone**, which renames the folder to the new phone's fingerprint; the old index isn't needed, the next nights start a new chain. Move is refused until the new phone has fetched the old folder's `latest.json` whole and made a backup after that. Without the key, the private part can't be opened by anyone (stated in the setup screen). |

### 3.7 Dependencies

None new, on the phone or the PC.

### 3.8 Tests

- **Phone, `BackupPlanTest`:** public only; with the private area; an unchanged private video is
  reused; a changed one gets a new `fileId`; the plan JSON never holds a name, key or mid of a
  private video; `privateBackupText` has no PIN or decoy hash and no break-in log; the sealed
  records file is always there and its size is a bucket size, with and without private backups.
- **Phone, `BackupRoutesTest`:** `not_store` from a second PC; 401 unpaired; `STORE_ONLY` mode
  serves these routes only to the store PC; a part commits only once all its files are verified; the
  public part commits while a private chain is still open; a reused segment the PC lacks is pulled;
  inventory stored.
- **Phone, `BackupParityTest`:** with 50 GB of private segments still pending, the Settings text,
  the notification timing and Back up now's duration class match a phone with no private area; the
  same under REAL, DECOY and locked.
- **Phone, `BackupRestoreTest`:** public restore through `put` with a hash check; an older public
  version through the sealed records file with `K` and with `Bk`; private restore end to end with a
  test `K`; a flipped byte in a segment is refused; not enough space gives the local "Not enough
  space" message.
- **Phone and desk, `AdoptRestoreTest`:** pair phone B, adopt phone A's folder (confirmed on the
  PC), restore public records, then private records with `K` from its words.
- **Desk, `BackupStoreTest`:** retention with `keep` 3; garbage collection keeps segments a kept
  chain lists; `latest.json` is replaced, never kept in versions; uncommitted sets reaped after
  48 h; `offload\` untouched; cloud-synced folders refused at pick time and at a later window (with
  faked environment variables and marker files).
- **Interop:** the Python PC vault (`desktop/`) opens a video `.vbv` taken out of a segment with the
  same `K` (as the existing VaultStore interop test does).

### 3.9 As built (wave 2)

The protocol as built is `docs/DESK.md` §8.20. Where the build differs from the text above:

1. **The PC makes the filler,** 80 × 256 MiB from the first plan (`BackupStore.FILLER_SEGMENTS` in
   VB Desk; there is no `PackMath.FILLER_SEGMENTS`). The phone sends and tracks none. Each real
   segment takes the place of one filler segment. On a nearly full disk filler gives way first.
2. **The public part and the chain go in separate plans,** public first; a chain-only plan names the
   last committed set again.
3. **The chain is committed in batches of about 8 segments (2 GiB),** so a large area never waits
   past the PC's 48 h clean-up.
4. **A segment holding a deleted or changed video is replaced as soon as nothing new is to be sent,**
   not when it falls below 50 % live. **A committed copy is never let go before another has taken its
   place:** a segment stays in every chain while the last committed chain has a video in it that is
   still on the phone's list, until a chain with that video's new copy whole is committed. It doesn't
   matter how often sending is cut off, or whether the video can be read meanwhile (card out, file
   moved). A segment the phone can't make again is only named, never sent or challenged; if the PC has
   lost one, its videos count as not backed up and are sent again.
   **The exception is a changed vault key:** copies under the old key leave the committed list at once,
   before any new copy is there. They can be restored only from the sets made before, with the old
   key, as long as the PC keeps those. (`KeyDependents` asks before a key that backups need is changed.)
   **A copy that failed a check** (`bad` in the index) stays in every chain too, as most of it may be
   good, but its videos don't count as backed up: "Last private backup" stands still and what is sent is
   less than the total until they are sent again. If the PC has no room for that, the private area says
   so. A video that can't be sent again, as it can't be read or is kept only on the PC, isn't tried
   every night; the private area says how many damaged copies there are. (For one kept only on the PC
   the date still moves on, as in 15.)
   **Order:** videos the PC has no copy of go first, in chains of their own, then those whose copy
   failed a check, in chains of their own. Only when there are none of either do
   videos move to other segments: out of those with a deleted video, those under half full when
   that makes fewer, and those 4.22.0 sent unmasked. If the PC is full during a move, what landed is
   committed, the rest is taken back, one segment is tried alone, and then the night ends as done, as
   every video is on the PC. A new video that arrives during a move goes before what is left of it.
5. **A video sent tonight can be restored from the next set on.** "Back up the private area now"
   ends with a public set for that reason, and the dialog says so.
6. **Turning private backups off commits an empty chain.** "Delete the private backups" (REAL only)
   clears what needs the vault key, so a lost key never stays stuck behind the guard of §16.
7. **`/v1/backup/inventory` has a 64 KiB body cap,** as it lists up to 30 sets.
8. **No plain `backup\chains\<id>.json` on the PC.** It would show which segments are filler.
   Chains, the filler list and which chain each set needs are in `backup\index.bin.dpapi`: sealed,
   padded to 1 MiB × 2ⁿ, there from the first plan. Set files say nothing about chains. The seal keeps
   out other Windows accounts and whoever has only the disk, not someone in the owner's signed-in
   session: they can read which segments are filler, and so the total in 256 MiB steps (§3.5).
9. **Set files are named `set-<setId>.json`,** as an id may start with `-`.
10. **Every segment has the same fixed file times,** so dates don't tell filler from real ones.
11. **After the owner deletes the newest set, the inventory leaves out `records`** for the one that is
    then newest.
12. There is no "Back up now" on the PC: the protocol has no request for it.

13. **Segments are masked (§1.5.2), since the version after VB Player 4.22.0.** 4.22.0 sent them with
    clear `.vbv` headers, from which someone at the PC could count the private videos and tell their
    sizes; VB Desk 1.2.0 made filler with invented headers to match.
    - *In the records:* a piece is `[segId, offset, length, fileOffset, 1]`. Without the fifth number
      its segment went unmasked, and it is restored as it is.
    - *Already on the PC:* unmasked segments are sent again under new ids, masked, some at a time, when
      nothing new is waiting (4), so every committed chain has a whole copy of every video. Sets from before still need the
      old ones and still restore; the PC deletes those segments when the last such set goes. Deleting
      the older backups in VB Desk gets rid of them sooner.
    - *Half sent:* a segment 4.22.0 began is never finished under its id, as that would put both
      kinds in one file and show what the mask hides. Its videos go into new segments.
    - *VB Desk's filler* goes by what may be in the folder. The plan says `"masks":true` when the phone
      masks (in every plan, private area or not) and `"masked"` for each segment. 4.22.0 says neither.
      With a phone that doesn't mask, all filler keeps invented headers (`fakeHeads()`), so its
      segments don't stand out. Once the phone masks, half the segments (40) show headers and half don't,
      for good, in every folder that ever had a phone that didn't mask (`mixed` in the index), private
      area or not. They never drop to none: a video that can't be read, or is kept only on the PC, keeps
      its unmasked segment, which would then be the only one with headers. Half is the same for
      everybody, so it says nothing. A segment from the phone takes the place of filler of its own look.
      A folder whose phone always masked never has headers. (`heads`, `masks` and `masked` in the index.)
    - *Limit of that:* it holds while neither the masked nor the unmasked segments are more than half,
      10 GiB. In such a folder, more private video than that shows as a different share of headers,
      now rather than at 20 GiB. A folder that always had a phone that masks hides up to 20 GiB.
    - **Update both apps.** New VB Desk with 4.22.0: as before, headers show on filler and segments
      alike. New phone with VB Desk 1.2.0: backups work, but all its filler shows headers and masked
      segments don't, so the segments (not the videos) can be counted until VB Desk is updated.
      4.22.0 can't bring back private videos from a backup a newer version
      made: each fails its check, nothing of it is kept, and 4.22.0 wrongly calls the PC's copy
      damaged. The backup is fine: a phone with a newer version restores it.
    - *Space:* until the sets from before go, the PC may hold both copies of the private videos.
14. **"Back up the private area now" leaves one more backup** when nothing private was sent, under
    either PIN (`BackupHub.backUpPrivate`). With no backup on the PC, the chain's session makes a set
    first, as a chain's plan names one; the set that follows is there to list the chain, so it is
    left out when there is nothing it would add. The decoy area goes through the same steps for an
    area with nothing in it, never reads the real one, and doesn't wait for a real chain on its way.
    Its failures show in the decoy session only, as the real area's show only there.
15. **A private video kept only on the PC (§13.5) can't be sent, and isn't waited for:** "Last private
    backup" goes by the videos on the phone. A copy the backup already has of one stays in it and is
    still listed. As that video can't be read, its segment stays as it is, unmasked too if 4.22.0 sent
    it, until the video is back on the phone or deleted. A restore counts it as already here while
    `StoredRepo.index` holds its file id, and otherwise fetches it from the backup into the vault.

**What the PC can still learn:** the times of backups and of traffic, and how much is sent; the
rounded total once it passes 20 GiB (someone in the owner's signed-in Windows session can work it
out below that too, from `index.bin.dpapi`, §3.5); and, by comparing the folder over time, that segments were
replaced, so that something private changed and about how much, in steps of 256 MiB. A real area with
videos whose very first backup is Back up now makes two sets, not one. In a folder that had backups
from 4.22.0, segments that went unmasked still show their headers, among as many of filler that do, and
private video past 10 GiB shows (13).

## 4. Item 2: keyboard clip marking on VB Desk (size M, after M4 and the player screen split of wave 0)

### 4.1 What the owner sees

In VB Desk's player, with a video open, the keyboard works like a video editor's:

| Key | Does |
|---|---|
| **I** / **O** | Set A / set B at the time of the frame on screen (§4.7) |
| **Shift+I** / **Shift+O** | Go to A / go to B |
| **S** | Save A–B as a clip. With a clip selected, save A–B into that clip |
| **J** / **K** / **L** | Shuttle: L plays forward at 1×, again 2×, again 4× (at most 2× for files over about 60 Mbps, which the phone's Wi-Fi can't feed faster; §4.7); K pauses; J jumps back 2 s, again 4 s, again 8 s per step (libVLC can't play backwards, §15) |
| **K+L** / **K+J**, or **.** / **,**, or **→** / **←** while paused | One frame forward / back |
| **Shift+→** / **Shift+←** | 1 s forward / back |
| **↑** / **↓** | Previous / next mark or clip edge |
| **M** / **Shift+M** | Add a mark / delete the nearest mark |
| **Enter** | Loop A–B |
| **Tab** / **Shift+Tab** | Select the next / previous clip |
| **1**–**5**, **0** | Rate the selected clip; 0 clears |
| **Delete** | Delete the selected clip |
| **Esc** | Clear A and B |
| **Ctrl+Z** / **Ctrl+Shift+Z** | Undo / redo (VB Desk's own history, sent as the opposite ops) |
| **?** | Show this table |

A filmstrip under the video (40 pictures from `/v1/thumb`, `w=160`, fetched as background
requests that never touch the scope, §1.9) shows A, B, the clips and the marks. A small line says "✓ Saved to phone" or "⏳ 3 changes waiting for the phone".

Every change is on the phone within about a second, and shows in the phone's own clip tools.

### 4.2 Where it runs

The PC (`desk/`), through `/v1/ops` (§1.2) on the phone. Changes made on the phone meanwhile reach
the PC through `/v1/changes` and a library fetch.

### 4.3 Protocol

Nothing new beyond §1.2. Ops are sent after 250 ms without a key press, or at 20 queued ops.
Each `clip.set` and `clip.delete` carries the `expect` of the clip as VB Desk last saw it, so the
phone playing a video or another device editing another clip doesn't block the batch.

### 4.4 Storage

- **Public:** the queue of unacknowledged ops MAY be kept in `pending-ops.json.dpapi` (DPAPI-sealed
  as §3.4 of `docs/DESK.md`), so a crash loses nothing. Deleted when empty.
- **Private:** the queue, undo history, A/B and filmstrip live only in `PrivateMirror` memory and
  are wiped with it.

### 4.5 Privacy

- Private videos can be marked only while VB Desk holds a REAL scope. Under DECOY the private area
  is empty, so there is nothing to mark, and `/ops` answers as for REAL-empty (§1.2).
- On a lock the owner starts (Lock button, Ctrl+L), VB Desk first sends what is queued (up to 2 s),
  then locks. On a lock it didn't start (idle, Windows lock, sleep, `locked:true`), the private
  queue is dropped silently, with no message afterwards, because a message would tell whoever sits
  down next that the private area was in use.

### 4.6 Failures

409 lists only the conflicting ops: fetch, rebase those, resend (§1.2). An op that can't be made
any more: "1 change couldn't be made: the clip was deleted on the phone". Phone gone: changes wait
(public ones survive a restart).

**As built (wave 2):** marking is in both players, public and private; **?** shows the keys. After a new
clip is saved, A and B clear and nothing is selected. A frame's time is worked out from libVLC's time
events, so a video with a variable frame rate may be off by about a frame.

### 4.7 Dependencies

None. vlcj 4.8.3 (libVLC 3) has `nextFrame()` and `setRate()`, but `setTime` has no
precise/fast switch, and a seek over the loopback proxy re-buffers a 4K HEVC stream from the phone
from its previous key frame, which costs hundreds of milliseconds to seconds per press. `getTime()`
is not frame-exact either. So:

- **Frame ring** (`D/clip/FrameRing.kt`, pure): `Vlc.FrameSink` already receives every decoded
  frame (callback-rendered at `maxW`); it now also keeps the last N of them with their times
  (N = 90, or whatever fits in 256 MB at the frame size). **←** within the ring is instant: it shows
  the stored frame. **I** and **O** take the **shown frame's** time, not `getTime()`.
- Only a step beyond the ring falls back to a seek and pause (§15).
- **L** is capped at 2× for files over about 60 Mbps (from the library's size and length); above
  that VB Desk shows "2× is the fastest for this file over Wi-Fi".

### 4.8 Tests

`KeyMapTest` (pure: key events to actions, including held keys and K+J/K+L); `FrameRingTest`
(pure: back-steps inside the ring, times of shown frames, eviction, falling back past the end);
`ClipSessionTest`
(I, O, S make the right ops; undo makes the opposite ops; batching timing with a fake clock);
`OpsQueueTest` (409 rebase, resend with the same op ids, private queue wiped on every lock reason,
public queue sealed on disk and gone when empty); `StubPhone` gains `/ops` with the phone's rules
so the round trip is tested end to end.

## 5. Item 3: overnight clip suggestions (size M)

### 5.1 What the owner sees

- A **✨ Suggested** shelf on the library's home and a tab in 🎬 Clips: cards with a short
  filmstrip, the length, the video's name and why ("Like clips you gave 5 ★", "A lively part",
  "🛩 Reveal" from item 4).
- **✓ Keep** makes it a clip. **✕ Reject** removes it and teaches VB Player that the owner doesn't
  want scenes like that. Swipe right or left does the same. **Keep all from this video**.
- Suggestions nobody answered go after 30 days.
- Settings → ✨ Suggest clips from new videos (on by default once the owner has rated at least 5
  **public** clips; off before, with "Rate a few clips first so suggestions match your taste"). The
  gate counts with `Viewer(false, false)` over public records only (§0.4 rule 1), so private
  ratings never change what Settings shows.

### 5.2 Where it runs

The phone, as the `suggest` task of the quiet job (§1.6: charging, battery not low, idle).

For each new public video (local, at least 20 s long, not looked at for suggestions yet), newest
first, **as many as fit in the slice**: the task stops after 8 minutes of work per job run, not after
a number of videos. A 4K HEVC drone file can take minutes on its own, so a night of 3-hourly slices
gets through a handful of long videos or a few dozen short ones; that is said in Settings ("Looks at
new videos while the phone charges").

**`SceneFinder` is split** (lane 2D). Today it is a singleton with one `current` scan, and `find()`
cancels whatever runs, with main-thread callbacks and no stop hook (§0.2), so a background task and
the owner's own scan would cancel each other. It becomes:

- `SceneScan(frames: FrameSource, stop: () -> Boolean)`: synchronous and pure-driven, returns the
  cuts **and the per-step change values** (needed for "liveliness"), and saves its progress every
  50 steps to `filesDir/scenes/<sha(key)>.part`, so a long video carries on in the next slice
  instead of starting over.
- `FrameSource`: an interface; on the phone `MediaMetadataRetriever.getScaledFrameAtTime`, in JVM
  tests a fake, so tests don't depend on Robolectric shadowing the retriever.
- `SceneFinder` stays as the thin UI wrapper the screens use today. When the owner starts a scan,
  the background task steps aside (pauses and gives up the retriever), as `AutoScan` already does
  for `Catalog`.
- For suggestions the scan **skips the exact-frame refinement** (about 80 × 8 `OPTION_CLOSEST`
  frames per video): key-frame accuracy is enough for a suggestion. **Keep** refines the two cuts of
  that one clip.

1. Scene cuts from `SceneScan`, now **kept on disk** for public videos (§5.4).
2. Detector looks from `Catalog` if the detector model is there (the `scan` task already does
   this).
3. `SuggestMath.candidates`: segments between cuts, 3 to 20 s; a longer scene is split into 8 to
   12 s windows at its strongest picture changes. Segments that overlap an existing clip by more
   than half, or a rejected stretch, are dropped.
4. `SuggestMath.score`: the taste estimate over the segment's scenes (`TasteMath`, from ratings
   and verdicts), plus how lively it is (`SceneScan`'s change values), plus a little for newer
   videos. At most 5 per video; the inbox keeps the best 50.

### 5.3 Protocol

None. (VB Desk could show the inbox later through `/v1/catalog`, M8; not in this roadmap.)

### 5.4 Storage

- `filesDir/scenes/<sha(key)>.txt` (and `.part` while a scan is under way): cuts and change values
  of public videos. In the private area `SceneFinder` keeps cuts in memory only, as today. When a
  video becomes private its files here are deleted (§0.5).
- `filesDir/suggest/inbox.json`: `[{key, start, end, score, why, made}]`, public videos only.
- Keep: `Store.addClip(ref, start, end, …)`, plus a 👍 verdict on that stretch (`Taste.judge(…,
  up = true)`). Reject: a 👎 verdict (`up = false`). Both are the same verdicts 🔎 Found already
  writes, so `Taste` learns from them with no change.

### 5.5 Privacy

Private videos are never looked at, suggested or learned from, as `Taste` already rules. When a
video becomes private, its suggestions are dropped at once (a Store listener), and
`Store.isPrivateNow` is checked again on every read. The ✨ Suggested tab and shelf are hidden in
the library's private mode under REAL and DECOY alike.

As built since 4.25.0, at the owner's request: private videos can be looked at too, by a task of
its own (`VaultSuggestTask`), off until turned on in the private area (⋮ → ✨ Suggested clips) and
only while there is a PIN. It keeps its results apart (`suggest/vault.json`, `scenes-vault/`), shows
them only in the private area under REAL, teaches `Taste` nothing, and drops them when a video
leaves the private area. Under DECOY the screen is that of an empty area and its switch is the
session's own (`DecoyMemory`). The public task still never looks at a private video.

### 5.6 Failures

No detector model: suggestions use scene cuts and liveliness only, and say "A lively part". A
video deleted or moved: its entries follow `Store.relocate` or go. The job is stopped mid-video:
the scan carries on from its `.part` checkpoint next time.

**As built (wave 2):** a verdict from Keep or Reject is kept as kind `BREAK`, so a 👎 on 10 seconds never
turns down a whole action stretch in 🔎 Found. A video is scored once: suggestions already made aren't
ranked again when 🔎 looks through it later. Folders left out of the library are not looked at. The
Clips screen has a ✨ Suggested button instead of a tab.

### 5.7 Dependencies

None.

### 5.8 Tests

`SuggestMathTest` (segments from cuts, splitting long scenes, overlap rules, ranking with a fixed
taste, at most 5 per video); `SceneScanTest` (plain JVM with a fake `FrameSource`: cuts and diffs,
checkpoint and resume give the same result as one run, `stop` honoured within one step);
`SuggestTaskTest` (skips private, remote, short and practice videos; keeps cuts; stops on time, not
on count; steps aside for the owner's scan); `SuggestGateTest` (the 5-rating gate is the same with
and without private ratings); `InboxTest` (Keep makes a clip and a 👍 verdict; Reject a 👎
verdict; a video turned private loses its entries; hidden in private mode under REAL and DECOY);
the existing `Taste` and `FoundMath` tests still pass.

## 6. Item 4: drone footage (size L+, with the map split out as its own M)

### 6.1 What the owner sees

For a drone video:

- **Video info** gains "🛩 Flight: 4:12 in the air, up to 87 m, 1.9 km flown".
- **Main part** set to skip the dull ends: the takeoff and landing when the file has them, and,
  more often (most files start already in the air), the **hover and gimbal fiddling** at the start
  and end. The first time, VB Player asks "Skip the dull start and end of drone videos
  automatically?" (yes / no / ask each time). An existing Main part is never replaced without
  asking.
- **✨ Suggested** (item 3) gets "🛩 Reveal" and "🛩 Fast pass" clips.
- **🗺 Map** (Library → ⋯ → Map, and a button in video info): flights as lines, clips as pins.
  Tap a pin to play the clip; tap a line to open the video at that point.

### 6.2 Which videos are drone videos, and how files really arrive

How DJI files reach a phone, which shaped this:

- The **4K originals and their `.SRT` sidecars usually stay on the drone's SD card** and get copied
  to the PC, not the phone. So the phone often has neither, and SRT-driven Main parts on the phone
  are the less common case; VB Desk reading the SRTs on the PC (§6.3, source 2) is the common one.
- DJI Fly's `video_cache` lives under `Android/data/dji.go.v5/…`, which MediaStore doesn't index
  on Android 11 and later, so VB Player never sees it. What the phone does see are DJI Fly's
  **album saves** in `DCIM/DJI Album`, named like
  `dji_fly_20261220_143005_42_1765800000000_video.mp4`.
- Long flights are split into files of about 4 GB (`DJI_0042.MP4`, `DJI_0043.MP4`), so takeoff and
  landing can sit in different files.

A video is a drone video if any of: the name matches `DJI_0042.MP4`,
`DJI_20261220143005_0042_D.MP4` or `dji_fly_<yyyymmdd>_<hhmmss>_<n>_<epoch ms>_video.mp4`;
MediaStore's `OWNER_PACKAGE_NAME` is a DJI app (`dji.go.v5`, `dji.go.v4`, `dji.pilot`), which
Android 11's package visibility shows only with a `<queries>` entry for those packages (added to
the manifest by Z3); or the file has a `djmd` track (§6.3). `DjiDetect` is pure and checks the name
and the package; the box reader adds the track check.

**Split files are one flight:** consecutive DJI names from the same minute whose lengths and times
join up are grouped, and the Main part's start is looked for in the first file and its end in the
last.

### 6.3 Where the flight data comes from, in order

1. **The `.SRT` file next to the video on the phone**, when the owner copied it there or DJI wrote
   it there ("Video captions" on in DJI Fly).
   - Android 13 and later don't list `.SRT` files to an app with only video access, so the owner
     picks the drone folder once (Settings → 🛩 Drone videos → Pick the folder with your drone's
     files; `ACTION_OPEN_DOCUMENT_TREE`, permission kept). VB Player matches by base name.
2. **The `.SRT` files on the PC** (VB Desk → Settings → 🛩 Drone files on this PC: the owner picks
   the folder where SD cards are copied). VB Desk parses them with the same shared `SrtParser`,
   matches each to a phone video by the DJI name, the timestamp and index in the name, and the
   length, and sends the samples with `POST /v1/flight/put` (feature `flight`, body cap 1 MiB):
   `{"mid":"Qn3b…","samples":"<base64 of the FlightStore format>"}`, `204`. Public mids only, unless
   the device's scope is REAL; any other mid gets `404 not_found`, identical to an unknown route.
   This is location data, but it stays on the home LAN and ends on the phone, which is the hub.
3. **Embedded `djmd` telemetry** (newer DJI models). It is a protobuf stream in an MP4 data track,
   not documented by DJI. **Experimental**, off by default, and turned on only for models whose
   files pass fixtures taken from the owner's own drone (§15). VB Player's own MP4 box walker and a
   minimal protobuf reader, no library.
4. **The MP4's location** (`©xyz`, ISO 6709): the start point only, so a pin but no Main part.
   Android hides it unless the app holds **`ACCESS_MEDIA_LOCATION`** (new permission, asked only
   when the owner turns on drone features or opens the map) and opens the file through
   `MediaStore.setRequireOriginal`.
5. **Nothing:** no automatic Main part, no flight suggestions; the map leaves the video out. The
   owner can still set a Main part by hand as today.

**Caption styles read** (fixtures from real files of both, made by the lane):

- The per-frame bracketed style: a cue per frame with `FrameCnt` and `DiffTime` lines and
  `[latitude: 47.123456] [longitude: 8.123456] [rel_alt: 25.300 abs_alt: 512.120]`, sometimes with
  `[gb_pitch: -30.0]`.
- The older Mavic style: `GPS(8.1234,47.1234,18) … H 25.3m H.S 3.2m/s`, with **longitude first**.

Unknown fields are ignored. Cue times are used as given, then scaled to the video's length if they
drift by more than 1 %.

DJI Fly's album copies normally have no `.SRT` and no `djmd`. Item 5 pairs them with the original
(by the names first, §7.2); the original's flight data then covers the clips moved onto it.

### 6.4 What is worked out (`FlightMath`, pure)

- Samples are smoothed (1 s median for height, 2 s for speed). Ground speed comes from successive
  positions (haversine).
- **Takeoff ends** at the first moment the relative height reaches 5 m, or reaches 3 m and the
  climb has slowed under 0.5 m/s for 2 s. **Landing starts** at the last moment above 5 m before
  the final descent to under 1.5 m.
- **Still ends:** at a start or end that is in the air, a stretch of at least 3 s where ground speed
  stays under 0.5 m/s, height changes under 0.3 m/s and (when the SRT has `gb_pitch`) the gimbal
  moves less than 2°/s or only the gimbal moves, is cut, up to 60 s at each end.
- The Main part must be at least 10 s, otherwise none is set.
- **Reveal:** the gimbal tilting up from below −45° to above −20° within 2 to 8 s (when the SRT has
  `gb_pitch`), or else climbing faster than 1.5 m/s for 3 s while moving faster than 1 m/s. A 3 to
  10 s suggestion around it.
- **Fast pass:** faster than 10 m/s and lower than 30 m for at least 2 s.

### 6.5 The map (its own piece, size M)

**Decision: offline only. No tile ever comes from the internet.** A tile server would learn where
the owner flies, which is mostly where they live, and OpenStreetMap's own tile servers don't allow
offline or bulk use anyway.

- **Always available:** the flights drawn on a plain grid in true proportions (Web Mercator), with a
  scale bar, a north arrow and the coordinates of the centre. It already shows where clips were
  shot relative to each other.
- **With a basemap the owner provides:** a raster **MBTiles** file (PNG or JPEG tiles). Settings →
  🗺 Map background → pick a file. It is copied into `filesDir/maps/` (Android's SQLite needs a file
  path) and read with Android's own SQLite. **The setup text recommends a region-wide or
  country-wide pack** (for example one rendered offline from an OpenStreetMap extract), not a small
  box drawn around home: asking a tile server for a box around one's house is the very leak the
  offline decision avoids.
- **Bounds:** the public map's automatic fit, its centre and the coordinates it shows are computed
  from **public flights only**. The private map, inside the REAL area, uses private flights.
- **No dependency:** a small `FlightMapView` (pan, pinch, tiles from MBTiles, lines and pins). If
  that view proves too much work, `org.osmdroid:osmdroid-android:6.1.20` (on Maven Central) is the
  fallback, and it MUST then be set to an offline-only tile source with network tile loading off.

### 6.6 Storage

- `filesDir/flight/<sha(key)>.bin` for public videos, `filesDir/flight/priv/<HMAC(Dk, key)>.bin`
  for private ones (§0.5): samples at 2 Hz (time, latitude and longitude as 1e-7 degree integers,
  relative height in decimetres, speed, gimbal pitch if known). Deleted with the video; moved when
  it changes sides.
- The picked drone folder's URI permission and the map file, in the drone prefs (`drone.xml`).

### 6.7 Privacy

- **Derived locations stay on the phone:** flight samples are not in the desk library JSON, not in
  backups' public part (they are derived data and are rebuilt), and not sent to any device.
- **But originals carry their own location.** A video sent through `/v1/media` or kept on the PC
  (item 11) is the original file, with its `©xyz` box and any `djmd` track. The offload setup screen
  says so once: "Videos kept on your PC keep the place they were filmed, as on the phone."
- **Renders strip it.** On the phone, Media3 Transformer can copy the source's location box: a test
  checks that a saved video has no `©xyz` unless the owner chose "Keep the location" (new export
  option, off). On the PC, `FfmpegPlan` MUST pass `-map_metadata -1 -map_chapters -1 -dn -sn` and
  map only the chosen video and audio streams (captions only burned in), unless that option is set
  (§9.3).
- Flights of private videos appear only on the map inside the REAL private area. The public map
  never draws them, and its bounds ignore them (§6.5). Under DECOY the private map is empty, as with
  REAL and no drone videos.

### 6.8 Failures

An unreadable or odd SRT: "Couldn't read the flight data" in video info, nothing set. No
`ACCESS_MEDIA_LOCATION`: no start pins, said on the map. A video with the GPS lost mid-flight:
samples without a fix are left out of lines and speed; heights still count for the Main part.

### 6.9 Dependencies

None (osmdroid only as the stated fallback). New permission `ACCESS_MEDIA_LOCATION`; a `<queries>`
entry for the DJI packages.

### 6.10 Tests

`SrtParserTest` (both styles from real fixtures, longitude first in the old one, missing fields,
CRLF, drift scaling, a garbage file); `FlightMathTest` (takeoff and landing, starts in the air,
still hover at both ends, gimbal-only start, a flight split over two files, too short, reveal by
gimbal and by climb, fast pass, haversine against known distances); `DjiDetectTest` (all three name
patterns, package names); `MercatorMathTest` (tile maths, fit to bounds); `MbtilesTest`
(Robolectric SQLite with a two-tile file); `FlightPrivacyTest` (private flights only in the REAL
map; DECOY map equals REAL with none; the public map's bounds and centre ignore private flights;
nothing location-related in `DeskSnapshot` JSON); `FlightPutTest` (`/flight/put` for a private mid
without REAL is the unknown-route bytes); `ExportLocationTest`; `DjmdReaderTest` only with fixtures
from the owner's files (skipped without them).

### 6.11 When a drone video becomes private

Its siblings would stay public: the `.SRT` (a full GPS track with times), the `.LRF` (a complete
low-resolution copy) and an album copy, all also visible to cloud photo apps. `CopyFinder` only looks
at MediaStore videos, so it never sees an `.LRF`. So in the hide and vault-move paths, and in private
rules (§8.4), VB Player looks up base-name siblings in the picked drone folder (`.SRT`, `.LRF`) and
album copies by name (§7.2), and lists them **inside the REAL private area only**, with **Move into
the vault** or **Delete**, through the consent queue (§8.3). `CopyFinder` runs on that video at once.

**Test** (`DroneSiblingsTest`): hiding `DJI_0042.MP4` lists its `.SRT` and `.LRF`, only in REAL;
under DECOY nothing is listed.

## 7. Item 5: matching cache copies to their originals (size M)

### 7.1 What the owner sees

Settings → 🧹 Clean up → **🛩 Smaller copies of the same video**: pairs such as "DJI_0042.MP4
(4K, 1.2 GB) and a 720p copy (180 MB)", with the two pictures side by side. **Move clips to the
original and delete the copy**, **Move clips only**, **Not the same**. "Undo" stays for a day.

It works for any app's lower-resolution copy, not only DJI Fly's.

### 7.2 How a match is found (`PHashMath` and `CopyFinder`, phone, quiet job task `copies`)

0. **Names first (DJI):** an album save `dji_fly_<yyyymmdd>_<hhmmss>_<n>_…_video.mp4` and an
   original `DJI_<yyyymmddhhmmss>_<n>_D.MP4` (or a `DJI_0042.MP4` whose recorded time matches) with
   the same time to the second and the same index are a candidate pair; picture prints only
   confirm it (steps 2 to 4). There is no `video_cache` rule: that folder isn't visible to the app
   (§6.2).
1. **Candidates otherwise:** two local videos whose lengths differ by at most max(1.5 s, 1 %), with
   the same aspect ratio (±0.02), where one has a clearly smaller picture (short side at least 1.4
   times smaller) or sits in `DCIM/DJI Album`.
2. **Picture prints:** 19 frames at 5 %, 10 %, … 95 % of the length
   (`MediaMetadataRetriever`, nearest key frame first, which is quick), each shrunk to 9 × 8 grey and
   turned into a 64-bit difference hash. Frames that are almost flat (dark, sky) are marked weak.
3. **Offset:** the copy may start a little later or earlier. For 5 frames, compare the copy at `t`
   with the original at `t + δ`, δ from −2 s to +2 s in 250 ms steps, with exact frames; keep the
   best δ.
4. **Match** when, at that δ, the mean distance is at most 8 bits and at least 16 of the 19 frames
   are within 12 bits. Fewer than 10 strong frames: "unsure", never offered on its own.
5. **Which is the original:** the larger picture; then the higher bitrate; then the older file.

### 7.3 Moving clips

New `data/StoreMerge.kt`, `Store.mergeInto(from = copy, to = original, offsetMs = δ)`:

- Clips, marks, removals and clip captions shift by δ and are clamped to the original's length; a
  clip under 300 ms after clamping is dropped. A clip the original already has (both ends within
  100 ms) is not doubled.
- Tags are joined; ⭐ fav if either was; views and play time added.
- Edit parts and playlist entries that named the copy now name the original (times shifted).
- A Main part on the original wins; otherwise the copy's moves over.
- The whole move is one undo record for 24 h.

Deleting the copy goes through the existing 🗑 Recently deleted path (`Trash`), with the system's
confirmation where Android requires it.

### 7.4 Privacy

- Only pairs **of the same kind** are offered: both public in Settings, both private inside the
  REAL private area. Under DECOY the private list is empty.
- A **public copy of a private video** is a leak waiting to happen. It is shown **only inside the
  REAL private area**, as "A public copy of this private video is still in your gallery", with
  **Hide the copy too** or **Delete the copy**. Clips never move across the line.
- Picture prints: `filesDir/phash/<sha(key)>.txt` for public videos and
  `filesDir/phash/priv/<HMAC(Dk, key)>.txt` for private ones, deleted with the video and moved when
  it changes sides (§0.5).
- `.LRF` proxies and album copies of a private video are handled when it becomes private (§6.11).

### 7.5 Failures

Frames can't be read: the video is skipped this time. A pair turns out wrong: **Not the same** keeps
the two apart for good (public pairs in `copies.xml`, private pairs in the private area's own state,
by `HMAC(Dk, key)`), and Undo restores the clips.

### 7.6 Dependencies

None.

### 7.7 Tests

`PHashMathTest` (a picture and its 4× smaller copy within 4 bits; different pictures over 20; flat
frames weak; offset search finds a 750 ms shift on synthetic frames); `CopyFinderTest` (DJI name
pairing first, then length and
aspect rules, which one is the original, unsure on dark videos, never across public and private);
`StoreMergeTest` (shift and clamp, edits and playlists follow, no doubles, undo, private records
never touched by a public merge); `CacheCopiesActivityTest` (Robolectric: public pairs in Settings;
private pairs and the public-copy-of-private warning only in REAL; DECOY empty).

## 8. Item 6: rules for new videos (size M)

### 8.1 What the owner sees

Settings → **⚡ Rules for new videos**: a short list, each with an on/off switch, in order. A rule
reads "When a new video **is in Drone** and **is longer than 1 min**, then **mark the main part**
and **add to Drone flights**".

**Conditions** (all must hold): folder is, size above/below, added within N days / older than N
days, length above/below, from an app (picked from the apps that made **public** videos on this
phone, from `OWNER_PACKAGE_NAME`) or "from a DJI drone" (§6.2), picture at least/at most 720p, 1080p
or 4K, name contains. The folder and app pickers are built from public records only (§0.4 rule 1);
the private rules screen builds its own from private records, inside REAL.

**Actions:**

| Action | Does | Light or heavy |
|---|---|---|
| ✂ Mark the main part | From flight data (item 4) when there is some, otherwise "skip N s at the start and M s at the end" as the series Main part does | light (flight data: analysis in the quiet job) |
| 🎬 Find scenes | Item 3 for that video, even if it is short or older | analysis in the quiet job |
| 🏷 Add tags | `Store.setTags` | light |
| ▶ Add to playlist | `Store` playlist add | light |
| 🗜 Shrink after N days | The 🗜 Shrink engine with the rule's size and quality | **prepared, then run with the owner in the app** (§8.3) |
| 🖥 Keep only on the PC after N days | Item 11 | resumable transfer in the home job, then consent |
| 🔒 Move to the private area | **Only in the REAL private area**, see §8.4 | vault copy in the job, then consent |

"**Run on the videos already here**" runs a rule once over everything that matches now.

### 8.2 Where it runs

The phone. `RuleMath` (pure) matches a video against a rule. Light actions run when the library
notices new videos; analysis and resumable I/O (a vault copy, a PC transfer) in the quiet or home job
(task `rules`). **Re-encoding never runs in a job:** Shrink goes through `Exports`, which starts
`ExportService` with `startForegroundService` (§0.2), and Android 12 and later refuse that from a
background job; a Transformer export also can't finish or resume inside a 10-minute slice. A rule acts on a video once: the
pair (rule id, video key) is remembered, so editing a rule doesn't redo old videos unless the owner
taps "Run on the videos already here".

### 8.3 Consent

Android lets an app delete or rewrite another app's gallery video only after the owner says yes in
a system dialog (`createDeleteRequest`, `createWriteRequest`). A background rule therefore never
deletes or overwrites by itself. It prepares the work and a card on the library's home says what is
ready:

- "3 videos ready to shrink: **Start**". Start launches the shrink exports from the foreground
  (through `ExportService`, as the 🗜 Shrink screen does today), then asks for the one system dialog
  for replacing them when they are done.
- "3 videos are on your PC: **Allow**" (item 11) and the vault copies of a private rule: the copy is
  already made and checked, and Allow shows one system dialog for all of them.

Files VB Player made itself (its own saves, the vault) need no dialog.

On Android 12 and later the owner MAY grant **Media management** (`MANAGE_MEDIA`, a special
access in Android's settings). Then Android doesn't ask each time and the cards aren't needed.
VB Player explains this and links to the setting; it never needs it.

### 8.4 Private rules

A rule that moves videos into the private area would, if it sat in Settings, tell anyone who opens
Settings under the decoy PIN that videos go to a private area that looks empty. So:

- "🔒 Move to the private area" exists **only** in the REAL private area's menu → **⚡ Move new
  videos here automatically**, with the same conditions. Those rules are stored apart
  (`filesDir/rules-private.json`) and are never shown in Settings. Under DECOY the entry is there
  too (§0.4 rule 2): an empty list whose edits live in decoy memory for that session only.
- Private rules run **before** public ones. A video a private rule takes is skipped by every public
  rule, so no public action (a tag, a playlist) can point at it.
- The video is hidden in VB Player at once (its key goes in `privateKeys`, as hiding in place does
  today), copied into the vault, and its gallery copy waits for consent (§8.3). Its DJI siblings and
  copies are listed too (§6.11), and its derived data moves (§0.5). The waiting card is shown
  **only inside the REAL private area**, never as a notification.
- **Stated plainly to the owner in that screen:** until the gallery copy is gone, other gallery
  apps still show it, and a photo app that uploads to the cloud may already have uploaded it. "If
  Google Photos backs up this folder, turn that off for it."

### 8.5 Storage

`filesDir/rules.json` (public rules), `filesDir/rules-private.json` (private rules), the public
rules' applied pairs in `rules.xml` (keys hashed with SHA-256, at most 20,000, oldest dropped), the
private rules' applied pairs apart, in the private area's own state, keyed by `HMAC(Dk, key)`, and
the waiting work in `rules-queue.json` (public) and inside the private area's own state (private).
A video that becomes private has its public applied pairs removed (§0.5).

### 8.6 Failures

An action fails (no space to shrink, PC unreachable): the rule's line says "Last run: 4 done, 1
failed" (public rules; private rules show it only in the REAL area) and tries again next night, at
most 3 times per video.

### 8.7 Dependencies

None.

### 8.8 Tests

`RuleMathTest` (every condition, AND, order, once per video, "run on existing"); `RulesTaskTest`
(light ones at library refresh, analysis and I/O in the job, **no export started from a job**, the
Shrink card's Start launches the exports from the foreground, nothing deleted or replaced without
consent, `MANAGE_MEDIA` path, private rules first and public rules skipping their videos);
`RulesPrivacyTest` (private rules never in Settings or the public backup; the DECOY entry is an
empty list whose edits are gone after lock; the waiting card only in REAL; no notification; the app
and folder pickers are the same with and without private videos).

## 9. Item 7: render on the PC (size L)

### 9.1 What the owner sees

In VB Desk, on an edit, a clip or a grid: **Save as a video**, then **Where: This PC** (shows "uses
your NVIDIA graphics card", "Intel", "AMD" or "the processor") or **The phone**. The same choices as
the phone's save screen (resolution, quality, ⚡ same as source). The Jobs screen shows both kinds
with progress, pause (phone jobs), cancel, and "Show in folder".

- A **public** video rendered on the PC is saved as MP4 in a folder the owner picks (default
  `Videos\VB Desk`). **Also put it on the phone** imports it into the phone's gallery. VB Desk
  keeps a list of the renders it saved, by source mid, so it can offer to delete them if a source
  becomes private (§0.5).
- A **private** one is sealed as a `.vbv` in the store folder's `render\` only until it is in the
  phone's vault: **Send to the phone's private area** imports it, and once the import is verified
  the `.vbv` is deleted. Keeping it on the PC is an explicit choice inside REAL ("Also keep a sealed
  copy on this PC"). Neither is possible without a REAL scope, and private work stops when the
  scope ends (§1.9).

### 9.2 Render on the phone: `/v1/jobs` (feature `jobs`, this is M6)

```
POST /v1/jobs
{"v":1,"area":"public","kind":"edit","editId":"1a2b3c4d",
 "options":{"size":1080,"quality":"standard","gif":false}}
```

- `kind` is `edit` (`editId`), `clip` (`mid`, `clipId`) or `grid` (`mids`, `sound`).
- **`options` wire form**, defined once in shared pure code (new `P/player/JobOptions.kt`, next to
  `ExportPlan.Options` and added to the desk's `shared` list, so VB Desk and the phone agree): `size` (an int, the
  short side: 480, 720, 1080, 1440 or 2160), `quality` (`"source"`, `"high"`, `"standard"` or
  `"small"`, mapping to `ExportPlan.SOURCE`, `HIGH`, `STANDARD`, `SMALL`), `gif` (bool). Missing
  fields take `ExportPlan.Options`' defaults; an unknown `quality` is `400 bad_request`.
- Body cap 16 KiB. `201 {"jobId":"<b64u 12>"}`. An unknown or private-out-of-scope target:
  `404 not_found`, the same bytes as an unknown route. `area=private` needs REAL; under DECOY the
  private area is empty, so every private target is the same 404 as under REAL-empty.
- **Starting the export.** Lane 3G adds `Exports.startJob(kind, target, options, viewer)` to
  `edits/Exports.kt`: no Toasts, and it returns a job id or a reason, instead of a `Boolean`. It
  runs on the main thread, exactly like the phone's own save buttons, so the private rules of
  exports (`stillPrivate`, `keepPrivate`) apply. It starts `ExportService`
  (`dataSync|mediaProcessing`) with `startForegroundService`. Whether Android lets that start while
  only `DeskService` (`connectedDevice`) is in the foreground MUST be checked on a real Android 14
  and Android 15 phone by lane 3G. If the start is refused
  (`ForegroundServiceStartNotAllowedException`), the job's state is `needs_phone` and VB Desk says
  "Open VB Player on the phone to start"; the export starts when the owner opens the app.
- `GET /v1/jobs`: `{"jobs":[{"jobId","area","kind","state","progress","name"}]}`, only the jobs this
  device started; private ones only while its scope is REAL. `state` is `waiting`, `needs_phone`,
  `running`, `paused`, `done`, `failed` or `cancelled`.
- `POST /v1/jobs/{id}/cancel`: `204`.
- `GET /v1/jobs/{id}/result`: a public result as `video/mp4` with `Range` (as `/media`); a private
  one only as a sealed `.vbv` stream (`application/octet-stream`, sealed on the fly with a new
  `fileId`), under REAL only. Otherwise 404.
- Progress: `job.update {"jobId","state","progress"}` events, at most one a second.
- A private job a device started is cancelled when its scope ends (`docs/DESK.md` §9).

### 9.3 Render on the PC

**Plan:** `desk/render/FfmpegPlan.kt` turns the shared `EditRenderPlan` (now added to the desk's
`shared` list, with `CaptionResolver` and `VaultCrypto`) into an ffmpeg **filter script** and a
fixed argument list, as `docs/DESK-PLAN.md` §4.2 sketches: `trim`/`atrim`, `setpts`/`atempo` for
speed, `crop`/`scale` for zoom, `volume`, `xfade`/`acrossfade`, ASS captions through `subtitles=`
on a loopback URL, `amix` for music, `xstack` for a grid. The script and the captions document are
served from `LoopbackProxy` memory; argv holds only fixed flags and loopback URLs (§1.8).

**Every plan also passes** `-map_metadata -1 -map_chapters -1 -dn -sn` and maps only the chosen
video and audio streams, so neither the location (`©xyz`) nor DJI's data streams reach the output,
unless the owner chose "Keep the location" (§6.7).

**Inputs:** loopback URLs (§1.8), always.

- A public video on the phone: `LoopbackProxy` relays `/v1/media`.
- A public video kept only on the PC (item 11): `LoopbackProxy` serves its file.
- A **private** video kept only on the PC is **streamed through the phone**, never opened on the
  PC: the phone fetches its ciphertext from the PC (`fetch`/`put`), opens it with `K`, and serves
  the plaintext on `/v1/media` to the REAL-scoped PC, like any private video. That costs the Wi-Fi
  twice; for long sources VB Desk suggests "Bring it back to the phone first" or "Render on the
  phone". The PC never gets a key for an offloaded blob.

**Decoding and encoding:**

- Decoding uses the GPU where it can: `-hwaccel d3d11va` (or `auto`), with `hwdownload` where a CPU
  filter needs the frames, and falls back to CPU decoding. 4K 10-bit HEVC decoded on the CPU would
  otherwise dominate the time.
- Encoder, first that works: `h264_nvenc` (`-preset p5 -cq 23`), `h264_qsv` (`-global_quality 23`),
  `h264_amf` (`-quality balanced -rc cqp -qp_i 22 -qp_p 22`), then `libx264` (`-crf 20 -preset
  medium`). HEVC variants when the owner picks HEVC. If a GPU encoder fails during a job, the job runs
  again once with `libx264`.
- A `format=yuv420p` (8-bit) step is placed before every H.264 encoder, because `h264_nvenc` and
  the others can't take 10-bit input: HLG and D-Log sources are converted even when not tone-mapped
  (tone mapping itself is §15).

**Private output, with no plaintext on disk:**

1. **The phone chooses the file id.** VB Desk asks for a key for a **new** file:

   ```
   POST /v1/filekey   (feature filekey, Content-Length: 0)
   → 200 {"fileId":"<32 hex>","key":"<b64u 32 bytes>"}
   ```

   - The request has **no body** (`bodyCap` 0); a PC can never name an id. A request that carries
     one anyway (for example naming a backup or offload `fileId`) gets `404 not_found`,
     byte-identical to an unknown route, answered from the headers alone (§1.1), instead of the
     usual 413. The phone makes a random 16-byte
     `fileId`, records it in memory as a **render id** bound to this device and its scope epoch,
     and drops it when that scope ends. It never derives a key for an id it handed out in a
     backup or offload plan, or one it ever saw from a PC: the request can't carry one, and the
     import below refuses any id that isn't a live render id.
   - **REAL with `K`:** `HKDF(K, fileId, "vbv1 file")`, so the phone's vault and the Python PC vault
     open the result as any `.vbv`. `K` never leaves the phone.
   - **REAL without `K`** (`VaultKey.has()` false): `409 no_vault_key`; VB Desk says "Make a
     PC-vault key on the phone first" (inside the private area).
   - **DECOY** copies REAL's answer exactly: `409 no_vault_key` when `VaultKey.has()` is false, and
     otherwise `200` with a fresh render id and `HKDF(D, fileId, "vbv1 file")`, where `D` is a random
     key in `noBackupFilesDir/desk/decoy.key` (wrapped). `decoy.key` is made **when the desk server
     is first set up**, not on first DECOY use, so its file date says nothing about the decoy PIN.
   - **NONE or PENDING:** `404 not_found`, identical to an unknown route.
   - 60 per minute per device; never logged. `docs/DESK.md` §9's `/filekey` entry says the same
     (updated with this revision).
2. ffmpeg writes **fragmented MP4 to stdout**
   (`-f mp4 -movflags +frag_keyframe+empty_moov+default_base_moof pipe:1`).
3. `PrivateSealWriter` seals that stream as VBV1 straight into `render\<fileId>.vbv.part`, with the
   new file-key forms `VaultCrypto.sealChunk(fileKey, fileId, counter, last, bytes)`,
   `sealMeta(fileKey, fileId, meta)` and `openWithFileKey` (wave 0, §14.3), because the PC has a file
   key and never `K`. The meta comes first in VBV1 but the size is known only at the end, so:
   - The header is written with `metaLen = 4096 + 16` (a meta JSON padded with spaces to exactly
     4,096 bytes, plus its tag), and the meta area is filled with **zero bytes, not encrypted**.
   - Chunks are sealed and written after it, one chunk read ahead so the last is known.
   - At the end the meta is encrypted **exactly once**, with the real size, and written into the
     reserved area. The meta nonce (`fileId[0..7]·0xFFFFFFFF`) therefore seals one plaintext only;
     sealing a placeholder first and re-sealing later would reuse it.
   - Then flush, rename, read back, and check the GCM tags once.
4. The key lives in one array, zeroed when the job ends, fails or is cancelled.
5. The scope ends during the job: ffmpeg is killed, the `.part` is deleted (it is sealed anyway),
   the key zeroed.

**Back to the phone:** VB Desk can't call the phone, so it tells the phone that a render is
waiting:

```
POST /v1/jobs/import   (body cap 4 KiB)
{"fileId":"<32 hex>","store":"render","area":"private"}
```

- `area=public`: the phone answers `204` and pulls the MP4 with `fetch` and `put` (§1.4) into
  `Movies/VB Player`.
- `area=private` needs a REAL scope **and** a `fileId` that is a live render id of this device and
  scope epoch; anything else is `404 not_found`, identical to an unknown route. The phone pulls the
  `.vbv`, opens it with `K` into the vault, and checks it as the remote-cut return already is
  (`docs/PC-VAULT.md` §4); then it queues `store.delete` for `render\<fileId>.vbv` unless the owner
  chose to keep it. Under DECOY with a live (`D`) render id the phone answers `204`, fetches the
  bytes and drops them, so the timing matches; under DECOY there is nothing private to render
  anyway.

**Renders of videos that became private** (§0.5): `POST /v1/renders/check` (feature `jobs`, body
cap 64 KiB) `{"mids":["<public mid at render time>",…]}` → `200 {"private":["…"]}`, only under a
REAL scope; under DECOY the answer is always `{"private":[]}`, as REAL with nothing private; under
NONE and PENDING `404 not_found`, identical to an unknown route. The phone resolves the mids against
the device's mid key, so it answers only about mids it gave that device. VB Desk then offers, inside
the REAL area only, "2 saved videos on this PC show videos that are now private: **Delete**".

### 9.4 How ffmpeg gets onto the PC (decision)

In this order:

1. A path the owner set in VB Desk's settings (public work only).
2. `ffmpeg.exe` on `PATH` (public work only).
3. VB Desk's own copy in `%LOCALAPPDATA%\VB Desk\tools\ffmpeg-<version>\` (public and private
   work; its SHA-256 is checked again at each launch for private work, §1.8).
4. Else VB Desk offers **Get ffmpeg (once)**:
   - From **one fixed URL of a permanent, versioned release asset in `.zip` form** (a numbered
     release of a known Windows x64 build that includes NVENC, QSV and AMF, not a rolling nightly
     autobuild, whose links expire), with its **size and SHA-256 written into VB Desk's code**. The
     lane that builds this MUST download that build once, check that it runs and lists
     `h264_nvenc`, `h264_qsv` and `h264_amf`, and record the three values. A VB Desk without them
     MUST NOT offer the download. A newer build is taken only through a VB Desk update that changes
     the pinned values ("A newer ffmpeg is available with this update").
   - A plain GET: no cookies, no `Authorization`, a generic `User-Agent` (Java's default), nothing
     about the user or the PC. **Redirects:** at most 2, HTTPS only, and only to a fixed list of
     hosts written next to the URL (for a GitHub release: `github.com`,
     `objects.githubusercontent.com`, `release-assets.githubusercontent.com`); the signed query
     string a CDN redirect carries is accepted as given, and nothing is added to it. The system
     proxy is used if there is one.
   - The SHA-256 and the size are checked before anything is unpacked. Only `ffmpeg.exe` and
     `ffprobe.exe` are kept. A mismatch deletes everything and says so.
   - ffmpeg is GPL software: VB Desk doesn't bundle it in its installer; the owner downloads it,
     and VB Desk links to its licence.

**Checks** (`Ffmpeg.probe`): `-version` must be 6.0 or newer; `-hide_banner -encoders` lists the
encoders; each GPU encoder is then **tried** for real
(`-f lavfi -i testsrc2=size=1280x720:rate=30 -t 1 -c:v <enc> -f null -`, 15 s limit), because a
listed encoder doesn't mean the card and driver are there; `-hwaccels` lists `d3d11va`. The results
are kept in `%LOCALAPPDATA%\VB Desk\media.json` with the ffmpeg path, version and SHA-256, and
probed again when any changes.

### 9.5 Privacy

- No private plaintext on the PC's disk: ffmpeg reads from loopback and writes to a pipe; the
  filter script and captions come from loopback memory, never a temp file (§1.8). ffmpeg's own
  process memory holds frames while it runs (the threat model already leaves out malware running as
  the user).
- ffmpeg's command line holds fixed flags and loopback URLs with per-job random paths, never names,
  mids or caption text. Output names are never passed to ffmpeg.
- **On any lock** (the owner's, idle, Windows lock, sleep, `locked:true`) every private job row
  and every private render is removed from VB Desk's UI at once; the Jobs screen afterwards looks as
  if they never were. A private render waiting for import is deleted on lock, unless the owner chose
  to keep it, and then it is listed only inside REAL.

### 9.6 Failures

ffmpeg missing: "Render on the phone" is the only choice, with **Get ffmpeg**. The phone disappears
during a render: the job fails "Lost the phone" and can start again (nothing partial is kept). The
disk fills: the job fails, its `.part` is removed. The private scope ends: the job is killed (§1.9).
HDR sources: see §15.

### 9.7 Dependencies

None in Gradle. ffmpeg is an outside program found or downloaded as §9.4 says.
`com.github.kokorin.jaffree:jaffree:2024.08.29` and `org.bytedeco:ffmpeg-platform:8.1.2-1.5.14`
are on Maven Central and were considered: Jaffree adds little over `ProcessBuilder`, and the
bytedeco build is very large and doesn't promise NVENC, QSV or AMF. Neither is added.

### 9.8 Tests

- `FfmpegPlanTest`: golden scripts and argument lists for trims, speed, fades, zoom, captions,
  music, a grid; every plan has `-map_metadata -1 -map_chapters -1 -dn -sn` and explicit maps unless
  "Keep the location" is set; `format=yuv420p` before H.264 encoders.
- `FfmpegGraphRunTest` (**runs when ffmpeg is present**, as on this build host): every plan's graph
  is executed against `lavfi` `testsrc2` and `sine` inputs served through a test `LoopbackProxy`,
  and the output is checked with `ffprobe` (streams, length, no data stream, no location tag), so a
  graph that is valid text but wrong for ffmpeg fails here.
- `FfmpegProbeTest` (version and encoder parsing; probe results from a fake process runner; CPU
  fallback); `FfmpegDownloadTest` (against a local HTTP stub: wrong hash, wrong size, partial file
  removed, no cookie or `Authorization` sent, a redirect to an unlisted host refused, a third
  redirect refused, only the two `.exe` kept).
- `PrivateSealWriterTest`: a fake ffmpeg streams bytes; the `.vbv` opens with `VaultCrypto` and the
  key, and with the Python vault; the padded meta reads back; the `.part` never holds an encrypted
  meta before the final write; an instrumented cipher asserts the meta nonce is used exactly once
  per `fileId`; no file appears in temp folders; the key array is zeroed; a scope end kills it.
- Desk `NothingOnDiskTest`, a private edit **with captions and music**: no new file anywhere but the
  sealed `.part`/`.vbv`, and the recorded argv holds no caption text and no mid.
- Phone `FileKeyTest`: a request whose body names a known backup or offload `fileId` gets the
  unknown-route bytes, and no key; REAL with `K` gives a new id each time;
  REAL without `K` is 409; **DECOY with and without `K` matches REAL-empty with and without `K`**
  (status, shape, timing class); NONE identical to an unknown route; rate limit; `decoy.key` exists
  from server setup on.
- Phone `JobsRouteTest`: the options wire form maps to `ExportPlan` constants; adapter over
  `Exports.startJob`; `needs_phone` when the start is refused; private only under REAL; cancel on
  scope end; result ranges; sealed result opens with `K`; **a private import whose `fileId` was not
  issued as a live render id (a backup or offload id, another device's, an old scope's) gets the
  unknown-route bytes**; import under DECOY matches REAL-empty; `renders/check` under DECOY matches
  REAL with nothing private.

## 10. Item 8: picture search (size L)

### 10.1 What the owner sees

In the library's search box, a **🖼 Pictures** chip. Typing "pool" or "Christmas lights" lists the
moments that look like it, best first, grouped by video, each with its picture; tap to play from
there. While VB Desk is running, any words work. Without it, a built-in list of about 1,000 common
things (pool, beach, snow, dog, birthday cake, fireworks, Christmas lights, …) works, and other
words say "Open VB Desk on your PC to search for that".

VB Desk → Settings → **🖼 Picture search**: "Get the picture model (about 155 MB, once)", then it
works through the phone's videos in the background **while the phone charges on the home Wi-Fi**,
and shows "1,240 of 3,000 videos looked at". That figure counts **public videos only**; the private
part of the work is shown only inside the REAL area and reset on every lock (§0.4 rule 1). Public
indexing never needs to be watched. Private indexing runs only while the owner is at the PC with
the private area open (§1.9).

### 10.2 Where it runs

- **Phone: the frames.** Frames are made **on the phone**, with its hardware decoder
  (`MediaMetadataRetriever.getScaledFrameAtTime` with `OPTION_CLOSEST_SYNC`, short side 224), and
  sent as small JPEGs (roughly 10 to 20 KB). Pulling frames with ffmpeg over `/v1/media` instead
  would read about one GOP per frame (megabytes for 100 to 150 Mbps 4K HEVC) and decode it on the
  PC's processor: close to streaming every file whole, terabytes and tens of hours for a library of
  3,000 videos. The phone also decides what to look at, keeps the results, and does the searching (a
  scan over small vectors; about 50 ms for 100,000 moments).
- **PC: the model and the maths.** ONNX Runtime for Java, CPU only (about 40 to 80 ms per frame on
  one thread for the 8-bit ViT-B/32, so roughly 750 to 1,500 frames a minute; getting frames, not
  the model, is the slow part). For videos **already on the PC** (item 11) VB Desk makes the frames
  itself with `FrameGrabber` in one sequential pass per video (§1.8).
- The lane's done criteria include a **measured** frames-per-minute figure for one 4K HEVC drone
  file, end to end (phone frame, Wi-Fi, PC vector), written into this section.

### 10.3 Protocol (feature `index`)

**`GET /v1/index/todo?model=clip-b32-q8&max=50`:**

```json
{"items":[{"mid":"Qn3b…","durationMs":93000,"times":[0,4200,9800,15000]}]}
```

- Videos with no vectors for this model yet, newest first. `times`: one per scene from the kept
  cuts (§5.4) or the detector's looks, or every 5 s when there are none; at most 120 per video.
- **Only while the phone charges on the home Wi-Fi.** Otherwise `{"items":[],"wait":"charging"}`
  (the same for every scope), and VB Desk waits.
- Public videos only, **unless** the device's scope is REAL and the owner turned on "🖼 Picture
  search in the private area" in the REAL private area's menu. Then private videos are listed too,
  with their private mids.
- 404 `not_found` for an unknown `model`.

**Frames:** `GET /v1/index/frame/{mid}?atMs=<ms>` → `200 image/jpeg` (short side 224, quality 85,
at most 64 KiB), made as §10.2 says, at most 2 at once. Same charging rule (`503 busy` with
`Retry-After: 60` when not charging). A private mid without a REAL scope, or any unknown mid:
`404 not_found`, identical to an unknown route. Requests carry `X-VB-Bg: 1` (§1.9).

**`POST /v1/index/put`** (body cap 1 MiB, because 120 vectors in base64 are about 85 KB and a few
videos go in one request):

```json
{"model":"clip-b32-q8","mid":"Qn3b…","items":[{"atMs":4200,"v":"<base64 of 512 signed bytes>"}]}
```

`204`. A private mid without a REAL scope, or any unknown mid: `404 not_found`, identical to an
unknown route. The vectors replace what the phone had for that video and model.

**`POST /v1/index/vocab`** (body cap 1 MiB): `{"model","terms":[{"t":"pool","v":"<base64>"}]}`,
sent once per model (and when VB Desk's list changes). `204`.

**Free-text words:** the phone queues `embed.text {"reqId","model","text"}` (lifetime 10 s) to a
connected PC that has `index`; VB Desk answers `POST /v1/index/text/{reqId}`
`{"v":"<base64>"}` (body cap 4 KiB). `204`. After 3 s without an answer the phone uses the list.

- **In the library's public mode** the text may go to any connected PC with `index`.
- **In the private mode** the phone sends `embed.text` **only** when it is in the REAL private area,
  the private index is **not empty**, and the PC's scope is REAL (a private event, §1.3). In every
  other case, including the phone's DECOY area and REAL with an empty private index, it answers
  **at once** from the word list, and a word not in the list gives the same "No pictures match" for
  vocabulary and free text alike. Text typed in the phone's DECOY private area is never sent, even
  to a REAL-scoped PC.

### 10.4 The model (decision, and where it comes from)

- **CLIP ViT-B/32, 8-bit quantized ONNX**, from the Hugging Face repository
  `Xenova/clip-vit-base-patch32` (MIT licence, as OpenAI's original), pinned to commit
  `6b7c523703ae26e39be4b03774966f8571c7f523`:

  | File | Bytes | SHA-256 |
  |---|---|---|
  | `onnx/vision_model_quantized.onnx` | 89,117,001 | `583fd1110a514667812fee7d684952aaf82a99b959760c8d7dca7e0ab9839299` |
  | `onnx/text_model_quantized.onnx` | 64,504,507 | `73baab855d406190da9faa498cfedf65f15cf309f4cc7385b7b032e6d08e5c3a` |
  | `tokenizer.json` | 2,224,119 | `f7f3b7af117d467b58374797691a6438d3e6b9e9cef800dfd5dced7f697a90cd` |

  (Sizes and hashes read from the repository on 20 Dec 2026, and checked again in review:
  `X-Linked-Size` and the etags match at that commit. The lane MUST check them again when it builds
  the download.)
- Downloaded **once, when the owner taps**, with `resolve/<commit>/<file>` URLs into
  `%LOCALAPPDATA%\VB Desk\models\clip-b32-q8\`. Those answer `302` to a CDN host with a signed query
  string, so the rules of §9.4 apply: at most 2 HTTPS redirects, only to a fixed host list written
  next to the URLs (`huggingface.co` and its CDN hosts as observed by the lane), the CDN's query
  string accepted as given, no cookies or `Authorization` forwarded, a generic `User-Agent`. Size and
  SHA-256 are checked after the download **and again at each load**. The model id `clip-b32-q8`
  names this exact set.
- **Pre-processing** (VB Desk's own code): shortest side to 224 (bicubic), centre crop 224 × 224,
  CLIP's mean and standard deviation. **Tokenizer:** CLIP's byte-level BPE, written in Kotlin from
  `tokenizer.json` (`search/core/ClipBpe.kt`, pure, shared), 77 tokens.
- Vectors are 512 numbers, made unit length, then stored as signed bytes (`round(x × 127)`).
- The quantized model is a little less accurate than the full one. If tests on the owner's videos
  disappoint, `onnx/vision_model_fp16.onnx` (176,080,659 bytes) from the same commit is the next
  step, at twice the download.

### 10.5 Storage

- **Phone:** `filesDir/index/clip-b32-q8/pub/<sha(key)>.bin` and
  `…/priv/<HMAC(Dk, key)>.bin` (§0.5), each `"VBIX1"`, a count, then `(atMs int64, 512 bytes)` per
  moment; `vocab.bin`. About 0.5 KB per moment, so 100,000 moments are about 52 MB. A video's file is
  deleted when the video is, and a video that turns private (or public) has its file moved between
  `pub` and `priv`, or dropped and redone. Rebuildable, so it is not in backups.
- **PC:** the model files only. **No frames, no vectors, no index, public or private, are kept on
  the PC.** VB Desk is a worker: it holds a frame and its vector in memory until the phone has
  answered `204`.

### 10.6 Privacy

- Private frames reach the PC only under a REAL scope and only with the private-area setting on,
  and live only in its memory. A scope end stops the worker at once and drops what it holds. The
  worker's requests never keep the scope open (§1.9).
- Private vectors are kept only on the phone, in `priv/`, and are read only for a
  `Viewer(private = true, decoy = false)`.
- **Decoy parity:** in the library's private mode the 🖼 chip is always there. Under DECOY, and
  under REAL when the private index is empty (setting off or not built yet), the answer is the same
  "No pictures match", at once, with nothing sent (§10.3). Whether the setting is on is shown only
  in the REAL private area's menu; under DECOY the same entry is there, backed by decoy memory
  (§0.4).

### 10.7 Failures

No model: the chip offers only the built-in list, and VB Desk shows "Get the picture model". A slow
or old PC: the worker uses one thread at low priority and pauses while VB Desk plays video. ONNX
Runtime can't start (a very old processor, or a missing Microsoft C++ runtime): "Picture search can't
run on this PC". The phone disconnects or stops charging: the worker stops and picks up from `todo`
next time.

### 10.8 Dependencies

- **VB Desk:** `com.microsoft.onnxruntime:onnxruntime:1.22.0` (Maven Central; the same version as
  the phone's `onnxruntime-android`, so both behave alike). Its jar is 139,129,141 bytes because it
  holds every platform's native library. A Gradle task (`ortWindowsJar`) rebuilds it without the
  `linux` and `osx` native folders for the Windows package (Compose's packaging can't do that by
  itself). The Windows natives need the Microsoft Visual C++ runtime (`vcruntime140.dll`,
  `msvcp140.dll`), which MUST be in the jpackage image; a smoke test loads `OrtEnvironment` from the
  packaged image on Windows (manual check, §14.9). `onnxruntime_gpu` needs CUDA installed and is not
  used; no DirectML build is on Maven Central.
- **Telemetry off:** the official Windows builds have ETW telemetry on by default. VB Desk calls
  `OrtEnvironment.getEnvironment().setTelemetry(false)` before it creates any session; a test checks
  that the call happens first.
- **Build needs Maven Central** for `onnxruntime` (it is not in the Gradle caches today; only
  `onnxruntime-android` is). It was reachable when this was written.
- **Phone:** none. (Running the text model on the phone too, for any words without the PC, is
  possible later with the phone's existing ONNX Runtime and the shared tokenizer, for a 64 MB
  download. Not in this roadmap.)

### 10.9 Tests

`ClipBpeTest` (token ids for 20 phrases against fixtures made once from the reference tokenizer);
`PreprocessTest` (golden pixels for a test picture); `EmbedderTest` (with the real model, tagged and
skipped unless it was downloaded: "a photo of a dog" scores a dog picture above a cat picture;
telemetry turned off before the session); `ModelDownloadTest` (redirect host list, hash checked
again at load); phone `IndexRoutesTest` (todo lists only public unless REAL and on; todo and frame
wait while not charging; frame and put refuse a private mid out of scope with the unknown-route
bytes; vocab kept; text round trip and the 3 s fallback; nothing sent from DECOY or from REAL with an
empty private index, and the same message at once; DECOY parity); `SearchMathTest` (byte dot
products, ranking, threshold, grouping by video); `IndexPrivacyTest` (private moments never in
public results, DECOY empty, files moved or dropped when a video changes sides or is deleted; the
VB Desk counter is the same with and without private videos); desk `NothingOnDiskTest` extended
(after indexing, no new files but the model).

## 11. Item 9: beat-synced highlight reels (size M)

### 11.1 What the owner sees

- Every **Sunday night** (charging, quiet job task `reel`), a new edit appears in 🧩 Timeline:
  "🎵 Best of 14–20 Dec", cut on the beats of a song the owner picked once (Settings → 🎵 Weekly
  reel: song, length 30 s / 60 s / 90 s / the whole song, on or off). A notification "Your week's
  reel is ready" (no names).
- It is an **ordinary edit**: the owner can reorder, trim, swap the music or delete it.
- In 🎬 Clips, with clips selected: **🎵 Beat reel from these** does the same at once, with a song
  picked then. Inside the REAL private area this works on private clips and makes a private edit.

### 11.2 How it is made (phone)

- **Beats** (`BeatMath`, pure, plus `AudioDecode` on the phone): the song is decoded with
  `MediaExtractor` and `MediaCodec` to mono 22,050 Hz; an onset curve from spectral flux (own FFT,
  1,024 samples, hop 512); tempo from the curve's autocorrelation between 60 and 180 BPM, with
  **tempo-octave correction** (of a tempo and its half or double, prefer the one in 90 to 140 BPM,
  where most pop and dance music sits, unless the other is clearly stronger); beats from a
  dynamic-programming beat tracker; then simple **bar detection**: of the four phases of every
  fourth beat, the one with the strongest summed onsets is taken as the downbeat. Result: beat times
  and downbeats, kept in `filesDir/beats/<sha(uri|size)>.txt`.
- **The reel** (`ReelMath`, pure): clips with 4 ★ or more, or 👍, made or played in the last 7
  days; best first (stars, then the taste score). Each clip gets a whole number of beats: 4 at 100
  BPM or faster, otherwise 2, more for a long clip when the song has room. The part is taken around
  the clip's middle (or its best-scored scene). Cuts fall exactly on beat times. Clips shorter than
  two beats are left out. It stops at the chosen length.
- Cuts land on **downbeats** when the clip lengths allow (a part of 4 beats starts on a bar), and
  on beats otherwise.
- The edit: parts as `EditPart`s with `volume = 0` (the song carries the sound), and on the `Edit`
  `fadeMs = 0` and `blend = false` (a crossfade would move the cuts off the beat), the song in
  `layers.music` with `musicVolume = 1.0` (its default is 0.3), saved with `EditSaves.save`.
- Saving a reel always **re-encodes**: "⚡ Same as source" would snap parts to key frames and move
  the cuts off the beat, so the reel's save screen starts at `STANDARD` and hides that choice.

### 11.3 Protocol

None. (A reel is an edit like any other: VB Desk sees it in `library`, and can render it, item 7.)

### 11.4 Privacy

The weekly reel uses **public clips only** and is a public edit. A private reel is made only by
hand inside the REAL private area. Under DECOY the private area has no clips, so the button makes
nothing (and says "No clips here yet", as under REAL-empty).

### 11.5 Failures

The song can't be decoded (DRM, an odd format): "This song can't be used", and the weekly reel waits.
No steady beat found (ambient or rubato music, low tracker confidence): the reel uses a steady 2 s
cut instead and says "No clear beat; cut every 2 s". Fewer than 3 clips that week: no reel, no
notification.

### 11.6 Dependencies

None (own FFT; JTransforms 3.2 is on Maven Central but not needed for one song a week).

### 11.7 Tests

`BeatMathTest` (plain JVM; synthetic click tracks at 90, 120 and 140 BPM and synthetic drum loops
with swing and fills: beats within 20 ms; a 70 BPM ballad and a 175 BPM track land in the right
octave; downbeats on bar starts; silence gives none; low confidence flagged); `WavReaderTest` (a
small pure-Kotlin WAV reader, so beat tests decode audio on the JVM); `ReelMathTest` (every cut on a
beat, on downbeats where lengths allow; length limit; short clips left out; order); `ReelTaskTest`
(Sunday only, once per week, public clips only, edit saved with music at 1.0, part volume 0,
`fadeMs = 0`, `blend = false`, the save forced to re-encode); `AudioDecodeTest` is an
**instrumented** test (`androidTest`), because Robolectric's `MediaCodec` and `MediaExtractor` are
shadows that decode nothing.

## 12. Item 10: the phone as the TV's remote (size M)

### 12.1 What the owner sees

- On the phone, with clips or videos selected, or from the player's ⋯: **📺 Play on TV**. VB Player
  lists the paired TVs that have VB TV open now. Pick one; the TV starts playing.
- A **remote screen** on the phone: play/pause, back 10 s / forward 10 s, previous / next, a seek
  bar with the TV's position, tiles 1 to 4 for the TV's wall, Stop. The same controls in a
  notification while the TV session lasts.
- On the TV, VB TV's Home says "📱 Ready for your phone" in a corner.

### 12.2 Where it runs, and why the TV must poll

The phone is the only server, and VB TV can't listen. So VB TV, while it is on screen, keeps a long
poll open on `/v1/events` (§1.3), and the phone answers it the moment there is a command. That costs
one round trip on the home Wi-Fi, usually 10 to 50 ms.

VB TV must be **open on the screen**. Android doesn't let a background app start an activity, and
Fire TV gives no way to wake it from the network, so "Play on TV" can't switch the TV on or bring
VB TV forward (§15).

### 12.3 Protocol (features `events` and `remote`)

Events to the TV:

```json
{"type":"remote.play","body":{"session":"Zq81…","mode":"wall","tiles":2,"sound":0,
 "items":[{"mid":"Qn3b…","start":1000,"end":5000,"loop":true}],"startAt":0}}
{"type":"remote.ctl","body":{"session":"Zq81…","do":"seek","toMs":30000,"tile":0}}
{"type":"remote.stop","body":{"session":"Zq81…"}}
```

- `session`: 9 random bytes, `b64u`. A TV ignores controls for a session it isn't playing. The phone
  **binds each session to the TV's fingerprint and device id** when it sends `remote.play`; its
  events go only to that device's mailbox.
- `mode`: `player` (one at a time, in order) or `wall` (1 to 4 tiles, as VB TV's wall). `tiles`
  1 to 4. `sound`: which tile has sound.
- `do`: `pause`, `play`, `next`, `prev`, `seek` (`toMs`), `tiles` (`n`). `tile` is optional
  (default: all, or the sound tile for `seek`).
- Mids are the TV's own (`DeskMath.mid(tv.midKey, key)`); the phone works them out.
- Lifetime 30 s: a command that sat longer is dropped, never played late.

State from the TV, **`POST /v1/remote/state`** (body cap 4 KiB, at most 5 a second; every 2 s
while the session lasts, paused too, and at every change):

```json
{"v":1,"session":"Zq81…","state":"playing","mode":"wall",
 "tiles":[{"i":0,"mid":"Qn3b…","item":0,"posMs":2400,"durMs":4000}],"error":""}
```

`state` is `playing`, `paused`, `idle` or `error` (`error`: `missing` when a mid isn't in the TV's
library, `decode` when the TV can't play it). `204`. The phone **ignores state from any device
other than the one the session is bound to** (still `204`, so a stranger learns nothing). It
resolves the state's mids **only against that session's own item list**, never against the whole
Store, and shows names from it; the TV never sends one.

### 12.4 Privacy

- `remote.play` with a private mid is a private event: it is sent only when **the TV's scope is
  REAL** and the phone itself is in the REAL private area (so it is showing private clips at all).
  Otherwise the phone shows "The TV's private area isn't open. Open it on the TV first.", **the
  same message for a TV under NONE, PENDING or DECOY**.
- Under DECOY on the phone the private lists are empty, so there's nothing private to send.
- When the TV's scope ends mid-play, VB TV stops its private players (as M3 already requires),
  posts `idle`, and the phone's remote says "The TV stopped".
- **The phone's own lock ends it too.** When the phone's private area locks for any cause
  (including `LockCause.AUTO` and the screen turning off), the phone sends `remote.stop` for every
  session that holds a private item, and closes its remote screen. `LockCause.AUTO` still doesn't
  end device scopes (`docs/DESK.md` §8.7); it only stops what the phone itself started.
- Private names are shown only while the phone is in the REAL private area; a public screen (the
  remote opened from public mode, the notification) shows "Clip 3 of 8" for a private item.
- The remote screen is `FLAG_SECURE` while it shows private clips. For a session with private
  items the notification is `VISIBILITY_PRIVATE` with no actions on the lock screen, and on API 31
  and later its actions use `setAuthenticationRequired(true)`. It never names a private clip
  ("Playing on VB TV 1A2B").

### 12.5 Failures

TV not open: it isn't listed; "Open VB TV on the TV". No state for 6 s: "The TV isn't answering",
with Stop. A command to a TV that went away: dropped after 30 s. A mid the TV doesn't know yet (its
library is older): `error: missing`, and the TV fetches its library again and plays if it now has
the video.

### 12.6 Dependencies

None.

### 12.7 Tests

Phone `RemoteHubTest` (online list from `/events` waiters; a private `remote.play` only to a REAL
TV and only from the REAL area; the same message for NONE, PENDING and DECOY; 30 s expiry; state
rate limit; names never in events; state from another paired device ignored; state mids resolved
only against the session's items; `remote.stop` sent on every phone lock cause, `AUTO` included;
the private session's notification is `VISIBILITY_PRIVATE` with no lock-screen actions and
authentication required on API 31+); TV `RemoteLinkTest` with `FakePhone` gaining `/events` and
`/remote/state` (play, pause, seek, next, tiles, stop; a stale session ignored; state at most 5 a
second; the poll runs only while an activity is resumed; private items only with a scope and stopped
when it ends); a latency test with a fake clock (command to player call within one poll answer).

### 12.8 As built (wave 2)

`docs/DESK.md` §8.21 has the contract. The notification has four buttons, as Android shows at most
five (a list: previous, play/pause, next, stop; one item: back 10, play/pause, forward 10, stop); a
tap opens the full remote. Screenshots in a private session follow the owner's "screenshots in the
private area" setting, blocked by default. Sessions are in memory only: if Android ends VB Player the
TV plays on and the phone forgets the session. A selection over 200 plays its first 200, and the phone
says so. A private session stops when anything covers VB TV for over 1 s; a public one plays on but
hears the phone again only when VB TV is back in front.

## 13. Item 11: free up phone space (size XL)

### 13.1 What the owner sees

- Settings → **📦 Free up space**: videos the owner has finished with (they have clips or are in an
  edit, weren't opened for 30 days, and are 200 MB or bigger), biggest first, with the space each
  frees. Pick, then **Keep only on my PC**. Inside the REAL private area, the same screen for
  private videos; under DECOY that entry is there too and says "Nothing to free" (§0.4). The first
  time, the setup screen says once: "Videos kept on your PC keep the place they were filmed, as on
  the phone" (§6.7).
- When a video's PC copy is checked, the phone copy is deleted (one system confirmation for the
  batch where Android needs it). The video stays in the library with a **🖥 Only on PC** badge; its
  clips, marks and edits stay as they were.
- Playing it streams it from the PC while VB Desk runs there. Otherwise: "This video is on your PC.
  Open VB Desk there."
- **📲 Bring back to the phone** copies it back, checks it, and clears the badge. "Also delete the
  PC copy?" follows.
- A filter in the library: **🖥 Only on PC**.
- Item 6 can do this on its own after N days (it then waits for consent, §8.3).

### 13.2 Where it runs

The phone plans and checks; the store PC keeps the files. Moving runs in the home job's windows
(§1.6.3), or at once in a user-initiated transfer when the owner taps (§1.6.2).

### 13.3 Protocol (feature `offload`, with §1.3 to §1.5)

Store PC only (`409 not_store` otherwise), no scope needed: public files go as they are, private
ones only sealed, as segments (§1.5.2), and every event about them is a sealed event (§1.3).

**`GET /v1/offload/plan`:**

```json
{"items":[{"fileId":"<32 hex>","kind":"plain","mid":"Qn3b…","size":1288490188,"sha256":"<hex>"},
          {"fileId":"<32 hex>","kind":"segment","size":268435456}]}
```

- `plain` (public): the PC pulls `/v1/media/{mid}`. `sha256` is the phone's `listHash` of the
  whole file (§1.5), made before the plan.
- `segment` (private): the PC pulls `/v1/sealed/{segId}?store=offload`. No mid, no name, no count
  of videos.
- Then `stored` and `verify` for each (§1.5).

**`POST /v1/offload/inventory`**, whenever the PC connects: `{"files":[{"fileId","size"}]}`. `204`.
The phone compares it with its list of videos kept only on the PC, and warns about any that is
missing: by name in Settings (public), only inside the REAL private area (private).

**Deleting the PC copy:** after a bring-back (or when the owner deletes the video for good), the
phone queues `store.delete {"store":"offload","fileId"}` (sticky until the PC confirms through the
next inventory). For a private video, its pieces are marked dead and its segments re-packed later
(§1.5.2).

**Streaming it back:** `OffloadDataSource` (a Media3 `DataSource`) and `OffloadMediaSource` (a
`MediaDataSource` for `MediaMetadataRetriever`) read 8 MiB windows with `fetch` and `put` (§1.4).
The phone's server must be up: the player starts `DeskService` from the foreground for the length
of the playback (§1.6.2).

- **Public:** windows follow the playhead, one ahead.
- **Private:** to hide where the owner is looking, a private file is always fetched **from its
  start, in fixed 8 MiB runs, in order, whatever the seek position**, into a sealed cache in the
  vault storage (ciphertext only, deleted when playback ends); a seek ahead of what has arrived
  waits. Each chunk is opened with `K` on the phone (each VBV1 chunk opens on its own: its nonce is
  the chunk counter, and `last` is known from the size). During every window the phone also makes
  **cover fetches**: a few random 8 MiB runs of other sealed segments, read and dropped. What the PC
  still learns is that sealed data is being read and roughly how fast (§15).

### 13.4 The rules that keep the video safe

1. **The phone copy is never deleted until the PC copy is verified** (§1.5: size and `listHash`
   after a read-back from the PC's disk, and the challenge).
2. If the check is older than 1 hour when the deletion runs, a new challenge first.
3. Public gallery files are deleted through `createDeleteRequest` (the owner confirms), or directly
   with `MANAGE_MEDIA`. VB Player's own files (the vault, its own saves) directly.
4. The PC's `offload\` folder is never cleaned by backup retention (§3.4), and VB Desk asks twice
   before the owner deletes anything there by hand: "These are the only copies".
5. Bring-back checks the whole file (`listHash` for plain; for sealed, every GCM tag plus the slice
   hashes recorded at send time) before it publishes anything on the phone.
6. **The key that sealed it stays.** Each private entry records `VaultKey.generation`; while any
   offloaded private video depends on the current `K`, the phone refuses to replace or forget `K`
   (§16, decision 2).

### 13.5 Storage, and how a stored video joins the library

- **Phone:** a video kept only on the PC becomes a **stored ref**: a `VideoRef` with
  `uri = "vbstore:<fileId hex>"` and the same name, size, length and picture size. `VideoRef` gains
  `val isStored get() = uri.startsWith("vbstore:")`.
- **It needs its own source.** The library comes from `MediaRepo` and `HiddenRepo` (§0.2), so a
  stored ref would otherwise vanish. A new `StoredRepo` reads `offload/index.bin` and is merged into
  the library next to the other two; private stored refs are private records like any private
  video, so the decoy view and every public list leave them out.
- **One way to open media.** About 16 files open media by `uri` today (§0.2), and
  `MediaMetadataRetriever` can't read `vbstore:` without a `MediaDataSource`. A new `MediaOpener`
  gives a Media3 `DataSource.Factory`, a retriever and a thumbnail for any `VideoRef`, and every one
  of those call sites is changed to use it. For a stored ref, thumbnails come from the cache kept
  before deletion; frame-hungry tools (scene scan, picture prints, catalog) skip stored refs, and
  the clip tools say "Bring it back to change the clip's frames".
- **Deleting the phone copy never forgets.** Today's delete path ends in `Store.forget`
  (`ui/VideoActions.kt:307`), which would wipe the clips being kept. Lane 3A deletes through a new
  path that first `Store.relocate`s the records onto the stored ref, then deletes the gallery or
  vault file, and never calls `forget`.
- **The desk library lists stored refs** with `"stored":true`, so VB Desk and VB TV still show them
  (item 7 renders from the PC's copy). The store PC also gets their `fileId` (`"storeId"`), so it
  can open its own public copy; other devices never get it.
- **Backups include stored-ref records** (public in the public records, private in the sealed
  records), so a restore keeps their clips and edits.
- `noBackupFilesDir/offload/index.bin`: `fileId → {kind, size, listHash, pieces, verifiedAt,
  storePcFp, kGeneration}`, wrapped like the backup index. Private entries are keyed by `fileId`
  only.
- Thumbnails: the poster frame is kept in `ThumbLoader`'s cache before deletion for public videos;
  for private ones, as private thumbnails are kept today.
- **PC:** `offload\<fileId>.mp4` (public, plain) and `offload\seg\<segId>.seg` (private), names
  opaque for both.

**As built (step 3.0):**

- The library's stored refs come from the **saved records** (`StoredRepo.list(viewer)`), not from
  `index.bin`: a record is what a backup restores, and the index names no videos. The index is
  asked one thing through `StoredRepo.index` (3A sets it): `holds(fileId)`. A stored record keeps
  its address when the media library lists a file of the same name and size, as long as the index
  holds it; without that (a backup restored on a new phone) the file on the phone is taken.
- `Store` never loses a stored record on its own: a screen holding the old address, clearing the
  history, or deleting the phone copy leaves it. Only `forget` with the stored ref itself drops it.
- `MediaOpener.stored` is the source of the bytes (3A sets it). It is asked only for the address of a
  saved video, told whether that video is private, and must give a file of the recorded size.
- Pictures of public stored videos are files, `offload/posters/<SHA-256 of the key>.jpg`
  (`ThumbLoader`'s own cache is memory only). `StoredRepo.keepPoster` is called before the phone
  copy goes; it refuses private videos, and a `PrivacyShift` step deletes the picture of one that
  becomes private.
- Saving anything from a stored video is refused with "Bring it back to the phone, then save"; 3A
  and 3G put their buttons there. So `Transformer` never reads one: `Exporter`, `Copier` and
  `GridMaker` keep Media3's own loader. Hiding and unhiding a stored video are refused too, until
  the sealed re-pull (§13.6) exists.

### 13.6 Privacy

- Private videos go to the PC only sealed with `K`, packed in segments, and are set up only in the
  REAL private area (which needs `K`).
- The PC learns the rounded total of offloaded private video and when sealed data is read (§15),
  never names, counts or sizes of private videos.
- Streaming a private one back to the phone needs no scope on the PC (the PC sends ciphertext; the
  phone opens it), and plays only where the phone's own private area is open.
- **A public video kept on the PC that becomes private** (§0.5): its plain copy is the video itself.
  The phone queues a **sealed re-pull**: it serves `/v1/sealed/{segId}` for new segments whose
  plaintext it reads, through `OffloadMediaSource`, from the PC's own plain copy, seals on the fly,
  and once the sealed copy is verified it queues `store.delete` for the plain one. Until then a
  warning shows inside the REAL private area only: "A plain copy of this video is still on your
  PC".

### 13.7 Failures

PC off: stored refs can't play; the badge says so. PC copy missing (disk died): the warning of
§13.3, and the video is marked lost; its clips stay so nothing else breaks. Not enough room to bring
back: "Not enough space on the phone (needs 1.2 GB)". Bring-back check fails: nothing is published,
and it tries again from the start once. Edits that use a stored video play by streaming; **saving**
such an edit on the phone first asks to bring the video back, or to render it on the PC (item 7),
which already has a public file and streams a private one through the phone (§9.3).

### 13.8 Dependencies

None.

### 13.9 Tests

`OffloadPlanTest` (candidates; plain hash made before the plan; segment items carry no mid or name);
`OffloadDeleteTest` (never before verified; a fresh challenge after 1 h; consent path; `MANAGE_MEDIA`
path; own files directly; **`Store.forget` never called**, clips and edits still there);
`OffloadDataSourceTest` (random seeks over plain files against a stub PC; a private file is fetched
from its start in order whatever the seeks; cover fetches happen; the last chunk; a missing window
fails cleanly); `MediaOpenerTest` (every call site's kind of use opens a stored ref or skips it as
said); `BringBackTest` (a bad hash publishes nothing; publish into the gallery and into the vault;
relocate back; PC delete queued); `StoredRefTest` (clips and edits follow; `StoredRepo` merged into
the library; badges and filter; a private stored ref hidden under DECOY and in public lists; the
desk snapshot lists stored refs with `storeId` for the store PC only; backups keep stored-ref
records); `ResealTest` (a public stored video hidden: sealed re-pull, verify, plain copy deleted, the
REAL-only warning until then); `KeyGenerationTest` (`VaultKey.set`/`forget` refused while an
offloaded private video depends on `K`); `InventoryTest` (missing warnings, private only in REAL);
desk `OffloadStoreTest` (never cleaned by retention; the double confirm).

### 13.10 As built: VB Desk's half (lane 3B)

The protocol as built is `docs/DESK.md` §8.23. Where it differs from the text above:

1. **Public videos only** (Q2 of §16 is open). VB Desk refuses any item that isn't `"kind":"plain"` with
   `"area":"public"` and in its public library. Segments, cover fetches, re-packing and the sealed
   re-pull (§13.6) aren't built.
2. **The PC pulls `GET /v1/offload/file/{fileId}`, not `/v1/media/{mid}`:** the store window
   (`STORE_ONLY`) serves no `/v1/media`, so nothing could have moved at night; and by its id, a private video can't be fetched
   while VB Desk's private area is open.
3. **The plan says what the phone relies on (`expect`), and the inventory answers each one with a state.** A list of what is there can't tell a
   deleted video from a lost one, from an unplugged drive, or from one in an old phone's folder. While one is unaccounted for, nothing new comes. Every inventory
   has an `epoch` and a `seq`, so an older one is never taken for news.
4. **`store.delete` names the hash too, and nothing is kept of one that can't be done now.** Giving up a lost video is another event, `store.forget`,
   which deletes no file.
5. **VB Desk compares with the plan's hash itself** before it says "stored", so a `409` never deletes anything.
6. **No delete button on the PC**, not even one that asks twice (§13.4, rule 4). Only the phone's
   `store.delete` deletes. The owner can say that a drive is gone for good (asked twice): that
   deletes nothing, and a drive that turns up after all is taken back.
7. **Every video is read whole again every 30 days**, slowly, and looked for every 10 minutes.
8. **File names are the ids, as §13.5 says**, with the ending that fits, so any player opens them.
9. **A new phone gets an old phone's moved videos only after "Move these backups to this phone"** (§3.6), which needs
   a backup from the old phone. Until then they are `elsewhere`. Without a backup, they stay in the old folder as ordinary files.

## 14. Build order

### 14.1 Sizes and effort

**Size key** (working days of one person who knows the code, tests included): **S** ≤ 2 days,
**M** 3 to 7 days, **L** 2 to 3 weeks, **XL** 4 weeks or more. **Z** lanes have a budget of 1 day
each and add only registry, list, manifest, menu, navigation and doc lines.

| Piece | Size | Needs |
|---|---|---|
| Wave 0: F1 routes split out with the four `DeskCall` abilities (§1.1) | M | |
| Wave 0: `VaultCrypto` file-key forms (§9.3) | S | |
| Wave 0: VB Desk player screen split out of `Screens.kt` | S | |
| F2 `/v1/ops`, M4, with `Store.batch` (§1.2) | L | F1 |
| F3 mailbox (§1.3), F4 `put` (§1.4) | M each | F1 |
| F5 transfer, chunk hashes, segments and check (§1.5), both sides | L | F1 |
| F6 runner, store window, user-initiated transfers (§1.6) | M | F1 |
| F7 VB Desk in the background, home-network sweep (§1.7) | M | F3 |
| F8 PC media rules (§1.8) | M | |
| Parity rules and `PrivacyShift` (§0.4, §0.5), with the PC-vault menu gap fixed | M | |
| M3 client on VB Desk (`docs/DESK.md` §8.13): PIN pad, `PrivateMirror`, Windows session-lock and sleep notifications and `SetWindowDisplayAffinity` on a Compose window handle through JNA (hard, and impossible to test headless) | L | (phone M3 is done) |
| M3 client on VB TV | M | |
| Item 1 backups: phone L, VB Desk M | L | F3–F7 |
| Key generation guard (§16, decision 2) | S | |
| Item 2 keyboard marking | M | F2, player split; its private half M3 on VB Desk |
| Item 3 suggestions, with `SceneScan` | M | F6 |
| Item 4 drone footage: flight data and Main part L, the map M, SRTs on the PC M | L+ | F6, item 3's inbox |
| Item 5 cache copies | M | F6 |
| Item 6 rules | M | F6, items 3, 4 and 11 for their actions |
| Item 7 render on the PC: VB Desk L, phone M | L | F3, F4, F8; its private half M3 on VB Desk |
| Item 8 picture search: VB Desk L, phone M | L | F3, F8; its private half M3 on VB Desk |
| Item 9 beat reels | M | F6 |
| Item 10 TV remote: phone M, VB TV M | M | F3; its private half M3 on VB TV |
| Item 11 free up space: step 3.0 (stored refs in the library, `MediaOpener`, 16 call sites) L, phone L, VB Desk M | XL | F3–F7, item 1's PC store |
| Windows device testing (§14.9) across all desk lanes | L | |

**Totals.** Counting S as 1–2 days, M as 3–7, L as 10–15 and XL's parts as listed, counting both
halves of split items, Windows testing and the Z lanes, the pieces above add up to roughly 170 to 300
working days: **about 8 to 14 months for one person**. These are estimates to plan by, not promises;
items 7, 8 and 11 carry most of the uncertainty (§15).

**Critical path:** wave 0 (M) → F3, F4, F5 in lane 1B (M + M + L) → item 1 in 2A (L) → step 3.0 (L)
→ item 11 in 3A (L) → item 6 in 4A (M, its "keep only on the PC" action needs item 11), plus the
Z lanes: about 56 to 92 working days, so **about 11 to 18 weeks with enough lanes in parallel**,
plus Windows device testing where a desk lane lands late. Everything else fits beside it. If lane 1B
runs late, F5 can be split off into its own lane (it owns `DeskSealed.kt`, `PackMath.kt`,
`ChunkHashes.kt`, `SealedSource.kt` and `Verifier.kt`), which takes about a week off the path.

### 14.2 How lanes stay apart

- A lane **owns** the files listed for it. Two lanes of one wave never own the same file. A lane may
  read any file and call any public function, but changes only its own.
- New code goes in **new files** wherever it can. Paths below: `P/` is
  `app/src/main/java/app/videobrowser/player/`, `D/` is `desk/src/main/kotlin/app/videobrowser/desk/`,
  `T/` is `tv/src/main/java/app/videobrowser/tv/`. Each lane also owns the tests of its files.
- The files everyone needs a line in are owned by **lane Z** of each wave, which runs after the
  wave's other lanes are merged and only adds the lines they asked for (registry entries, list
  entries, manifest entries, menu entries in both the REAL and DECOY branches, navigation, docs).
  Real work never goes to Z: a lane that needs more than a line in one of these files owns that
  file (or a region split out of it) for its wave, as named below.
  - `P/desk/DeskRoutes.kt` (the registry list), `P/jobs/NightTasks.kt` (the task list, made in
    wave 1),
  - `app/src/main/AndroidManifest.xml`,
  - `P/ui/SettingsActivity.kt`, `P/ui/PrivateActivity.kt` (menu entries, after wave 1),
    `P/ui/LibraryPanel.kt`, `P/clips/ClipsActivity.kt` and `P/player/MorePanel.kt` (one entry each),
  - `P/data/Prefs.kt` (the Reset to defaults list),
  - `D/DeskApp.kt` and `D/Screens.kt` (navigation),
  - `docs/DESK.md` (the new routes, copied from this page into its §8, and its §9 and §12 brought
    up to date), `desk/README.md`, `docs/TV.md`.
- `P/data/Store.kt` has exactly one owner per wave (named below). Lanes that need Store data use its
  public functions or the `Viewer` forms.
- `desk/build.gradle.kts` (dependencies and the `shared` list) has one owner per wave.
- Each lane runs its module's tests (`./gradlew :app:testDebugUnitTest`, `-p desk test`,
  `:tv:testDebugUnitTest`) before it is merged; lane Z runs all three plus lint. Every desk lane's
  done criteria include its rows of the Windows checklist (§14.9), run on a real Windows PC.

### 14.3 Wave 0: groundwork (2 lanes in parallel)

| Lane | Owns | Done when |
|---|---|---|
| **0A** phone | `P/desk/DeskServer.kt`, `P/desk/DeskRoutes.kt` (new, with an empty registry and the `DeskRoute` interface of §1.1 including `bodyCap` and `storeOnly`), `P/desk/DeskCall.kt` (new), `P/pcvault/VaultCrypto.kt` (adds `sealChunk`, `sealMeta`, `openWithFileKey` and a reserved-meta seal, all taking a file key) | Every existing `DeskServerTest`, `DeskSnapshotTest`, `VaultCryptoTest` and TV/desk interop test passes unchanged. `DeskRoutesTest` checks the body rules and that `features` follows the registry. **`DeskCallTest` covers the four abilities:** a route answers before any body byte is read; a streamed body is handed to another thread with backpressure; a 25 s long poll is released by a second waiter; a computed response honours `Range` and gives 416 otherwise. `VaultCryptoTest` gains: a file sealed with the file-key forms opens with `open(K, …)`, a padded-meta file opens on the phone and in the Python vault. |
| **0B** desk | `D/Screens.kt`, `D/PlayerScreen.kt` (new: the player screen split out of `Screens.kt`, no change in behaviour), `desk/README.md` (adds the empty "Manual checks on Windows" section, §14.9) | `-p desk test` passes unchanged; the player behaves as before. |

### 14.4 Wave 1: plumbing (7 lanes in parallel, then Z1)

| Lane | Builds | Owns |
|---|---|---|
| **1A** phone | F2 `/v1/ops` | `P/data/Store.kt` (wave owner: `Store.batch`, `addClip(ref, clip: Clip)`), `P/data/StoreOps.kt`, `P/desk/DeskOps.kt`, `P/desk/DeskOpIds.kt` (replay entries by device, area and scope epoch) |
| **1B** phone | F3, F4, F5 (phone half) | `P/desk/DeskEvents.kt`, `P/desk/DeskUpload.kt`, `P/desk/DeskSealed.kt` (`/sealed`, `/stored`, `/verify`), `P/transfer/core/TransferMath.kt`, `P/transfer/core/PackMath.kt`, `P/transfer/ChunkHashes.kt`, `P/transfer/SealedSource.kt`, `P/transfer/Verifier.kt` |
| **1C** phone | F6, the store window, §1.9's phone side | `P/jobs/NightTask.kt`, `NightRunner.kt`, `NightJob.kt`, `NightState.kt`, `StoreWindow.kt`, `UserTransferJob.kt`, `NightTasks.kt` (made here, empty; later waves' entries go through Z), `P/desk/DeskServer.kt` (`Mode.STORE_ONLY`, the `X-VB-Bg` touch skip), `P/desk/DeskScopes.kt` (scope epochs), `P/desk/DeskService.kt` and `P/desk/DeskServerHolder.kt` (one server, handed over) |
| **1D** desk | F2–F5 client half, F7 | `D/PhoneClient.kt` (its first commit adds a generic `call(method, path, body)` that 1E builds on), `D/OpsQueue.kt`, `D/DeskLibrary.kt`, `D/background/Mailbox.kt`, `Tray.kt`, `Finder.kt` (home-network sweep), `NetworkId.kt`, `Autostart.kt`, `D/store/BlobStore.kt`, `D/store/SyncFolders.kt`, `D/Main.kt`, `desk/build.gradle.kts` (wave owner: `shared` gains `transfer/core/TransferMath.kt`, `transfer/core/PackMath.kt` and `pcvault/VaultCrypto.kt`; no new library), `desk/src/test/.../StubPhone.kt` |
| **1E** desk | M3 client on VB Desk | `D/secure/PrivateMirror.kt`, `PinPad.kt`, `SessionWatch.kt` (its idle timer ignores background fetches), `CaptureGuard.kt`, `D/PrivateClient.kt`, `D/PrivateScreens.kt`, `D/LoopbackProxy.kt` (wave owner: private playback, `X-VB-Bg` on background requests) |
| **1F** TV | M3 client on VB TV | `T/PinPad.kt`, `T/PrivateArea.kt`, `T/PrivateActivity.kt`, `T/TvSession.kt`, `T/PhoneLink.kt`, `T/HomeActivity.kt`, `tv/src/test/.../FakePhone.kt` |
| **1G** phone | §0.4 and §0.5 | `P/data/PrivacyShift.kt` (the listener and a `register(step)` hook that later lanes use from their own files), `P/data/DerivedKey.kt` (`Dk`), `P/data/DecoyMemory.kt`, `P/ui/PrivateActivity.kt` (wave owner: every entry under DECOY too, the PC-vault gap fixed), `P/pcvault/PcVaultActivity.kt` (the decoy-backed key screen) |
| **Z1** | hooks | registry lines for 1A and 1B; `NightJob`, `UserTransferJob` and `RUN_USER_INITIATED_JOBS` in the manifest; private-area navigation in `D/DeskApp.kt`; `docs/DESK.md` §8 gains ops, events, put and sealed, §8.7's touch rules gain `X-VB-Bg`, §9's M4 entry points here |

1B depends on nothing in 1A. 1E needs 1D's first commit only.

### 14.5 Wave 2: first features (7 lanes, then Z2)

| Lane | Builds | Owns |
|---|---|---|
| **2A** phone | Item 1 | `P/data/Store.kt` (wave owner: `privateBackupText`), `P/backup/BackupPlan.kt`, `BackupIndex.kt`, `BackupKeys.kt` (`Bk`), `BackupTask.kt`, `BackupRoutes.kt`, `BackupRestore.kt`, `P/ui/BackupActivity.kt`, `P/ui/PrivateBackupDialog.kt` |
| **2B** desk | Item 1 | `D/store/BackupStore.kt`, `D/store/AdoptFolder.kt`, `D/background/BackupWorker.kt`, `D/screens/BackupScreen.kt` |
| **2C** desk | Item 2 | `D/clip/KeyMap.kt`, `ClipSession.kt`, `ClipScreen.kt`, `Filmstrip.kt`, `FrameRing.kt`, `D/Vlc.kt`, `D/PlayerScreen.kt` |
| **2D** phone | Item 3 | `P/suggest/SuggestMath.kt`, `SuggestTask.kt`, `Inbox.kt`, `P/clips/SceneScan.kt`, `P/clips/FrameSource.kt`, `P/clips/SceneFinder.kt`, `P/ui/SuggestedActivity.kt`, `P/ui/SuggestedShelf.kt` |
| **2E** phone | Item 10, phone half | `P/remote/RemoteHub.kt`, `RemoteStateRoute.kt`, `RemoteNotification.kt`, `RemoteLockStop.kt`, `P/ui/TvRemoteActivity.kt` |
| **2F** TV | Item 10, TV half | `T/RemoteLink.kt`, `T/RemoteCommands.kt`, `T/PhoneLink.kt`, `T/PlayerActivity.kt`, `T/WallActivity.kt`, `T/TvPlayers.kt`, `T/HomeActivity.kt`, `FakePhone.kt` |
| **2G** phone | Key generation guard (§16, decision 2) | `P/pcvault/VaultKey.kt`, `P/pcvault/KeyDependents.kt`, `P/pcvault/PcVaultActivity.kt`, `P/pcvault/PcVaultExport.kt` |
| **Z2** | hooks | routes for 2A and 2E; tasks `backup` and `suggest`; `PrivacyShift` steps of 2A and 2D registered; Settings rows (Backups, Suggest), the private-area menu entry for backups (REAL and DECOY), the Suggested shelf in `LibraryPanel`, "Play on TV" in `ClipsActivity` and `MorePanel`; VB Desk navigation (Backups, keyboard marking in the player); the Reset list; docs |

Built as lanes C2 (wave 1's hooks), 2A to 2G, and **2H**, added for the owner: updating VB Player from
an APK file, past Samsung's Auto Blocker (`P/update/*`, `P/ui/UpdateActivity.kt`), in Settings → 💡
Help and tips.

### 14.6 Wave 3: storage, drones, copies, reels and PC rendering (serial step, 8 lanes, then Z3)

**Step 3.0 (serial, L): stored refs in the app.** It lands alone before the lanes start, so it may
own files that are Z files in other waves. It owns `P/data/Models.kt` (`isStored`), `P/data/Store.kt`
(backups include stored-ref records), `P/desk/DeskSnapshot.kt` (stored refs listed with
`"stored":true`, and `storeId` for the store PC only), new `P/data/StoredRepo.kt` (merged into the
library where `MediaRepo` and `HiddenRepo` are, in `P/ui/LibraryPanel.kt`, `P/ui/MainActivity.kt`
and `P/ui/PrivateActivity.kt`), new `P/data/MediaOpener.kt` (a Media3 `DataSource.Factory`, a
`MediaDataSource` for the retriever, a thumbnail), and the call sites that open media by uri:
`ThumbLoader`, `ScrubPreview`, `VideoTile`, `Frames`, `TrimBar`, `DragFrames`, `ClipPreview`,
`Exporter`, `GifMaker`, `GridMaker`, `Copier`, `Catalog`, `SceneFinder`, `AutoFrame`, `HiddenRepo`,
`PhoneLibrary`. Every `isRemote` use is checked too. Done when the app, desk and TV builds pass, and
a stored ref backed by a stub source shows in the library, plays, keeps its clips, and is skipped by
scans.

| Lane | Builds | Owns |
|---|---|---|
| **3A** phone | Item 11, and **Move to a new key** (§16, decision 2) | `P/pcvault/VaultKey.kt`, `P/pcvault/KeyDependents.kt`, `P/pcvault/PcVaultActivity.kt`, `P/offload/OffloadPlan.kt`, `OffloadIndex.kt`, `OffloadTask.kt`, `OffloadRoutes.kt`, `OffloadDataSource.kt`, `OffloadMediaSource.kt`, `OffloadDelete.kt` (relocate, then delete, never `forget`), `Reseal.kt`, `BringBack.kt`, `P/ui/FreeUpActivity.kt` |
| **3B** desk | Item 11 | `D/store/OffloadStore.kt`, `D/background/OffloadWorker.kt`, `D/screens/StoreScreen.kt` |
| **3C** phone | Item 4: flight data and Main part | `P/drone/DjiDetect.kt`, `SrtParser.kt` (pure), `Mp4Boxes.kt`, `DjmdReader.kt`, `FlightMath.kt`, `FlightStore.kt`, `FlightTask.kt`, `DroneSiblings.kt`, `P/clips/MainPart.kt`, `P/clips/ClipPanel.kt` (wave owner: its Main-part code moves to `MainPart`), `P/ui/DroneSettingsActivity.kt` |
| **3H** phone | Item 4: the map | `P/map/MercatorMath.kt`, `Mbtiles.kt`, `FlightMapView.kt`, `P/ui/FlightMapActivity.kt` |
| **3D** phone | Item 5 | `P/data/Store.kt` (wave owner: the merge hook), `P/data/StoreMerge.kt`, `P/dedupe/PHashMath.kt`, `CopyFinder.kt`, `CopiesTask.kt`, `P/ui/CacheCopiesActivity.kt` |
| **3E** phone | Item 9 | `P/reel/BeatMath.kt`, `WavReader.kt`, `AudioDecode.kt`, `ReelMath.kt`, `ReelTask.kt`, `P/ui/ReelDialog.kt` |
| **3F** desk | F8 and item 7, PC half | `D/media/Ffmpeg.kt`, `FfmpegDownload.kt`, `FrameGrabber.kt`, `D/render/FfmpegPlan.kt`, `RenderQueue.kt`, `RenderLog.kt`, `PrivateSealWriter.kt`, `D/LoopbackProxy.kt` (wave owner: in-memory graph and captions documents, file serving for PC copies), `D/screens/JobsScreen.kt`, `desk/build.gradle.kts` (wave owner: `shared` gains `edits/EditRenderPlan.kt`, the caption files it needs after checking they are pure, and `player/JobOptions.kt`) |
| **3G** phone | Item 7, phone half | `P/desk/DeskJobs.kt`, `DeskFileKey.kt`, `DecoyKey.kt`, `DeskImport.kt`, `RendersCheck.kt`, `P/edits/Exports.kt` (`startJob`: no Toasts, returns a job id; checked on Android 14 and 15), `P/player/JobOptions.kt` |
| **Z3** | hooks | routes for 3A and 3G; tasks `offload`, `flight`, `copies`, `reel`; `PrivacyShift` steps of 3A, 3C and 3D registered; `DecoyKey.ensure()` called at desk server setup (one line in `DeskService`); `ACCESS_MEDIA_LOCATION`, the DJI `<queries>` and the new activities in the manifest; Settings rows (Free up space, Drone videos, Map background, Weekly reel), the private-area menu (Free up space, REAL and DECOY), Clean up's new section, "Beat reel from these" in `ClipsActivity`; VB Desk navigation (Jobs, Store); docs |

3C reads item 3's `Inbox` (from 2D) to add flight suggestions; 3A reuses 2B's store folder layout and
1B's segments.

### 14.7 Wave 4: rules, picture search and drone files on the PC (4 lanes, then Z4)

| Lane | Builds | Owns |
|---|---|---|
| **4A** phone | Item 6 | `P/rules/RuleMath.kt`, `Rules.kt`, `RulesTask.kt`, `ConsentQueue.kt`, `ShrinkCard.kt`, `P/ui/RulesActivity.kt`, `P/ui/PrivateRulesActivity.kt` |
| **4B** desk | Item 8, PC half | `D/search/ModelDownload.kt`, `Preprocess.kt`, `Embedder.kt`, `IndexWorker.kt`, `desk/src/main/resources/vocab.txt`, `P/search/core/ClipBpe.kt` (pure, shared), `desk/build.gradle.kts` (wave owner: `onnxruntime:1.22.0`, the `ortWindowsJar` task, the MSVC runtime in the image, `shared` gains `ClipBpe.kt` and `drone/SrtParser.kt`) |
| **4C** phone | Item 8, phone half | `P/search/IndexStore.kt`, `SearchMath.kt`, `IndexRoutes.kt`, `IndexFrames.kt`, `PictureSearch.kt` |
| **4D** desk and phone | Item 4: SRTs on the PC | `D/drone/SrtScan.kt`, `D/screens/DroneScreen.kt`, `P/drone/FlightRoute.kt` |
| **Z4** | hooks | routes for 4C and 4D; task `rules`; `PrivacyShift` step of 4A and 4C registered; Settings row (Rules), private-area menu (move new videos here, picture search here, REAL and DECOY), the 🖼 chip in `LibraryPanel`'s search; VB Desk navigation (Picture search, Drone files); docs |

4A calls `MainPart` (3C), the `Inbox` (2D), `OffloadPlan` (3A) and the vault move that exists today.
4B uses `Ffmpeg` and `FrameGrabber` (3F) for videos on the PC only.

### 14.8 If fewer hands are available

The waves are also a sensible order for one person: wave 0 and 1 make everything else smaller.
After wave 1, items 1 and 2 give the most value soonest; items 7, 8 and 11 are the largest and the
least certain (§15). One person should follow the critical path (§14.1) and take the M items beside
it when blocked on a Windows test.

### 14.9 Manual checks on Windows

These can't run headless on the Linux build host. Each desk lane copies its rows into
`desk/README.md`'s "Manual checks on Windows" section when it lands, and runs them on a real
Windows 10 or 11 PC before it is merged:

| Check | Lane |
|---|---|
| Tray icon, Keep running in the tray, Start with Windows (`HKCU\…\Run`) on and off | 1D |
| No Windows Firewall prompt ever (VB Desk never listens); the sweep finds the phone after a DHCP change; nothing is sent on another network | 1D |
| DPAPI sealing of the identity and `pending-ops.json.dpapi` | 1D, 2C |
| Windows lock, sleep and session switch end the private scope; `SetWindowDisplayAffinity` blocks screenshots of private screens | 1E |
| A store folder inside OneDrive (and one that becomes synced later) is refused | 1D, 2B |
| NVENC, QSV and AMF probes on the GPUs at hand; `-hwaccel d3d11va`; CPU fallback | 3F |
| Get ffmpeg: download, size and hash check, redirects | 3F |
| ONNX Runtime loads from the packaged image (MSVC runtime present), telemetry off | 4B |

Robolectric doesn't reliably shadow `getScaledFrameAtTime` or `NsdManager`, so frame sources sit
behind `FrameSource` (§5.2) and nothing here uses NSD.

## 15. Honest flags: what is risky, and the fallback

| Risk | Why | Fallback |
|---|---|---|
| **Background limits on the phone** | Android 12+ won't start a foreground service from a background job; regular jobs get about 10 minutes; some makers (Samsung, Xiaomi, Huawei) stop jobs harder. | The server runs inside the job (§1.6.3) and all automatic work is sliced and resumable; transfers the owner taps use user-initiated jobs on Android 14+ and `DeskService` before (§1.6.2). Settings says when nothing ran for 3 nights, and explains the battery setting to exempt VB Player. |
| **Re-encoding in the background** | `Exports` starts `ExportService` with `startForegroundService`, which a job can't do on Android 12+, and an export can't resume inside a 10-minute slice. Whether `/v1/jobs` may start it while only `DeskService` runs on Android 14 and 15 is not known until tried on a device. | Shrink rules prepare work and the owner taps **Start** (§8.3); `/v1/jobs` shows `needs_phone` "Open VB Player on the phone to start" if Android refuses (§9.2). |
| **The PC sleeps at night** | Windows sleep stops VB Desk; VB Desk doesn't wake the PC. | The home job runs every hour while charging, so a backup happens whenever both are up. "Back up now" on either side. |
| **Gallery deletes and rewrites need the owner's yes** | `createDeleteRequest`/`createWriteRequest` show a system dialog; no background way around it without `MANAGE_MEDIA`. | Consent cards (§8.3); `MANAGE_MEDIA` offered, never required. Nothing is deleted unless verified. |
| **A video moved to private may already be in the cloud** | Other gallery and photo apps see it, and its `.SRT` and `.LRF`, until they are gone, and may have uploaded them. | Said plainly in the private rules screen (§8.4); siblings and copies offered for the vault or deletion (§6.11); the owner should turn off cloud upload for that folder. |
| **DJI file reality** | 4K originals and SRTs usually stay on the SD card and go to the PC; DJI Fly's cache isn't visible to the app on Android 11+; SRT styles differ by model and firmware; `djmd` is undocumented protobuf; most files start in the air; long flights split into 4 GB files. | SRTs read on the PC by VB Desk (§6.3); album copies paired by name (§7.2); the still-hover rule as well as takeoff and landing; split files joined; `djmd` experimental and fixture-gated; otherwise no automatic Main part. |
| **Map tiles offline** | No free tile source allows offline or bulk use; online tiles leak where the owner flies, and so does asking a tile server for a small box around home. | A plain map always works; an MBTiles pack the owner brings, region-wide or country-wide, is the only basemap. No online tiles. |
| **Model size and quality** (item 8) | About 155 MB on the PC; ONNX Runtime's jar is 139 MB with every platform and needs the MSVC runtime; the 8-bit model is a little weaker; CLIP knows English best and small objects poorly. | Download on request only; Windows-only natives in a rebuilt jar; fp16 vision model as the step up; the word list covers the common cases; search results are a list to look through, not an answer. |
| **Picture search throughput** | Frames come from the phone over Wi-Fi, only while it charges at home; a 3,000-video library takes many nights. | Phone-made 224 px JPEGs (§10.2); the measured rate is written into §10.2 by the lane; the word list works meanwhile. |
| **GPU encoders and decoding** (item 7) | NVENC, QSV and AMF depend on the card, driver and ffmpeg build; a listed encoder may not work; decoding 4K 10-bit HEVC on the CPU is slow; H.264 GPU encoders take 8-bit only. | A real one-second test per encoder; `-hwaccel d3d11va` with CPU fallback; `format=yuv420p` before H.264 encoders; CPU `libx264` always; a failed GPU job is run again on the CPU. |
| **HDR sources** (DJI HLG and D-Log) | Turning HDR into normal video needs tone mapping that this first PC render doesn't do; the 8-bit conversion alone looks flat or washed out. | VB Desk detects HDR (`color_transfer` from `ffprobe`) and offers "Render on the phone", where Media3 already handles it. |
| **Frame-exact stepping on VB Desk** | libVLC 3 steps forward by one frame but not back; its `setTime` has no precise mode; a back-seek over the loopback proxy re-buffers a 4K stream from its key frame, seconds per press; 4× shuttle of a 100 Mbps file is more than the phone's Wi-Fi gives. | A ring of recent decoded frames makes back-steps instant within it, and I/O use the shown frame's time (§4.7); beyond the ring, a seek; L capped at 2× for heavy files. The phone's own tools can refine a clip. |
| **Playing a video kept only on the PC** | It needs the PC on, VB Desk running and the phone's server up. | Said on the badge; `DeskService` started for playback; "Bring back to the phone" before travelling. |
| **Access timing of private videos kept on the PC** | The store PC sees when sealed data is read and roughly how fast, even with no scope. | Whole-file sequential fetches whatever the seeks, and cover fetches of other segments (§13.3); never shown or logged by VB Desk. What remains is that sealed data is being read. |
| **What a PC's disk shows** | Even with segments and padded records, someone at the PC can see the **rounded total** of private video (in 256 MiB steps) and when it grows, and that private backups or private offload are on at all, even if they only know the decoy PIN. | Counts and sizes per video are hidden (segments are masked, §1.5.2, §3.5); VB Desk shows nothing sealed in its UI; BitLocker recommended. **Owner's decision (§16, Q1): a fixed 20 GiB of filler segments from the day backups are set up** (§3.5), so the disk shows nothing of the total below 20 GiB. Someone in the owner's signed-in Windows session can still work it out (§3.5). |
| **Cloud-synced folders on the PC** | A store folder inside OneDrive, Dropbox, Google Drive or iCloud would send sealed private files off the LAN; a folder can start syncing later. | Refused at pick time and at every start and window, best effort (§1.7, §3.4). A sync tool VB Desk doesn't know can't be detected: the setup text says to pick a plain local folder. |
| **The phone's address changes** | DHCP gives the phone a new address; VB Desk only knew the old one. | The home-network sweep of the /24 with the pinned TLS check (§1.7); a DHCP reservation is suggested. Larger home networks fall back to the last address. |
| **A gallery file made to attack ffmpeg** | A "video" that is really a playlist could make ffmpeg read local files or fetch URLs; a local proxy could see private plaintext. | Forced input formats, a format whitelist, no `file` protocol, a cleaned environment (§1.8). ffmpeg itself parsing a hostile MP4 is still ffmpeg's attack surface; the pinned build is updated through VB Desk updates. |
| **Beat detection** | Weak on music without a steady beat; half- and double-tempo mistakes. | Tempo-octave correction and bar detection (§11.2); low confidence switches to a steady 2 s cut, and says so. |
| **Perceptual matching** | A different video could look alike at all 19 points (very rare with the length rule); dark videos can't be told apart. | Never deletes on its own; "unsure" pairs aren't offered; **Not the same** and Undo. |
| **ffmpeg licence** | Windows ffmpeg builds with the GPU encoders are GPL. | Not bundled; downloaded by the owner, with the licence linked. |
| **Windows-only behaviour can't be tested here** | Tray, Run key, DPAPI, capture blocking, session lock, GPU encoders and the packaged ONNX Runtime only exist on Windows. | The manual checklist (§14.9) is part of every desk lane's done criteria. |
| **This roadmap's size** | About 8 to 14 months for one person (§14.1). | The waves let it stop after any wave with something whole. |

## 16. Decided here, and questions for the owner

**Decided (the owner may overrule):**

1. In a PC backup only the **newest** public records file is plain, so it opens without any key;
   older public versions live inside each set's sealed records file. Private parts are sealed.
2. The private part of backups, item 11 for private videos, and private PC renders all use the
   existing PC-vault key `K`, and are turned on only in the REAL private area. **`K` is tracked by
   generation:** `VaultKey.generation` is recorded in `index.bin`, `offload/index.bin` and each
   sealed records file. While any offloaded private video or kept private chain depends on the
   current `K`, the phone refuses `VaultKey.set` and `forget` (the PC-vault screen says why, inside
   REAL only) and says what to do first: delete the private backups, or bring the stored videos back.
   `VaultKey.generation` names the key itself, so the same key put back has the same generation.
   **Moving to a new key is not available yet** (lane 3A, §14.6): it will re-seal every dependent
   file under the new `K` (from the phone's plaintext, or relayed and re-sealed for offloaded files)
   and verify it before the old copies are deleted. It needs a second, wrapped slot in `VaultKey`
   for the pending key, `KeyDependents.whileInstalled` accepting the pending generation, and the
   pending key promoted once no source needs the old one. `K` arrays are zeroed after each
   night task.
3. One store PC per phone; a new phone can adopt an old phone's folder after a confirmation on the
   PC (§3.6).
4. VB TV and VB Desk never listen on a port; the mailbox and `put` carry everything the phone needs
   from them. VB Desk finds the phone by a sweep of the home /24, not by mDNS.
5. The map is offline only.
6. The picture model is CLIP ViT-B/32 quantized, run on the PC's processor on frames the phone
   makes; the phone keeps all vectors; the PC keeps none.
7. The weekly reel uses public clips only.
8. ffmpeg is found on the PC or downloaded once by the owner from one pinned, versioned build; it
   is never bundled; private work uses only that pinned copy.
9. The phone chooses every file id a PC gets a key for; a PC never gets a key for a file it stores.
10. A private source kept only on the PC is streamed through the phone for a PC render.

**Questions for the owner:**

- **Q1.** With segments and padded records, the store PC's disk still shows the rounded total of
  private video (in 256 MiB steps), when it grows, and that private backups or offload are on. Is
  that acceptable? If not, the options are: always keep a fixed amount of filler segments (for
  example 20 GiB) from the day backups are first set up, whether or not a private area is used, at
  that cost in disk space; or keep private backups and private offload off.
  **Answered (2026-12-21): fixed 20 GiB filler** (§3.5).
- **Q2.** The store PC sees when sealed data is read (§13.3). Is that acceptable for private videos
  kept only on the PC, or should private videos never be offloaded?

## 17. Review notes: changed or not taken

Every blocker and major point of the review was taken. These were taken in a different form, or
not taken:

- **Plan-time SHA-256 of each private file's plaintext:** replaced by per-chunk plaintext hashes
  recorded while sealing and checked before every re-seal (§1.5.1); same protection against nonce
  reuse, without a full extra read of every file each plan.
- **Hiding public records history:** taken as "only the newest public JSON is plain, older versions
  sealed" (§3.2), not by sealing all public records, so a lost phone still restores without a key.
- **Where the `VaultCrypto` file-key forms are built:** in wave 0 (lane 0A), not lane 3F, because
  `VaultCrypto.kt` is a phone file shared with VB Desk and wave 0 already touches nothing else of
  wave 3's; the desk's `shared` list gains it in wave 1 (lane 1D).
- **Item 7 reading an offloaded private source on the PC:** the job-bound key option was not taken;
  such sources are streamed through the phone (§9.3), so a PC never holds a key for a stored file.
- **Separate HKDF info for render keys:** not needed once the phone picks every render id and the
  request carries none; render files keep "vbv1 file" so the phone's vault and the Python vault open
  them as they are.
- **jmdns kept with its caveats, or Windows DNS-SD:** neither; a pinned-TLS sweep of the home /24
  (§1.7), so VB Desk opens no listening socket and the build needs no new library. The phone's NSD
  announcement is dropped with it.
- **Frames for picture search through `/v1/thumb`:** a separate `/v1/index/frame` route instead,
  because `/thumb` makes exact frames (`Frames.exact`) and has a 2-at-once cap meant for browsing.
- **The review's 5 to 7 months and 8 to 12 weeks:** this page's own sum is larger (8 to 14 months,
  11 to 18 weeks on the critical path) because it counts both halves of split items, the parity
  and `PrivacyShift` work, and Windows testing.
- **Windows checklist in `desk/README.md` now:** the section is created in wave 0 and each desk lane
  adds its rows when it lands (§14.9), so the README never lists checks for features not built.
