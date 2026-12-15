# 🖥 VB Desk protocol v1 and threat model

This is the contract between the phone (VB Player, the server) and VB Desk (the Windows app, the
client). Someone building only one side should be able to work from this page alone and still
talk to the other side. It follows the plan in `docs/DESK-PLAN.md` (sections 1, 2 and 5), changed
where the owner has since decided things.

The words MUST, MUST NOT, SHOULD and MAY mean what they mean in RFC 2119.

## 0. Owner decisions (final)

1. The desktop is a **Windows app** (Compose Desktop with vlcj/libVLC). It is not a page in a browser.
2. **Nothing of VB Player's goes to Google cloud backup.** `res/xml/backup_rules.xml` and
   `data_extraction_rules.xml` already leave out every domain. That MUST stay so, and new desk
   files go under the same rules (or under `noBackupFilesDir`).
3. Opening the private area from the desktop needs **the PIN typed on the PC and a confirming
   tap on the phone**. Neither one is enough without the other.
4. Private videos **hidden in place** (still in shared storage, not moved into the vault) stream
   like vault videos once the private area is open. Until then they are as absent as any other
   private video.

These rules hold in every milestone:

- Private content never leaves the home LAN.
- It is never written in plaintext on the PC's disk.
- It never shows up in URLs or logs.
- The decoy PIN shows the same empty private views on the desktop as it does on the phone.

## 1. Notation

- `||` joins byte strings with nothing between them.
- `b64u(x)` is base64url (RFC 4648 §5) with the `=` padding removed.
- `hex(x)` is lower-case hexadecimal.
- `ASCII("...")` is the bytes of a literal string, with no terminator.
- `HMAC(k, m)` is HMAC-SHA256.
- All times are milliseconds since the Unix epoch (UTC). All sizes are bytes. JSON numbers are
  integers unless this page says otherwise, and they all fit in 2^53.

## 2. Pieces

| Side | Piece | What it is |
|---|---|---|
| Phone | `net/HttpCore.kt` | Request parsing, `BridgeMath.range`, the 200/206/416/HEAD answer and the streaming loop, moved out of `net/Bridge.kt`. Bridge keeps its loopback binding and its link format. |
| Phone | `desk/core/DeskMath.kt` | Pure rules: the peer allowlist, `mid`, constant-time equality, the pairing proofs, code normalising, size caps. |
| Phone | `desk/core/DerCert.kt` | A small hand-written X.509 DER builder (§3.2). The desktop and VB TV (docs/TV.md) use the same file. |
| Phone | `desk/DeskIdentity.kt` | The phone's AndroidKeyStore key and certificate. |
| Phone | `desk/DeskPairing.kt` | The one-time code, checking proofs, and the wrapped list of paired PCs. |
| Phone | `desk/DeskSnapshot.kt` | The PUBLIC library JSON (§8.3). |
| Phone | `desk/DeskServer.kt`, `desk/DeskService.kt` | The TLS listener and the foreground service with its Stop button. |
| PC | `desk/` (a separate Gradle build) | `PhoneClient`, `LoopbackProxy`, `LibraryMirror`, the screens. It compiles `data/Models.kt`, `player/Logic.kt`, `util/Format.kt` and `net/Bridge.kt` (for `BridgeMath`) as source dirs, with stubs for `android.os.Parcelable` and `kotlinx.parcelize.Parcelize`. |

The phone is the only source of truth. In v1 the desktop never writes to the phone's data, and
from M4 on, every write goes through Store APIs on the phone.

## 3. Identities and certificates

Each side has one long-lived **EC P-256 (secp256r1) key pair** and a **self-signed X.509 v3
certificate** for it. The certificate is only a container for the public key. Nobody trusts it
because of who signed it. A side is trusted only because its **fingerprint** was pinned at pairing.

### 3.1 Fingerprint

`fp = SHA-256(certificate DER)`, 32 bytes.

- **On the wire** (JSON): `hex(fp)`, 64 lower-case characters.
- **On screen:** upper-case hex in 16 groups of 4, split over two lines of 8 groups, e.g.
  `4556 9DA5 7F4B 7BF4 72D7 A864 EF47 8145` / `1CAE 6383 FEE9 FB0A E40C 59AA 1CE4 75B7`.
  Both sides show both fingerprints on the pairing screens and in the device lists, so a careful
  user can compare them.
- **In logs:** at most the first 8 hex characters (§10).

A new key means a new fingerprint, which means pairing again. Neither side renews or rotates its
key on its own.

### 3.2 `DerCert`: the hand-written certificate builder

The app's dependencies (`app/build.gradle.kts`) include `bcprov-jdk18on` only as a transitive
dependency of `jcifs-ng`. **`bcpkix` is not on the classpath and is not in the local Gradle
caches**, so `JcaX509v3CertificateBuilder` is not available. The JDK's own builder
(`sun.security.x509`) is internal and is not on Android. bcprov's `org.bouncycastle.asn1` classes
would work, but v1 MUST NOT depend on a library that only arrives through jcifs-ng: it could
vanish in a jcifs update, and the desktop does not need jcifs at all.

So v1 uses **`DerCert`**, a pure-Kotlin builder of about 100 lines with no Android or BouncyCastle
imports, so both builds can share it. It needs only:

- the subject's `PublicKey.encoded` (Java already gives the DER SubjectPublicKeyInfo),
- a `sign: (ByteArray) -> ByteArray` function, which is `Signature.getInstance("SHA256withECDSA")`
  with the private key (JCA already returns a DER `ECDSA-Sig-Value`),
- a common name, a serial and two dates.

The structure is fixed. Every element uses DER lengths (one byte below 128, otherwise `0x81`/`0x82`
plus the big-endian length), and INTEGERs are minimal, with a leading `0x00` when the top bit is set.

```
Certificate ::= SEQUENCE {
  tbs            TBSCertificate,
  sigAlg         SEQUENCE { OID 1.2.840.10045.4.3.2 }          -- ecdsa-with-SHA256, no parameters
  signature      BIT STRING { 0x00 unused-bits || sign(tbs DER) }
}
TBSCertificate ::= SEQUENCE {
  [0] EXPLICIT INTEGER 2                                      -- v3
  serial         INTEGER  (16 random bytes, top bit cleared, so it is positive)
  sigAlg         SEQUENCE { OID 1.2.840.10045.4.3.2 }
  issuer         Name                                          -- same as subject
  validity       SEQUENCE { UTCTime notBefore, UTCTime notAfter }  -- "YYMMDDHHMMSSZ"
  subject        Name = SEQUENCE { SET { SEQUENCE { OID 2.5.4.3, UTF8String cn } } }
  spki           (PublicKey.encoded, copied unchanged)
  [3] EXPLICIT SEQUENCE {
    SEQUENCE { OID 2.5.29.19, BOOLEAN TRUE, OCTET STRING { 30 00 } }        -- basicConstraints, critical, CA false
    SEQUENCE { OID 2.5.29.15, BOOLEAN TRUE, OCTET STRING { 03 02 07 80 } }  -- keyUsage, critical, digitalSignature
    SEQUENCE { OID 2.5.29.37, OCTET STRING { SEQUENCE {
        OID 1.3.6.1.5.5.7.3.1, OID 1.3.6.1.5.5.7.3.2 } } }                  -- extKeyUsage serverAuth, clientAuth
  }
}
```

- `notBefore` is the creation time minus 1 day, to allow for clock skew. `notAfter` is
  `491231235959Z`. UTCTime only, so no year from 2050 on.
- The common name is `VB-xxxx` on the phone and `VB Desk xxxx` on the PC, where `xxxx` is 4
  random Crockford characters (§5.1). It is generic on purpose and MUST NOT hold a device,
  account or person's name.
- There is no subjectAltName. Pinning replaces hostname checks, and the phone's address changes
  with DHCP.
- **Required test** (`DerCertTest`, plain JVM): build a certificate for a fresh `KeyPairGenerator`
  EC key. `CertificateFactory.getInstance("X.509")` MUST parse it, `cert.verify(publicKey)` MUST
  pass, and the subject, the serial, both dates and all three extensions MUST read back. The same
  structure was checked by hand with `openssl x509 -text`, `openssl verify -check_ss_sig` and
  `keytool -printcert`.

### 3.3 The phone's identity (`DeskIdentity`)

- **Key:** in AndroidKeyStore under the alias `vb_desk_identity`, from
  `KeyPairGenerator.getInstance("EC", "AndroidKeyStore")` with:
  - `KeyGenParameterSpec.Builder(alias, PURPOSE_SIGN)`,
  - `setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))`,
  - `setDigests(DIGEST_SHA256)`,
  - `setCertificateSubject(X500Principal("CN=VB-xxxx"))`, `setCertificateSerialNumber`,
    `setCertificateNotBefore` and `setCertificateNotAfter` with the values in §3.2.

  No user authentication is required, because the server has to sign handshakes with the screen
  off. Not StrongBox, which is too slow for handshakes. The private key cannot be exported.
- **Certificate:** with `PURPOSE_SIGN`, AndroidKeyStore makes its own self-signed certificate.
  `DeskIdentity` MUST check it with `cert.verify(cert.publicKey)` and a P-256 key check.
  - If the check fails (some Keystore builds put in a placeholder signature), it builds the
    certificate with `DerCert`, signing through the Keystore key. It then installs it with
    `KeyStore.setKeyEntry(alias, privateKey, null, arrayOf(cert))`.
  - If the Keystore refuses that, it keeps the DER in `noBackupFilesDir/desk/identity.crt` and
    the KeyManager (§4.1) gives that certificate with the Keystore key.
  - Either way, the bytes it hands to TLS are the bytes `fp` is computed over.
- **TLS key manager:** a small `X509ExtendedKeyManager` that returns the Keystore
  `PrivateKey` and the one certificate. (`KeyManagerFactory` over the `AndroidKeyStore` KeyStore
  also works on API 26+.)
- **Removal:** Settings → Use on a PC → *Forget all PCs and make a new key* deletes the alias and
  the device list.

### 3.4 The desktop's identity

- **Key:** `KeyPairGenerator.getInstance("EC")` with `secp256r1` (SunEC). The certificate comes
  from `DerCert` with CN `VB Desk xxxx`.
- **Storage in M2:**
  - A PKCS12 file at `%APPDATA%\VB Desk\identity.p12`, protected by a 32-byte random password
    (sent as `b64u`).
  - On Windows, the password is kept sealed by DPAPI (`CryptProtectData`, CurrentUser scope,
    optional entropy `ASCII("vbdesk-identity-v1")`) in `identity.pw.dpapi`. The call goes through
    JNA's `Crypt32Util`, the only native helper needed. It is justified because DPAPI has no JDK
    API.
  - On a non-Windows development machine, `~/.config/vbdesk/identity.p12` and `identity.pw`,
    with the file at mode `0600` and the directory at `0700`.
- **Later:** the key itself MAY move to the Windows certificate store or be DPAPI-sealed whole.
  The fingerprint rules do not change.
- **Pinned phones:** `phones.json` (fp, name, last host, port), sealed with DPAPI the same way.

## 4. Transport

### 4.1 TLS

- **Versions:** TLS 1.3 is preferred and TLS 1.2 is the minimum. Android before 10 (API 29) has
  no TLS 1.3, and `minSdk` is 26. `SSLv3`, `TLSv1` and `TLSv1.1` MUST be disabled on both sides.
- **Suites:**
  - TLS 1.3: the platform's defaults (`TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384`,
    `TLS_CHACHA20_POLY1305_SHA256`).
  - TLS 1.2: only `TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256`,
    `TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384` and `TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256`.
- **Mutual auth:** the server calls `setNeedClientAuth(true)`. A client that sends no
  certificate fails the handshake.
- **Server trust manager:** an `X509ExtendedTrustManager` whose `checkClientTrusted` accepts a
  chain of exactly one certificate that has a P-256 EC key and passes `verify(itsOwnKey)`. It
  ignores the validity dates. It does **not** decide whether the client is authorised; §6 does
  that, per request, from the fingerprint. This is what lets an unknown PC finish the handshake
  so that it can pair.
- **Client trust manager:** also an `X509ExtendedTrustManager`. Once paired,
  `checkServerTrusted` MUST throw unless `SHA-256(chain[0].encoded)` equals the pinned phone fp.
  - It MUST be the *extended* kind. JSSE wraps a plain `X509TrustManager` and adds hostname
    checks, which fail here because there is no subjectAltName.
  - During pairing (§5) the client accepts any well-formed self-signed P-256 certificate and
    remembers its fp for the proof.
- **Resumption:** allowed. The session timeout is 10 minutes or less. When a device is revoked,
  the phone MUST call `SSLSession.invalidate()` on that device's sessions and close their sockets.
- **Application protocol:** HTTP/1.1 only (ALPN `http/1.1` MAY be offered). No HTTP/2, no
  WebSocket.

### 4.2 Network

- **Port** **39418/TCP**. It is fixed, with no fallback: the desktop remembers it. If the port
  is taken, the service shows "Port 39418 is in use" and stays off.
- **Bind** only to the IPv4 address of the active Wi-Fi network: the `ConnectivityManager`
  network with `TRANSPORT_WIFI`, and its `LinkProperties` IPv4 link address. Never `0.0.0.0`,
  never loopback, never the cellular or the hotspot/tethering interface. The server MUST NOT
  start when:
  - the active network is not Wi-Fi,
  - that address is not private (`10/8`, `172.16/12`, `192.168/16`), or
  - the phone is a hotspot.

  It stops when the Wi-Fi network it serves on is lost (losing another, as in a
  make-before-break switch, changes nothing) and rebinds when the address changes, dropping its
  connections. The hotspot and tethering state come from Android's sticky
  `WIFI_AP_STATE_CHANGED` and `TETHER_STATE_CHANGED` broadcasts.
  IPv6 (ULA) is reserved for a later version.
- **Peer allowlist** (`DeskMath.peerAllowed`): checked on `accept()`, *before* the TLS
  handshake. A refused peer gets its socket closed with no bytes sent. IPv4-mapped IPv6
  addresses are unwrapped first.
  - Allowed: `10/8`, `172.16/12`, `192.168/16`, and only inside the bound Wi-Fi address's own
    subnet (its `LinkAddress` prefix), so a hotspot's or a VPN's clients never get in.
  - Refused: everything else, including `169.254/16`, `100.64/10` (CGNAT), `127/8`, `0/8`,
    multicast, broadcast, and **every address of the phone's own** (any interface: Wi-Fi, VPN,
    hotspot, USB). Without that last rule, other apps on the phone could connect through the
    Wi-Fi address, or send from another of the phone's addresses.
- **Caps:**
  - 32 connections at once in total, and 24 per peer address, enough for a 12-tile wall plus
    thumbnails and the API.
  - 2 at once from certificates that are not paired.
  - Still in the TLS handshake: 8 at once in total and 2 per peer address, counted apart from
    the caps above, so strangers can't take paired PCs' places. The desktop opens at most 2 new
    connections at a time (TLS session resumption keeps that quick).
  - 300 new connections per minute per peer address.
  - 10 s to finish the whole handshake (a deadline, however slowly the bytes come), 30 s idle on
    a keep-alive connection, 30 s read timeout, at most 1000 requests per connection.
  - Over a cap, new sockets are closed after `accept()`.
  - 2 pictures (`/v1/thumb`) made at once; over that, `503 busy` with `Retry-After: 1`.
- **Foreground service:** `DeskService` runs while the server is on. Its notification says
  "VB Player is open to your PCs on Wi-Fi" and has a Stop button. WifiLock and the partial wake
  lock are held only while a paired PC has a connection open.

### 4.3 HTTP framing

- The request line plus headers can be at most 16 KiB, with at most 100 header lines and at most
  8 KiB per line, as in Bridge. Over that: close the connection.
- Methods are GET, HEAD and POST only. Anything else gets 405.
- The only request body in v1 is `POST /v1/pair`. Any other request that comes with a body
  (`Content-Length` other than 0, or `Transfer-Encoding`) is answered and the connection closed.
  - `Content-Length` is required (411 without it), and `Transfer-Encoding` gets 400.
  - At most 4 KiB (413 over that).
  - `Content-Type: application/json`.
- Every response has `Content-Length`. Responses are never chunked in v1.
- The path is matched exactly after percent-decoding, and case-sensitive. A trailing slash, `//`,
  `.` or `..` makes it 404.

## 5. Pairing

### 5.1 The one-time code

- **Alphabet:** Crockford base32, `0123456789ABCDEFGHJKMNPQRSTVWXYZ` (no I, L, O, U).
- **Code:** 10 characters from `SecureRandom`, about 50 bits. Shown as `XXXXX-XXXXX`.
- **Normalising** (`DeskMath.normalizeCode`, used by both sides): upper-case it, drop spaces and
  `-`, then map `O` to `0` and `I`/`L` to `1`. The result MUST be exactly 10 characters of the
  alphabet. The desktop refuses a bad code before sending it. The phone counts a malformed proof
  as a failed attempt.
- **Life:**
  - At most one code exists at a time.
  - It lives 3 minutes from when it is shown, or until the pairing dialog closes, whichever comes
    first.
  - It can be used for one success only.
  - 3 failed attempts in total, from any peer, kill it.
  - A dead code needs the user to tap *New code*.
- **What the phone shows** (Settings → Use on a PC → Pair a PC): `host:port` (for example
  `192.168.1.20:39418`), the code, a countdown, and the phone's fingerprint. A QR code holding
  `vbdesk://pair?h=<host>&p=<port>&c=<code>&fp=<hex phone fp>` is reserved for M8. With it the
  desktop would pin the phone before pairing.
- **Who can pair:** anyone holding the phone with VB Player open. Pairing gives **public** access
  only. The private area needs the PIN and a tap every time (§9.1), so pairing does not ask for
  the PIN. That also means pairing never has to tell a real PIN from a decoy one.

### 5.2 The exchange

The desktop opens TLS to `host:port`, presenting its certificate, and notes `phoneFp`, the fp of
the certificate the server sent. It then sends:

```
POST /v1/pair
Content-Type: application/json

{"v":1,"name":"VB Desk on DESKTOP-1","proof":"<b64u 32 bytes>"}
```

- `K = ASCII(normalized code)`
- `proof = HMAC(K, ASCII("vbdesk-pair-v1") || phoneFp || desktopFp)`, with both fps as raw
  32-byte values **as seen in this TLS session**.
- `name` is for display only. The phone strips control characters and cuts it to 64 characters.

The phone takes `desktopFp` from the client certificate of the same session and `phoneFp` from
its own certificate. Then:

1. With no live code, it answers `409 pair_closed`.
2. It recomputes the proof and compares the decoded 32 bytes in constant time
   (`MessageDigest.isEqual`; a decode failure is a mismatch).
   - On a mismatch: attempts + 1, then `403 pair_failed` with no further detail. At 3 attempts
     the code dies and the dialog says "Pairing stopped after 3 wrong tries".
3. On a match, the code is used up. The phone makes:
   - `deviceId = b64u(9 random bytes)`,
   - `midKey`, 32 random bytes (§7),
   - a device record `{id, name, fp, midKey, pairedAt, lastSeen}`.

   If `desktopFp` was already paired, the old record is replaced: new id, new `midKey`. The phone
   answers:

```
200 OK
{"v":1,
 "proof":"<b64u HMAC(K, ASCII(\"vbdesk-pair-v1-phone\") || phoneFp || desktopFp)>",
 "phone":{"name":"VB-7Q2K","fp":"<hex phoneFp>"},
 "device":{"id":"<deviceId>"}}
```

The desktop checks the phone's proof in constant time, and checks that `phone.fp` equals the
`phoneFp` it saw in TLS.

- **Only then** does it pin `phoneFp` and save the phone.
- If either check fails, it saves nothing and shows "This may not be your phone. Pair again
  standing next to it."

The two labels differ, so neither proof can be reflected as the other. The phone shows "Paired
with VB Desk on DESKTOP-1" with the desktop's fingerprint and an Undo button.

**Why a relaying machine in the middle fails:** each side computes over the fingerprints *it*
saw. A relay has to end TLS on both sides with its own key, so the phone sees a different
`desktopFp`, or the desktop sees a different `phoneFp`, and the proof does not match. A relay
that has the desktop's proof could try to brute-force the 50-bit code offline. It would have to
do that within the code's 3 minutes, and before the real desktop finishes; the dying code and
the user watching the dialog cover that.

**Test vector** (`DeskMathTest` MUST include it):

| | |
|---|---|
| code | `7Q2K9M4XHT` |
| phoneFp | `SHA-256(ASCII("phone"))` = `45569da57f4b7bf472d7a864ef4781451cae6383fee9fb0ae40c59aa1ce475b7` |
| desktopFp | `SHA-256(ASCII("desktop"))` = `68693d02ab4fbb2331b8cc39915322e48e61f06d4d1b31e7d19913202857bc8a` |
| desktop proof | `83mM3StyC0-uP9ywP4Pqx--s0XgUG0tXUbDFp27Pe98` |
| phone proof | `QRhYaH4Gcgz8Q9cVpyXU9lc5wjIdtocpFT58rq2GwZc` |

### 5.3 Rate limits

- `POST /v1/pair`: 5 per minute per peer address, and 20 per minute across all peers. Over that:
  `429 rate_limited` with `Retry-After`.
- Every other route from an unpaired certificate, other than `GET /v1/hello` (60 per minute per
  peer), gets `401 not_paired`. That too is rate limited at 60 per minute per peer.

### 5.4 Where pairings are kept

- **Phone:** `noBackupFilesDir/desk/devices.bin`, holding the JSON list of device records
  wrapped as `iv(12) || AES-256-GCM(ciphertext || tag)`. The key is in AndroidKeyStore under the
  alias `vb_desk_wrap`, made like `VaultKey.Keystore` (`pcvault/VaultKey.kt`), with its own alias.
  Settings (on/off, the CN suffix) go in the `desk` prefs (`desk.xml`). The backup rules already
  leave out every domain, and the existing `BackupRulesTest` MUST keep checking that.
- **Forget a PC** (in the phone's list): removes the record, closes that PC's sockets and
  invalidates its TLS sessions at once.
- **Desktop:** `phones.json`, sealed with DPAPI (§3.4). Forgetting a phone deletes it there.

## 6. Who may call what

On every request the server reads the client certificate's fp from the `SSLSession` and looks it
up in the paired list.

| Caller | Allowed in v1 |
|---|---|
| Not paired | `GET /v1/hello` (reduced form), `POST /v1/pair` |
| Paired | All M1 routes, **PUBLIC scope only** |

There is no other credential: no cookies, no tokens in URLs. `lastSeen` is updated at most once a
minute.

From M3 a paired PC can hold a private scope as well (§9.1). The scope is per device, kept in
memory on the phone and tied to the device id. It never flips the phone's own
`Privacy.unlocked`.

## 7. `mid`, the media id

`mid = b64u(HMAC(midKey, UTF-8(VideoRef.key)))`, cut to its **first 22 characters** (132 bits).

- `VideoRef.key` is `VideoRef.keyOf(name, size)`, which is `name.lowercase(Locale.ROOT) + "|" + size`.
- `midKey` belongs to one pairing, so two PCs get different, unlinkable mids for the same video,
  and pairing again changes them all.
- A mid follows a video's key, as the phone's own saved data does. Renaming a file therefore gives
  it a new mid.
- Syntax: exactly 22 characters of `[A-Za-z0-9_-]`. Anything else gets 404 `not_found`.
- **Test vector:** with `midKey` = bytes `00 01 02 … 1f` and key `holiday.mp4|1048576`, the mid
  is `Qn3bxyE-wyekfeUpTkrqRB`.

The server keeps a `mid → VideoRef` map per device for the public set (§8.3), rebuilt whenever it
builds a snapshot. The map holds only public videos in M1.

**Every route checks privacy again at request time with `Store.isPrivateNow(ref)`** (the
privateKeys check also covers renames and moves), and answers a private video exactly like an
unknown mid. That covers a video hidden after the last snapshot.

**A private mid is 404 `not_found`, never 403.** The bytes are the same as for a mid that never
existed: same status, headers (except `Date`) and body.

## 8. Endpoints

### 8.1 Rules for every response

- `Cache-Control: no-store`, on every response including errors and media.
- `X-Content-Type-Options: nosniff`.
- `Content-Length`, always.
- There is no `Server` header, no `Set-Cookie`, no `Content-Disposition`, and no file names in any
  header.
- JSON is `Content-Type: application/json; charset=utf-8`, UTF-8 without a BOM. Keys are in
  camelCase. Both sides MUST ignore fields they do not know. A field left out means its default
  (`false`, `0`, `""` or `[]`).

**Versioning:**

- The path prefix is `/v1`. `hello.api` is `1`.
- Inside v1, changes only add things: new fields, new routes, new `features` values.
- Removing or changing the meaning of a field means `/v2`. The phone then serves both for at least
  one release.
- The desktop MUST check that `api == 1` (or that `apis` includes it in the future), and MUST say
  "Update VB Player on your phone" when a `feature` it needs is missing.

### 8.2 Errors

```
{"error":{"code":"not_found","message":"Not found"}}
```

`message` is a fixed English string for each code. It MUST NOT contain names, paths, mids, keys or
counts.

| Status | `code` | When |
|---|---|---|
| 400 | `bad_request` | Malformed query, JSON or header |
| 401 | `not_paired` | The certificate is not in the paired list |
| 403 | `pair_failed` | Wrong pairing proof |
| 404 | `not_found` | Unknown route, unknown **or private** mid, `area` not served |
| 405 | `method_not_allowed` | With `Allow:` |
| 409 | `pair_closed` | No live pairing code |
| 411 / 413 | `length_required` / `too_large` | Request body rules (§4.3) |
| 416 | *(no body)* | `Content-Range: bytes */<size>`, `Content-Length: 0` |
| 422 | `no_frame` | A **public** video whose frame cannot be decoded |
| 429 | `rate_limited` | With `Retry-After: <seconds>` |
| 503 | `busy` | The store is not loaded yet, or a cap was reached. With `Retry-After` |

### 8.3 `GET /v1/hello`

Paired:

```json
{"api":1,
 "app":"VB Player","appVersion":"4.16.1",
 "phone":{"name":"VB-7Q2K","fp":"<hex>"},
 "paired":true,
 "device":{"id":"<deviceId>","name":"VB Desk on DESKTOP-1"},
 "features":["library","media","thumb"],
 "limits":{"maxConnections":24},
 "time":1765800000000}
```

Not paired: only `{"api":1,"phone":{"name":…,"fp":…},"paired":false,"features":[]}`.

`hello` never says whether a PIN or a decoy PIN is set, whether anything private exists, or how
many videos there are.

### 8.4 `GET /v1/library?area=public`

- `area` is required.
  - In M1 only `public` is served. `area=private` (and any other value) gets 404 `not_found`.
  - From M3, `area=private` without a private scope gets the **same** 404. With a REAL or a DECOY
    scope it gets the same shape as below. Under DECOY the arrays are empty, as they are for a
    real but empty private area.
- `If-None-Match: "<rev>"` MUST be honoured: `304` with `ETag`, and no body.
- The public view is kept, and built again only when saved data, the media library or the hidden
  folders change (or after 30 s), one build at a time: a 304 or a repeat poll costs the phone
  nothing. Who's private is read once per build (`Store.privateIndex()`).

```json
{"area":"public",
 "rev":"XVNLLxDcxLhlA0_aJB7rm9",
 "generated":1765800000000,
 "videos":[
  {"mid":"Qn3bxyE-wyekfeUpTkrqRB",
   "name":"holiday.mp4","durationMs":93000,"width":1920,"height":1080,
   "size":1048576,"modified":1765000000000,"folder":"Camera",
   "fav":false,"pos":0,"views":2,"last":1765700000000,"speed":0,"tags":["beach"],
   "look":{"shape":"","turn":0,"mirror":false},
   "clips":[{"id":"a1b2c3d4","start":1000,"end":5000,"repeat":1,"rating":3,"on":true,
             "created":1765100000000,"name":"Jump","tags":["funny"],
             "zoom":{"s":1.5,"x":0.5,"y":0.4}}],
   "marks":[12000,48000],
   "removals":[[0,2000]]}
 ],
 "playlists":[{"id":"9f8e7d6c","name":"Summer","created":1765000000000,"updated":1765100000000,
               "videos":["Qn3bxyE-wyekfeUpTkrqRB"]}],
 "edits":[{"id":"1a2b3c4d","name":"Best bits","loop":true,"created":…,"updated":…,
           "fade":300,"blend":false,
           "layers":{"title":"…","music":"","volume":1.0,"captions":[[0,2000,"Hi"]]},
           "parts":[{"mid":"Qn3bxyE-wyekfeUpTkrqRB","start":1000,"end":5000,
                     "speed":1.0,"vol":1.0,"zoom":null}]}]}
```

**Field shapes** are those of `Store.Codec` (`Store.kt`, `Codec.encode` / `clipsJson` /
`videosJson`), with one change: every `VideoRef` (Codec's `putRef`, which holds the `uri`) is
replaced by a **`mid`**.

- `uri`, `mediaId`, `vaultFolder`, `log`, `subs`/`subsShift` and `sound` are never sent. Paths
  and URIs never leave the phone.
- `name`, `durationMs`, `width`, `height`, `size`, `modified` and `folder` come from `VideoRef`.
  `marks` comes from `Store.marks(key)`, `clips` from `Store.clips(key)`, and `removals` from
  `Store.removals(key)` as `[first, last]` pairs.
- `speed`, `vol` and `volume` are JSON floats.
- A part with `clipCaptions` carries `ClipCaptionCodec.FIELD` exactly as Codec writes it.
- A playlist entry or edit part whose video is not in `videos` (deleted, or not on the phone)
  keeps its mid. The desktop shows it as missing.

**What counts as public** (`DeskSnapshot.build`): the snapshot is taken on the main Handler, and
the JSON is encoded off that thread.

1. Candidates are `MediaRepo.loadOrNull(context)`, plus local refs in `Store.all(false)`. Remote
   refs (`VideoRef.isRemote`: PC and share links) are left out in v1. When the media library
   can't be read (`null`, not an empty list), there's no new snapshot: `503 busy`, and each PC's
   last one stays, so its media ids keep working.
2. A video is dropped when **any** of these hold:
   - `Store.isPrivate(key)`
   - `Store.isPrivateNow(ref)`
   - `Store.isPrivateUri(uri)`
   - its lower-case name is in `Store.privateNames()`
   - `Store.inBin(key)`
   - its folder is one left out of the library (🙈 `Prefs.hiddenFolders`), as the phone's own
     library leaves it out
   - its file is under `VideoFiles.privateDir`, `Vault.dir` or `VideoFiles.fromAppsDir`

   Hidden-in-place videos are in `privateKeys`, so they always fall here. Dropping by name only
   is deliberately cautious: a public copy that shares a private video's name is hidden too, as
   on the PC lists.
3. Edits are `Store.edits(private = false)`, minus any edit where some part's video fails step 2
   (not only `Store.isPrivateEdit`).
4. Playlists are `Store.playlists(private = false)`, minus any where `Store.isPrivatePlaylist`
   holds. Videos dropped in step 2 are taken out of the remaining playlists.
5. The global `Privacy.decoy` and `Privacy.unlocked` are **not** read for the public snapshot.
   The answer is the same whether the phone is locked, open, or open with the decoy PIN.
   `DeskSnapshotTest` checks all three.

**`rev`** is opaque, at most 32 characters, and clients compare it only for equality. In M1 it is
`b64u(HMAC(midKey, ASCII("vbdesk-rev-v1") || UTF-8(videos, playlists and edits JSON as sent)))`
cut to 22 characters. It therefore changes only when the public view changes, and a private-only
change can never move it.

**Size cap:** a body over 32 MiB is not sent: `503 busy`. `DeskMath.maxLibraryBytes`.

### 8.5 `GET | HEAD /v1/media/{mid}`

The file's bytes, exactly as `Bridge` serves them today, through `HttpCore`.

- **Source:** `FdSource` over `ContentResolver.openFileDescriptor(uri, "r")` (or the file, for
  file URIs), using positional reads.
- **No `Range` header:** `200`, the whole file, `Content-Length: <size>`.
- **`Range` header:** `BridgeMath.range(header, size)` decides. Only the first range of a comma
  list is used. `bytes=a-b`, `bytes=a-` and `bytes=-n` (suffix) are supported, with `b` clamped
  to `size-1`.
  - Satisfiable: `206 Partial Content`, `Content-Range: bytes a-b/size`,
    `Content-Length: b-a+1`. `bytes=0-` on a whole file is still a 206.
  - Unsatisfiable (`null`: `a ≥ size`, `b < a`, `bytes=-0`, malformed, or any Range on a
    0-byte file): `416`, `Content-Range: bytes */size`, `Content-Length: 0`.
  - A 0-byte file without Range: `200` with `Content-Length: 0`.
- **Headers:** `Accept-Ranges: bytes`, and `Content-Type: BridgeMath.type(name)`
  (`application/octet-stream` for unknown extensions). `If-Range`, `ETag` and `Last-Modified` are
  not used. The size is part of the key, so a changed file has a new mid.
- **HEAD:** the same status and headers, with no body.
- **A file that gets shorter while streaming:** close the connection. Never pad.
- `Store.isPrivateNow` is checked again **at open**. The stream is also cut when the video turns
  private while it plays: `Store.addListener` makes the server check its open streams again.

### 8.6 `GET /v1/thumb/{mid}?atMs=<ms>&w=<px>`

- `atMs` is optional. Without it, or at `-1`, the server picks the poster frame, the same choice
  `ThumbLoader` makes. Otherwise it is clamped to `0..durationMs`.
- `w` is optional: the width, 64 to 640 (default 320). The height keeps the video's aspect.
- The frame is the **raw** frame, without `Look` and without zoom; the desktop applies those, as it
  does in playback. It comes from MediaStore's thumbnail or `Frames.exact(context, uri, atMs)`.
- `200`, `Content-Type: image/jpeg`, quality 80, at most 256 KiB.
- Unknown or private mid: 404 `not_found`, identical to §7. A public video with no decodable frame
  gets `422 no_frame`.
- The phone MAY keep public thumbnails in an in-memory LRU cache. Private ones (M3) are kept in
  memory only, in `DeskThumbs`, and dropped on lock.

## 9. Routes kept for later milestones

None of these exist in M1. An M1 phone answers each with 404 `not_found` (the paths are not
routed), and `features` does not list them.

### 9.1 `POST /v1/unlock` (M3, feature `private`)

1. The body is `{"pin":"<4-8 digits>"}`. The desktop never stores the PIN and clears its char
   array after sending.
2. The phone runs `Privacy.classify(pin)`, a new function with no side effects that returns
   REAL, DECOY or WRONG. It shares the attempt counter, the backoff and the break-in log with the
   phone's own lock screen, so a PC adds no attempts to the phone's budget. `Privacy.check` and
   `checkDecoy` are the building blocks, and `Privacy.open` is **not** called.
3. WRONG: `403 wrong_pin` after the backoff.
4. REAL or DECOY: the phone shows the **same** confirming prompt, a heads-up notification
   "Open the private area on VB Desk on DESKTOP-1?" with Allow and Deny, open for 60 s. The
   request waits for it, for up to 65 s.
   - Allow: `200 {"scope":"private","until":<hard cap ms>}`. From then on, the device's
     `area=private` requests and private mids work. DECOY makes the views empty.
   - Deny or timeout: `403 not_confirmed`.

   REAL and DECOY MUST NOT differ in status, prompt text, timing class or response shape.
5. The scope ends:
   - after `Prefs.lockAfterMs` idle (at least 1 minute on the desktop) and always after 2 hours,
   - on `POST /v1/lock`,
   - when the desktop reports that Windows locked or went to sleep,
   - on Wi-Fi loss,
   - and whenever the phone runs `Privacy.lock()`. `Privacy.lockHook` is chained, so a manual
     lock, QuickLock or the NavBar lock all end it.

   When it ends, private streams are cut and `/changes` carries `locked:true`. Phone screen-off
   ends it only if a setting (off by default) says so.
6. The private scope uses the Store `Viewer(private, decoy)` overloads, never the global
   `Privacy.decoy` or `Privacy.unlocked`. **Hidden-in-place private videos stream through
   `/media` like vault files** (decision 4), and their mids are computed the same way.

### 9.2 The others

- **`POST /v1/lock`** (M3): ends the device's private scope. 204.
- **`GET /v1/changes?since=<rev>`** (M3): a long poll of 30 s or less that returns
  `{"rev":…,"locked":bool}`. A rev moved only by private changes is hidden from sessions that are
  not REAL.
- **`POST /v1/ops`** (M4): a batch `{"baseRev":…,"ops":[…]}` for clips, marks, removals and
  playlists, applied through Store APIs. `409 conflict` when `baseRev` is stale. Edits arrive
  through `trySaveEdit` (M5), and `SaveEditResult.Rejected` reasons come back.
- **`/v1/jobs`** (M6): renders on the phone, through an adapter over `Exports.start`,
  `startFile`, `startGrid` and `addListener`. A private job is cancelled when its scope ends.
  Public results can be downloaded as MP4, and private ones only as sealed `.vbv`.
- **`POST /v1/filekey`** (M7): `HKDF(K, fileId, "vbv1 file")`, only for a REAL scope and only if
  the PC-vault key exists, so K never leaves the phone.
- **`/v1/catalog`** (M8): Found scenes and Taste ops.

## 10. Logging

- **Phone:** in release builds the desk server writes **no per-request log**. Debug builds MAY
  log `method`, the route **template** (`/v1/media/:mid`), status, byte count, duration, the
  peer's address and the device's fp cut to 8 hex characters.
  - Never in any log: names, URIs or paths, folders, mids, `VideoRef.key`, PINs, codes, proofs,
    `midKey`, full fingerprints, request bodies or query strings.
  - Exceptions are logged by class name only.
- **Phone's break-in log:** a wrong PIN from a PC (M3) is recorded as from "a PC" with the
  device name, as phone attempts are.
- **Desktop:**
  - The same rules apply to its own log file.
  - libVLC runs with logging off (`--quiet`, no file log), no media library, and no recent list,
    because libVLC logs URLs.
  - `LoopbackProxy` URLs (`http://127.0.0.1:<port>/<128-bit run token>/<mid>`) appear only in
    memory.
  - Private names and thumbnails never reach disk, Windows Recent, jump lists, window titles of
    capturable windows, or crash dumps written by the app.

## 11. Threat model

**Assets, most sensitive first:**

1. Private videos and their names, thumbnails, clips, edits and playlists.
2. That a private area exists at all, and whether the decoy PIN is in use.
3. Public videos and metadata.
4. The keys: the phone identity, `midKey`s, the PC-vault K.

| Adversary | What stops them |
|---|---|
| A device elsewhere on the internet | The server is bound to a private Wi-Fi address only, and the peer allowlist refuses public and CGNAT addresses before TLS. There is no UPnP, no relay, no cloud. |
| Another device on the same Wi-Fi | Mutual TLS. Without a paired certificate it gets `hello` (phone name and fp only) and `pair`. A code needs physical sight of the phone, has about 50 bits, 3 tries and 3 minutes. Rate limits. |
| A machine in the middle on the LAN (ARP or DHCP spoofing) | Pinned fingerprints both ways. The pairing proofs bind both TLS fingerprints, so a relay fails (§5.2). |
| A paired PC that should see only public things (M1, or M3 while locked) | Private mids are byte-for-byte the same 404 as unknown ones. The public snapshot and its `rev` never depend on private data. Privacy is checked again at request time. |
| Someone at the PC who knows only the decoy PIN | DECOY scope: the same prompt, the same statuses, empty views shaped like real ones, a rev that never moves for private changes. |
| Someone at the PC with the real PIN but without the phone | The confirming tap on the phone is required (decision 3). |
| Another app on the phone | No loopback or self-address peers. A client certificate is required. Bridge stays loopback-only with its own token, unchanged. |
| Google cloud backup | Every domain is left out (decision 2). Desk files live in `noBackupFilesDir`, and Keystore-wrapped keys would be useless restored elsewhere. |
| Someone who later takes the PC's disk | Nothing private is written: the mirror, names and thumbnails stay in RAM. The identity and pinned phones are DPAPI-sealed. Sealed `.vbv` renders only (M7). |
| Screen capture or screen sharing on the PC | Private windows use `WDA_EXCLUDEFROMCAPTURE` (M3). |
| A LAN observer watching traffic | Sees only that TLS traffic flows between two LAN hosts, and how much. Content, names and mids are encrypted. |

**Not covered (stated plainly):**

- A compromised phone OS.
- Malware running as the Windows user while a private scope is open: it can read process memory.
- RAM forensics.
- Windows pagefile and hiberfile: use BitLocker.
- Traffic sizes and timing showing that *something* is being watched.
- A user who reads the code aloud to someone on another network.

## 12. What each milestone promises

- **M1 (phone only):**
  - The server is off by default, is opt-in, and shows a notification with Stop.
  - Wi-Fi-only binding, the private-peer allowlist and connection caps.
  - Mutual TLS with the identities in §3, and pairing as in §5.
  - The read-only **public** API: `hello`, `pair`, `library?area=public`, `media`, `thumb`.
  - **No private byte, name, count or timing signal is served**: every private mid and
    `area=private` is 404. Bridge behaves as before.
  - Tests: `DeskMathTest` (allowlist, mid and proof vectors, a relayed proof rejected,
    constant-time compare used), `DerCertTest`, `HttpCoreTest` (with NetTest still passing),
    `DeskSnapshotTest` (no private key, edit or playlist leaks, hidden-in-place videos and decoy
    state included), and `BackupRulesTest` still passing.
- **M2 (desktop skeleton):**
  - Pairing and pinning, with the identity stored as §3.4 describes.
  - `PhoneClient` over pinned TLS, and `LoopbackProxy` with a per-run token, so libVLC only ever
    sees `127.0.0.1` URLs.
  - The Videos grid, the player, and a wall of 1 to 12 tiles over public clips.
  - Nothing private exists yet. Any public cache on disk is optional and off by default.
- **M3 (private area):**
  - `/unlock` (PIN plus tap), `/lock`, `/changes`, REAL and DECOY scopes through Store `Viewer`
    overloads (tests prove the phone's own behaviour is unchanged).
  - Hidden-in-place streaming, rev suppression, and the lockHook chain.
  - A memory-only mirror on the desktop, capture exclusion and the Windows lock hook.
  - DECOY parity tests.
- **M4 to M8:** writes through `/ops` with baseRev, phone renders through `/jobs`, PC renders with
  sealed `.vbv` through `/filekey`, and `/catalog`. Each keeps every rule above, and private
  writes are allowed only in a REAL scope.
