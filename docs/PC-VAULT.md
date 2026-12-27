# PC vault transfer and remote cut protocol

VB Player and the [desktop companion](../desktop/README.md) exchange encrypted video files over Wi-Fi or through a folder. Existing version 1 exports and key backups are supported.

All numbers are big-endian. `·` means bytes joined together. Hex is lowercase.

## 1. The vault key

One 256-bit key `K`, made on the phone with a secure random generator. On the phone it is kept
wrapped by an Android Keystore key. It reaches the PC only through one of two backups.

Derived values (HKDF-SHA256, RFC 5869, one output block of 32 bytes; an empty salt means 32 zero bytes):

| Name | Derivation |
| --- | --- |
| file key | `HKDF(K, salt = fileId, info = "vbv1 file")` |
| network key `N` | `HKDF(K, salt = empty, info = "vbv1 net auth")` |
| fingerprint | first 8 hex characters, uppercase, of `HKDF(K, salt = empty, info = "vbv1 fingerprint")` |

The fingerprint is safe to show. Both sides show it so the user can see they hold the same key.

### 1a. Backup file (`.vbkey`)

JSON text:

```json
{"format":"vbkey1","kdf":"PBKDF2-HMAC-SHA256","iterations":310000,
 "salt":"<32 hex>","nonce":"<24 hex>","key":"<96 hex>","fingerprint":"<8 chars>"}
```

- wrapping key = PBKDF2-HMAC-SHA256(passphrase as UTF-8, salt, iterations, 32 bytes)
- `key` = AES-256-GCM(wrapping key, nonce, AAD = the ASCII bytes `vbkey1`) over `K`; 32 bytes of
  ciphertext followed by the 16-byte tag
- a wrong passphrase fails the GCM tag check

### 1b. Recovery words

34 words: one word for each of the 32 bytes of `K`, then two check words for the first two bytes
of SHA-256(`K`). The word for byte value `n` is entry `n` of the 256-word list in
`pcvault/Words.kt`. The list and its order must be copied exactly and never changed. Input is
case-insensitive and any non-letter separates words.

## 2. The encrypted file (`.vbv`)

One video per file.

```
"VBV1"            4 bytes
fileId            16 random bytes
chunkSize         int (the phone writes 1048576)
metaLen           int
meta              metaLen bytes: AES-256-GCM ciphertext + 16-byte tag
chunk 0, 1, 2 …   each AES-256-GCM of up to chunkSize plain bytes, + 16-byte tag
```

- key: the file key for this `fileId`
- nonce (12 bytes): `fileId[0..7] · counter (int)`; the counter is `0xFFFFFFFF` for the meta and
  `0, 1, 2 …` for the chunks
- AAD (25 bytes): `"VBV1" · fileId · counter (int) · last (1 byte)`; `last` is 1 for the meta and
  for the final chunk, otherwise 0
- every chunk except the final one holds exactly `chunkSize` plain bytes; the final chunk holds
  the rest (possibly 0 bytes, and it is always present)

A reader must reject the file if any tag fails, if the stream ends before a chunk marked last, or
if data follows the last chunk. Read one chunk ahead to know which one is last. Reject `chunkSize`
outside 1 byte to 64 MiB and `metaLen` outside 16 bytes to 4 MiB.

`meta` decrypts to UTF-8 JSON:

```json
{"name":"Holiday.mp4","size":123456789,"durationMs":600000,"width":1920,"height":1080,
 "modified":1790000000000,
 "tags":["…"],"fav":true,"marks":[12000],
 "clips":[{"start":1000,"end":5000,"name":"…","tags":["…"]}]}
```

`tags`, `fav`, `marks` and `clips` are present only when the phone has them. Unknown fields must
be ignored.

Files written to a folder are named `<fileId hex>.vbv`, so names reveal nothing. The phone opens them
again with the same key (📥 Bring videos back, `PcVaultImport.kt`): the video goes into its vault, and what
`meta` holds is added to its saved data.

## 3. Over the home network

The phone is the client. The PC vault listens on plain HTTP (default port 8788). Confidentiality
and integrity come from the file format; the network key `N` lets each side prove it holds `K`
without sending it. `HMAC` is HMAC-SHA256, output as hex.

### `GET /vbv/1/hello?nonce=<32 hex>`

Reply `200`:

```json
{"name":"<the PC's name>","proof":"<HMAC(N, \"server\" · nonce bytes)>"}
```

The phone refuses to send anything if the proof is wrong (the PC holds a different key).

### `HEAD /vbv/1/item/<itemTag>`

Legacy lookup. The desktop receiver returns `404` so older clients upload the file for verification. The current sender always uploads. Filename and size alone cannot identify file contents or a new edit revision.
`itemTag = HMAC(N, "item" · name (UTF-8) · "|" · size in decimal)`.

### `PUT /vbv/1/file/<fileId hex>`

Body: the `.vbv` bytes (`Content-Length` is set). Headers:

| Header | Value |
| --- | --- |
| `X-VBV-Item` | the item tag |
| `X-VBV-Time` | the phone's clock, milliseconds since 1970, decimal |
| `X-VBV-Auth` | `HMAC(N, "put" · fileId bytes · itemTag (ASCII) · time (ASCII))` |

The PC vault must:

1. check `X-VBV-Auth` in constant time, and reject a time more than a few minutes off its own
   clock (replay);
2. stream the body to a temporary file, verifying every chunk with the file key as it goes;
3. only when the final chunk has verified, publish the verified file and index its incoming file ID. The receiver deduplicates after checking both full contents and edit metadata;
4. reply `201` with `{"proof":"<HMAC(N, \"stored\" · fileId bytes)>"}`.

On failure, discard the incomplete upload and return an error without a proof. The phone counts a video
as sent only after it has verified the proof.

## 4. Remote cut and private return

`POST /vbv/1/cut` accepts UTF-8 JSON containing exactly `source` and `jobId` (32 lowercase hex characters each), and integer `startMs` and `endMs` specifying one half-open interval. A source is an uploaded or imported vault file ID, or the opaque ID of a video registered on the PC. The PC reads the registered file locally and verifies its content revision before rendering.

Send `X-VBV-Time` as a 13-digit Unix timestamp in milliseconds and `X-VBV-Auth` as hex HMAC-SHA256 with N over ASCII `cut`, ASCII timestamp and the exact request body, in order. The PC accepts a maximum five-minute clock difference. On success it returns a complete encrypted phone copy with HTTP 200, Content-Length and `X-VBV-Result`. That header is hex HMAC-SHA256 with N over ASCII `cut-result`, the 16 job ID bytes and the 16 result file ID bytes. Android checks the proof, the authenticated final chunk and the decoded size before publishing its private copy. It also accepts the same encrypted format through the folder picker.

The PC publishes a master and mobile result together. Retrying a completed job with the same parameters returns the stored result. Changed parameters for that ID or a changed registered source return 409. A busy PC returns 503 and a missing source returns 404. A completed master can be opened from the desktop companion. The Android return imports the video file. Full project or cross-device timeline restoration is outside this version.

## 5. Phone backups kept by VB Desk

VB Desk keeps a phone's nightly backups in `<store>/<phone>/backup`. The private videos in them are
`.vbv` files like those in section 2, laid end to end across segments of 256 MiB
(`seg/<segId hex>.seg`) and masked. `vb_vault.py import-backup <store>/<phone>` puts them in the vault.
One that is damaged is reported and the others still go in; the exit code is then not zero.

1. `sets/set-*.json` lists the backups; `n` grows with each, and `sealedRecords` names its records.
2. `sealed/<sealedRecords>.vbv` opens with `K` (meta `"kind":"vb-records"`) to JSON padded with spaces.
   `videos` lists each private video: `{"id":"<fileId hex>","sealed":<length>,"p":[…]}`.
3. Each piece in `p` is `[segId, offset, length, fileOffset, 1]`: `length` bytes at `offset` of that
   segment are the `.vbv` from `fileOffset` on. A piece with only four numbers is in a segment VB
   Player 4.22.0 sent, which isn't masked.
4. The mask: XOR with AES-256-CTR under `HKDF-SHA256(K, salt = segId bytes, info = "vbv1 mask")`, 32
   bytes. The initial counter block is 0 at the start of the segment, as a 16-byte big-endian number;
   a piece at `offset` begins at block `offset / 16`, `offset mod 16` bytes in.
5. The mask proves nothing. Check every video as in section 2 before it is used.

## 6. Security notes

- The phone's own vault is not encrypted at rest: it relies on Android's app-private storage and
  the PIN. Only what is sent to the PC is encrypted.
- Anyone who holds `K` (the backup file with its passphrase, or the words) can open every file.
- The default HTTP transport exposes traffic sizes, timing, opaque identifiers and the requested cut times. Video bytes and exported names are encrypted. Use a trusted home LAN. The CLI also accepts an Android-trusted TLS certificate and key.
