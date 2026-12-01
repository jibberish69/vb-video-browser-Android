# PC vault: what the phone sends, and what the PC side must do

VB Player (Android) can send private videos to a "PC vault". The phone side is built
(`app/src/main/java/app/videobrowser/player/pcvault/`). This document is the contract for the PC
program, which is not written yet. Everything here is implemented and tested on the phone; the
test `privateVideosAreSentEncryptedToThePcVaultOverTheNetwork` contains a small stand-in server
that follows it.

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
outside 1 to 64 MiB and `metaLen` outside 16 bytes to 4 MiB.

`meta` decrypts to UTF-8 JSON:

```json
{"name":"Holiday.mp4","size":123456789,"durationMs":600000,"width":1920,"height":1080,
 "modified":1790000000000,
 "tags":["…"],"fav":true,"marks":[12000],
 "clips":[{"start":1000,"end":5000,"name":"…","tags":["…"]}]}
```

`tags`, `fav`, `marks` and `clips` are present only when the phone has them. Unknown fields must
be ignored.

Files written to a folder are named `<fileId hex>.vbv`, so names reveal nothing.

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

`200` if the PC vault already stores this video, `404` if not.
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
3. only when the final chunk has verified, move the file into the vault and record the item tag;
4. reply `201` with `{"proof":"<HMAC(N, \"stored\" · fileId bytes)>"}`.

Any failure: delete the temporary file and reply `4xx` without a proof. The phone counts a video
as sent only after it has verified the proof.

## 4. What the PC vault still needs to decide

- how it stores files at rest (keeping the `.vbv` as received is the simplest: it is already
  encrypted and seekable by chunk);
- how it lets the user enter the key (backup file plus passphrase, or the 34 words) and where it
  keeps it between runs;
- playback (decrypting chunks on demand) and sending videos back to the phone, which the phone
  side does not implement yet.

## 5. Security notes

- The phone's own vault is not encrypted at rest: it relies on Android's app-private storage and
  the PIN. Only what is sent to the PC is encrypted.
- Anyone who holds `K` (the backup file with its passphrase, or the words) can open every file.
- Plain HTTP reveals to others on the same network that a transfer is happening and how large it
  is, not its contents or names.
