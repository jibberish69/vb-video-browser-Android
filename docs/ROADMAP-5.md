# VB Player roadmap 5: backups, PC power and automation

This page is one buildable spec for the eleven things the owner asked for, numbered as the owner
numbered them. Each item says what the owner sees, where it runs, what it adds to the protocol in
`docs/DESK.md` (same style: exact routes, JSON, statuses, `features` in `hello`), what is kept
where, the privacy rules (REAL, DECOY, public), what happens when things fail, any new
dependency, the tests that prove it, and its size (S, M or L). §14 gives the build order in waves
and lanes. §15 lists what is risky or not possible, and the fallback for each.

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
| Build order, risks, decisions | §14, §15, §16 |

## 0. Ground rules

### 0.1 Owner decisions (final)

1. **The phone is the hub.** Its Store is the only source of truth. Every write from a PC or a TV
   goes through Store APIs on the phone. The phone is the only TLS server: VB Desk and VB TV never
   listen on a port (§1.3 explains how the phone still gets bytes from the PC).
2. **Private content never leaves the home LAN.** It is never plaintext on a PC's or TV's disk.
   The only private bytes a PC may store are sealed `.vbv` files (`docs/PC-VAULT.md` §2).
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
| The app has **no WorkManager**. Background work uses `JobScheduler` directly: `AutoScan` (job 45110, charging and battery not low, every 6 h) and `ScheduledBackup` (job 45109). `androidx.work` is not in the Gradle caches. | `catalog/AutoScan.kt`, `data/ScheduledBackup.kt` | The shared runner (§1.6) stays on `JobScheduler`. No new library. |
| `ScheduledBackup` already writes the **public** records (`Store.backupText(withPrivate = false)`) as JSON into a folder the owner picked. | `data/ScheduledBackup.kt` | Item 1 reuses that text for the public part. |
| The PC-vault key `K` is made, shown and used **only inside the REAL private area**, never under the decoy PIN (`PrivateActivity` menu, `PcVaultActivity.realSession()`). `VaultKey.get` needs no user authentication, so a background job can read it. | `pcvault/VaultKey.kt`, `ui/PrivateActivity.kt:267` | Everything private that goes to a PC is sealed with `K`. Turning it on lives in the REAL private area. |
| `.vbv` sealing is deterministic for a given `fileId` and plaintext: nonces come from `fileId` and the chunk counter. | `pcvault/VaultCrypto.kt`, `docs/PC-VAULT.md` §2 | The phone can recompute any ciphertext chunk to check a PC's copy without keeping it (§1.5). |
| `DeskServer` is one 778-line file. It takes request bodies only for `/pair`, `/unlock` and `/lock`, at most 4 KiB. | `desk/DeskServer.kt` | Wave 1 starts by splitting routes out (§1.1), so lanes don't all edit one file. |
| `SceneFinder` keeps the cuts it found **in memory only**. `Catalog` keeps detector looks in `filesDir/catalog/`. | `clips/SceneFinder.kt`, `catalog/Catalog.kt` | Item 3 persists cuts. |
| `Taste` never learns from the private area, from incognito, or from the practice video. 👍/👎 verdicts in Found feed it. | `catalog/Taste.kt` | Item 3's reject is a 👎 verdict, public only. |
| The detector model is fetched once from a pinned URL and checked against a SHA-256 and a size. ONNX Runtime for Android 1.22.0 is already a dependency. | `catalog/CatalogModel.kt`, `app/build.gradle.kts` | Items 7 and 8 copy that pattern on the PC. |
| A "Main part" is a clip named "Main part"; one per video. | `clips/ClipPanel.kt:1271` | Item 4 sets it from flight data. |
| Deleting or overwriting another app's gallery video needs `MediaStore.createDeleteRequest` / `createWriteRequest`, which shows a system dialog. The app has no `MANAGE_MEDIA` and no `ACCESS_MEDIA_LOCATION`. | `ui/VideoActions.kt`, `data/Trash.kt`, manifest | Background jobs can never delete or replace a gallery file on their own (§15). Locations in videos are hidden from the app until it asks for `ACCESS_MEDIA_LOCATION`. |
| **The private area is not on VB Desk or VB TV yet.** The phone serves M3 (`/unlock`, `/lock`, `library?area=private`, private mids), but `desk/` has no `PrivateMirror`, PIN pad, `SessionWatch` or `CaptureGuard`, and VB TV's Home still says "not on the TV yet". | `desk/src`, `tv/src` (no `area=private` anywhere) | The private halves of items 2, 7, 8 and 10 need the M3 clients first. They are lanes in wave 1 (§14). |
| `VideoRef.isRemote` means "the uri starts with `http://` or `https://`". | `data/Models.kt:22` | Item 11's videos kept only on the PC need their own marker, and every `isRemote` use has to be checked (§13). |
| VB Desk compiles a fixed list of the phone's plain files (`shared` in `desk/build.gradle.kts`). VB TV compiles `desk/core/`. | `desk/build.gradle.kts`, `tv/build.gradle.kts` | New pure code the PC needs goes in new `core` folders and is added to that list. |

### 0.3 Words

- **Store PC:** the one paired PC the owner chose to keep backups and moved-off videos (items 1
  and 11). A phone has at most one. Any paired PC can still do everything else.
- **Window:** a time when the phone's desk server is up and the store PC can reach it (§1.6.3).
- **Private event:** a mailbox event (§1.3) that names a private mid, a private file id or text
  typed in the private area.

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

- `DeskCall` gives the request, a bounded body stream, the device, `scopes.state(fp, id)`, the
  device's mid maps and the error helpers of §8.2 of `docs/DESK.md`.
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

{"v":1,"area":"public","baseRev":"XVNLLxDcxLhlA0_aJB7rm9",
 "ops":[
  {"id":"q3Jk0x8mW1u2Yt5bVv7cAa","op":"clip.add","mid":"Qn3bxyE-wyekfeUpTkrqRB",
   "start":1000,"end":5000,"repeat":1,"rating":0,"name":"","tags":[],"zoom":null},
  {"id":"Hh2Lw9…","op":"mark.add","mid":"Qn3bxyE-wyekfeUpTkrqRB","atMs":12000}]}
```

- `area` is `public` or `private`. `baseRev` is the `rev` of that area's library the client last
  read (`docs/DESK.md` §8.4, §8.10.1).
- `id` is a client-made op id: 16 random bytes, `b64u`, 22 characters.
- At most 500 ops per batch.

**Ops** (all times in ms of the video; field shapes are `Store.Codec`'s; the Store functions are
the ones the phone's own screens call today, and `StoreOps` adds a `Viewer` check around each):

| `op` | Fields | Store call on the phone | Result fields |
|---|---|---|---|
| `clip.add` | `mid, start, end`, optional `repeat, rating, name, tags, zoom, on` | `Store.addClip`, then `updateClip` for the other fields | `clipId` |
| `clip.set` | `mid, clipId`, any of `start, end, repeat, rating, name, tags, zoom, on` | `Store.updateClip` | |
| `clip.delete` | `mid, clipId` | `Store.deleteClip` | |
| `mark.add` / `mark.delete` | `mid, atMs` | `Store.addMark` / `Store.removeMark` | |
| `removal.add` / `removal.delete` | `mid, first, last` | `Store.setRemovals` with the list changed | |
| `video.set` | `mid`, any of `fav, tags` | `Store.setFavorite`, `Store.setTags` | |
| `playlist.add` | `name, mids` (at least one mid) | `Store.newPlaylist(name, videos, private)` | `playlistId` |
| `playlist.set` | `playlistId`, any of `name, mids` | `Store.renamePlaylist`, `addToPlaylist`, `removeFromPlaylist` | |
| `playlist.delete` | `playlistId` | `Store.deletePlaylist` | |

`edit.save` (through `trySaveEdit`, with `SaveEditResult.Rejected` reasons) is reserved for M5
and is not part of this roadmap.

**What the phone does**, on the main Handler, in this order:

1. Not paired: 401. Body rules: 400, 411, 413. Store not loaded: `503 busy`.
2. `area=private` and the scope is not REAL or DECOY: `404 not_found`, byte-identical to an
   unknown route (so a public-only device learns nothing).
3. **Replay check first.** If every op id in the batch was already applied for this device
   (kept in memory: the last 2,000 op ids per device for 24 h, with their results), answer `200`
   with the stored results and the current rev. A client that lost an answer can resend safely.
   A batch where only some ids are known: `400 bad_request`.
4. `baseRev` is not the area's current rev: `409 conflict` with
   `{"error":{"code":"conflict","message":"Changed on the phone"},"rev":"<current>"}`.
5. **Check every op** against the current Store, with the device's mid map for the area. A mid
   not in the map (or now private for a public batch, or `inBin`): per-op `not_found`. A bad value
   (end ≤ start, out of the video's length, more than 8 tags, a name over 200 characters):
   per-op `invalid`. If any op fails, **nothing is applied**:
   `422` with `{"error":{"code":"op_failed","message":"Not applied"},"failed":3,"opCode":"not_found"}`
   (index of the first failing op).
6. Apply all ops in order (nothing else runs on the main Handler in between, so this is atomic
   for every reader). Answer:

```
200 OK
{"rev":"Yx0…","results":[{"id":"q3Jk0x8mW1u2Yt5bVv7cAa","clipId":"a1b2c3d4"},{"id":"Hh2Lw9…"}]}
```

`rev` is the area's new rev, computed as for the library, so the client can send the next batch
without fetching again. `/changes` waiters of other devices wake as usual.

**Store, on the phone.** Writes from a device go through new `Viewer` forms
(`Store.applyOps(v: Viewer, ops)` in a new `data/StoreOps.kt` that calls Store's own setters), so
the private checks, decoy rules and `healEdits` still run. Public batches use
`Viewer(false, false)`; private ones `Viewer(true, scope == DECOY)`.

**Privacy:**

- A public batch can never touch a private video, edit or playlist: every mid comes from the
  device's public map, and `Store.isPrivateNow` is checked again in step 5. A playlist that holds a
  private video is not in the public map, so it can't be changed or deleted from there.
- **DECOY parity:** under DECOY the private mid map is empty, so every private op that names a
  mid fails `not_found`, exactly as it does under REAL with an empty private area. The one op that
  could otherwise create something without a mid, `playlist.add`, requires at least one mid in both
  areas. So DECOY and REAL-empty give the same bytes for every batch (tested).
- Op ids, results and values are never logged in release builds.

**Failures:** the client keeps a queue of ops not yet acknowledged (memory only for private, see
item 2). On 409 it fetches the area's library, drops queued ops whose target is gone (and says
"1 change couldn't be made: the clip was deleted on the phone"), and resends with the new rev. On
an I/O error it resends the same batch (same op ids). On 422 it drops the batch and fetches again.

**Tests** (`DeskOpsTest`, Robolectric Store, fake clock): every op; atomicity (a failing third op
leaves ops one and two unapplied); 409 then resend; replay of a fully known batch gives the stored
results; partly known gives 400; a public batch naming a private mid gets the same per-op
`not_found` as an unknown mid; DECOY versus REAL-empty byte parity for 20 random batches; a
private batch under NONE or PENDING is byte-identical to an unknown route; `Privacy.unlocked` and
`Privacy.decoy` untouched; the phone's own screens see the change (a listener test).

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
- **Private events** are queued only when that device's scope is REAL at that moment, and every
  private event of a device is dropped the moment its scope ends (`DeskScopes` listeners). A
  device under NONE, PENDING or DECOY therefore never sees one. Under DECOY the phone has nothing
  private to send anyway, so the mailbox looks like REAL-empty.
- **Who's online:** the phone counts a device as online while it has a `/events` waiter open, or
  had one in the last 30 s. Items 1, 8 and 10 use that.
- `/events` never `touch`es a scope (as `/changes`, `docs/DESK.md` §8.11).

**Event types** (each item defines its body):

| Type | From item | Lifetime | Private? |
|---|---|---|---|
| `backup.due`, `backup.list` | 1 | while the window is open | no |
| `fetch` | 1, 11 | 60 s to start | when its file is private |
| `verify` | 1, 11 | 60 s | when its file is private |
| `store.delete` | 11 | sticky until done | no (file ids only) |
| `job.update` | 7 | 120 s | when the job is private |
| `embed.text` | 8 | 10 s | when typed in the private area |
| `remote.play`, `remote.ctl`, `remote.stop` | 10 | 30 s | `remote.play` when it holds a private mid |

**Tests** (`DeskEventsTest`): long poll timing with a fake clock; `run` reset; `after` drops;
256 cap; expiry; a second waiter releases the first; private events queued only under REAL and
purged on every scope end reason; DECOY and NONE see the same bytes as REAL-empty; online
tracking.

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
- `store`: `backup`, `offload` or `render`: which folder of the PC (§3.3) the file is in.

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

### 1.5 Sending and checking whole files (F5, size M)

Items 1 and 11 move big files between the phone and the store PC and must be sure the PC's copy is
whole before anything on the phone relies on it. They share one pure core and one check.

**Pure core:** `app/src/main/java/app/videobrowser/player/transfer/core/TransferMath.kt`, no
Android imports, added to VB Desk's `shared` list:

- `sealedRange(plainSize, metaLen, chunkSize)`: where each `.vbv` chunk starts and ends
  (`VaultCrypto.sealedSize` gives the total).
- `chunkOf(offset)`, so a pull can resume from any chunk boundary.
- `pickChallenges(sizeOrChunks, random)`: 8 ranges, or all if 8 or fewer chunks; for a sealed
  file each range is one whole ciphertext chunk; for a plain file 8 random 1 MiB ranges.
- `challengeHash(nonce, bytes) = SHA-256(nonce || bytes)`, hex.
- Constant-time hex comparison.

**Phone to PC** (the PC pulls; nothing new for public videos):

- A **public** file streams from `GET /v1/media/{mid}` (Range, `docs/DESK.md` §8.5).
- A **sealed** file streams from a new `GET /v1/sealed/{fileId}?store=backup|offload` (feature
  `sealed`). The phone seals on the fly with `VaultCrypto.seal` and a `fileId` it chose. `Range` is
  honoured on whole-chunk boundaries only (`bytes=<chunk start>-`), otherwise `416`; that is all
  a resume needs. `404 not_found` for any `fileId` the phone did not hand to **this** device in a
  plan (items 1 and 11). Private file ids are only ever handed out in a plan the phone made, so
  the route gives nothing to a device that only guesses.
- While it streams, the phone computes the SHA-256 of the exact bytes it sends and keeps it with
  the plan (`sentSha`).

**The check** (`verify`), before anything is counted as stored:

1. The PC writes the file to `<name>.part`, flushes it to disk (`FileChannel.force(true)`),
   renames it, then **reads it back from disk** and computes its SHA-256.
2. It reports `POST /v1/stored` (feature `sealed`, body cap 4 KiB):
   `{"store":"backup","fileId":"<hex>","size":734003200,"sha256":"<hex>"}`.
   The phone compares `size` and `sha256` with `sentSha` in constant time: `200 {"ok":true}` or
   `409 conflict` (the PC deletes the file and pulls it again, at most 3 times).
3. Then a **challenge**, so a PC can't pass by remembering a hash: the phone queues
   `verify {"reqId","fileId","store","nonce":"<b64u 16>","ranges":[[a,b],…]}` and the PC answers
   `POST /v1/verify/{reqId}` with `{"sha256":"<whole file, read again>","ranges":["<hex>",…]}`
   (body cap 4 KiB). The phone computes each range's hash from **its own source**: for a plain
   file by reading those bytes; for a sealed file by sealing just those chunks again (deterministic,
   §0.2). All equal: verified. Answer `204`. Unknown `reqId`: 404 as in §1.4.
4. A file is **verified** only after steps 2 and 3. Items 1 and 11 say what each needs on top.

**PC side:** `desk/src/main/kotlin/app/videobrowser/desk/store/BlobStore.kt`: `.part`, force,
rename, read-back hash, range hashes, delete, free-space check (refuse below 2 GiB free plus the
file's size), and a folder lock so two VB Desk processes can't share one store.

**Tests:** `TransferMathTest` (plain JVM, run by both builds): chunk ranges against
`VaultCrypto.sealedSize` for 0 bytes, one byte, exactly one chunk, many chunks; resume offsets;
challenge picks are in range and distinct. `SealedRouteTest` (phone): the ciphertext from a
resumed pull equals the whole one; a range not on a chunk boundary is 416; a file id not in this
device's plan is 404. `BlobStoreTest` (desk): a crash between write and rename leaves no visible
file; read-back catches a flipped byte; a full disk refuses. `VerifyTest` (phone and a stub PC):
a PC that stored a truncated file, a PC that lies about the whole hash, and a PC that answers the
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
      val id: String                       // "backup", "suggest", "flight", "copies", "rules", "reel", "offload", "scan"
      val needs: Set<Need>                 // CHARGING, IDLE, UNMETERED, HOME_WIFI, STORE_PC
      fun due(c: Context, now: Long): Boolean
      /** Does a slice of work. Stops soon after [stop] turns true. Returns whether more is left. */
      fun run(c: Context, stop: () -> Boolean): Boolean
  }
  ```
- `NightRunner.kt`: two `JobInfo`s.
  - **Quiet job** (id 45111): `setRequiresCharging(true)`, `setRequiresBatteryNotLow(true)`,
    `setRequiresDeviceIdle(true)`, periodic 3 h, persisted. For CPU work.
  - **Home job** (id 45112): `setRequiresCharging(true)`,
    `setRequiredNetworkType(NETWORK_TYPE_UNMETERED)`, periodic 1 h, persisted. For transfers.
    It does **not** ask for idle, because idle can wait for hours and a backup should happen the
    same night.
  - Each run takes the due tasks whose `needs` hold, in a fixed order, and gives each a slice.
    It stops all tasks when `onStopJob` comes, and asks to be rescheduled when one says more is
    left.
- `NightJob.kt`: the `JobService` (one class, both ids).
- `NightState.kt`: per task, last run, last result and a short status, in its own prefs file
  `night.xml`. No names, no counts of private things.
- `HOME_WIFI` means `DeskServer`'s own rules hold: the active network is Wi-Fi with a private
  IPv4 address and no hotspot (`docs/DESK.md` §4.2). `UNMETERED` alone is not enough (a paid
  hotspot can be unmetered).
- `STORE_PC` means a store PC is paired and was seen in the last 30 days.

`AutoScan` becomes the `scan` task (its job 45110 is cancelled on upgrade, its `Prefs.autoScan`
setting kept). `ScheduledBackup` stays as it is (it writes to a folder, not to a PC).

#### 1.6.2 Time limits

A regular job gets about 10 minutes before Android stops it (less on some phones). So every task
works in slices, keeps its own checkpoint, and is safe to stop at any byte. Nothing in this
roadmap relies on a job running longer.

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
- While a window is open the phone announces itself with NSD as `_vbdesk._tcp` with the generic
  name `VB-xxxx` (`docs/DESK-PLAN.md` §2), so the PC finds it after a DHCP change.
- Settings → Backups says plainly: "At night, while charging on your home Wi-Fi, VB Player opens
  for your store PC for a few minutes."

**Tests** (`NightRunnerTest`, Robolectric `ShadowJobScheduler`): both jobs scheduled with the
constraints above; a task runs only when its needs hold; `onStopJob` stops it within one slice;
reschedule when more is left; `HOME_WIFI` false on a hotspot and on a public address;
`STORE_ONLY` serves only its routes and only to the store PC (`DeskServerTest` extended); the
`scan` task behaves as `AutoScan` did (its tests move over).

### 1.7 VB Desk in the background (F7, size M)

Items 1 and 11 need VB Desk running when nobody is looking.

- Settings in VB Desk: **Keep running in the tray** and **Start with Windows** (a value under
  `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`, off by default, through JNA's
  `Advapi32Util`; JNA already comes with vlcj). Compose Desktop's `Tray` API gives the icon.
- **Finding the phone:** every 60 s, `GET /v1/hello` at the last host and port (a refused
  connection costs nothing). If that fails for 10 minutes, browse `_vbdesk._tcp` with mDNS
  (**new dependency `org.jmdns:jmdns:3.6.5`**, pure Java, Apache 2.0, on Maven Central; only for
  this) and try each answer. A host is accepted only if TLS shows the pinned fingerprint.
- `desk/.../background/Mailbox.kt`: keeps one `/v1/events` poll open while connected and hands
  events to the item that owns their type.
- Nothing about the user is sent anywhere outside the LAN. VB Desk's only internet requests in
  this whole roadmap are the two optional one-time downloads of §9.4 and §10.4.

**Tests** (`BackgroundTest` with `StubPhone`): reconnect after the phone drops; mDNS answer with
the wrong fingerprint is ignored; the mailbox resumes with the right `after`; the Run value is
written only when the setting is on.

### 1.8 PC media access (F8, size M)

Items 7 and 8 both read videos on the PC with ffmpeg. They share:

- `desk/.../media/Ffmpeg.kt`: finds and checks ffmpeg (§9.4).
- `desk/.../media/FrameGrabber.kt`: one frame at a time from a video:
  `ffmpeg -nostdin -hide_banner -loglevel error -ss <s> -i <url> -frames:v 1 -vf scale=… -f rawvideo -pix_fmt rgb24 pipe:1`,
  read from stdout into memory. Never a file.
- Inputs are always `LoopbackProxy` URLs (`http://127.0.0.1:<port>/<run token>/<mid>`) or, for
  videos already on the PC (item 11), a local file (public) or a new loopback route that opens a
  sealed `.vbv` with its file key (private, §9.3). ffmpeg gets
  `-protocol_whitelist file,http,tcp,pipe` and nothing else.
- ffmpeg's stderr is read into a bounded in-memory buffer and dropped. Release builds log only
  the exit code.

## 2. The hello features this roadmap adds

All are added to every paired device's `hello`, whatever its PIN state, scope or role, so
`features` tells nothing about the phone's contents.

| Feature | Routes | Section |
|---|---|---|
| `ops` | `POST /v1/ops` | §1.2 |
| `events` | `GET /v1/events` | §1.3 |
| `put` | `POST /v1/put/{reqId}` | §1.4 |
| `sealed` | `GET /v1/sealed/{fileId}`, `POST /v1/stored`, `POST /v1/verify/{reqId}` | §1.5 |
| `backup` | `GET /v1/backup/plan`, `POST /v1/backup/commit`, `POST /v1/backup/inventory` | §3 |
| `offload` | `GET /v1/offload/plan`, `POST /v1/offload/inventory` | §13 |
| `filekey` | `POST /v1/filekey` | §9 |
| `jobs` | `GET/POST /v1/jobs`, `POST /v1/jobs/{id}/cancel`, `GET /v1/jobs/{id}/result`, `POST /v1/jobs/import` | §9 |
| `index` | `GET /v1/index/todo`, `POST /v1/index/put`, `POST /v1/index/vocab`, `POST /v1/index/text/{reqId}` | §10 |
| `remote` | `POST /v1/remote/state` | §12 |

A client MUST check for a feature before using it, and say "Update VB Player on your phone"
when it is missing (`docs/DESK.md` §8.1).

New error codes (fixed English messages, as `docs/DESK.md` §8.2):

| Status | `code` | Message | When |
|---|---|---|---|
| 409 | `conflict` | "Changed on the phone" | `/ops` with an old `baseRev`; `/stored` hash mismatch; `/put` reader gone |
| 422 | `op_failed` | "Not applied" | `/ops` op check failed |
| 409 | `no_vault_key` | "No vault key" | `/filekey` under REAL when the phone has no `K` |
| 409 | `not_store` | "Not the store PC" | a `backup/*` or `offload/*` route from a paired PC that isn't the store PC |
| 507 | `phone_full` | "Not enough space" | a restore or bring-back that wouldn't fit on the phone |

`not_store` is safe to send: it says nothing private, only which PC the owner picked.

## 3. Item 1: automatic encrypted backups to the PC (size L)

### 3.1 What the owner sees

- **Settings → 💾 Backups to your PC.** Pick the store PC from the paired PCs, and "Keep the last
  3 / 7 / 14 / 30 backups" (default 7). A status line: "Last backup: Sun 20 Dec, 03:12 to VB Desk
  on DESKTOP-1", or "No backup for 3 nights: your PC wasn't reachable". **Back up now** and
  **Restore from your PC**.
- Backups happen on their own **at night, while the phone charges on the home Wi-Fi**, when VB Desk
  is running on the store PC (in the tray, §1.7). Nothing to tap.
- **Inside the REAL private area**, menu → **💾 Include the private area in PC backups**. It needs
  the PC-vault key (made there today) and a checked key backup (`VaultKey.backedUp`); without them
  the menu leads to the key screen first. This entry is not there under the decoy PIN, exactly as
  the PC vault entry isn't today.
- **On the PC,** VB Desk → Backups lists backups by date ("Sun 20 Dec, 03:12"), with **Delete**
  and the folder they are in. It shows no sizes per backup and no counts.
- After 3 nights without a backup the phone posts a notification "VB Player couldn't back up for
  3 nights" (no other detail). One per week at most.

### 3.2 What a backup is

One **set** per night, named by a random `setId` (12 bytes, `b64u`):

| Part | What | On the PC |
|---|---|---|
| Public records | `Store.backupText(withPrivate = false)`, the same JSON the existing scheduled backup and Settings restore use | a plain `.json` file (it is public, and opening it needs no key, which matters most when the phone is lost) |
| Private records (only when included) | new `Store.privateBackupText()`: the records whose key is in `privateKeys`, `privateKeys` itself, private edits and playlists, the private area's folders, clip captions. **Never** the PIN or decoy hashes, `wrongPinTimes`/`wrongPinFrom`, or the vault key. It also lists, for each private video, the `fileId` of its blob in this set. | one sealed `.vbv` (meta `{"name":"records","size":…,"kind":"vb-records-private","v":1}`) |
| Private videos (only when included) | every local, readable private video: vault files and hidden-in-place ones | one sealed `.vbv` each, meta from `PcVaultExport.meta(ref)`, so the Python PC vault and the phone's existing `.vbv` import can open them |

Public videos are not copied: they are the gallery's own files. Item 11 is how a public video is
kept on the PC.

Unchanged private videos are **not sent again**: the phone keeps a backup index (§3.4), and a set
refers to blobs the PC already holds.

### 3.3 Protocol (feature `backup`, plus §1.3 to §1.5)

All `backup/*` routes answer only the store PC. Another paired PC gets `409 not_store`; an
unpaired one 401. None of them needs a scope: the PC only ever gets public JSON and sealed bytes.

**Start.** When a window opens (§1.6.3) and the last good set is over 20 h old, the phone makes a
plan and queues `backup.due {"setId":"…","keep":7}` (lifetime: while the window is open).

**`GET /v1/backup/plan?setId=<id>`:**

```json
{"setId":"T0pX…","created":1765800000000,"keep":7,
 "records":{"fileId":"<32 hex>","size":48211,"sha256":"<hex>"},
 "blobs":[{"fileId":"<32 hex>","size":734003200,"reuse":false},
          {"fileId":"<32 hex>","size":52430000,"reuse":true}]}
```

- `blobs` is empty when the private area isn't included. When it is, the **first** blob is the
  sealed private records file (a new phone needs to find it to restore); the PC can tell which one
  it is, which says no more than its size does.
- `reuse:true` means the phone has a verified record that this PC holds that blob. The PC checks
  that it really has it; if not, it pulls it like a new one.
- 404 for an unknown or old `setId`.

**`GET /v1/backup/records?setId=<id>`:** the public records bytes (`application/json`, at most
32 MiB, `Range` allowed). Then `POST /v1/stored` and `verify` (§1.5) with `"store":"backup"`.

**Blobs:** `GET /v1/sealed/{fileId}?store=backup`, then `stored` and `verify` for each new one.
For reused blobs the phone sends only a `verify` with 2 ranges each, up to 16 reused blobs a night
in turn, so over a few weeks every kept blob is checked again.

**`POST /v1/backup/commit`:** `{"setId":"T0pX…"}` (cap 4 KiB).

- `200 {"ok":true,"keep":7}` when every part of the set is verified. The phone writes "Last
  backup …" and the PC writes the set descriptor, then applies `keep` (§3.4).
- `409 conflict` when something is not verified yet (the PC carries on pulling).

**`POST /v1/backup/inventory`:** the PC sends it after each commit and whenever it connects:

```json
{"sets":[{"setId":"T0pX…","created":1765800000000,"sealed":true,
          "records":{"fileId":"<32 hex>","size":48211,"sha256":"<hex>"},
          "blobs":["<32 hex>","<32 hex>"]}],
 "freeBytes":512000000000}
```

`sealed` says whether the set has sealed parts, which the phone uses only inside the REAL private
area. `204`.

**Restore.** The phone queues `backup.list` (the PC answers with `inventory`), shows the sets by
date, and fetches what the owner picks with `fetch` events and `POST /v1/put` (§1.4). A public
restore checks the records file's SHA-256 against the inventory's and then runs the existing
restore path, which already reconciles references with the current library. A private restore
fetches the set's first blob (the private records), opens it with `K`, then fetches and opens the
video blobs it lists; the GCM tags prove every byte.

### 3.4 What is kept where

**Phone:**

- `noBackupFilesDir/backup/index.bin`: per private video, `HMAC(N, VideoRef.key)` → `{fileId,
  plainSize, modified, sentSha, verifiedAt}`. No names. Wrapped with a Keystore AES-GCM key (alias
  `vb_backup_wrap`), as `devices.bin` is. Dropped when the store PC changes.
- `night.xml`: last good backup time, last failure kind (`unreachable`, `pc_full`, `failed`), the
  inventory's dates and `sealed` flags.
- `backup.xml` (its own prefs file): the store PC's fingerprint and `keep`. The "include the private area" flag is kept in
  the PC-vault prefs (`pcvault.xml`), which are only read and changed in the REAL private area.
- The public records text of the current plan is held in memory until commit or the window ends.

**PC**, in the store folder (default `%LOCALAPPDATA%\VB Desk\Store\<first 16 hex of the phone fp>\`,
changeable in VB Desk):

- `backup\blobs\<fileId>.vbv`, `backup\records\<fileId>.json`, `backup\sets\<setId>.json`
  (descriptor: `setId`, `created`, `keep`, the records file id, size and hash, and the list of blob
  ids). No names anywhere outside the public records JSON.
- **Retention:** after a commit, keep the newest `keep` committed sets; delete older descriptors,
  then every blob and records file no kept set lists. Sets never committed are deleted after 48 h
  (their blobs too, unless a kept set lists them). Item 11's `offload\` folder is never touched by
  this.
- **Refused folders:** VB Desk MUST NOT use a store folder inside a cloud-synced folder, because
  sealed private files would then leave the home LAN (decision 2). It checks the `OneDrive`,
  `OneDriveConsumer` and `OneDriveCommercial` environment folders, Dropbox's `info.json` paths,
  Google Drive for desktop's mounted drive, and iCloud Drive's folder, and refuses with "This
  folder is synced to the internet. Choose a folder on this PC." This is best effort (§15).

### 3.5 Privacy

- The PC never gets `K`, a file key, or the name of a private video. It sees how many sealed files
  there are and their sizes (§15).
- Backups never need the PIN and never open a scope. They never read `Privacy.unlocked` or
  `Privacy.decoy`.
- **Decoy parity on the phone:** Settings shows the same status line whatever is in the private
  area and whichever PIN was used last. Sizes and counts of private things are only ever shown
  inside the REAL private area. The decoy private area has no backup entry, as it has no PC-vault
  entry today. Restoring from Settings restores public records only; the private part can only be
  restored from the REAL private area.
- **Decoy parity at the PC:** the Backups screen shows dates only, the same whether a set has
  sealed parts or not.

### 3.6 Failures

| What | What happens |
|---|---|
| PC off, asleep or VB Desk not running | Nothing to do; the home job tries again each hour while charging. After 3 nights, the notification. |
| Phone's address changed | The PC finds it again through NSD and mDNS (§1.7). |
| The window closes mid-file | The next window makes a new plan; finished, verified blobs are reused; a half-pulled blob resumes from its last whole chunk (the same `fileId` is reused while the file is unchanged). |
| A private video changes or is deleted during a pull | Its stream ends early; the set doesn't commit; the next plan gives it a new `fileId`. |
| `stored` hash differs, or a challenge fails | The PC deletes the file and pulls again, at most 3 times a night; then the set fails with `failed`. |
| PC disk full | The PC posts `stored` with `{"error":"pc_full"}`; the phone shows "Your PC is out of space for backups". |
| Phone lost | On a new phone: pair the PC, Restore public records from Settings. For the private part, set a PIN, open the private area, put the vault key back from its 34 words or `.vbkey` file, then Restore. Without the key, the private part can't be opened by anyone (stated in the setup screen). |

### 3.7 Dependencies

None new on the phone. On the PC, `jmdns` from §1.7.

### 3.8 Tests

- **Phone, `BackupPlanTest`:** public only; with the private area; an unchanged private video is
  reused; a changed one gets a new `fileId`; the plan JSON never holds a name, key or mid of a
  private video; `privateBackupText` has no PIN or decoy hash and no break-in log.
- **Phone, `BackupRoutesTest`:** `not_store` from a second PC; 401 unpaired; `STORE_ONLY` mode
  serves these routes only to the store PC; commit only once everything is verified; a reused blob
  the PC lacks is pulled; inventory stored; status line text identical under REAL, DECOY and
  locked.
- **Phone, `BackupRestoreTest`:** public restore through `put` with a hash check; private restore
  end to end with a test `K`; a flipped byte in a `.vbv` is refused; not enough space gives the
  local "Not enough space" message.
- **Desk, `BackupStoreTest`:** retention with `keep` 3; garbage collection keeps blobs a kept set
  lists; uncommitted sets reaped after 48 h; `offload\` untouched; cloud-synced folders refused
  (with faked environment variables and marker files).
- **Interop:** the Python PC vault (`desktop/`) opens a backup blob with the same `K` (as the
  existing VaultStore interop test does).

## 4. Item 2: keyboard clip marking on VB Desk (size M, after M4)

### 4.1 What the owner sees

In VB Desk's player, with a video open, the keyboard works like a video editor's:

| Key | Does |
|---|---|
| **I** / **O** | Set A / set B at the current frame |
| **Shift+I** / **Shift+O** | Go to A / go to B |
| **S** | Save A–B as a clip. With a clip selected, save A–B into that clip |
| **J** / **K** / **L** | Shuttle: L plays forward at 1×, again 2×, again 4×; K pauses; J jumps back 2 s, again 4 s, again 8 s per step (libVLC can't play backwards, §15) |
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

A filmstrip under the video (40 pictures from `/v1/thumb`, `w=160`) shows A, B, the clips and the
marks. A small line says "✓ Saved to phone" or "⏳ 3 changes waiting for the phone".

Every change is on the phone within about a second, and shows in the phone's own clip tools.

### 4.2 Where it runs

The PC (`desk/`), through `/v1/ops` (§1.2) on the phone. Changes made on the phone meanwhile reach
the PC through `/v1/changes` and a library fetch.

### 4.3 Protocol

Nothing new beyond §1.2. Ops are sent after 250 ms without a key press, or at 20 queued ops.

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

409: fetch, rebase, resend (§1.2). An op that can't be made any more: "1 change couldn't be made:
the clip was deleted on the phone". Phone gone: changes wait (public ones survive a restart).

### 4.7 Dependencies

None. vlcj 4.8.3 has `nextFrame()` and `setRate()`. A frame back is a precise seek to
`time − 1/fps` and pause; see §15 for its limits.

### 4.8 Tests

`KeyMapTest` (pure: key events to actions, including held keys and K+J/K+L); `ClipSessionTest`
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
  clips; off before, with "Rate a few clips first so suggestions match your taste").

### 5.2 Where it runs

The phone, as the `suggest` task of the quiet job (§1.6: charging, battery not low, idle).

For each new public video (local, at least 20 s long, not looked at for suggestions yet), newest
first, at most 20 a night:

1. Scene cuts from `SceneFinder`, now **kept on disk** for public videos (§5.4).
2. Detector looks from `Catalog` if the detector model is there (the `scan` task already does
   this).
3. `SuggestMath.candidates`: segments between cuts, 3 to 20 s; a longer scene is split into 8 to
   12 s windows at its strongest picture changes. Segments that overlap an existing clip by more
   than half, or a rejected stretch, are dropped.
4. `SuggestMath.score`: the taste estimate over the segment's scenes (`TasteMath`, from ratings
   and verdicts), plus how lively it is (`SceneFinder`'s change values), plus a little for newer
   videos. At most 5 per video; the inbox keeps the best 50.

### 5.3 Protocol

None. (VB Desk could show the inbox later through `/v1/catalog`, M8; not in this roadmap.)

### 5.4 Storage

- `filesDir/scenes/<sha(key)>.txt`: cuts of public videos. In the private area `SceneFinder` keeps
  cuts in memory only, as today.
- `filesDir/suggest/inbox.json`: `[{key, start, end, score, why, made}]`, public videos only.
- Keep: `Store.addClip(ref, start, end, …)`, plus a 👍 verdict on that stretch (`Taste.judge(…,
  up = true)`). Reject: a 👎 verdict (`up = false`). Both are the same verdicts 🔎 Found already
  writes, so `Taste` learns from them with no change.

### 5.5 Privacy

Private videos are never looked at, suggested or learned from, as `Taste` already rules. When a
video becomes private, its suggestions are dropped at once (a Store listener), and
`Store.isPrivateNow` is checked again on every read. The ✨ Suggested tab and shelf are hidden in
the library's private mode under REAL and DECOY alike.

### 5.6 Failures

No detector model: suggestions use scene cuts and liveliness only, and say "A lively part". A
video deleted or moved: its entries follow `Store.relocate` or go. The job is stopped mid-video:
that video starts over next time (cuts already found are kept).

### 5.7 Dependencies

None.

### 5.8 Tests

`SuggestMathTest` (segments from cuts, splitting long scenes, overlap rules, ranking with a fixed
taste, at most 5 per video); `SuggestTaskTest` (skips private, remote, short and practice videos;
keeps cuts; resumes; respects `stop`); `InboxTest` (Keep makes a clip and a 👍 verdict; Reject a 👎
verdict; a video turned private loses its entries; hidden in private mode under REAL and DECOY);
the existing `Taste` and `FoundMath` tests still pass.

## 6. Item 4: drone footage (size L)

### 6.1 What the owner sees

For a drone video:

- **Video info** gains "🛩 Flight: 4:12 in the air, up to 87 m, 1.9 km flown".
- **Main part** set to skip the takeoff and the landing. The first time, VB Player asks "Skip
  takeoff and landing on drone videos automatically?" (yes / no / ask each time). An existing Main
  part is never replaced without asking.
- **✨ Suggested** (item 3) gets "🛩 Reveal" and "🛩 Fast pass" clips.
- **🗺 Map** (Library → ⋯ → Map, and a button in video info): flights as lines, clips as pins.
  Tap a pin to play the clip; tap a line to open the video at that point.

### 6.2 Which videos are drone videos

Any of: the name looks like `DJI_0042.MP4` or `DJI_20261220143005_0042_D.MP4`; MediaStore's
`OWNER_PACKAGE_NAME` is a DJI app (`dji.go.v5`, `dji.go.v4`, `dji.pilot`); or the file has a
`djmd` track (§6.3). `DjiDetect` is pure and checks the name and the package; the box reader adds
the track check.

### 6.3 Where the flight data comes from, in order

1. **The `.SRT` file DJI writes next to the video** when "Video captions" is on in DJI Fly.
   - Android 13 and later don't list `.SRT` files to an app with only video access, so the owner
     picks the drone folder once (Settings → 🛩 Drone videos → Pick the folder with your drone's
     files; `ACTION_OPEN_DOCUMENT_TREE`, permission kept). VB Player matches by base name.
   - Two caption styles are read: the newer bracketed one
     (`[latitude: 47.123456] [longitude: 8.123456] [rel_alt: 25.300 abs_alt: 512.120]`, sometimes
     with `[gb_pitch: -30.0]`), and the older one (`GPS(8.1234,47.1234,18) … H 25.3m H.S 3.2m/s`).
     Unknown fields are ignored. Cue times are used as given, then scaled to the video's length if
     they drift by more than 1 %.
2. **Embedded `djmd` telemetry** (newer DJI models). It is a protobuf stream in an MP4 data track,
   not documented by DJI. **Experimental**, off by default, and turned on only for models whose
   files pass fixtures taken from the owner's own drone (§15). VB Player's own MP4 box walker and a
   minimal protobuf reader, no library.
3. **The MP4's location** (`©xyz`, ISO 6709): the start point only, so a pin but no Main part.
   Android hides it unless the app holds **`ACCESS_MEDIA_LOCATION`** (new permission, asked only
   when the owner turns on drone features or opens the map) and opens the file through
   `MediaStore.setRequireOriginal`.
4. **Nothing:** no automatic Main part, no flight suggestions; the map leaves the video out. The
   owner can still set a Main part by hand as today.

DJI Fly's **video_cache** copies normally have no `.SRT` and no `djmd`. Item 5 pairs them with the
SD-card original; the original's flight data then covers the clips moved onto it.

### 6.4 What is worked out (`FlightMath`, pure)

- Samples are smoothed (1 s median for height, 2 s for speed). Ground speed comes from successive
  positions (haversine).
- **Takeoff ends** at the first moment the relative height reaches 5 m, or reaches 3 m and the
  climb has slowed under 0.5 m/s for 2 s. **Landing starts** at the last moment above 5 m before
  the final descent to under 1.5 m. A video that starts or ends in the air keeps that end. The
  Main part must be at least 10 s, otherwise none is set.
- **Reveal:** the gimbal tilting up from below −45° to above −20° within 2 to 8 s (when the SRT has
  `gb_pitch`), or else climbing faster than 1.5 m/s for 3 s while moving faster than 1 m/s. A 3 to
  10 s suggestion around it.
- **Fast pass:** faster than 10 m/s and lower than 30 m for at least 2 s.

### 6.5 The map

**Decision: offline only. No tile ever comes from the internet.** A tile server would learn where
the owner flies, which is mostly where they live, and OpenStreetMap's own tile servers don't allow
offline or bulk use anyway.

- **Always available:** the flights drawn on a plain grid in true proportions (Web Mercator), with a
  scale bar, a north arrow and the coordinates of the centre. It already shows where clips were
  shot relative to each other.
- **With a basemap the owner provides:** a raster **MBTiles** file (PNG or JPEG tiles, which tools
  such as Mobile Atlas Creator make, subject to the tile source's own terms). Settings → 🗺 Map
  background → pick a file. It is copied into `filesDir/maps/` (Android's SQLite needs a file
  path) and read with Android's own SQLite.
- **No dependency:** a small `FlightMapView` (pan, pinch, tiles from MBTiles, lines and pins). If
  that view proves too much work, `org.osmdroid:osmdroid-android:6.1.20` (on Maven Central) is the
  fallback, and it MUST then be set to an offline-only tile source with network tile loading off.

### 6.6 Storage

- `filesDir/flight/<sha(key)>.bin`: samples at 2 Hz (time, latitude and longitude as 1e-7 degree
  integers, relative height in decimetres, speed, gimbal pitch if known). Deleted with the video.
- The picked drone folder's URI permission and the map file, in the drone prefs (`drone.xml`).

### 6.7 Privacy

- Locations never leave the phone: they are not in the desk library JSON, not in backups' public
  part (they are derived data and are rebuilt), and not sent to any device.
- Flights of private videos appear only on the map inside the REAL private area. The public map
  never draws them. Under DECOY the private map is empty, as with REAL and no drone videos.
- Exports: Media3 Transformer can copy the source's location box. A test checks that a saved video
  has no `©xyz` unless the owner chose "Keep the location" (new export option, off).

### 6.8 Failures

An unreadable or odd SRT: "Couldn't read the flight data" in video info, nothing set. No
`ACCESS_MEDIA_LOCATION`: no start pins, said on the map. A video with the GPS lost mid-flight:
samples without a fix are left out of lines and speed; heights still count for the Main part.

### 6.9 Dependencies

None (osmdroid only as the stated fallback). New permission `ACCESS_MEDIA_LOCATION`.

### 6.10 Tests

`SrtParserTest` (both styles, missing fields, CRLF, drift scaling, a garbage file); `FlightMathTest`
(takeoff and landing, starts in the air, ends in the air, too short, reveal by gimbal and by climb,
fast pass, haversine against known distances); `DjiDetectTest`; `MercatorMathTest` (tile maths,
fit to bounds); `MbtilesTest` (Robolectric SQLite with a two-tile file); `FlightPrivacyTest`
(private flights only in the REAL map; DECOY map equals REAL with none; nothing location-related in
`DeskSnapshot` JSON); `ExportLocationTest`; `DjmdReaderTest` only with fixtures from the owner's
files (skipped without them).

## 7. Item 5: matching cache copies to their originals (size M)

### 7.1 What the owner sees

Settings → 🧹 Clean up → **🛩 Smaller copies of the same video**: pairs such as "DJI_0042.MP4
(4K, 1.2 GB) and a 720p copy (180 MB)", with the two pictures side by side. **Move clips to the
original and delete the copy**, **Move clips only**, **Not the same**. "Undo" stays for a day.

It works for any app's lower-resolution copy, not only DJI Fly's.

### 7.2 How a match is found (`PHashMath` and `CopyFinder`, phone, quiet job task `copies`)

1. **Candidates:** two local videos whose lengths differ by at most max(1.5 s, 1 %), with the same
   aspect ratio (±0.02), where one has a clearly smaller picture (short side at least 1.4 times
   smaller) or sits in a cache-like folder (`DJI Album`, a path with `video_cache`).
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
- Picture prints: `filesDir/phash/<sha(key)>.txt`, deleted with the video.

### 7.5 Failures

Frames can't be read: the video is skipped this time. A pair turns out wrong: **Not the same** keeps
the two apart for good (a list of pairs in `copies.xml`), and Undo restores the clips.

### 7.6 Dependencies

None.

### 7.7 Tests

`PHashMathTest` (a picture and its 4× smaller copy within 4 bits; different pictures over 20; flat
frames weak; offset search finds a 750 ms shift on synthetic frames); `CopyFinderTest` (length and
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
days, length above/below, from an app (picked from the apps that made videos on this phone, from
`OWNER_PACKAGE_NAME`) or "from a DJI drone" (§6.2), picture at least/at most 720p, 1080p or 4K, name
contains.

**Actions:**

| Action | Does | Light or heavy |
|---|---|---|
| ✂ Mark the main part | From flight data (item 4) when there is some, otherwise "skip N s at the start and M s at the end" as the series Main part does | light (flight data: heavy) |
| 🎬 Find scenes | Item 3 for that video, even if it is short or older | heavy |
| 🏷 Add tags | `Store.setTags` | light |
| ▶ Add to playlist | `Store` playlist add | light |
| 🗜 Shrink after N days | The 🗜 Shrink engine with the rule's size and quality | heavy, needs consent (§8.3) |
| 🖥 Keep only on the PC after N days | Item 11 | heavy, needs consent |
| 🔒 Move to the private area | **Only in the REAL private area**, see §8.4 | heavy, needs consent |

"**Run on the videos already here**" runs a rule once over everything that matches now.

### 8.2 Where it runs

The phone. `RuleMath` (pure) matches a video against a rule. Light actions run when the library
notices new videos; heavy ones in the quiet job (task `rules`). A rule acts on a video once: the
pair (rule id, video key) is remembered, so editing a rule doesn't redo old videos unless the owner
taps "Run on the videos already here".

### 8.3 Consent

Android lets an app delete or rewrite another app's gallery video only after the owner says yes in
a system dialog (`createDeleteRequest`, `createWriteRequest`). A background rule therefore never
deletes or overwrites by itself. It prepares the work (the shrunk copy, the PC copy, the vault
copy) and a card says "3 videos are ready: **Allow**", which shows one system dialog for all of
them. Files VB Player made itself (its own saves, the vault) need no dialog.

On Android 12 and later the owner MAY grant **Media management** (`MANAGE_MEDIA`, a special
access in Android's settings). Then Android doesn't ask each time and the cards aren't needed.
VB Player explains this and links to the setting; it never needs it.

### 8.4 Private rules

A rule that moves videos into the private area would, if it sat in Settings, tell anyone who opens
Settings under the decoy PIN that videos go to a private area that looks empty. So:

- "🔒 Move to the private area" exists **only** in the REAL private area's menu → **⚡ Move new
  videos here automatically**, with the same conditions. Those rules are stored apart
  (`filesDir/rules-private.json`) and are never shown in Settings. The decoy private area has no
  such entry, as it has no PC-vault entry.
- Private rules run **before** public ones. A video a private rule takes is skipped by every public
  rule, so no public action (a tag, a playlist) can point at it.
- The video is hidden in VB Player at once (its key goes in `privateKeys`, as hiding in place does
  today), copied into the vault, and its gallery copy waits for consent (§8.3). The waiting card is
  shown **only inside the REAL private area**, never as a notification.
- **Stated plainly to the owner in that screen:** until the gallery copy is gone, other gallery
  apps still show it, and a photo app that uploads to the cloud may already have uploaded it. "If
  Google Photos backs up this folder, turn that off for it."

### 8.5 Storage

`filesDir/rules.json` (public rules), `filesDir/rules-private.json` (private rules), the applied
pairs in `rules.xml` (keys hashed with SHA-256, at most 20,000, oldest dropped), and the waiting
work in `rules-queue.json` (public) and inside the private area's own state (private).

### 8.6 Failures

An action fails (no space to shrink, PC unreachable): the rule's line says "Last run: 4 done, 1
failed" (public rules; private rules show it only in the REAL area) and tries again next night, at
most 3 times per video.

### 8.7 Dependencies

None.

### 8.8 Tests

`RuleMathTest` (every condition, AND, order, once per video, "run on existing"); `RulesTaskTest`
(light ones at library refresh, heavy ones in the job, nothing deleted or replaced without consent,
`MANAGE_MEDIA` path, private rules first and public rules skipping their videos); `RulesPrivacyTest`
(private rules never in Settings, never under DECOY, never in the public backup; the waiting card
only in REAL; no notification).

## 9. Item 7: render on the PC (size L)

### 9.1 What the owner sees

In VB Desk, on an edit, a clip or a grid: **Save as a video**, then **Where: This PC** (shows "uses
your NVIDIA graphics card", "Intel", "AMD" or "the processor") or **The phone**. The same choices as
the phone's save screen (resolution, quality, ⚡ same as source). The Jobs screen shows both kinds
with progress, pause (phone jobs), cancel, and "Show in folder".

- A **public** video rendered on the PC is saved as MP4 in a folder the owner picks (default
  `Videos\VB Desk`). **Also put it on the phone** imports it into the phone's gallery.
- A **private** one is saved only as a sealed `.vbv` in the store folder's `render\`, and **Send to
  the phone's private area** imports it there. Neither is possible without a REAL scope.

### 9.2 Render on the phone: `/v1/jobs` (feature `jobs`, this is M6)

```
POST /v1/jobs
{"v":1,"area":"public","kind":"edit","editId":"1a2b3c4d",
 "options":{"height":1080,"quality":"high","same":false}}
```

- `kind` is `edit` (`editId`), `clip` (`mid`, `clipId`) or `grid` (`mids`, `sound`). `options` are
  the fields of `ExportPlan.Options` as the phone's Codec writes them; unknown ones are ignored.
- Body cap 16 KiB. `201 {"jobId":"<b64u 12>"}`. An unknown or private-out-of-scope target:
  `404 not_found`, the same bytes as an unknown route. `area=private` needs REAL; under DECOY the
  private area is empty, so every private target is the same 404 as under REAL-empty.
- It calls `Exports.start`, `startFile` or `startGrid` on the main thread, exactly like the phone's
  own save buttons, so the private rules of exports (`stillPrivate`, `keepPrivate`) apply.
- `GET /v1/jobs`: `{"jobs":[{"jobId","area","kind","state","progress","name"}]}`, only the jobs this
  device started; private ones only while its scope is REAL. `state` is `waiting`, `running`,
  `paused`, `done`, `failed` or `cancelled`.
- `POST /v1/jobs/{id}/cancel`: `204`.
- `GET /v1/jobs/{id}/result`: a public result as `video/mp4` with `Range` (as `/media`); a private
  one only as a sealed `.vbv` stream (`application/octet-stream`, sealed on the fly with a new
  `fileId`), under REAL only. Otherwise 404.
- Progress: `job.update {"jobId","state","progress"}` events, at most one a second.
- A private job a device started is cancelled when its scope ends (`docs/DESK.md` §9).

### 9.3 Render on the PC

**Plan:** `desk/render/FfmpegPlan.kt` turns the shared `EditRenderPlan` (now added to the desk's
`shared` list, with `CaptionResolver` and `VaultCrypto`) into ffmpeg arguments, as
`docs/DESK-PLAN.md` §4.2 sketches: `trim`/`atrim`, `setpts`/`atempo` for speed, `crop`/`scale` for
zoom, `volume`, `xfade`/`acrossfade`, ASS captions, `amix` for music, `xstack` for a grid.

**Inputs:** loopback URLs (§1.8). A video kept only on the PC (item 11) is read from its own file
(public), or through a loopback route that opens its `.vbv` with its file key (private).

**Encoder,** first that works: `h264_nvenc` (`-preset p5 -cq 23`), `h264_qsv`
(`-global_quality 23`), `h264_amf` (`-quality balanced -rc cqp -qp_i 22 -qp_p 22`), then `libx264`
(`-crf 20 -preset medium`). HEVC variants when the owner picks HEVC. If a GPU encoder fails during a
job, the job runs again once with `libx264`.

**Private output, with no plaintext on disk:**

1. Needs a REAL scope. VB Desk picks a random `fileId` and asks for its key:

   ```
   POST /v1/filekey   (feature filekey, body cap 4 KiB)
   {"fileId":"<32 hex>"}
   → 200 {"key":"<b64u 32 bytes>"}
   ```

   - **REAL** with the vault key `K` on the phone: `HKDF(K, fileId, "vbv1 file")`. `K` never leaves
     the phone.
   - **REAL without `K`:** `409 no_vault_key`; VB Desk says "Make a PC-vault key on the phone first"
     (inside the private area).
   - **DECOY:** `200` with `HKDF(D, fileId, "vbv1 file")`, where `D` is a random key the phone
     made once and keeps wrapped in `noBackupFilesDir/desk/decoy.key`. So the answer has the
     shape and timing of REAL-with-`K`. (Under DECOY there's nothing private to render, so `D`
     protects nothing; it only keeps the answers alike.)
   - **NONE or PENDING:** `404 not_found`, identical to an unknown route.
   - 60 per minute per device; never logged.
2. ffmpeg writes **fragmented MP4 to stdout**
   (`-f mp4 -movflags +frag_keyframe+empty_moov+default_base_moof pipe:1`).
3. `PrivateSealWriter` seals that stream as VBV1 straight into `render\<fileId>.vbv.part`. The
   meta comes first in VBV1 but the size is only known at the end, so the meta JSON is **padded with
   spaces to a fixed 4,096 bytes** (valid JSON; the phone and the Python vault ignore the
   whitespace), the header is written with a placeholder, and once the last chunk is sealed the
   header is written again in place. Then flush, rename, read back, and check the GCM tags once.
4. The key lives in one array, zeroed when the job ends, fails or is cancelled.
5. The scope ends during the job: ffmpeg is killed, the `.part` is deleted (it is sealed anyway),
   the key zeroed.

**Back to the phone:** VB Desk can't call the phone, so it tells the phone that a render is
waiting:

```
POST /v1/jobs/import   (body cap 4 KiB)
{"fileId":"<32 hex>","store":"render","area":"public"}
```

The phone answers `204` and pulls the file with `fetch` and `put` (§1.4): a public MP4 into
`Movies/VB Player`, a private `.vbv` opened with `K` into the vault, checked as the remote-cut
return already is (`docs/PC-VAULT.md` §4). `area=private` needs a REAL scope; under NONE, PENDING
and DECOY it is `404 not_found`, identical to an unknown route. (Under DECOY the PC never holds a
private render anyway: there is nothing private to render.)

### 9.4 How ffmpeg gets onto the PC (decision)

In this order:

1. A path the owner set in VB Desk's settings.
2. `ffmpeg.exe` on `PATH`.
3. VB Desk's own copy in `%LOCALAPPDATA%\VB Desk\tools\ffmpeg-<version>\`.
4. Else VB Desk offers **Get ffmpeg (about 90 MB, once)**:
   - From **one fixed URL** of one fixed release build of ffmpeg for Windows x64, with its **size
     and SHA-256 written into VB Desk's code**. The lane that builds this MUST download that build
     once, check that it runs and lists `h264_nvenc`, `h264_qsv` and `h264_amf`, and record the
     three values. A VB Desk without them MUST NOT offer the download.
   - A plain GET: no query string, no cookies, `User-Agent: VB-Desk`, nothing about the user or
     the PC. The system proxy is used if there is one.
   - The SHA-256 and the size are checked before anything is unpacked. Only `ffmpeg.exe` and
     `ffprobe.exe` are kept. A mismatch deletes everything and says so.
   - ffmpeg is GPL software: VB Desk doesn't bundle it in its installer; the owner downloads it,
     and VB Desk links to its licence.

**Checks** (`Ffmpeg.probe`): `-version` must be 6.0 or newer; `-hide_banner -encoders` lists the
encoders; each GPU encoder is then **tried** for real
(`-f lavfi -i testsrc2=size=1280x720:rate=30 -t 1 -c:v <enc> -f null -`, 15 s limit), because a
listed encoder doesn't mean the card and driver are there. The results are kept in
`%LOCALAPPDATA%\VB Desk\media.json` with the ffmpeg path and version, and probed again when either
changes.

### 9.5 Privacy

- No private plaintext on the PC's disk: ffmpeg reads from loopback and writes to a pipe.
  ffmpeg's own process memory holds frames while it runs (the threat model already leaves out
  malware running as the user).
- ffmpeg's command line holds loopback URLs with the run token and mids, never names. Output names
  are never passed to ffmpeg.
- Private jobs are shown with their names only while the scope is REAL; after a lock the Jobs screen
  shows "Private job" with no name, and the finished `.vbv` shows only its date.

### 9.6 Failures

ffmpeg missing: "Render on the phone" is the only choice, with **Get ffmpeg**. The phone disappears
during a render: the job fails "Lost the phone" and can start again (nothing partial is kept). The
disk fills: the job fails, its `.part` is removed. HDR sources: see §15.

### 9.7 Dependencies

None in Gradle. ffmpeg is an outside program found or downloaded as §9.4 says.
`com.github.kokorin.jaffree:jaffree:2024.08.29` and `org.bytedeco:ffmpeg-platform:8.1.2-1.5.14`
are on Maven Central and were considered: Jaffree adds little over `ProcessBuilder`, and the
bytedeco build is very large and doesn't promise NVENC, QSV or AMF. Neither is added.

### 9.8 Tests

`FfmpegPlanTest` (golden argument lists for trims, speed, fades, zoom, captions, music, a grid);
`FfmpegProbeTest` (version and encoder parsing; probe results from a fake process runner; CPU
fallback); `FfmpegDownloadTest` (against a local HTTP stub: wrong hash, wrong size, partial file
removed, no query or cookie sent, only the two `.exe` kept); `PrivateSealWriterTest` (a fake ffmpeg
streams bytes; the `.vbv` opens with `VaultCrypto` and the key; the padded meta reads back; no file
appears in temp folders; the key array is zeroed; a scope end kills it); phone `FileKeyTest` (REAL
with `K`, REAL without, DECOY same shape and timing class as REAL-with-`K`, NONE identical to an
unknown route, rate limit); phone `JobsRouteTest` (adapter over `Exports`, private only under REAL,
cancel on scope end, result ranges, sealed result opens with `K`, import under DECOY identical to an
unknown file).

## 10. Item 8: picture search (size L)

### 10.1 What the owner sees

In the library's search box, a **🖼 Pictures** chip. Typing "pool" or "Christmas lights" lists the
moments that look like it, best first, grouped by video, each with its picture; tap to play from
there. While VB Desk is running, any words work. Without it, a built-in list of about 1,000 common
things (pool, beach, snow, dog, birthday cake, fireworks, Christmas lights, …) works, and other
words say "Open VB Desk on your PC to search for that".

VB Desk → Settings → **🖼 Picture search**: "Get the picture model (about 155 MB, once)", then it
works through the phone's videos in the background whenever it is connected, and shows "1,240 of
3,000 videos looked at". It never needs to be watched.

### 10.2 Where it runs

- **PC:** the model, the frames and the maths. ONNX Runtime for Java, CPU only.
- **Phone:** decides what to look at, keeps the results, and does the searching (a scan over small
  vectors; about 50 ms for 100,000 moments).

### 10.3 Protocol (feature `index`)

**`GET /v1/index/todo?model=clip-b32-q8&max=50`:**

```json
{"items":[{"mid":"Qn3b…","durationMs":93000,"times":[0,4200,9800,15000]}]}
```

- Videos with no vectors for this model yet, newest first. `times`: one per scene from the kept
  cuts (§5.4) or the detector's looks, or every 5 s when there are none; at most 120 per video.
- Public videos only, **unless** the device's scope is REAL and the owner turned on "🖼 Picture
  search in the private area" in the REAL private area's menu. Then private videos are listed too,
  with their private mids.
- 404 `not_found` for an unknown `model`.

**Frames:** VB Desk takes each frame with `FrameGrabber` over `/v1/media` (§1.8), or from
`/v1/thumb?atMs=…&w=224` when ffmpeg isn't there (which costs the phone more).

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
Text typed in the private area's search is sent **only** to a PC whose scope is REAL (it is a
private event, §1.3); otherwise only the list is used.

### 10.4 The model (decision, and where it comes from)

- **CLIP ViT-B/32, 8-bit quantized ONNX**, from the Hugging Face repository
  `Xenova/clip-vit-base-patch32` (MIT licence, as OpenAI's original), pinned to commit
  `6b7c523703ae26e39be4b03774966f8571c7f523`:

  | File | Bytes | SHA-256 |
  |---|---|---|
  | `onnx/vision_model_quantized.onnx` | 89,117,001 | `583fd1110a514667812fee7d684952aaf82a99b959760c8d7dca7e0ab9839299` |
  | `onnx/text_model_quantized.onnx` | 64,504,507 | `73baab855d406190da9faa498cfedf65f15cf309f4cc7385b7b032e6d08e5c3a` |
  | `tokenizer.json` | 2,224,119 | `f7f3b7af117d467b58374797691a6438d3e6b9e9cef800dfd5dced7f697a90cd` |

  (Sizes and hashes read from the repository on 20 Dec 2026; the lane MUST check them again when it
  builds the download.)
- Downloaded **once, when the owner taps**, with `resolve/<commit>/<file>` URLs, a plain GET with
  nothing about the user (as §9.4), checked by size and SHA-256, into
  `%LOCALAPPDATA%\VB Desk\models\clip-b32-q8\`. The model id `clip-b32-q8` names this exact set.
- **Pre-processing** (VB Desk's own code): shortest side to 224 (bicubic), centre crop 224 × 224,
  CLIP's mean and standard deviation. **Tokenizer:** CLIP's byte-level BPE, written in Kotlin from
  `tokenizer.json` (`search/core/ClipBpe.kt`, pure, shared), 77 tokens.
- Vectors are 512 numbers, made unit length, then stored as signed bytes (`round(x × 127)`).
- The quantized model is a little less accurate than the full one. If tests on the owner's videos
  disappoint, `onnx/vision_model_fp16.onnx` (176,080,659 bytes) from the same commit is the next
  step, at twice the download.

### 10.5 Storage

- **Phone:** `filesDir/index/clip-b32-q8/pub/<sha(key)>.bin` and `…/priv/<sha(key)>.bin`, each
  `"VBIX1"`, a count, then `(atMs int64, 512 bytes)` per moment; `vocab.bin`. About 0.5 KB per
  moment, so 100,000 moments are about 52 MB. A video's file is deleted when the video is, and a
  video that turns private (or public) has its file moved between `pub` and `priv`, or dropped and
  redone. Rebuildable, so it is not in backups.
- **PC:** the model files only. **No frames, no vectors, no index, public or private, are kept on
  the PC.** VB Desk is a worker: it holds a frame and its vector in memory until the phone has
  answered `204`.

### 10.6 Privacy

- Private frames reach the PC only under a REAL scope and only with the private-area setting on,
  and live only in its memory. A scope end stops the worker at once and drops what it holds.
- Private vectors are kept only on the phone, in `priv/`, and are read only for a
  `Viewer(private = true, decoy = false)`.
- **Decoy parity:** in the library's private mode the 🖼 chip is always there. Under DECOY, and
  under REAL when the private index is empty (setting off or not built yet), the answer is the same
  "No pictures match". Whether the setting is on is shown only in the REAL private area's menu.
- Text from the private area's search only goes to a REAL-scoped PC.

### 10.7 Failures

No model: the chip offers only the built-in list, and VB Desk shows "Get the picture model". A slow
or old PC: the worker uses one thread at low priority and pauses while VB Desk plays video. ONNX
Runtime can't start (a very old processor): "Picture search can't run on this PC". The phone
disconnects: the worker stops and picks up from `todo` next time.

### 10.8 Dependencies

- **VB Desk:** `com.microsoft.onnxruntime:onnxruntime:1.22.0` (Maven Central; the same version as
  the phone's `onnxruntime-android`, so both behave alike). Its jar is about 139 MB because it holds
  every platform's native library; the desk's Windows packaging MUST keep only the Windows x64 one.
  `onnxruntime_gpu` needs CUDA installed and is not used; no DirectML build is on Maven Central.
- **Phone:** none. (Running the text model on the phone too, for any words without the PC, is
  possible later with the phone's existing ONNX Runtime and the shared tokenizer, for a 64 MB
  download. Not in this roadmap.)

### 10.9 Tests

`ClipBpeTest` (token ids for 20 phrases against fixtures made once from the reference tokenizer);
`PreprocessTest` (golden pixels for a test picture); `EmbedderTest` (with the real model, tagged and
skipped unless it was downloaded: "a photo of a dog" scores a dog picture above a cat picture);
phone `IndexRoutesTest` (todo lists only public unless REAL and on; put refuses a private mid out of
scope with the unknown-route bytes; vocab kept; text round trip and the 3 s fallback; DECOY parity);
`SearchMathTest` (byte dot products, ranking, threshold, grouping by video); `IndexPrivacyTest`
(private moments never in public results, DECOY empty, files moved or dropped when a video changes
sides or is deleted); desk `NothingOnDiskTest` extended (after indexing, no new files but the
model).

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
  1,024 samples, hop 512); tempo from the curve's autocorrelation between 60 and 180 BPM; beats from
  a dynamic-programming beat tracker. Result: beat times, kept in `filesDir/beats/<sha(uri|size)>.txt`.
- **The reel** (`ReelMath`, pure): clips with 4 ★ or more, or 👍, made or played in the last 7
  days; best first (stars, then the taste score). Each clip gets a whole number of beats: 4 at 100
  BPM or faster, otherwise 2, more for a long clip when the song has room. The part is taken around
  the clip's middle (or its best-scored scene). Cuts fall exactly on beat times. Clips shorter than
  two beats are left out. It stops at the chosen length.
- The edit: parts as `EditPart`s, `fade = 0` and `blend = false` (a crossfade would move the cuts
  off the beat), the song in `layers.music`, saved with `EditSaves.save`.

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

`BeatMathTest` (synthetic click tracks at 90, 120 and 140 BPM: beats within 20 ms; silence gives
none; low confidence flagged); `ReelMathTest` (every cut on a beat; length limit; short clips left
out; order); `ReelTaskTest` (Sunday only, once per week, public clips only, edit saved with music,
`fade = 0`); `AudioDecodeTest` (Robolectric with a small bundled WAV).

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

- `session`: 9 random bytes, `b64u`. A TV ignores controls for a session it isn't playing.
- `mode`: `player` (one at a time, in order) or `wall` (1 to 4 tiles, as VB TV's wall). `tiles`
  1 to 4. `sound`: which tile has sound.
- `do`: `pause`, `play`, `next`, `prev`, `seek` (`toMs`), `tiles` (`n`). `tile` is optional
  (default: all, or the sound tile for `seek`).
- Mids are the TV's own (`DeskMath.mid(tv.midKey, key)`); the phone works them out.
- Lifetime 30 s: a command that sat longer is dropped, never played late.

State from the TV, **`POST /v1/remote/state`** (body cap 4 KiB, at most 5 a second; every 2 s
while playing and at every change):

```json
{"v":1,"session":"Zq81…","state":"playing","mode":"wall",
 "tiles":[{"i":0,"mid":"Qn3b…","item":0,"posMs":2400,"durMs":4000}],"error":""}
```

`state` is `playing`, `paused`, `idle` or `error` (`error`: `missing` when a mid isn't in the TV's
library, `decode` when the TV can't play it). `204`. The phone shows names from its own Store;
the TV never sends one.

### 12.4 Privacy

- `remote.play` with a private mid is a private event: it is sent only when **the TV's scope is
  REAL** and the phone itself is in the REAL private area (so it is showing private clips at all).
  Otherwise the phone shows "The TV's private area isn't open. Open it on the TV first.", **the
  same message for a TV under NONE, PENDING or DECOY**.
- Under DECOY on the phone the private lists are empty, so there's nothing private to send.
- When the TV's scope ends mid-play, VB TV stops its private players (as M3 already requires),
  posts `idle`, and the phone's remote says "The TV stopped".
- The remote screen is `FLAG_SECURE` while it shows private clips. The notification never names a
  private clip ("Playing on VB TV 1A2B").

### 12.5 Failures

TV not open: it isn't listed; "Open VB TV on the TV". No state for 6 s: "The TV isn't answering",
with Stop. A command to a TV that went away: dropped after 30 s. A mid the TV doesn't know yet (its
library is older): `error: missing`, and the TV fetches its library again.

### 12.6 Dependencies

None.

### 12.7 Tests

Phone `RemoteHubTest` (online list from `/events` waiters; a private `remote.play` only to a REAL
TV and only from the REAL area; the same message for NONE, PENDING and DECOY; 30 s expiry; state
rate limit; names never in events); TV `RemoteLinkTest` with `FakePhone` gaining `/events` and
`/remote/state` (play, pause, seek, next, tiles, stop; a stale session ignored; state at most 5 a
second; the poll runs only while an activity is resumed; private items only with a scope and stopped
when it ends); a latency test with a fake clock (command to player call within one poll answer).

## 13. Item 11: free up phone space (size L)

### 13.1 What the owner sees

- Settings → **📦 Free up space**: videos the owner has finished with (they have clips or are in an
  edit, weren't opened for 30 days, and are 200 MB or bigger), biggest first, with the space each
  frees. Pick, then **Keep only on my PC**. Inside the REAL private area, the same screen for
  private videos.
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
(§1.6.3), or at once when the owner taps and the PC is connected.

### 13.3 Protocol (feature `offload`, with §1.3 to §1.5)

Store PC only (`409 not_store` otherwise), no scope needed: public files go as they are, private
ones only sealed.

**`GET /v1/offload/plan`:**

```json
{"items":[{"fileId":"<32 hex>","kind":"plain","mid":"Qn3b…","size":1288490188,"sha256":"<hex>"},
          {"fileId":"<32 hex>","kind":"sealed","size":734003200}]}
```

- `plain` (public): the PC pulls `/v1/media/{mid}`. `sha256` is the phone's hash of the whole file
  (`Duplicates.wholeHash`), made before the plan.
- `sealed` (private): the PC pulls `/v1/sealed/{fileId}?store=offload`. No mid, no name.
- Then `stored` and `verify` for each (§1.5).

**`POST /v1/offload/inventory`**, whenever the PC connects: `{"files":[{"fileId","size"}]}`. `204`.
The phone compares it with its list of videos kept only on the PC, and warns about any that is
missing: by name in Settings (public), only inside the REAL private area (private).

**Deleting the PC copy:** after a bring-back (or when the owner deletes the video for good), the
phone queues `store.delete {"store":"offload","fileId"}` (sticky until the PC confirms through the
next inventory).

**Streaming it back:** `OffloadDataSource` (a Media3 `DataSource`) asks for 8 MiB windows with
`fetch` and reads them from `put` (§1.4), one window ahead. A sealed file is fetched on chunk
boundaries and each chunk is opened with its file key on the phone (each VBV1 chunk can be opened on
its own: its nonce is the chunk counter, and `last` is known from the size).

### 13.4 The rules that keep the video safe

1. **The phone copy is never deleted until the PC copy is verified** (§1.5: size and SHA-256 after a
   read-back from the PC's disk, and the challenge).
2. If the check is older than 1 hour when the deletion runs, a new challenge first.
3. Public gallery files are deleted through `createDeleteRequest` (the owner confirms), or directly
   with `MANAGE_MEDIA`. VB Player's own files (the vault, its own saves) directly.
4. The PC's `offload\` folder is never cleaned by backup retention (§3.4), and VB Desk asks twice
   before the owner deletes anything there by hand: "These are the only copies".
5. Bring-back checks the whole file (SHA-256 for plain; for sealed, every GCM tag plus the
   ciphertext SHA-256 recorded at send time) before it publishes anything on the phone.

### 13.5 Storage

- **Phone:** a video kept only on the PC becomes a **stored ref**: a `VideoRef` with
  `uri = "vbstore:<fileId hex>"` and the same name, size, length and picture size. `Store.relocate`
  moves its records onto it, so clips and edits follow. `VideoRef` gains
  `val isStored get() = uri.startsWith("vbstore:")`, and every use of `isRemote` (http links) is
  checked for whether it should also cover `isStored` (scans, duplicate finding, the desk snapshot
  and backups leave stored refs out; players open them through `OffloadDataSource`). The list of
  call sites is part of the lane's work.
- `noBackupFilesDir/offload/index.bin`: `fileId → {kind, size, sha256 or sentSha, verifiedAt,
  storePcFp}`, wrapped like the backup index. Private entries are keyed by `fileId` only.
- Thumbnails: the poster frame is kept in `ThumbLoader`'s cache before deletion for public videos;
  for private ones, as private thumbnails are kept today.
- **PC:** `offload\<fileId>.mp4` (public, plain) and `offload\<fileId>.vbv` (private, sealed),
  names opaque for both.

### 13.6 Privacy

- Private videos go to the PC only sealed with `K`, and are set up only in the REAL private area
  (which needs `K`). Their stored refs are private records, so the decoy view and every public list
  leave them out as for any private video.
- The PC learns sizes and that sealed files exist (§15), never names.
- Streaming a private one back to the phone needs no scope on the PC (the PC sends ciphertext; the
  phone opens it), and plays only where the phone's own private area is open.

### 13.7 Failures

PC off: stored refs can't play; the badge says so. PC copy missing (disk died): the warning of
§13.3, and the video is marked lost; its clips stay so nothing else breaks. Not enough room to bring
back: "Not enough space on the phone (needs 1.2 GB)". Bring-back check fails: nothing is published,
and it tries again from the start once. Edits that use a stored video play by streaming; **saving**
such an edit on the phone first asks to bring the video back, or to render it on the PC (item 7),
which already has the file.

### 13.8 Dependencies

None.

### 13.9 Tests

`OffloadPlanTest` (candidates; plain hash made before the plan; sealed items carry no mid or name);
`OffloadDeleteTest` (never before verified; a fresh challenge after 1 h; consent path; `MANAGE_MEDIA`
path; own files directly); `OffloadDataSourceTest` (random seeks over plain and sealed files against
a stub PC; the last chunk; a missing window fails cleanly); `BringBackTest` (a bad hash publishes
nothing; publish into the gallery and into the vault; relocate back; PC delete queued);
`StoredRefTest` (clips and edits follow; badges and filter; a private stored ref hidden under DECOY
and in public lists; scans and backups skip stored refs); `InventoryTest` (missing warnings, private
only in REAL); desk `OffloadStoreTest` (never cleaned by retention; the double confirm).

## 14. Build order

### 14.1 Sizes at a glance

| Piece | Size | Needs |
|---|---|---|
| F1 routes split out (§1.1) | S | |
| F2 `/v1/ops`, M4 (§1.2) | L | F1 |
| F3 mailbox (§1.3), F4 `put` (§1.4), F5 transfer and check (§1.5) | M each | F1 |
| F6 runner and store window (§1.6) | M | F1 |
| F7 VB Desk in the background (§1.7) | M | F3 |
| M3 clients: VB Desk and VB TV private area (`docs/DESK.md` §8.13) | M each | (phone M3 is done) |
| Item 1 backups | L | F3–F7 |
| Item 2 keyboard marking | M | F2; its private half M3 on VB Desk |
| Item 3 suggestions | M | F6 |
| Item 4 drone footage | L | F6, item 3's inbox |
| Item 5 cache copies | M | F6 |
| Item 6 rules | M | F6, items 3, 4 and 11 for their actions |
| Item 7 render on the PC | L | F3, F4, F8; its private half M3 on VB Desk |
| Item 8 picture search | L | F3, F8; its private half M3 on VB Desk |
| Item 9 beat reels | M | F6 |
| Item 10 TV remote | M | F3; its private half M3 on VB TV |
| Item 11 free up space | L | F3–F7, item 1's PC store |

### 14.2 How lanes stay apart

- A lane **owns** the files listed for it. Two lanes of one wave never own the same file. A lane may
  read any file and call any public function, but changes only its own.
- New code goes in **new files** wherever it can. Paths below: `P/` is
  `app/src/main/java/app/videobrowser/player/`, `D/` is `desk/src/main/kotlin/app/videobrowser/desk/`,
  `T/` is `tv/src/main/java/app/videobrowser/tv/`. Each lane also owns the tests of its files.
- The files everyone needs a line in are owned by **lane Z** of each wave, which runs after the
  wave's other lanes are merged and only adds the hooks they asked for:
  - `P/desk/DeskRoutes.kt` (the registry list), `P/jobs/NightTasks.kt` (the task list, made in
    wave 1),
  - `app/src/main/AndroidManifest.xml`,
  - `P/ui/SettingsActivity.kt`, `P/ui/PrivateActivity.kt` (menu entries), `P/ui/LibraryPanel.kt`,
    `P/clips/ClipsActivity.kt` and `P/player/MorePanel.kt` (one entry each),
  - `P/data/Prefs.kt` (the Reset to defaults list),
  - `D/DeskApp.kt` and `D/Screens.kt` (navigation),
  - `docs/DESK.md` (the new routes, copied from this page into its §8, and its §9 and §12 brought
    up to date), `desk/README.md`, `docs/TV.md`.
- `P/data/Store.kt` has exactly one owner per wave (named below). Lanes that need Store data use its
  public functions or the `Viewer` forms.
- `desk/build.gradle.kts` (dependencies and the `shared` list) has one owner per wave.
- Each lane runs its module's tests (`./gradlew :app:testDebugUnitTest`, `-p desk test`,
  `:tv:testDebugUnitTest`) before it is merged; lane Z runs all three plus lint.

### 14.3 Wave 0: routes split out (one lane, serial, S)

| Lane | Owns | Done when |
|---|---|---|
| **0** | `P/desk/DeskServer.kt`, `P/desk/DeskRoutes.kt` (new, with an empty registry and the `DeskRoute` interface of §1.1 including `bodyCap` and `storeOnly`), `P/desk/DeskCall.kt` (new) | Every existing `DeskServerTest`, `DeskSnapshotTest` and TV/desk interop test passes unchanged; a new `DeskRoutesTest` checks the body rules and that `features` follows the registry. |

### 14.4 Wave 1: plumbing (6 lanes in parallel, then Z1)

| Lane | Builds | Owns |
|---|---|---|
| **1A** phone | F2 `/v1/ops` | `P/data/Store.kt` (wave owner), `P/data/StoreOps.kt`, `P/desk/DeskOps.kt`, `P/desk/DeskOpIds.kt` |
| **1B** phone | F3, F4, F5 (phone half) | `P/desk/DeskEvents.kt`, `P/desk/DeskUpload.kt`, `P/desk/DeskSealed.kt` (`/sealed`, `/stored`, `/verify`), `P/transfer/core/TransferMath.kt`, `P/transfer/Verifier.kt` |
| **1C** phone | F6 and the store window | `P/jobs/NightTask.kt`, `NightRunner.kt`, `NightJob.kt`, `NightState.kt`, `StoreWindow.kt`, `NightTasks.kt` (made here with `scan`; later waves' entries go through Z), `P/catalog/AutoScan.kt`, `P/desk/DeskServer.kt` (`Mode.STORE_ONLY`), `P/desk/DeskNsd.kt` |
| **1D** desk | F2–F5 client half, F7 | `D/PhoneClient.kt` (its first commit adds a generic `call(method, path, body)` that 1E builds on), `D/OpsQueue.kt`, `D/DeskLibrary.kt`, `D/background/Mailbox.kt`, `Tray.kt`, `Finder.kt`, `Autostart.kt`, `D/store/BlobStore.kt`, `D/Main.kt`, `desk/build.gradle.kts` (wave owner: `jmdns:3.6.5`; `shared` gains `transfer/core/TransferMath.kt` and `pcvault/VaultCrypto.kt`), `desk/src/test/.../StubPhone.kt` |
| **1E** desk | M3 client on VB Desk | `D/secure/PrivateMirror.kt`, `PinPad.kt`, `SessionWatch.kt`, `CaptureGuard.kt`, `D/PrivateClient.kt`, `D/PrivateScreens.kt` |
| **1F** TV | M3 client on VB TV | `T/PinPad.kt`, `T/PrivateArea.kt`, `T/PrivateActivity.kt`, `T/TvSession.kt`, `T/PhoneLink.kt`, `T/HomeActivity.kt`, `tv/src/test/.../FakePhone.kt` |
| **Z1** | hooks | registry lines for 1A and 1B; `NightJob` in the manifest; private-area navigation in `D/DeskApp.kt`; `docs/DESK.md` §8 gains ops, events, put and sealed; §9's M4 entry points here |

1B depends on nothing in 1A. 1E needs 1D's first commit only.

### 14.5 Wave 2: first features (6 lanes, then Z2)

| Lane | Builds | Owns |
|---|---|---|
| **2A** phone | Item 1 | `P/data/Store.kt` (wave owner: `privateBackupText`), `P/backup/BackupPlan.kt`, `BackupIndex.kt`, `BackupTask.kt`, `BackupRoutes.kt`, `BackupRestore.kt`, `P/ui/BackupActivity.kt`, `P/ui/PrivateBackupDialog.kt` |
| **2B** desk | Item 1 | `D/store/BackupStore.kt`, `D/store/SyncFolders.kt`, `D/background/BackupWorker.kt`, `D/screens/BackupScreen.kt` |
| **2C** desk | Item 2 | `D/clip/KeyMap.kt`, `ClipSession.kt`, `ClipScreen.kt`, `Filmstrip.kt`, `D/Vlc.kt` |
| **2D** phone | Item 3 | `P/suggest/SuggestMath.kt`, `SuggestTask.kt`, `Inbox.kt`, `P/clips/SceneFinder.kt`, `P/ui/SuggestedActivity.kt`, `P/ui/SuggestedShelf.kt` |
| **2E** phone | Item 10, phone half | `P/remote/RemoteHub.kt`, `RemoteStateRoute.kt`, `RemoteNotification.kt`, `P/ui/TvRemoteActivity.kt` |
| **2F** TV | Item 10, TV half | `T/RemoteLink.kt`, `T/RemoteCommands.kt`, `T/PhoneLink.kt`, `T/PlayerActivity.kt`, `T/WallActivity.kt`, `T/TvPlayers.kt`, `T/HomeActivity.kt`, `FakePhone.kt` |
| **Z2** | hooks | routes for 2A and 2E; tasks `backup` and `suggest`; Settings rows (Backups, Suggest), the private-area menu entry for backups, the Suggested shelf in `LibraryPanel`, "Play on TV" in `ClipsActivity` and `MorePanel`; VB Desk navigation (Backups, keyboard marking in the player); the Reset list; docs |

### 14.6 Wave 3: storage, drones, copies, reels and PC rendering (serial step, 7 lanes, then Z3)

**Step 3.0 (serial, S):** `P/data/Models.kt` gains `isStored` (§13.5), and every `isRemote` call
site is checked and changed where a stored ref must be treated the same way. This touches many files,
so it lands alone before the lanes start. Desk and TV builds compile `Models.kt` and must still pass.

| Lane | Builds | Owns |
|---|---|---|
| **3A** phone | Item 11 | `P/offload/OffloadPlan.kt`, `OffloadIndex.kt`, `OffloadTask.kt`, `OffloadRoutes.kt`, `OffloadDataSource.kt`, `BringBack.kt`, `P/ui/FreeUpActivity.kt` |
| **3B** desk | Item 11 | `D/store/OffloadStore.kt`, `D/background/OffloadWorker.kt`, `D/screens/StoreScreen.kt` |
| **3C** phone | Item 4 | `P/drone/DjiDetect.kt`, `SrtParser.kt`, `Mp4Boxes.kt`, `DjmdReader.kt`, `FlightMath.kt`, `FlightStore.kt`, `FlightTask.kt`, `P/map/MercatorMath.kt`, `Mbtiles.kt`, `FlightMapView.kt`, `P/clips/MainPart.kt`, `P/ui/FlightMapActivity.kt`, `P/ui/DroneSettingsActivity.kt` |
| **3D** phone | Item 5 | `P/data/Store.kt` (wave owner: the merge hook), `P/data/StoreMerge.kt`, `P/dedupe/PHashMath.kt`, `CopyFinder.kt`, `CopiesTask.kt`, `P/ui/CacheCopiesActivity.kt` |
| **3E** phone | Item 9 | `P/reel/BeatMath.kt`, `AudioDecode.kt`, `ReelMath.kt`, `ReelTask.kt`, `P/ui/ReelDialog.kt` |
| **3F** desk | F8 and item 7, PC half | `D/media/Ffmpeg.kt`, `FfmpegDownload.kt`, `FrameGrabber.kt`, `D/render/FfmpegPlan.kt`, `RenderQueue.kt`, `PrivateSealWriter.kt`, `D/LoopbackProxy.kt`, `D/screens/JobsScreen.kt`, `desk/build.gradle.kts` (wave owner: `shared` gains `edits/EditRenderPlan.kt` and the caption files it needs, after checking they are pure) |
| **3G** phone | Item 7, phone half | `P/desk/DeskJobs.kt`, `DeskFileKey.kt`, `DecoyKey.kt`, `DeskImport.kt` |
| **Z3** | hooks | routes for 3A and 3G; tasks `offload`, `flight`, `copies`, `reel`; `ACCESS_MEDIA_LOCATION` and the new activities in the manifest; Settings rows (Free up space, Drone videos, Map background, Weekly reel), the private-area menu (Free up space), Clean up's new section, "Beat reel from these" in `ClipsActivity`, the player's choice of `OffloadDataSource` for stored refs (one line where players build their data source), `ClipPanel` calling `MainPart`; VB Desk navigation (Jobs, Store); docs |

3C reads item 3's `Inbox` (from 2D) to add flight suggestions; 3A reuses 2B's store folder layout.

### 14.7 Wave 4: rules and picture search (3 lanes, then Z4)

| Lane | Builds | Owns |
|---|---|---|
| **4A** phone | Item 6 | `P/rules/RuleMath.kt`, `Rules.kt`, `RulesTask.kt`, `ConsentQueue.kt`, `ShrinkStarter.kt`, `P/ui/RulesActivity.kt`, `P/ui/PrivateRulesActivity.kt` |
| **4B** desk | Item 8, PC half | `D/search/ModelDownload.kt`, `Preprocess.kt`, `Embedder.kt`, `IndexWorker.kt`, `desk/src/main/resources/vocab.txt`, `P/search/core/ClipBpe.kt` (pure, shared), `desk/build.gradle.kts` (wave owner: `onnxruntime:1.22.0`, the Windows-only native filter, `shared` gains `ClipBpe.kt`) |
| **4C** phone | Item 8, phone half | `P/search/IndexStore.kt`, `SearchMath.kt`, `IndexRoutes.kt`, `PictureSearch.kt` |
| **Z4** | hooks | routes for 4C; task `rules`; Settings row (Rules), private-area menu (move new videos here, picture search here), the 🖼 chip in `LibraryPanel`'s search; VB Desk navigation (Picture search); docs |

4A calls `MainPart` (3C), the `Inbox` (2D), `OffloadPlan` (3A) and the vault move that exists today.
4B uses `FrameGrabber` (3F).

### 14.8 If fewer hands are available

The waves are also a sensible order for one person: wave 0 and 1 make everything else small. After
wave 1, items 1 and 2 give the most value soonest; items 7 and 8 are the largest and the least
certain (§15), so they come last.

## 15. Honest flags: what is risky, and the fallback

| Risk | Why | Fallback |
|---|---|---|
| **Background limits on the phone** | Android 12+ won't start a foreground service from a background job; regular jobs get about 10 minutes; some makers (Samsung, Xiaomi, Huawei) stop jobs harder. | The server runs inside the job (§1.6.3) and all work is sliced and resumable. Settings says when nothing ran for 3 nights, and explains the battery setting to exempt VB Player. |
| **The PC sleeps at night** | Windows sleep stops VB Desk; VB Desk doesn't wake the PC. | The home job runs every hour while charging, so a backup happens whenever both are up. "Back up now" on either side. |
| **Gallery deletes and rewrites need the owner's yes** | `createDeleteRequest`/`createWriteRequest` show a system dialog; no background way around it without `MANAGE_MEDIA`. | Consent cards (§8.3); `MANAGE_MEDIA` offered, never required. Nothing is deleted unless verified. |
| **A video moved to private may already be in the cloud** | Other gallery and photo apps see it until its gallery copy is gone, and may have uploaded it. | Said plainly in the private rules screen (§8.4); the owner should turn off cloud upload for that folder. |
| **DJI formats** | SRT styles differ by model and firmware; `djmd` is undocumented protobuf; DJI Fly's cache copies have neither; Android 13+ doesn't list `.SRT` files. | SRT with a folder the owner picks; `djmd` experimental and fixture-gated; cache copies borrow the original's data through item 5; start location from `©xyz` with `ACCESS_MEDIA_LOCATION`; otherwise no automatic Main part. |
| **Map tiles offline** | No free tile source allows offline or bulk use, and online tiles leak where the owner flies. | A plain map always works; an MBTiles file the owner brings is the only basemap. No online tiles. |
| **Model size and quality** (item 8) | About 155 MB on the PC; ONNX Runtime's jar is about 139 MB with every platform; the 8-bit model is a little weaker; CLIP knows English best and small objects poorly. | Download on request only; Windows-only natives in the package; fp16 vision model as the step up; the word list covers the common cases; search results are a list to look through, not an answer. |
| **GPU encoders** (item 7) | NVENC, QSV and AMF depend on the card, driver and ffmpeg build; a listed encoder may not work. | A real one-second test per encoder; CPU `libx264` always; a failed GPU job is run again on the CPU. |
| **HDR sources** (DJI HLG and D-Log) | Turning HDR into normal video needs tone mapping that this first PC render doesn't do. | VB Desk detects HDR (`color_transfer` from `ffprobe`) and offers "Render on the phone", where Media3 already handles it. |
| **Frame-exact stepping on VB Desk** | libVLC steps forward by one frame but not back; seeking back to a frame lands on the nearest it can decode. | A precise seek to `time − 1/fps`; for most phone and drone files that is the right frame. The clip times are what is shown, and the phone's own tools can refine them. |
| **Playing a video kept only on the PC** | It needs the PC on and VB Desk running. | Said on the badge; "Bring back to the phone" before travelling. |
| **What a PC's disk shows** | Sealed files reveal their count and size, so someone at the PC can tell there is private material, even if they only know the decoy PIN. | Stated in Settings and in VB Desk; BitLocker recommended. Names, contents and keys are never on the PC. |
| **Cloud-synced folders on the PC** | A store folder inside OneDrive, Dropbox, Google Drive or iCloud would send sealed private files off the LAN. | Refused, best effort (§3.4); the folder picker says why. A sync tool VB Desk doesn't know can't be detected: the setup text says to pick a plain local folder. |
| **The phone's address changes** | DHCP gives the phone a new address; VB Desk only knew the old one. | NSD on the phone and mDNS (`jmdns`) on the PC during windows; a DHCP reservation is suggested. |
| **Beat detection** | Weak on music without a steady beat. | Low confidence switches to a steady 2 s cut, and says so. |
| **Perceptual matching** | A different video could look alike at all 19 points (very rare with the length rule); dark videos can't be told apart. | Never deletes on its own; "unsure" pairs aren't offered; **Not the same** and Undo. |
| **ffmpeg licence** | Windows ffmpeg builds with the GPU encoders are GPL. | Not bundled; downloaded by the owner, with the licence linked. |
| **This roadmap's size** | Four L items and a dozen M pieces. | The waves let it stop after any wave with something whole. |

## 16. Decided here (the owner may overrule)

1. Public records in a PC backup are plain JSON, like the existing scheduled backup, so they open
   without any key. Only private parts are sealed.
2. The private part of backups, item 11 for private videos, and private PC renders all use the
   existing PC-vault key `K`, and are turned on only in the REAL private area.
3. One store PC per phone.
4. VB TV and VB Desk never listen on a port; the mailbox and `put` carry everything the phone needs
   from them.
5. The map is offline only.
6. The picture model is CLIP ViT-B/32 quantized, run on the PC's processor; the phone keeps all
   vectors; the PC keeps none.
7. The weekly reel uses public clips only.
8. ffmpeg is found on the PC or downloaded once by the owner from one pinned build; it is never
   bundled.
