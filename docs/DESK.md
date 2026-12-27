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
3. Opening the private area from a PC or a TV needs **the PIN typed on that device and a
   confirming tap on the phone** (§8.8). Neither one is enough without the other.
4. Private videos **hidden in place** (still in shared storage, not moved into the vault) stream
   like vault videos once the private area is open. Until then they are as absent as any other
   private video.

These rules hold in every milestone:

- Private content never leaves the home LAN. The phone enforces the LAN part (§4.2: private
  Wi-Fi addresses in the bound subnet only, never routed, never a hotspot). It cannot tell the
  owner's own Wi-Fi from a hotel's without location access, so it promises no more than that:
  Settings says it works on any Wi-Fi the phone and the device share.
- It is never written to the PC's or the TV's disk, and never shows up in URLs, window titles,
  notifications on the client, logs or crash dumps.
- The decoy PIN looks identical to the real one from the device (the same prompt, statuses,
  timing class and shapes), and shows the same empty private views as it does on the phone.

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
- **The store window (ROADMAP-5 §1.6.3):** a night job or a transfer the owner started may run
  the same server in `Mode.STORE_ONLY` (§8.7) while Desktop access is off, through one
  `DeskServerHolder`, so there is only ever one server and one port. While Desktop access is off,
  a store window's or transfer's own server stops at once when its Wi-Fi is lost or the phone
  becomes a hotspot or tethered.

### 4.3 HTTP framing

- The request line plus headers can be at most 16 KiB, with at most 100 header lines and at most
  8 KiB per line, as in Bridge. Over that: close the connection.
- Methods are GET, HEAD and POST only. Anything else gets 405.
- The server's own routes with a body are `POST /v1/pair`, `POST /v1/unlock` and
  `POST /v1/lock` (M3; `/lock`'s may be empty): at most 4 KiB, `Content-Type: application/json`.
- The routes after M3 (§8.15 on, `desk/DeskRoutes.kt`) each declare a `bodyCap`; a route takes a
  body only if it is over 0. For every request (ROADMAP-5 §1.1):
  - `Transfer-Encoding` gets 400, and a body on GET or HEAD gets 400.
  - Any other method needs `Content-Length` (411 without it, 400 when it isn't a number).
  - Over the route's cap: 413 and the connection closed, unless the route answers otherwise from
    the headers alone (no body byte is read first).
  - A body the route leaves unread closes the connection after its answer, so it is never taken
    for the next request.
  - A route with a cap over 4 KiB reads its body as a stream, never into one array (`/ops` 256 KiB,
    `/put` 8 MiB; ROADMAP-5 says why). `DeskCall.readBody` is for bodies of 4 KiB at most.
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
  only. The private area needs the PIN and a tap every time (§8.8), so pairing does not ask for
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

From M3 a paired PC or TV can also hold a private scope, REAL or DECOY (§8.7). With REAL it may
read `library?area=private` and private mids. With DECOY it reads the empty private view. The
scope is per device, kept in memory on the phone and tied to the fp and the device id. It never
flips the phone's own `Privacy.unlocked` or `Privacy.decoy`.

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
builds a snapshot. The map holds only public videos in M1. From M3 a device with a REAL scope
also has a private map, kept for that scope's epoch only (§8.10.2).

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
counts. The M3 ones are `wrong_pin` "Wrong PIN", `not_confirmed` "Not confirmed" and
`unlock_pending` "Already waiting".

| Status | `code` | When |
|---|---|---|
| 400 | `bad_request` | Malformed query, JSON or header |
| 401 | `not_paired` | The certificate is not in the paired list |
| 403 | `pair_failed` | Wrong pairing proof |
| 403 | `wrong_pin` | `/unlock` with a PIN that is neither the real nor the decoy one (M3) |
| 403 | `not_confirmed` | `/unlock` denied on the phone, not answered in 60 s, or cancelled (M3) |
| 404 | `not_found` | Unknown route, unknown **or private** mid, `area` not served |
| 405 | `method_not_allowed` | With `Allow:` |
| 409 | `pair_closed` | No live pairing code |
| 409 | `unlock_pending` | `/unlock` while the device's earlier one still waits for the tap (M3) |
| 411 / 413 | `length_required` / `too_large` | Request body rules (§4.3) |
| 416 | *(no body)* | `Content-Range: bytes */<size>`, `Content-Length: 0` |
| 422 | `no_frame` | A **public** video whose frame cannot be decoded |
| 204 | *(no body)* | `POST /v1/lock`, always (M3) |
| 429 | `rate_limited` | With `Retry-After: <seconds>` |
| 503 | `busy` | The store is not loaded yet, or a cap was reached. With `Retry-After` |
| 409 | `conflict` | "Changed on the phone": `/ops` when an op's `expect` no longer holds; `/stored` hash mismatch; `/put` reader gone (§8.15 to §8.18) |
| 422 | `op_failed` | "Not applied": an `/ops` op check failed (§8.15) |
| 409 | `no_vault_key` | "No vault key": `/filekey` under REAL or DECOY when the phone has no `K` (§9) |
| 409 | `not_store` | "Not the store PC": a `backup/*` or `offload/*` route from a paired PC that isn't the store PC |
| 507 | `phone_full` | "Not enough space": a restore or bring-back that wouldn't fit on the phone |
| 500 | `internal` | "Not all made": an `/ops` batch where a setter failed after some ops were made (§8.15) |

Every `code` has exactly one message (`DeskServer.MESSAGES`, through `DeskCall.error`); `internal`
is still built by `DeskOps` itself and belongs in that table.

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

`hello` never says whether a PIN or a decoy PIN is set, whether anything private exists, whether
a scope is open, or how many videos there are. An M3 phone sends
`"features":["library","media","thumb","changes","private"]` to every paired device, whatever its
PIN state.

After M3, `features` is that list plus each registered route's feature (`DeskRoutes.all`), once
each, in registry order, the same for every paired device whatever its PIN state, scope or role.
With ROADMAP-5 waves 1 to 3 and VB Player 4.27.0 it is
`["library","media","thumb","changes","private","ops","events","put","sealed","remote","backup","jobs","filekey","ask","ops2"]`
(`ops2` is not a route: §8.15 says what it adds to `ops`). A client MUST
check for a feature before using its routes, and say "Update VB Player on your phone" when it is
missing.

### 8.4 `GET /v1/library?area=public`

- `area` is required.
  - In M1 only `public` is served. `area=private` (and any other value) gets 404 `not_found`.
  - From M3, `area=private` without a private scope gets the **same** 404. With a REAL or a DECOY
    scope it gets §8.10.1's shape. Under DECOY the arrays are empty, as they are for a real but
    empty private area.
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
- `stored` is `true` on a video whose file is kept only on the store PC (docs/ROADMAP-5.md §13.5),
  and absent on every other video. The phone still has its clips, edits and picture; `/v1/media` for
  it is passed on from the store PC, and answers 404 while that PC can't be asked. Its `/v1/thumb`
  without `atMs` is the picture kept before the file went; with `atMs` it's `422 no_frame`.
- `storeId` (hex) is the id of that file in the store. Only the store PC gets it, only on a `stored`
  video; the same holds in the private area's answer (§8.10.1). The `rev` a PC gets covers both.
- `speed`, `vol` and `volume` are JSON floats.
- A part with `clipCaptions` carries `ClipCaptionCodec.FIELD` exactly as Codec writes it.
- A playlist entry or edit part whose video is not in `videos` (deleted, or not on the phone)
  keeps its mid. The desktop shows it as missing.

**What counts as public** (`DeskSnapshot.build`): the snapshot is taken on the main Handler, and
the JSON is encoded off that thread.

1. Candidates are `MediaRepo.loadOrNull(context)`, plus local refs in `Store.all(false)`. Remote
   refs (`VideoRef.isRemote`: PC and share links) are left out in v1. Stored ones
   (`VideoRef.isStored`) are in, from their records. When the media library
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

### 8.7 Private scopes on the phone (`desk/DeskScopes.kt`)

§8.7 to §8.14 are the exact M3 contract for the private area. They replace what §9 used to sketch. Feature name:
`private`. A phone without it answers every route below with 404 `not_found`, and the client
says "Update VB Player on your phone".

"Device" below means a paired PC or a paired TV. Both are clients of the same server and get
exactly the same answers. The phone tells them apart only for display (§8.12.5).

A new class, pure Kotlin with an injected `clock: () -> Long` and no `Context`, so plain JVM
tests can drive it. `DeskService` owns one instance and passes it to `DeskServer`. The clock MUST
never jump: the service gives it `SystemClock.elapsedRealtime()` (which counts deep sleep), since
idle, the cap and the 60 s wait are durations, and a wall clock set back an hour would keep a scope
open an hour longer. Wall time is used only for what the device is told (`until`, `generated`,
`time`) and for the break-in log.

**Memory only.** It is never written to disk, prefs, a log or a notification extra. A process
restart means every device is back to NONE.

**Keyed by** the paired fingerprint (`Device.fp`, lower-case hex). The record also holds the
device id it was opened for. A request is in scope only when both its fp and the current device
id match, so a device paired again (new id, §5.2) never inherits a scope.

```kotlin
enum class ScopeState { NONE, PENDING, REAL, DECOY }

class Scope(
    val state: ScopeState,
    val deviceId: String,
    val epoch: Long,          // a new random 63-bit number each time a scope starts or ends
    val startedAt: Long,      // when Allow was tapped (REAL/DECOY); when the request came (PENDING)
    val lastUsed: Long,
)
```

PENDING also keeps, privately, the classified kind (REAL or DECOY), a 16-byte random `token`
(for the notification) and the request's deadline. Nothing outside `DeskScopes` and its tests
can read the kind of a PENDING scope.

**API** (all `@Synchronized`; listeners are told after the lock is released):

| Function | Does |
|---|---|
| `state(fp, deviceId): ScopeState` | Applies expiry first (below), then answers. |
| `begin(fp, deviceId, kind): Pending?` | NONE, REAL or DECOY → PENDING (an open scope ends first, reason `REPLACED`). Returns null when that fp is already PENDING. |
| `confirm(token): Boolean` | PENDING → REAL or DECOY, as classified. False when the token is unknown or its 60 s window has passed. |
| `deny(token)` | PENDING → NONE. |
| `touch(fp)` | `lastUsed = now`, only when REAL or DECOY. |
| `touch(fp, background)` | `touch(fp)` unless `background` (a request with `X-VB-Bg: 1`, below). |
| `end(fp, why)` / `endAll(why)` | → NONE. |
| `listeners: (fp, epoch, why) -> Unit` | Told on every end. The server cuts streams and wakes `/changes` waiters. Its `epoch` is the new one. |
| `endedListeners: (fp, endedEpoch, why) -> Unit` | Told on every end with the epoch that **ended**, so routes drop only what was bound to it. |
| `epochOf(fp, deviceId)`, `isOpen(fp, epoch)`, `isReal(fp, epoch)` | The current epoch; whether that epoch is still open (REAL or DECOY), or REAL. |
| `ScopeBound<K, V>` | Data kept per epoch: dropped when its epoch ends, and never stored for an epoch already closed. |

**Expiry**, checked on every `state` call and by a sweep every 15 s on the server's scheduler:

- **Idle:** `now - lastUsed >= idleMs`, where `idleMs = max(Prefs.lockAfterMs, 60_000)`. The phone's
  ⚙ Lock timer choices are 0, 1, 5 and 15 minutes, so the device gets 1, 1, 5 or 15 minutes.
  A TV uses the same rule, so its default is also 1 minute. `idleMs` is read when the scope
  starts and kept for that scope.
- **Hard cap:** `now - startedAt >= 2 h` (`DeskMath.SCOPE_CAP_MS = 7_200_000`), however busy
  the device is.
- **PENDING:** 60 s after `begin` (`DeskMath.CONFIRM_MS = 60_000`), → NONE as if denied.

**What counts as use** (`touch`): a `200` or `304` for `library?area=private`, each private
`/media` or `/thumb` served, and a private `/ops` batch (§8.15). While a private stream runs,
`touch` is called at most every 10 s. `/changes`, `/events`, `/hello`, public routes and `/lock`
never touch.

**Background requests never touch** (ROADMAP-5 §1.9). A request with the header `X-VB-Bg: 1`
(exactly `1`, `DeskScopes.BG_HEADER`) is work the owner isn't watching: private indexing, a
private render, a filmstrip read ahead, a library read again because `/changes` said so. It is
served as usual but never counts as use, so background work can't keep a scope open; the scope
still ends at `idleMs` unless the owner is really using the device. Clients send it on every such
request and never on the owner's own (VB Desk's `PrivateClient` with `background = true`, VB TV's
`refreshPrivate(background = true)`, §8.13).

**The store window** (`DeskServer.Mode.STORE_ONLY`, ROADMAP-5 §1.6.3): a server the phone runs for
a night job or a transfer while Desktop access is off serves only `hello` and the routes marked
`storeOnly` (`events`, `put`, `sealed`, `stored`, `verify`, and later `backup/*` and `offload/*`),
and only to the store PC. Every other device gets exactly the answers of an unpaired stranger
(unpaired `hello`, `401 not_paired`, the same rate limits); the store PC gets `404 not_found` for
everything else. Switching to it ends every scope, drops every other connection and clears the
caches. Desktop access turned on during a window takes over the same server and socket in
`Mode.FULL`.

**End reasons** (`why`, internal only; the device just sees `locked:true`): `IDLE`, `CAP`,
`CLIENT` (`POST /v1/lock`), `PHONE_LOCK`, `SCREEN_OFF`, `PIN_CHANGED`, `UNPAIRED`, `STOPPED`,
`REPLACED`. They are never logged in release builds.

**Every way a scope ends:**

| Event | Hooked where |
|---|---|
| Idle, cap, pending timeout | `DeskScopes` itself |
| `POST /v1/lock` (any reason, §8.9) | `DeskServer` |
| A new `POST /v1/unlock` from the same device | `begin` (`REPLACED`) |
| `Privacy.lock(LockCause.MANUAL)`: NavBar lock, PrivateActivity's "Lock now" and menu lock, QuickLock (flip, shake, panic) | `Privacy.lockHooks` (§8.12.3) → `endAll(PHONE_LOCK)` |
| `Privacy.lock(LockCause.SCREEN_OFF)` (`VBApp.screenOff`) | Only when the new setting `Prefs.deskLockOnScreenOff` is on. It is **off by default** (owner decision; `docs/DESK-PLAN.md` §6, question 2). |
| `Privacy.lock(LockCause.AUTO)`: `Guard.stop`, the lock timer in `Privacy.unlocked`, Settings' backup unlock | Never. The phone leaving its own private screens is not the device's business. |
| `Privacy.setPin`, `setDecoyPin`, `clearDecoy` | `lockHooks` with `LockCause.PIN_CHANGED` → `endAll(PIN_CHANGED)`. The phone's own state does not change. |
| Forget a device, or pair the same fp again | `DeskPairing.forgetListeners` (already fired by `forget`; `tryPair` MUST fire it too when it replaces a record) → `end(fp, UNPAIRED)` |
| `DeskServer.stop()`: Stop button, Wi-Fi lost, address changed (rebind), hotspot on, service destroyed | `endAll(STOPPED)` before sockets close |
| The phone's `DeskService` notification action **Lock** (shown while any scope is REAL or DECOY) | `endAll(PHONE_LOCK)` |

**When a scope ends**, in this order:

1. The state becomes NONE and the epoch changes.
2. The device's private snapshot, private mid map and `DeskThumbs` entries are dropped.
3. Every private stream of that device stops at its next chunk: the stream's check compares the
   epoch it started under. The server then closes that connection, never pads.
4. Every waiting `/changes` of that device answers at once with `locked:true`.
5. A PENDING request's notification is removed, and its waiting `/unlock` answers `403 not_confirmed`.

**The phone's own lock is never touched.** Nothing in `desk/` reads or writes `Privacy.unlocked`
or `Privacy.decoy`, and nothing calls `Privacy.open`, `unlock` or `lock`.

**The phone's notification while a scope is open.** `DeskService`'s notification gets a second
line "🔒 Private area open on PC VB Desk on DESKTOP-1" (or "on 2 devices") and a **Lock** action.
The line is the same for REAL and DECOY. The notification's lock-screen version
(`VISIBILITY_PRIVATE` with a public version) stays "VB Player is open to your PCs on Wi-Fi".

### 8.8 `POST /v1/unlock`

```
POST /v1/unlock
Content-Type: application/json
Content-Length: 22

{"v":1,"pin":"123456"}
```

- `pin` is 4 to 8 ASCII digits. The client builds the body bytes straight from its `CharArray`,
  then zeroes the array and the body buffer once the request is written. It never keeps, logs
  or caches the PIN.
- Body rules are those of §4.3 (`Content-Length` required, at most 4 KiB, JSON).

**The phone, step by step.** These run in this order. Steps 1 to 4 never look at the PIN.

1. Not paired: `401 not_paired` (§5.3). Wrong method: `405`, `Allow: POST`.
2. Read the whole body. Over 4 KiB: `413 too_large`. No `Content-Length`: `411`.
3. Store not loaded yet (`!Prefs.ready`): `503 busy`, `Retry-After: 5`.
4. **Limits**, all answered `429 rate_limited` with `Retry-After: <s>`:
   - 5 requests per minute per device and 10 per minute over all devices (`DeskMath.Window`).
   - The shared PIN backoff (§8.12.2): when `PinAttempts.waitMs(now) > 0`,
     `Retry-After = ceil(waitMs / 1000)`. This check and steps 6 to 8 run under one lock over
     every device, so tries sent at once are looked at one by one: the first wrong one is counted
     before the next one is checked against the backoff. (The lock is let go before step 8's
     one-second wait and before step 9's wait for the tap.)
   - These tries are not counted as attempts, and nothing goes in the break-in log.
5. Malformed JSON, `v != 1`, or `pin` that is not 4 to 8 digits: `400 bad_request`. Not counted,
   not logged. (The clients refuse such a PIN before sending.)
6. That device already PENDING: `409 unlock_pending`. The PIN is not classified.
7. `kind = Privacy.classify(pin)` (§8.12.1), with its fixed cost (both hashes always computed).
8. **WRONG:** `PinAttempts.failed(now)`. Add the break-in entry (§8.12.5). If the device held a
   REAL or DECOY scope, it ends (`REPLACED`). Answer `403 wrong_pin`, no sooner than 1 s after
   the body was read. When the next try would have to wait, add `Retry-After`.
9. **REAL or DECOY:** call `scopes.begin(fp, id, kind)`, post the
   confirming notification (§8.8.1), and block this request's thread until confirm, deny, the
   60 s window, or the scope ending. There is **one code path from here on**: nothing branches
   on `kind` until `confirm` sets the state.
   - **Allow:** `PinAttempts.succeeded()`, for REAL and DECOY alike, and only now. A right PIN
     that is denied, runs out or is cancelled resets nothing and counts as nothing, so the decoy
     PIN (which the owner may hand out) can't be used to clear the backoff without the owner's
     tap. Then answer at once with

     ```
     200 OK
     {"scope":"private","until":1765807200000,"idleMs":60000}
     ```

     `until` is when the 2 h cap ends, as wall time (epoch ms), and `idleMs` is the scope's idle limit. The same
     keys, in the same order, for REAL and DECOY.
   - **Deny, 60 s with no answer, the scope ended meanwhile, or the server stopping:**
     `403 not_confirmed`.

The connection stays open after any of these answers (keep-alive), except after a 413 or 411.

**REAL and DECOY MUST NOT differ** in: whether the prompt shows and what it says, the status, the
headers (names, order and values other than `Date`), the body's keys and order, or the timing
class (both wait for the same tap; both answer within the same few milliseconds of it).

#### 8.8.1 The confirming prompt on the phone

- A new notification channel `desk_confirm` ("Requests from your PCs and TVs"),
  `IMPORTANCE_HIGH`, so it shows heads-up. One notification per device (id from the device id),
  `setTimeoutAfter(60_000)`, `setOnlyAlertOnce(true)`, category `CATEGORY_STATUS`.
- **Text:** title "Open the private area?", text "Asked by PC VB Desk on DESKTOP-1" (or
  "TV VB TV 1A2B"). The device's name and nothing else: no PIN kind, no counts, no video names.
- **Lock screen:** `VISIBILITY_PRIVATE` with a public version "VB Player — Unlock your phone to
  answer a request". The public version has no actions.
- **Actions:**
  - **Allow** opens `DeskConfirmActivity` (`PendingIntent.getActivity`, `FLAG_IMMUTABLE`). On API
    31+ the action also has `setAuthenticationRequired(true)`.
  - **Deny** goes to a not-exported `BroadcastReceiver` that calls `scopes.deny(token)`. Denying
    needs no unlock.
  - Tapping the notification itself opens `DeskConfirmActivity` showing both buttons.
- **`DeskConfirmActivity`:** not exported, `excludeFromRecents`, `FLAG_SECURE`, with neither
  `showWhenLocked` nor `turnScreenOn`. So Android makes the owner unlock the phone (keyguard)
  before it shows.
  - On Allow it checks `KeyguardManager.isKeyguardLocked == false`. If the phone is still locked,
    it calls `requestDismissKeyguard` and confirms only after that succeeds.
  - It then calls `scopes.confirm(token)` and finishes. Arriving through the Allow action counts
    as the tap. Arriving through the notification body, the owner taps Allow in the activity.
  - The token comes in the intent and is compared in constant time with the one in memory. An
    old or used token shows "This request has ended" and does nothing.
- **Overlays:** on API 31+ the activity hides other apps' overlay windows
  (`setHideOverlayWindows`, `HIDE_OVERLAY_WINDOWS`). Allow has `filterTouchesWhenObscured`, and a
  touch with `FLAG_WINDOW_IS_OBSCURED` or `FLAG_WINDOW_IS_PARTIALLY_OBSCURED` never counts as the
  tap.
- **Screen off or phone locked:** the request still waits its 60 s, also with
  `deskLockOnScreenOff` on (that setting ends REAL and DECOY scopes only). Answering it needs the
  phone unlocked by its owner. Notifications turned off for VB Player (or just the
  `desk_confirm` channel, `IMPORTANCE_NONE`) mean no answer is possible: the request times out
  (`403 not_confirmed`), and Settings → Desktop access shows a button "Allow notifications to
  answer your PCs and TVs" that asks for `POST_NOTIFICATIONS` or opens Android's notification
  settings. Turning Desktop access on asks for `POST_NOTIFICATIONS` (Android 13+). Settings also
  has "Lock PCs and TVs now" while the service runs (`endAll(PHONE_LOCK)`), so locking from the
  phone never depends on a notification.

#### 8.8.2 What the client does while it waits

- It sends `POST /v1/unlock` on its own connection with a read timeout of **75 s**. The phone always answers within 65 s. Other connections (public browsing, thumbnails) carry on.
- It shows "Tap **Allow** on your phone" with a 60 s countdown and a **Cancel** button. It shows
  this for every PIN that gets this far. It can't tell REAL from DECOY, and never tries.
- **Cancel:** `POST /v1/lock {"reason":"cancel"}` on another connection. The waiting request then
  answers `403 not_confirmed`.
- **It never retries `/unlock` by itself.** Every try needs the PIN typed again.
- On an I/O error or timeout: "No answer from the phone", then `POST /v1/lock {"reason":"cancel"}`
  once it can reach the phone again.
- What it shows for each answer:

| Answer | Client shows |
|---|---|
| 200 | Opens the private views, fetches `library?area=private`, starts `/changes` with `open=1` |
| 403 `wrong_pin` | "Wrong PIN" (and the wait from `Retry-After`, if there is one) |
| 403 `not_confirmed` | "Not allowed on the phone" |
| 409 `unlock_pending` | "Answer the request on your phone first" |
| 429 | "Too many tries. Try again in N s"; the pad is disabled for that long |
| 400 / 404 / 503 | "Update VB Player on your phone" (404) or "Try again" |

### 8.9 `POST /v1/lock`

```
POST /v1/lock
Content-Type: application/json

{"reason":"user"}
```

- The body is optional (`Content-Length: 0` is allowed). `reason` is one of `user`, `idle`,
  `session` (Windows locked, logged off or disconnected), `sleep`, `cancel`, `quit`, `stopped`
  (the TV app left the foreground or the screen turned off). An unknown or missing reason is
  allowed. The reason is not logged in release builds, and it changes nothing.
- The phone ends the device's scope (`CLIENT`) **before** it parses the body, so even a bad body
  locks. PENDING ends too.
- The answer is always **`204 No Content`**, whether there was a scope or not, so `/lock` tells
  nothing. The only exceptions are the body-framing errors of §4.3 (`411`, `413`), and the scope
  still ends then.
- Not paired: `401 not_paired`. Wrong method: `405`, `Allow: POST`.

### 8.10 Private library, private mids and thumbnails

#### 8.10.1 `GET /v1/library?area=private`

- **Scope NONE or PENDING:** `404 not_found`, byte-identical (except `Date`) to `area=bogus` and to
  an M1 phone's answer.
- **REAL or DECOY:** `200` (or `304` with `If-None-Match`, as for public) with:

```json
{"area":"private",
 "rev":"Jt3mXc9QkH2aZp0LwYv7bE",
 "generated":1765800000000,
 "videos":[
  {"mid":"pT0wq2vX8sY1nC4dE5fG6h",
   "name":"trip.mp4","durationMs":61000,"width":1920,"height":1080,
   "size":52428800,"modified":1765000000000,"folder":"Camera",
   "fav":false,"pos":0,"views":1,"last":1765700000000,"speed":0,"tags":[],
   "look":{"shape":"","turn":0,"mirror":false},
   "clips":[],"marks":[],"removals":[],
   "vaultFolder":"Trips"}
 ],
 "playlists":[{"id":"…","name":"…","created":…,"updated":…,"videos":["pT0wq2vX8sY1nC4dE5fG6h"]}],
 "edits":[…same shape as public…],
 "folders":["Trips","Work"]}
```

- The top-level keys are always these seven, in this order. A video's keys are the public ones in
  the public order, then `vaultFolder` (`""` when none). Playlists and edits have exactly the
  public shapes.
- `folders` is `Store.vaultFolders(viewer)`: the private area's virtual folders, as plain labels,
  sorted as the phone sorts them.
- `folder` is the video's `VideoRef.folder`, as for public. For a vault file that is the vault's
  label, never a path. `uri`, `mediaId`, paths, `log`, `subs` and `sound` are never sent, as §8.4
  says.
- **Under DECOY:** exactly what the phone's own decoy private area shows, which is nothing:

```json
{"area":"private","rev":"<rev of the empty view>","generated":1765800000000,
 "videos":[],"playlists":[],"edits":[],"folders":[]}
```

  This is byte for byte what a REAL scope gets when the private area is truly empty (except
  `generated`). Both come from the **same build function**. Only the `Viewer` differs, and with
  `Viewer(private = true, decoy = true)` the Store returns empty lists. DECOY therefore also reads
  the media library, so it gets `503 busy` exactly when REAL would.

**What counts as a private video** (`DeskSnapshot.collectPrivate(viewer, candidates, ...)`, a
snapshot taken on the main Handler and encoded off it, as for public):

1. Refs from `Store.all(viewer)` (the records whose key is in `privateKeys`).
2. Local only: `content://` or `file:`. PC and share links (`isRemote`) are left out in v1.
3. Not `Store.inBin(key)`.
4. Readable now:
   - a `file:` ref when its file exists with the ref's size (the vault, `VideoFiles.privateDir`,
     `fromAppsDir`);
   - a `content://` ref when its uri is in `MediaRepo.loadOrNull(context)`'s list. **This is how
     hidden-in-place videos get in** (owner decision 4): they are still in shared storage and
     still in MediaStore.
   - An unreadable ref is left out of `videos`. A playlist or edit that names it keeps its mid,
     which the client shows as missing.
5. Edits: `Store.edits(viewer)`, the ones with any private part. Their public parts keep their
   public mids.
6. Playlists: `Store.playlists(viewer)`, the ones made private or with a private video, with every
   entry kept as a mid.
7. Sorted by key (videos) and id (playlists, edits), as for public.

**`rev`** = `b64u(HMAC(midKey, ASCII("vbdesk-rev-private-v1") || UTF-8(videos, playlists, edits
and folders JSON as sent)))`, cut to 22 characters (`DeskMath.rev(midKey, body, label)`). It
differs from the public label, so a public and a private rev never match. The empty view always
has the same rev for a given pairing, whether REAL-empty or DECOY.

**The size cap** of §8.4 applies (`503 busy`).

#### 8.10.2 Private mids, `/media` and `/thumb`

A private video's mid uses the same `DeskMath.mid(midKey, key)` as a public one. One pairing has
one mid namespace. Every `/media/{mid}` and `/thumb/{mid}` is resolved like this:

1. In the device's public map and `isPublic(ref)` → served as §8.5 / §8.6.
2. Else, when `scopes.state(fp, id) == REAL`, in the device's private map (from its last private
   snapshot in this epoch, built now if there is none yet), and `Store.isPrivateNow(ref)` and not
   `inBin` → served privately, exactly as §8.5 / §8.6 (same headers, ranges, HEAD, 416 and
   `422 no_frame`). `touch(fp)`.
3. Else → `404 not_found`, byte-identical to an unknown mid.

Under DECOY step 2 looks the mid up in the device's DECOY private map, built now if there is none
yet, exactly as under REAL (the same build, the same cost), and that map is empty. So a private mid
the person at the device learned some other way is a plain 404, in the same timing class as an
unknown mid under a REAL scope over an empty private area.

- **Hidden-in-place videos** open through `ContentResolver.openFileDescriptor(uri, "r")` like any
  gallery video. Vault files open as files. Both go through `PhoneLibrary.open`.
- **The stream's check** (per chunk, cheap) is: the epoch is still the one it started under, and
  on a Store change `Store.isPrivateNow(ref)` still holds. Otherwise the connection closes.
- **Private thumbnails** are made like public ones (MediaStore's thumbnail for content URIs,
  otherwise `Frames`) and kept only in `DeskThumbs`: memory, at most 16 MiB in all, keyed by
  (device id, epoch, mid, atMs, w), dropped when the scope ends. Never written to disk, never in
  `ThumbLoader`'s disk cache.

### 8.11 `GET /v1/changes?since=<rev>&privateSince=<rev>&open=<0|1>`

A long poll, so the device learns about changes and locks without polling the library.

- `since` (required, may be empty) is the public rev the device holds. `privateSince` (optional,
  default `""`) is its private rev. `open` (optional, default `0`) is `1` while the device thinks
  it holds a scope. Any rev longer than 32 characters or outside `[A-Za-z0-9_-]`: `400 bad_request`.
- **Answer:**

```
200 OK
{"rev":"XVNLLxDcxLhlA0_aJB7rm9","privateRev":"","locked":true}
```

  - `rev` is the current public rev (as §8.4).
  - `privateRev` is the current private rev under REAL or DECOY, and `""` otherwise.
  - `locked` is `true` unless the scope is REAL or DECOY. PENDING counts as locked.
- **Answers at once** when `rev != since`, or the scope is REAL or DECOY and
  `privateRev != privateSince`, or `open == 1` and `locked`. Otherwise it waits until one of those
  becomes true or a scope of this device ends, **at most 25 s**, then answers with the current
  values.
- **Rev suppression:** under DECOY `privateRev` is the empty view's constant, and under NONE or
  PENDING it is `""`, so a private-only change wakes no one except a REAL scope. The public rev
  never depends on private data (§8.4).
- One waiting `/changes` per device. A second one makes the first answer at once with the current
  values.
- It never `touch`es the scope.
- When the public view can't be built: `503 busy`, `Retry-After: 5`.
- A phone without `changes` in `features`: the client polls `library` every 30 s, as in M2.

### 8.12 What M3 adds outside `desk/`

#### 8.12.1 `Privacy.classify`

```kotlin
enum class PinKind { REAL, DECOY, WRONG }

/** Which PIN [pin] is, with no side effects: nothing opens, nothing is counted or noted. */
fun classify(pin: String): PinKind
```

- **No side effects:** it doesn't change `unlocked`, `decoy`, `leftAt`, `PinAttempts`,
  `Prefs.wrongPinTimes` or anything else, and doesn't read the `unlocked` getter (which may lock).
- **Fixed cost:** it always computes both PBKDF2 hashes (20 000 iterations each). When no PIN or no
  decoy is set, it hashes against a fixed dummy salt and compares with a dummy value. So the time
  shows neither which PIN matched nor whether a decoy PIN exists.
- An invalid PIN (not 4 to 8 digits) is `WRONG`, still after both hashes. No PIN set: always `WRONG`.
- `REAL` wins if both would match (they can't: `setDecoyPin` refuses the real PIN).
- `Privacy.open(pin)` keeps its behaviour, written as
  `when (classify(pin)) { REAL -> unlock(); DECOY -> unlock(decoy = true); WRONG -> return false }`.

#### 8.12.2 `PinAttempts`: the shared counter and backoff (`data/PinAttempts.kt`)

**Today the phone has no attempt counter and no backoff.** The only record is the break-in log
(`Prefs.wrongPinTimes`). M3 adds one counter that every PIN entry feeds:

`now` is `SystemClock.elapsedRealtime()` everywhere, never the wall clock: a clock set forward
must not skip a wait.

```kotlin
object PinAttempts {
    fun failed(now: Long)        // consecutive += 1, lastFailAt = now
    fun succeeded()              // consecutive = 0
    fun waitMs(now: Long): Long  // what a remote try must wait
}
```

- In memory, in the phone's process.
- The phone's `PinDialogs.askPin` calls `failed` on a wrong PIN (where it already appends to
  `wrongPinTimes`) and `succeeded` on a correct one. So do the fingerprint/face unlock (`succeeded`)
  and the desk `/unlock` (§8.8: `succeeded` only on the owner's Allow). The library search box's silent `Privacy.open(query)` does not
  count, as it never logged.
- **Backoff,** for remote tries only. With `f` consecutive failures from any source:

| `f` | `waitMs` from `lastFailAt` |
|---|---|
| 0 to 2 | 0 |
| 3, 4, 5, 6, 7, 8, 9 | 5 s, 10 s, 20 s, 40 s, 80 s, 160 s, 300 s |
| 10 or more | 300 s, renewed on every try, until the PIN is entered correctly on the phone or a device |

- **The phone's own PIN dialog keeps its behaviour:** no wait, the same "Wrong PIN" toast. Someone
  holding the phone has already passed its keyguard. A PC or TV therefore never adds to the
  phone's budget. It is the phone's mistakes that slow the devices down, not the other way round.

#### 8.12.3 `Privacy.lock(cause)` and the chained hooks

```kotlin
enum class LockCause { AUTO, SCREEN_OFF, MANUAL, PIN_CHANGED }

fun lock(cause: LockCause = LockCause.AUTO)
/** Told after lockHook, on every lock (and on PIN changes), with why. */
val lockHooks = java.util.concurrent.CopyOnWriteArrayList<(LockCause) -> Unit>()
```

- `lock()` still runs the existing `lockHook` first (`LibraryPanel.forgetPrivate`, set in `VBApp`),
  then each of `lockHooks` (each in `runCatching`), then clears `unlocked`, `leftAt` and `decoy`, as
  today.
- **Call sites:**
  - `MANUAL`: `NavBar.kt` (the lock button), `PrivateActivity.kt` (the "Lock now" button and the menu
    lock), `QuickLock.kt` (flip, shake, panic).
  - `SCREEN_OFF`: `VBApp.screenOff`.
  - `AUTO` (the default): `Guard.stop`, the timer in the `unlocked` getter, `SettingsActivity`'s
    backup unlock.
- `setPin`, `setDecoyPin` and `clearDecoy` run `lockHooks` with `PIN_CHANGED`, without locking the
  phone.
- `DeskService.onCreate` adds the desk hook and `onDestroy` removes it. The hook does
  `MANUAL → endAll(PHONE_LOCK)`, `SCREEN_OFF → endOpen(SCREEN_OFF)` (REAL and DECOY only; a
  PENDING request keeps waiting, §8.8.1) only when `Prefs.deskLockOnScreenOff`,
  `PIN_CHANGED → endAll(PIN_CHANGED)`, and nothing for `AUTO`.
- `Prefs.deskLockOnScreenOff`: a Boolean, default false, under Settings → Use on a PC: "Lock PCs
  and TVs when the phone's screen turns off". It is in Reset to defaults.

#### 8.12.4 Store `Viewer` overloads

**No `Viewer` overloads exist yet.** The private-aware queries read the global `Privacy.decoy`
(and `vaultFolders` also reads `Privacy.unlocked`). M3 adds the minimal pure ones, in `Store.kt`:

```kotlin
/** Who is looking: the phone's own screens, or a PC's or TV's private scope. */
data class Viewer(val private: Boolean, val decoy: Boolean)

@Synchronized fun all(v: Viewer): List<VideoRecord> =
    if (v.private && v.decoy) emptyList() else records.values.filter { (it.ref.key in privateKeys) == v.private }
@Synchronized fun edits(v: Viewer): List<Edit>          // edits(private, sourceUri = null)'s body with v
@Synchronized fun playlists(v: Viewer): List<Playlist>  // playlists(private)'s body with v
fun vaultFolders(v: Viewer): List<String>               // no Privacy.unlocked check; empty unless v.private && !v.decoy
```

The existing functions keep their signatures and **delegate**:

- `all(private) = all(Viewer(private, Privacy.decoy))`, and the same for `edits(private)` without
  `sourceUri` and for `playlists(private)`.
- `edits(private, sourceUri)` with a `sourceUri` keeps its own body.
- `vaultFolders() = if (!Privacy.unlocked) emptyList() else vaultFolders(Viewer(true, Privacy.decoy))`.
  This keeps the getter's auto-lock side effect where it was.
- `allClips`, `allTags`, `videoTags` and `fileInVaultFolder` are not needed by M3 and stay as they
  are.

`desk/` calls only the `Viewer` forms, with `Viewer(true, scope == DECOY)` for private and
`Viewer(false, false)` for public (`Store.all(false)` already ignores the decoy).

#### 8.12.5 Device kind, and the break-in log

- `DeskPairing.Device` gains `kind` (`"pc"` or `"tv"`).
  - `POST /v1/pair` takes an optional `"kind":"pc"|"tv"` (additive in v1). VB TV sends `"tv"` and VB
    Desk sends `"pc"`.
  - Records without it (paired before M3) are read as `"tv"` when the name starts with `"VB TV "`,
    and as `"pc"` otherwise.
  - The kind is only a label for the phone's screens. It grants nothing.
- **Break-in log entry** for a WRONG `/unlock`:
  - `Prefs.wrongPinTimes += now`, so the count and the dialog include it.
  - New `Prefs.wrongPinFrom`: the last 20 `"<time>\t<label>"` lines, where `label` is
    `"PC <name>"` or `"TV <name>"` (`DeskMath.cleanName`, tabs and newlines removed).
  - `PrivateActivity`'s 🚨 dialog then shows that attempt as
    `• 20 Dec 14:03 · PC VB Desk on DESKTOP-1: wrong PIN` (or `TV VB TV 1A2B: wrong PIN`). Phone
    attempts keep their current line.
  - It still never shows under the decoy PIN.
  - Rate-limited, backed-off and malformed tries (steps 4 and 5) are not logged.

### 8.13 Client duties

**Both clients:**

- **Memory only.** The private snapshot, names, thumbnails, mids and the private rev live in one
  in-memory object (`PrivateMirror` on the PC, `TvSession.privateArea` on the TV).
  - Nothing private is written to disk, prefs, a cache, a log, a crash report, a notification, a
    window title, a URL other than the in-memory loopback one, or the clipboard.
  - Thumbnails are decoded from `ByteArray`s. The PC sets `ImageIO.setUseCache(false)`.
- **Wipe on lock.** When a scope ends for any reason (a local trigger, `locked:true` from
  `/changes`, a `404` on a private route, losing the phone), in this order:
  1. stop and release every private player;
  2. close the private views;
  3. zero the thumbnail byte arrays (`Arrays.fill`);
  4. drop every reference to the mirror;
  5. then send `POST /v1/lock` with the reason, best effort, if the phone didn't start it.
- **Its own idle timer** of the `idleMs` it was given, counting user input and private playback,
  ending with `reason:"idle"`.
- **The PIN pad:** a custom digit pad (0 to 9, ⌫, OK), at most 8 digits, shown as dots. It is
  never a text field, so there is no IME, no autofill, no undo history, no clipboard and no
  spell-check learning. It is cleared on send, on cancel and when the window or activity loses
  focus.
- REAL and DECOY look the same on the client, because the client can't tell them apart.

**VB Desk (Windows), in `desk/src/main/kotlin/app/videobrowser/desk/secure/`:**

- **`SessionWatch`:**
  - A hidden top-level window (never shown, `WS_EX_TOOLWINDOW`, titled "VB Desk") on its own
    thread, made with JNA's `User32`, registered with
    `Wtsapi32.WTSRegisterSessionNotification(hwnd, NOTIFY_FOR_THIS_SESSION)`. Not a message-only
    window (`HWND_MESSAGE`): those get no broadcasts, and `WM_POWERBROADCAST` and
    `WM_QUERYENDSESSION` are broadcasts.
  - It locks on `WM_WTSSESSION_CHANGE` with `WTS_SESSION_LOCK` (7), `WTS_CONSOLE_DISCONNECT` (2),
    `WTS_REMOTE_DISCONNECT` (4) or `WTS_SESSION_LOGOFF` (6) (reason `session`); on
    `WM_POWERBROADCAST` / `PBT_APMSUSPEND` (reason `sleep`); and on `WM_QUERYENDSESSION` (reason
    `quit`).
  - **Polling fallback,** used when registration fails and always run alongside it, every 2 s:
    - `OpenInputDesktop(0, false, DESKTOP_SWITCHDESKTOP)` returning null means locked (`session`).
    - A wall-clock jump over the monotonic clock of more than 15 s, or a poll more than 15 s late,
      means the PC slept (`sleep`).
  - The rules are a pure `SessionRules` state machine, so `SessionWatchTest` feeds it the codes
    and poll inputs on any OS; off Windows only the clock check runs.
- **`PrivateArea` and `PrivateMirror`** (`desk/src/main/kotlin/app/videobrowser/desk/`):
  - `/v1/unlock` goes on a connection of its own (an HTTP client made for that one request) with
    the 75 s read timeout, so a long wait holds nothing else up and a stale pooled connection can
    never turn into a retry. `/v1/changes` uses a second long-lived client, apart from the one
    for pictures and videos. `/v1/lock` goes on that client too, never waiting for one of the
    picture and video client's two places, so a lock never waits behind pictures stuck on a
    phone that went quiet.
  - While open, `/v1/changes?open=1` runs continuously. `locked:true`, a 404 on any private route,
    or any other error status wipes at once without sending `/lock` (the phone started it). Two
    failed polls in a row (no answer) mean the phone is lost: wipe, then `/lock` with `stopped`,
    kept and sent the next time the phone answers.
  - When the person is active but only cached things were looked at for half of `idleMs`, the PC
    sends a `library?area=private` with `If-None-Match` (a 304), so the phone's idle timer stays
    in step with the PC's. The PC's own timer also locks (`idle`) 2 h after the 200, counted on
    the PC's monotonic clock. It never compares the phone's `until` (the phone's wall clock) with
    the PC's wall clock, since any skew between the two would move the cap; the phone keeps its
    own cap.
  - A `/lock` that couldn't be sent (cancel after "No answer from the phone", the phone lost) is
    sent the next time the phone answers, or right before the next `/v1/unlock`, whichever comes
    first. Every `/lock` goes out in order, and the next `/v1/unlock` waits until they have.
    Once another PIN has been sent, an older `/lock` that is still owed is dropped, so it can
    never end the newer scope. Quitting, forgetting the phone and a new address send it at once,
    off the window's thread, which waits for it at most 2 s.
  - Private media always plays through `PhoneMedia` callbacks, never a `LoopbackProxy` link, also
    with `VBDESK_VLC=links`. Once libVLC lets a player go, its staging buffer is zeroed and every
    picture it still holds is erased (pixels set to zero) and let go. While it plays, each picture
    two frames back is erased.
  - **libVLC's cover-art cache.** libVLC 3 saves a video's embedded cover (MP4 `covr`, MKV
    attached pictures, ID3 APIC) during plain playback, callback media included, under its user
    folder's `art\artistalbum\<artist>\<album>\` or `art\arturl\<md5>\`, and no option turns
    that off. So while the private area is open, `VlcArtCache` moves VLC's `art` folder aside
    (`art.vbdesk-held`) and puts an empty file named `art` in its place, so libVLC's `mkdir` and
    `fopen` there fail. Once every private player has been let go, the folder comes back. If it
    couldn't be moved aside, every file made under `art` during the scope is overwritten with
    zeros and deleted instead (a fallback: the bytes did reach the disk then). At start a move
    left over from a crash is undone.
  - **The private grid's Find box** is not a text field. A focusable box reads key events into
    memory, as the PIN pad does, so no text input session starts and nothing typed reaches an IME
    (whose dictionary learns words on disk), text suggestions or the clipboard.
  - VB Desk pairs with `"kind":"pc"` (§8.12.5).
  - Requests nobody watches (private indexing, a private render, a filmstrip read ahead) go
    through `PrivateClient` with `background = true` and carry `X-VB-Bg: 1`. The PC's own idle
    timer counts only the owner's input and private playback on a window that isn't minimized,
    never background requests, so background work never keeps the scope open (ROADMAP-5 §1.9).
  - Tools that need a URL for private media (ffmpeg) get it from the scope's own opaque
    `LoopbackProxy` (`PrivateArea.links()`): `http://127.0.0.1:<port>/<token>/~<random id>`, never
    a mid, read with `X-VB-Bg: 1`, closed by the wipe. The private player still never uses a link.
  - Whatever later features keep about private videos lives in a `PrivateMirror` slot and is
    wiped with it. The Lock button and Ctrl+L (the owner's lock) give slots with queued work up to
    2 s to send it first; no other lock does.
- **`CaptureGuard`:**
  - `SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE = 0x11)`, through a small JNA interface
    on `user32`, on every top-level window, **before** the first private frame or name is drawn.
    The HWND comes from the Compose window. vlcj's heavyweight child surfaces are covered by
    their top-level window.
  - If that fails (Windows before 10 2004), it uses `WDA_MONITOR` (1).
  - If both fail, the private views show a banner "Screen capture can't be blocked on this
    Windows".
  - `WDA_NONE` again after the wipe.
- **Titles:** every window is titled "VB Desk", always. Nothing goes to Recent, jump lists or
  Windows notifications. An exception inside the window (composition, layout, drawing, input,
  effects) never opens Compose's own "Error" box, which is a new window that shows the message:
  `WindowCrash` wipes and quits, reports class names and frames only, and shows nothing.
  libVLC private media gets `:no-media-library` and no recent list (§10).
- **Crash dumps:**
  - The launcher passes `-XX:-CreateCoredumpOnCrash -XX:-HeapDumpOnOutOfMemoryError
    -XX:ErrorFile=NUL -XX:+DisableAttachMechanism`.
  - At start the app calls `WerAddExcludedApplication(<its exe>, FALSE)` and
    `SetErrorMode(SEM_NOGPFAULTERRORBOX)`.
  - The app's own crash log keeps exception class names and stack frames only, never messages.

**VB TV (`:tv`):**

- Private screens are `SecureActivity` (`FLAG_SECURE`, already, and `setRecentsScreenshotEnabled(false)`
  on Android 13+). The private Home, player and Wall are the public ones with a `private` extra,
  reading `TvSession.privateArea` (its library and its own `Thumbs`), so REAL, DECOY and an empty
  REAL area look the same.
- It locks with `reason:"stopped"` on:
  - `onStop` of the last started VB TV screen while a scope is open (this covers the Home button,
    switching apps, the screen saver and the TV going off). Moves inside VB TV start the next
    screen with `FLAG_ACTIVITY_NO_USER_ACTION`, so they never count as leaving;
  - `onUserLeaveHint`;
  - `ACTION_SCREEN_OFF` and `ACTION_DREAMING_STARTED` (a receiver registered while a scope is open);
  - and Back out of the private section.

  The Lock button sends `user`, its idle timer `idle`, and Back while it waits for the tap
  `cancel`. It wipes without sending `/lock` on `locked:true` from `/changes` and on a 404 from
  `library?area=private`; a 404 on a private `/media` or `/thumb` makes it ask for the private
  library, so a closed scope wipes there. A `/changes` that can't reach the phone wipes too.
- **Idle in step with the phone:** keys and private playback reset the TV's timer, but the phone
  counts only private library, `/thumb` and `/media` requests. When the TV is in use but the phone
  hasn't been asked for anything for half of `idleMs` (every picture was in memory), the TV sends
  a `library?area=private` with `If-None-Match` (a 304), as the PC does. Private requests the
  owner didn't ask for (the private library read again after `/changes` reports a new
  `privateRev`, the older-phone 30 s poll, the check after a 404 on a private `/media` or
  `/thumb`) carry `X-VB-Bg: 1`, so the phone never counts them as use. The keepalive 304 does not
  carry it.
- **Private pictures** are blanked on lock wherever they are: the private `Thumbs` keeps every
  picture its LRU lets go of until it is blanked, at the wipe or once more than 24 MB of them pile
  up and no tile shows it. A picture decoded while the lock runs is blanked, never cached.
- **The PIN pad** is a 3 × 4 grid of focusable buttons for the D-pad. A remote's number keys
  (`KEYCODE_0`..`KEYCODE_9`, and the number pad's) also type. There is no `EditText` in the
  hierarchy, so the IME never sees the PIN: the keys and the dots are views that draw themselves.
  The digits are kept in a `CharArray` (`PinBuffer`), the body is built byte by byte from it,
  and both are zeroed once the request is written.
- ExoPlayer reads private videos through `PhoneDataSource` with no cache, as it does for public
  ones. No `Log` call carries a name or mid. There is no media session (Media3's session module
  is not a dependency), a `MediaItem` carries no `MediaMetadata`, and nothing is published to
  Android TV's Watch Next or recommendation rows (no `tvprovider`, no EPG permission).
  Private players set `ALLOW_CAPTURE_BY_NONE` on their audio attributes, so no other app can
  record their sound with playback capture (`FLAG_SECURE` covers only the picture).
- The Home screen's **🔒 Private** entry is greyed out until `hello.features` has `private`, and
  then opens the pad.

### 8.14 Tests M3 MUST add

**Phone (`:app`):**

- **`PrivacyClassifyTest`:**
  - REAL, DECOY and WRONG.
  - No decoy set; no PIN set; malformed PINs.
  - No side effects: `unlocked`, `decoy`, the auto-lock timer, `PinAttempts` and `wrongPinTimes`
    are all unchanged.
  - Both hashes are computed on every call, counted through an internal test hook on the hasher.
- **`PinAttemptsTest`:** the backoff table, the reset on success, and that phone and remote
  failures share one count.
- **Phone's own behaviour unchanged:**
  - `PrivacyDialogsTest` (extended): a wrong PIN in `askPin` still toasts "Wrong PIN" with no delay
    and appends to `wrongPinTimes`; `open` still unlocks REAL and DECOY as before.
  - A new `StoreViewerTest`:
    - With the phone locked, open, and open under the decoy PIN, the no-argument and Boolean forms
      of `all`, `edits`, `playlists` and `vaultFolders` return what they returned before M3, on a
      fixed fixture.
    - The `Viewer` forms never change `Privacy` state, and work with the phone locked.
    - `Viewer(true, decoy = true)` gives empty lists.
  - A `LockCause` test:
    - `lockHook` still runs once per `lock()`, before the state clears.
    - `lockHooks` get the right cause from each call site.
    - `AUTO` never ends a scope, `SCREEN_OFF` ends scopes only with the setting on, `MANUAL` and
      `PIN_CHANGED` always do.
- **`DeskScopesTest`** (plain JVM, fake clock):
  - Every transition.
  - One pending per device (null from `begin`).
  - The 60 s window, with a late `confirm` failing.
  - `idleMs = max(lockAfterMs, 60 s)` for 0, 1, 5 and 15 minutes.
  - The 2 h cap even while touched.
  - A new epoch on every start and end.
  - Device id mismatch means NONE.
  - Listeners fire once per end.
  - The class takes no `Context` or `File`.
- **`DeskServerTest`** (extended; a fake confirmer answers Allow, Deny or nothing at a set time):
  - `/unlock`: 200 shape, 403 `wrong_pin`, 403 `not_confirmed` (deny, timeout, lock while
    pending), 409, 429 (per-device limit and backoff, with the PIN **not** classified: the classify
    counter doesn't move), 400, 401, 405, 411, 413, 503.
  - `/lock`: 204 always (no scope, PENDING, REAL, empty body, bad body).
  - **DECOY parity:** for `/unlock`, `library?area=private`, `/changes`, `HEAD`/`GET /media` and
    `/thumb` of a private mid, compare DECOY with REAL over an **empty** private area:
    - the status;
    - the header names, order and values except `Date`;
    - the body bytes except `generated`, `until` and `time`;
    - the timing class: with the fake tap at T, both answer within T + 200 ms, and WRONG within
      1 s to 3 s.
  - Under NONE, PENDING and DECOY, a private mid's `/media` (GET and HEAD) and `/thumb` are
    byte-identical to an unknown mid's 404, and `area=private` is byte-identical to `area=bogus`.
  - Under REAL: a hidden-in-place `content://` video and a vault `file:` video both stream
    (200, 206 ranges, 416, HEAD) and have thumbnails.
  - Private streams are cut by `POST /v1/lock` from another connection, by
    `Privacy.lock(MANUAL)`, by idle expiry and by `stop()`.
  - The public library body and rev are the same before, during and after a REAL or DECOY scope,
    and a private-only Store change moves neither the public rev nor (under DECOY or NONE)
    `privateRev`.
  - `/changes` wakes on a public change, on a private change under REAL only, on lock with
    `open=1`, and at the (test-shortened) 25 s cap. A second waiter releases the first.
  - The break-in log: a wrong PIN from a PC writes `wrongPinTimes` and `"PC <name>"` in
    `wrongPinFrom`; from a TV, `"TV <name>"`. 429s and 400s write nothing.
  - Forget, re-pair and `stop()` end the scope.
  - `Privacy.unlocked` and `Privacy.decoy` are untouched by every desk call.
- **`DeskSnapshotTest`** (extended):
  - REAL includes hidden-in-place and vault videos with `vaultFolder` and `folders`, and leaves out
    binned, remote and unreadable ones.
  - DECOY gives empty lists with the same key order.
  - REAL-empty and DECOY bodies are equal except `generated`.
  - No `uri` or path appears.
  - The private rev label differs from the public one.
- **`DeskConfirmTest`** (Robolectric):
  - The notification text has the device name only.
  - The lock-screen public version has no name and no actions.
  - The activity has no `showWhenLocked`, refuses while the keyguard is locked, and refuses old
    tokens.
  - Deny works without an unlock.
- **Nothing on the phone's disk:** after an unlock, browse and lock cycle,
  `noBackupFilesDir/desk/` holds only `devices.bin` (and `identity.crt` if used), and no new file
  exists under `filesDir` or `cacheDir`.
- `BackupRulesTest` still passes.

**VB Desk (`desk/`):**

- **`PhoneClientTest`** (with `StubPhone`):
  - What the client does for each `/unlock` answer.
  - A 75 s read timeout, and no automatic retry.
  - The PIN `CharArray` and body buffer are zeroed after the write.
  - The PIN never appears in captured log output.
  - Cancel sends `/lock`.
  - `locked:true` on `/changes` wipes within one poll.
- **`PrivateMirrorTest`:**
  - After unlock, fetch, thumbnails and lock, a listing of a temp `APPDATA`, `user.home` and
    `java.io.tmpdir` is unchanged.
  - The thumbnail arrays are zeroed.
  - The mirror is null.
- **`SessionWatchTest`:** a pure state machine fed WTS and power codes, plus the polling fallback's
  inputs (input desktop null, a 16 s clock jump), with idle expiry.
- **`CaptureGuardTest`:** a fake affinity function sees `0x11` before the first private draw, `1`
  as the fallback, and `0` after the wipe.
- **`PinPadTest`:** digits only, at most 8, ⌫, cleared on focus loss.
- Window titles are always "VB Desk".

**VB TV (`:tv`):**

- **`TvPrivateTest`** (Robolectric, against `M3Phone`, the mutual-TLS stand-in with the M3 routes):
  - The pad has no `EditText` (and no view a keyboard would type into); the D-pad moves through
    it; the number keys type; at most 8 digits; the PIN is zeroed on send, focus loss and stop.
  - `FLAG_SECURE` is on the private screens.
  - REAL opens the private library; WRONG (with and without `Retry-After`), `not_confirmed`,
    `429` and Back while waiting (`/lock` with `cancel`) each say what §8.8.2 says.
  - `onStop`, `onUserLeaveHint`, screen-off, the screen saver, Back, the Lock button, idle,
    `locked:true` and losing the phone each wipe (and send `/lock` where the TV started it).
  - DECOY and empty REAL render the same, on the Home and the Wall.
  - A private player has no media session and no title, and is released on lock.
- **`NothingOnDiskTest`** (extended) covers the private flow: unlock, library, thumbnails,
  playback and lock leave `filesDir`, `cacheDir`, `noBackupFilesDir` and the databases as they were.
- `FakePhone` gains the M3 routes (`M3Phone`).

### 8.15 `POST /v1/ops` (M4, feature `ops`)

Two-way metadata: VB Desk changes clips, marks, removals, favourites, tags and playlists on the
phone. The full design, with its reasons, is ROADMAP-5 §1.2; this is the contract as built
(`desk/DeskOps.kt`, `data/StoreOps.kt`, `desk/DeskOpIds.kt`). Body cap: 256 KiB, read as a stream
(a keyboard session sends many small batches; a playlist of 2,000 entries fits).

```
POST /v1/ops
{"v":1,"area":"public",
 "ops":[{"id":"q3Jk0x8mW1u2Yt5bVv7cAa","op":"clip.add","mid":"…","start":1000,"end":5000},
        {"id":"Vb81…","op":"clip.set","mid":"…","clipId":"a1b2c3d4","expect":{"start":20000,"end":26000},"end":26400}]}
```

- `v` is 1. `area` is `public` or `private`. `id` is a client-made op id: 16 random bytes,
  `b64u`, 22 characters. 1 to 500 ops per batch.
- Ops: `clip.add`, `clip.set`, `clip.delete`, `mark.add`, `mark.delete`, `removal.add`,
  `removal.delete`, `video.set`, `playlist.add`, `playlist.set`, `playlist.delete` (fields as in
  ROADMAP-5 §1.2). `edit.save` is reserved (M5).
- **No global `baseRev`.** `clip.set` and `clip.delete` carry `expect` (the clip's `start` and
  `end` plus each field the op sets, as last read); `playlist.set` and `playlist.delete` carry
  `expect: {"updated": <ms>}`. The other ops are deltas. `clip.set` checks only the fields it
  sets.
- `playlist.set`'s `mids` is the full new list of the videos the device can see; videos it can't
  see (in a hidden folder, say) stay.
- **Feature `ops2`** (VB Player 4.27.0) adds:
  - `video.set` also takes `look` (`{"shape","turn","mirror"}`, whole; `shape` is one of the phone's
    own, `turn` 0, 90, 180 or 270) and `pos` (ms where watching stopped; near the end it counts as
    watched, and with watch history off nothing is kept).
  - `clip.set` (and its `expect`) also takes `offWall`. The library says `offWall` only when true.
  - `playlist.set` keeps the order of `mids`; a video the device can't see keeps its place in the list.
  - Private area only: `folder.put` `{"mids","folder"}` files videos in a folder, made when there's
    none by that name (`""`: out of any folder), `folder.rename` `{"folder","name"}` and
    `folder.delete` `{"folder"}` (its videos stay private). A name is at most 80 characters and is
    matched whatever its capitals. An empty folder can't be made from a PC: it would be the one op an
    empty REAL area takes, and the decoy's would have to be remembered.
  - An older phone takes the order as before (it keeps its own) and refuses the rest with `invalid`,
    so a client checks for the feature first.

**What the phone does**, in this order:

1. Not paired: 401. Body rules (§4.3). A bad batch (bad JSON, duplicate keys, `v` other than 1, an
   empty `ops`, a bad or repeated op id): `400 bad_request`. Store not loaded: `503 busy`.
2. `area=private` and the scope is not REAL or DECOY: `404 not_found`, byte-identical to an unknown
   route.
3. **Replay:** entries per (device, area, scope epoch), the last 2,000 op ids for 24 h, kept only
   for batches that were made; a private scope's entries go when it ends. Every id known: `200`
   with the stored answer. Some known: `400 bad_request`.
4. The batch runs on the main thread inside `Store.batch`; the desk thread waits at most 2 s, then
   `503 busy` and nothing is made. A private batch whose scope ends while it waits makes nothing
   and gets the unknown-route 404.
5. **Checks**, against the Store as the earlier ops of the batch leave it: a mid not in the
   device's map for the area, or a playlist not in the area: per-op `not_found`. A bad value (an
   unknown op name, a field of the wrong type, end ≤ start, a clip shorter than 0.2 s, more than 8
   tags, a name over 200 characters): per-op `invalid`. A time past the video's known length is
   never refused. Any failure: nothing is made,
   `422 {"error":{"code":"op_failed","message":"Not applied"},"failed":<index>,"opCode":"not_found"|"invalid"}`.
6. **Expects:** any target changed (or a clip gone, for `clip.set` and `clip.delete`): nothing is
   made, `409 {"error":{"code":"conflict","message":"Changed on the phone"},"conflicts":[<op ids>]}`.
7. Made: `200 {"rev":"…","results":[{"id":…,"clipId":…},…]}`; `rev` (the area's new library rev)
   is left out when the phone can't give it cheaply, and the client then revalidates the library.
   A setter that failed after some ops were made: `500 {"error":{"code":"internal","message":"Not all made"}}`,
   what was made is kept, and the same batch sent again is a 400 (some ids known), so the client
   drops it and reads the library again.

Under DECOY every op that names something fails as in an empty REAL area, so DECOY and REAL-empty
give the same bytes. A private batch counts as use unless it carries `X-VB-Bg: 1` (§8.7). Op ids,
results and values are never logged.

**Client (VB Desk, `OpsQueue`):** batches after 250 ms of quiet or at 20 ops. 409: read the area
again and rebase only the conflicting ops in order (new op ids, new `expect`), at most 3 times per
op, then drop it with "1 change couldn't be made: …". 400, 413, 422: drop the batch. A private
404: wipe. I/O errors, 401, 429, 5xx: resend the same ids with backoff from 1 s to 30 s. Public
ops waiting are kept in `pending-ops.json` (sealed with DPAPI as `pending-ops.json.dpapi`; nothing
is written when the sealer is unavailable); private ones are memory only. VB Desk's player sends
clip and mark ops from the keyboard; a private batch it resends by itself carries `X-VB-Bg: 1`.
The desk server gives `/ops` its cheap revs (`DeskOps.revs`) while it runs.

### 8.16 `GET /v1/events?run=<run>&after=<seq>` (feature `events`)

The mailbox (ROADMAP-5 §1.3, `desk/DeskEvents.kt`): the phone stays the only server, and a device
keeps one long poll open to hear what the phone wants of it.

```
200 {"run":"k2V9xQe1aYc","events":[{"seq":42,"type":"fetch","at":1765800000100,"body":{…}}],"next":42}
```

- `run`: 8 random bytes, `b64u`, per mailbox. A client that sends another `run` (or none) gets
  every queued event and the current `run`, and starts its `after` again. `seq` is per device.
- `after`: the last `seq` the client handled; those events are dropped. Anything but digits: 400.
  `next` is the last `seq` returned, else `after` (0 after a new `run`).
- Answers at once when there is something after `after`, else waits at most 25 s and answers
  `"events":[]`. One wait per device: a second releases the first with an empty answer.
- At most 256 events per device; over that the oldest non-sticky one goes (and a new one is
  refused when all are sticky). Lifetimes are per type (`fetch` and `verify` 60 s, default
  120 s); an event with a key replaces the earlier one of that key.
- **Public** events name only public things. **Private** ones are queued only while the device's
  scope is REAL and all go the moment it ends, so NONE, PENDING and DECOY see what REAL-empty
  sees. **Sealed** ones need no scope and carry only `reqId`, `fileId`, `start`, `end`, `store`,
  `nonce` and `ranges`, never a mid or a name; a client MUST NOT show or log them.
- A device is online while its wait is open, or for 30 s after. Reading the mailbox never touches
  a scope. Served in `STORE_ONLY` too.
- **Client (VB Desk, `Mailbox`):** a background request (`X-VB-Bg: 1`, 40 s timeout, its own
  connection); events are handed over in `seq` order to the owner of each type. A 404 means an
  older phone: poll again every 300 s. Failures back off from 2 s to 60 s.
- A forgotten (or re-paired) device's events, `/sealed` offers and `/verify` challenges are dropped
  when it is forgotten and each time the server starts (`DeskPerDevice`).

### 8.17 `POST /v1/put/{reqId}` (feature `put`)

Bytes from the PC to the phone (ROADMAP-5 §1.4, `desk/DeskUpload.kt`): the phone queues a `fetch`
event (`{"reqId","fileId","start","end","store"}`, `end` inclusive, at most 8 MiB asked at once)
and the PC answers by posting the bytes.

```
POST /v1/put/cX8…
Content-Length: 8388608
X-VB-Total: 734003200
```

- `reqId`: 16 random bytes, `b64u`, for that device only, once, for 60 s until the first body
  byte. Checked from the headers alone: unknown, expired, used or another device's is
  `404 not_found` and the connection is closed unread.
- The body is exactly `end - start + 1` bytes, or fewer only when the file ends sooner, then
  ending exactly at `X-VB-Total`. Longer: 413; any other length: 400; closed either way.
- The body is streamed to the phone's waiting reader (TCP backpressure). All taken: `204`. The
  reader gave up or is gone, or none was waiting: `409 conflict`.
- A PC that can't send posts `Content-Length: 0` with `X-VB-Error: missing` or `io`: `204`, and
  that fetch fails.
- A private fetch lives only while its REAL scope does: when it ends the event goes, the reader is
  let go and the `reqId` gets 404.
- Body cap: 8 MiB, read as a stream. Served in `STORE_ONLY` too.

### 8.18 `GET /v1/sealed/{id}`, `POST /v1/stored`, `POST /v1/verify/{reqId}` (feature `sealed`)

Sending whole files to the store PC and checking its copy (ROADMAP-5 §1.5, `desk/DeskSealed.kt`,
`transfer/`). All three are served in `STORE_ONLY` too.

- **`GET | HEAD /v1/sealed/{id}?store=backup|offload`:** a 256 MiB segment or a sealed records
  file, built on the fly from `VaultCrypto` chunks and padding. A segment is masked as a whole
  (AES-256-CTR under `HKDF(K, segId, "vbv1 mask")`, counter = offset / 16; ROADMAP-5 §1.5.2), so it
  looks like random bytes; every hash here is over the masked bytes. An id always gives the same
  bytes, whether sent from 0, resumed or challenged. A bad or missing `store`: 400. An
  id the phone didn't hand to **this** device in a plan: `404 not_found`. `Range` only as
  `bytes=<n·1 MiB>-`, no further than the slices the phone recorded as sent, else `416` (the PC
  then pulls from 0). A segment whose own record on the phone is damaged: 404, and the phone marks
  it `changed` (it gets a new id). A source that changes mid-stream ends the stream early with
  the bytes already sent and closes the connection; it is marked `changed`.
- **`POST /v1/stored`** (body cap 4 KiB): `{"store","fileId","size","sha256"}`, where `sha256` is
  the whole-file `listHash` the PC computed after reading the file back from its disk. Compared
  with what was sent in constant time: `200 {"ok":true}`, else `409 conflict` (the PC deletes it
  and pulls again, at most 3 times, then the file fails `failed`). `{"error":"pc_full"}` or
  `{"error":"failed"}` instead of a hash: `204`.
- **`POST /v1/verify/{reqId}`** (body cap 4 KiB): the PC's answer to a sealed `verify` event
  `{"reqId","fileId","store","nonce","ranges":[[a,b],…]}`:
  `{"sha256":"<listHash, read again>","ranges":["<SHA-256(nonce||bytes) hex>",…]}`. The `reqId`
  is checked before the body: unknown, used, expired or another device's is 404, closed. A
  malformed body: 400, and the `reqId` is used up. A wrong hash: `409 conflict` (reason
  `challenge`). All right: `204`, verified. For an offloaded file the phone has no plaintext, so it
  pulls the challenged slices back through `fetch`/`put` and checks them against the slice hashes
  it recorded when it sent them; a PC that doesn't answer that pull fails `unreachable` (ask again
  later), never `mismatch`.
- A file counts as stored and checked only when `/stored` matched, the challenge passed, and it
  isn't marked `changed`.
- One `fileId` always seals one plaintext (ROADMAP-5 §1.5.1): the phone records each 1 MiB
  plaintext chunk's hash, the meta hash and each sent slice's hash in an append-only log under
  `noBackupFilesDir`, named and sealed with keys taken from `Dk`; any later seal that finds a
  different chunk stops before sending it and the file gets a new `fileId`.
- **PC side (`store/BlobStore.kt`, `BlobLink`):** writes go to `.part`, then `force(true)`, an
  atomic rename and a read-back hash; resume is on the 1 MiB grid, and a 416 starts the pull again
  from 0 (that restart isn't counted as one of the 3 pulls). The store folder is locked by `.vbdesk-lock`, refused inside OneDrive, Dropbox, Google
  Drive or iCloud folders, and needs 2 GiB free plus what is left of the file.

### 8.19 VB Desk in the background

ROADMAP-5 §1.7 (`desk/.../background/`). Background requests carry `X-VB-Bg: 1` (§8.7).

- VB Desk sends nothing away from home. Home is the gateway's MAC plus the IPv4 subnet, kept only
  as `home-network.json(.dpapi)`; with no home recorded, the background sends nothing either.
  Hidden in the tray, every request follows that rule; with the window shown, the phone's answer
  records the network as home.
- The finder probes the phone's last address every 60 s; after 10 minutes of failures it sweeps the
  home /24 (private addresses only, 16 at a time, 1 s timeouts), accepting only the paired
  fingerprint in the TLS handshake. VB Desk never listens on a socket.
- "Keep running in the tray" and "Start with Windows" (both off by default) are kept in
  `background.json`. Start with Windows writes the `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` value `VB Desk` =
  `"<exe>" --background`; `--background` starts hidden in the tray.

### 8.20 `/v1/backup/*` (feature `backup`)

The nightly backups to the store PC (ROADMAP-5 §3, `backup/BackupRoutes.kt`, VB Desk's
`BackupWorker`). Served in `STORE_ONLY` too. Only the store PC the owner picked gets them: another
paired device gets `409 not_store`, an unpaired one 401. No scope is needed or looked at, and the
answers are the same under any PIN state.

- **`GET /v1/backup/plan?setId=<id>`:** the plan made for this window; 404 for any other id.

  ```json
  {"setId":"T0pX…","created":1765800000000,"keep":7,
   "records":{"fileId":"<32 hex>","size":48211,"sha256":"<hex>"},
   "sealedRecords":{"fileId":"<32 hex>","size":4194304},
   "masks":true,
   "chain":{"chainId":"Lm2…","segments":[{"segId":"<32 hex>","reuse":false,"masked":true}]}}
  ```

  The public part and the private chain go in separate plans, public first. A **chain-only plan**
  names the last committed set again, with its `records` and `sealedRecords`, which the PC already
  has. A long chain is committed in batches of about 8 segments (2 GiB). `chain` is absent when
  there is nothing private to send. `sealedRecords` is always 4 MiB × 2ⁿ.
  `masks` is in every plan of a phone that masks its segments, private area or not; `masked` is false
  for a segment 4.22.0 sent. Without them (4.22.0) the PC takes everything as unmasked.
- **A segment that is only named** (`reuse`, and the phone can't make it again) has no bytes to serve:
  a GET of it is `404`, and tells the phone the PC has lost it.
- **What makes a set:** one a night, one for each Back up now. "Back up the private area now" makes
  one when it sent nothing private, under the decoy PIN too, and with new private videos ends with a
  set that lists them (ROADMAP-5 §3.9, 14).
- **Filler:** VB Desk's own segments are random bytes. All have invented clear headers while the phone
  is on 4.22.0. In a folder where that was ever so, half of all segments go on showing headers for good
  after the phone's update, with and without private video, up to 10 GiB of it. In any other folder
  none do (ROADMAP-5 §3.9, 13).
  **Limit:** `backup\index.bin.dpapi` lists the filler and each chain's segments, and any program run
  as the owner's Windows user can open it. So someone in that signed-in session can tell filler from
  real segments and get the total of private video in 256 MiB steps, below 20 GiB too; not the names,
  the number of videos or their sizes.
- **`GET /v1/backup/records?setId=<id>`:** the public records, `application/json`, at most 32 MiB,
  `Range` at any offset.
- **`POST /v1/backup/commit`** (cap 4 KiB): `{"setId","part":"public"}` or
  `{"setId","part":"private","chainId"}`. `200 {"ok":true,"keep":7}` once every file of the part is
  stored and verified (§8.18), `409 conflict` before that.
- **`POST /v1/backup/inventory`:** the sets the PC keeps, and `freeBytes`. `204`. Body cap
  **64 KiB**, over the usual 4 KiB because it lists up to 30 sets; read as a stream. The PC sends it
  after each commit and whenever it connects: the phone's own list first, then, while the owner is
  restoring another phone's backups, that list with `"adopted":{"label","last"}`. When the owner
  deleted the newest set on the PC, the set that is then newest is listed without `records`.
- **Events** (§8.16): `backup.due {"setId","keep"}` when a plan is ready, `backup.list {}` when the
  phone wants the inventory. Restores use `fetch` (§8.17), checks use `verify` (§8.18), both with
  `"store":"backup"`.

### 8.21 `POST /v1/remote/state` and the `remote.*` events (feature `remote`)

The phone as VB TV's remote (ROADMAP-5 §12, `remote/RemoteHub.kt`, the TV's `RemoteLink.kt`).
Not served in `STORE_ONLY`.

Events to the TV, 30 s lifetime, in that TV's mailbox only:

- `remote.play {"session","mode":"player"|"wall","tiles":1..4,"sound":0,"items":[{"mid","start","end","loop"}],"startAt":0}`.
  `session` is 9 random bytes, `b64u`; a new play replaces that TV's session. `start` and `end` are
  ms in the video, `end` 0 its end. `startAt` is an index into `items` (always 0 now). `loop` is
  true on the wall and for a single clip. At most 200 items. Wall tile `i` plays items `i`,
  `i + tiles`, and so on.
- `remote.ctl {"session","do":"pause"|"play"|"next"|"prev"}`, `{"session","do":"seek","toMs","tile"}`
  (`toMs` counts from the item's start, like `posMs`), or `{"session","do":"tiles","n":1..4}`.
- `remote.stop {"session"}`.

**`POST /v1/remote/state`** (`application/json`, cap 4 KiB):

```json
{"v":1,"session":"Zq81…","state":"playing","mode":"wall",
 "tiles":[{"i":0,"mid":"Qn3b…","item":0,"posMs":2400,"durMs":4000}],"error":""}
```

- `state`: `playing`, `paused`, `idle` (ends the session) or `error` with `error` `missing` or
  `decode`. `204` for any well-formed state, whoever's session it names; 400 malformed; 413 over
  the cap; `429 rate_limited` with `Retry-After` past 5 a second per device.
- The phone takes state only from the device its session is bound to, and looks mids up only in that
  session's own list. A state other than `idle` for a session that has ended, from its own TV,
  queues `remote.stop` again.
- A private item is sent only from the phone's open REAL private area to a TV whose scope is REAL;
  any other case gives the owner one and the same message. Every lock of the phone's private area
  stops a session with a private item.
- **TV:** while a VB TV screen is in front and the phone offers `events` and `remote`, VB TV keeps
  one `/v1/events` wait open and hangs it up 1 s after it leaves the front. It posts
  `/v1/remote/state` at every change and every 2 s while a session lasts (paused too), at most 5 a
  second. Both carry `X-VB-Bg: 1`. A session with a private item ends when the private area locks or
  VB TV is no longer in front.

### 8.22 Jobs, file keys, imports and the renders check (features `jobs` and `filekey`)

Built as ROADMAP-5 §9.2 and §9.3 specify. Not served in `STORE_ONLY`. Every private request needs an
open scope; without one, and for anything a device may not know of, the answer is an unknown route's
404. DECOY answers as REAL with nothing private.

- **`GET`, `POST /v1/jobs`, `POST /v1/jobs/{id}/cancel`, `GET /v1/jobs/{id}/result`**: saves on the
  phone. The same edit asked for twice gives the same job only while what it makes is the same (its
  parts, layers, name, looks and options); otherwise `409 conflict` until the first is over.
  A save asked for from a private area shows only "Saving edits as videos" on the phone, and no
  notification when it ends, whichever PIN opened the area.
- **`POST /v1/filekey`**: `200 {"fileId","key"}`, or `409 no_vault_key`. The phone picks the id.
- **`POST /v1/jobs/import`** `{"fileId","store":"render","area","name"}`: `204`, then the phone
  fetches the file (§8.17). `name` is for `area=public` only and ignored for a private one, whose
  name is sealed inside it. `store.delete` follows only once the video, its name and the phone's
  record of it are on its disk. A file already in place is never fetched again.
  A fragmented MP4 gets one ordinary index, checked against its samples afterwards. Its edit lists may
  hold only waits and then one stretch at normal speed to the track's end (duration 0, or exactly
  that long); any other list and the file is refused as `bad`.
- **`POST /v1/jobs/import/status`** (the same body, the same access rules): `200 {"state"}` with
  `fetching`, `done`, `unknown` (VB Player was closed since), or `failed` and a `reason`: `gone` (the
  PC has no such file), `unreachable`, `room`, `bad` (not the whole video it should be), or `failed`.
  A PC asks while it waits; asked with `X-VB-Bg: 1` it never keeps a private area open. A phone
  without this route answers 404, which says nothing about the import.
- **`POST /v1/renders/check`** `{"mids"}`: `200 {"private":[...]}`. A video renamed since is found by
  the id that device had for it before, too.

### 8.23 `/v1/offload/*`, `offload.due` and `store.forget` (feature `offload`)

Videos kept only on the store PC (ROADMAP-5 §13; VB Desk's `OffloadWorker` and `OffloadStore`). The PC
may hold **the only copy**. All three routes are for the store PC only (`409 not_store`), need no scope, never
look at one, and are served in `STORE_ONLY` too. **Public videos only, for now:** the owner hasn't
agreed to keep private ones only on the PC. Names are the same everywhere: `fileId` (32 hex), `size`,
`sha256` (the whole file's `listHash`, 64 lower-case hex).

**`GET /v1/offload/plan`** (phone to PC). The PC asks each time it reaches the phone (after `hello` lists `offload`), and
on `offload.due {}` (public class, one key), which the phone queues when the plan has something new.

```json
{"items":[{"fileId":"<32 hex>","kind":"plain","area":"public","mid":"Qn3b…","size":1288490188,"sha256":"<64 hex>"}],
 "expect":["<32 hex>"],"ackDeleted":["<32 hex>"],"ackForgotten":["<32 hex>"]}
```

- `items`: what the PC may fetch. `kind` must be `plain` **and** `area` must be `public`, and `mid` must be in this PC's
  `/v1/library?area=public` with the same `size` and without `stored` (checked unless that answers 404, as in
  the store window). Anything else is refused with `failed`, before a byte of it is read. At most 4,000 (and videos in all).
  The phone makes `sha256`, and hands the PC an offer (`DeskSealed.offer`), before it lists a video. An item stays listed until its video
  is stored **and** has passed its challenge, or is given up; meanwhile the PC reads its copy again in every window.
- `expect`: every video the PC said it stored and whose record or move the phone still relies on: checked, moved,
  brought back but not yet asked to delete. Not: only offered, waiting for deletion, or given up. **Required, `[]` when there is none:** without
  it the PC takes nothing new.
- `ackDeleted`, `ackForgotten`: ids the phone has seen under `deleted` and `forgotten` in an inventory. The PC then stops listing them.
- A `fileId` is random and never used for a second file. An id for which a `store.delete` was ever queued stays retired on the phone for good,
  also when the owner stops waiting or a `store.forget` is cancelled. The PC refuses (`failed`) an id it deleted (while it lists the deletion, and until VB Desk
  is closed) and one it has a note of, for good.

**`GET /v1/offload/file/{fileId}`** (phone to PC): the file's bytes, `200` with `Content-Length`; with
`Range: bytes=<n·1 MiB>-`, `206` from there (the PC goes on after a break). `404 not_found` for an id
not in this PC's plan, and for a video that is private **now** (checked at open and on every Store
change; the stream is cut), whatever scope is open. One video at a time.

**`POST /v1/stored`** (PC to phone) `{"store":"offload","fileId","size","sha256"}`. By then the PC has written
the file, flushed it to the drive, read it back past Windows' memory, found it equal to the plan's
`sha256`, renamed it into place, and written, flushed and read back its record. It can come more than once for one
video. **Whatever the phone answers, the PC keeps the file.** Errors: `"error":"pc_full"`, or `"error":"failed"` (three
pulls didn't match or couldn't be read back, the id is retired or has another, good video, or the item was refused).

**The phone then** sends the challenge (`verify`, §8.18), **one video at a time**: its `reqId` starts running out when it is
queued, and the PC reads the whole file again to answer. It deletes its own copy only when all of this holds, looked at right before the delete, and
again right before Android's prompt opens and after it returns:

- the phone file's whole hash is the plan's `sha256`, computed after `stored`; or its size, modified time and MediaStore generation (with the
  same `MediaStore.getVersion`) are unchanged since such a hash. Without a generation (below Android 11): hash again;
- a challenge for this id passed, made after `stored`, by the current store PC, in this process, under 1 hour ago (`SystemClock.elapsedRealtime`);
- the newest inventory (`epoch`, `seq`) lists it as `ok` with the same `sha256`. The PC sends one after each video it stores;
- its deletion was never asked, it is still public and not in use, and `Store.saveNow()` returned true with the moved record.

Android 11 and later: into Recently deleted, hashed again there before the move counts as done. If the PC's copy turned out not ok meanwhile, the phone
brings the video back from the trash, or tells the owner how, at once. Android 10 and older: every check again
after the permission, with a new whole hash and a new challenge. If the PC can't be reached, nothing is deleted.

**`POST /v1/offload/inventory`** (PC to phone): each time the PC reaches the phone (after it read the plan), after a video was stored,
after `store.delete` and `store.forget`, and when something changed (looked at every 10 minutes). Answer `204`; after
anything else the PC sends again. **Body cap 2 MiB**, read as a stream (about 200 bytes a video).

```json
{"epoch":"kT5…","seq":17,"folder":true,"freeBytes":812345678900,
 "files":[{"fileId":"<32 hex>","state":"ok","size":1288490188,"sha256":"<64 hex>","checkedAt":1765800000000}],
 "deleted":["<32 hex>"],"forgotten":["<32 hex>"]}
```

- `epoch`: random (22 characters), new each time VB Desk starts. `seq` goes up by one with each inventory. They are made and sent one at a time, the folder looked at
  again for each. Only one VB Desk runs at a time for a Windows user (`OneDesk`), so no second `epoch` comes in between. The phone ignores a `seq` not above the last one of the same `epoch`, and an `epoch` it has already seen replaced.
- `folder`: false while the PC's folder isn't here or can't be opened (unplugged, write-protected, in use by another VB Desk). The inventory
  goes out all the same, with every video in it `away` (or `elsewhere`).
- `freeBytes`: left out when it can't be read.
- `files`: every video the PC has a record of, and every id of `expect` that isn't in `deleted`. **An id that isn't listed means nothing.**
  - `fileId`.
  - `state`: `ok` (its last whole read, at `checkedAt`, was right; read every 30 days), `unchecked` (here, to be read soon; plays),
    `damaged` (its bytes changed, or can't be read; what is left can still be fetched), `missing` (the folder is open and has the video's own
    record, without the video), `away` (its folder or drive isn't here; also when the folder that is here never had it, as an older copy of it),
    `elsewhere` (it is in the folder of another phone on this PC: the owner moves it over in Backups), `unknown` (the folder is open, and
    nothing is known of the id). Only `missing` means lost, and even that is shown as "can't be found", never acted on.
  - `size`, `checkedAt` (0: not read yet): left out when the PC has no record of the video.
  - `sha256`: also left out while the PC doesn't know it (its records were lost, and it wasn't read yet). **The phone compares it with its own:** a difference means damaged, whatever `state` says.
- `deleted`: deletions that are done, kept until `ackDeleted`, also across a restart. A deletion is done only when it is listed here.
- `forgotten`: videos given up as asked, kept until `ackForgotten`; also how the deletion of a `missing` one ends. The phone takes it as the end of a deletion too, and says a copy may still
  be on that drive if the PC last called it away. An id can be in `files` too when the plan still expects it: `files` says what is there.
- An id the phone doesn't know: never deleted by the phone on its own. It may be the only copy of a
  video whose record was lost. The owner decides.

**When the PC takes nothing new:** while any video it has a record of, or any id of `expect`, is `away`, `elsewhere` or `unknown`
(an id of `items` the PC never had is no reason), or while its own list can't be read. It says why on its screen; the plan waits. `missing` and `damaged` don't stop it.

**`store.delete {"store":"offload","fileId","sha256"}`** (event, public class, no scope, to the store PC only): the only thing that ever deletes a
stored video. The phone sends it only while one of these is true, looked at **each time it asks**, not only the first:

- (a) the phone file is there, public or private, and is what the PC's copy was made from;
- (b) the brought-back file is there, was checked whole against `sha256`, synced to disk, published and recorded;
- (c) the owner chose, in a dialog of its own, to delete this video for good;
- (d) a newer id of the same video (same `sha256`) has passed every check for deleting the phone file, and is `ok` in the newest inventory.

For (a) and (b) the phone file is published, not in Recently deleted (a trashed one is restored first), and unchanged since its whole hash (size, modified time, generation
and `MediaStore.getVersion`), or hashed whole again. When none holds any more, the phone withdraws the delete and goes on relying on the PC's copy. **A video turning private is never a reason.** One whose only copy is on the PC can't be hidden: the phone says so and offers to bring it back first.

- The PC deletes nothing unless `sha256` is the one in its record (or, without a good record, that of the file itself, read whole).
  After a wrong one the id is in `files` with the PC's own `sha256`, whether `expect` has it or not: the phone stops asking, keeps its record, never uses that id
  as proof, and shows the video under trouble. The same goes for `store.forget`.
- **Neither this nor `store.forget` is ever sticky.** The phone withdraws one from its mailbox as soon as its reason ends. The PC drops one it has held for more than 2 minutes,
  counted from before the poll that brought it, by the monotonic **and** the wall clock (a sleeping laptop can stop the first), or when the wall clock went back. It looks when it starts, and again right before
  the file goes, after any reading. What it read for a deletion counts for 15 minutes while the file is unchanged, so a big video goes when the phone asks again.
- While one may still be running (not confirmed, and withdrawn or last sent less than 5 minutes ago), VB Player itself doesn't delete, trash or replace the phone file, and says why.
- **Several ids of the same video** (same `sha256`): before one goes, the PC reads the file of every other. If one has no good file, the file is renamed to that id instead of deleted
  (a bad one stays beside it), and the id that was asked for is confirmed under `deleted`. A renamed file found in the folder goes first to an id whose deletion wasn't asked.
- It deletes only a video that is here now. One that is `missing` (looked for under another name too) is confirmed under **`forgotten`**: nothing is deleted, and the PC leaves a note,
  as for `store.forget`. So is one the PC has no trace of (no record, part, note or file: a move cancelled before anything came), but only with the folder open, its list readable and
  nothing `away`; the PC refuses that id from then on. For one that is `away` or `elsewhere`, for any other without a trace, or while the folder can't be opened, it does nothing, confirms nothing **and keeps nothing of the request**.
  So a file or drive that comes back never loses a video to an old event.
- The phone asks again, quietly, until the id is under `deleted` or `forgotten` (a mailbox drops an event once it is picked up), each time only if (a), (b), (c) or (d) still
  holds. The owner can stop waiting: that sends `store.forget`.

**`store.forget {"store":"offload","fileId","sha256"}`** (event, public class, no scope, to the store PC only): the owner gave a video up. **It never deletes a video.**

- The PC looks for the file first, also under another name in the folder. If it is there, nothing happens and it is listed with its state; the phone cancels the
  forget, puts the id back in `expect`, and un-retires it unless a `store.delete` was ever queued for it. A `sha256` that isn't the one in the PC's record or note changes nothing either.
- Otherwise (`missing`, `away`, `elsewhere`) the PC's record becomes a small note, the PC no longer waits for it, and the id goes under `forgotten`. One without a trace is confirmed only as for `store.delete`.
- If the file turns up later, the PC keeps it, checks it against the `sha256` and size in its note (other bytes are `damaged`, never a new hash), takes the id out of `forgotten`, lists it with its true state, and shows it on its screen as here again.
- The phone leaves the id out of `expect` from the moment the owner gives it up. While the PC can't write its list, or another VB Desk has the folder, nothing is confirmed: the phone asks again.

**Playing and bringing back:** `fetch` and `put` (§8.17) with `"store":"offload"`, any range up to 8 MiB, also from a folder that can only be read.
When it can't be had, `X-VB-Error` says what is known: `missing` only when the folder is open and has lost the file; `away` (not here now, or nothing is known of it);
`io` (it is here and couldn't be read, or the range is past its end). **None of them means lost.** The PC serves a damaged file too, so
the phone checks a whole file (`listHash`) before it publishes anything. Only the phone whose folder it is gets it.

**On the PC's disk:** `offload\<fileId>.mp4` (or `.mov`, `.mkv`, `.webm`, `.avi`, `.ts`, `.3gp`, by what it is), the video as it was;
`offload\index\<fileId>.json`, one record each (size, hash, date; no names); `offload\<fileId>.part`, on its
way (reaped after a week); `offload\<fileId>.damaged-<n>.*`, a bad copy kept beside the good one that replaced it (it goes when the video is deleted);
`offload\<fileId>.other-<n>.*`, another video that had the same name when two phones' folders became one (never deleted); and a note
to whoever finds the folder. `offload-<phone>.json` in VB Desk's own folder is the second copy of the records, with `deleted`, `forgotten` and the notes, and how it
knows of videos whose drive is unplugged. When that file is there and can't be read, VB Desk never writes over it, takes nothing new and deletes nothing.
Unknown files are left alone; a video with no record is taken in again.

### 8.24 `/v1/ask` (feature `ask`)

What a PC asks to have done to the video **files** (`desk/DeskAsks.kt`, `desk/DeskAskActivity.kt`; VB
Player 4.27.0). **Deleting, moving into the vault and putting back in the gallery always wait for the
owner's tap on the phone**, also where Android lets VB Player do it by itself. The work is then done by
the phone's own code (`ui/VideoActions`), with Android's own questions. A rename can be undone, so it
is made at once where Android allows it (vault files, VB Player's own videos, All files access), and
waits for the tap where Android wants to ask.

```
POST /v1/ask
{"v":1,"area":"public","id":"q3Jk0x8mW1u2Yt5bVv7cAa","kind":"rename","items":[{"mid":"…","name":"Goal"}]}
200 {"id":"q3Jk…","kind":"rename","state":"waiting","total":1,"done":0,"failed":0,"canAsk":true}
```

- `kind`: `delete`, `hide` (into the vault), `unhide` (back in the gallery), `rename` (each item has its
  new `name`; the file's own type is kept). 1 to 500 items, each video once. Body cap 256 KiB.
- `state`: `waiting` (for the owner), `working`, `done` (`done` and `failed` say how many), `denied`,
  `ended` (taken back, replaced, ran out after 10 minutes, or Desktop access went off). `canAsk` false:
  notifications are off on the phone, so the owner sees nothing.
- `GET /v1/ask/{id}`: how it stands; the PC asks every 1.5 s or so. `POST /v1/ask/{id}/cancel`: takes it
  back while it waits. The same `id` sent again gives the same request.
- A device has one request waiting: a new one takes its place. While one is being done: `503 busy`.
- A mid not known in the area: `422 op_failed` with `failed` (its index) and `opCode` `not_found`; a video
  kept only on the PC, or one that can't be moved or renamed: `invalid`. Nothing is asked then.
- **Private** requests need a REAL or DECOY scope (else the unknown-route 404), live only in the epoch
  they were made in, and end with it while they wait; one the owner has said yes to is finished. Under
  DECOY no mid is known, so every answer is that of an empty REAL area. Asking for the state never counts
  as use of the area.
- **On the phone:** the notification says who asks and, for public videos, what for; never which videos,
  nothing on the lock screen, and nothing at all about a private request in a decoy session. The screen
  has the rules of `DeskConfirmActivity` (never over the lock screen, no screenshots, not in the recent
  apps, no tap through another app's window). It names private videos only while the private area is open
  on the phone.
- In memory only, never logged. After a rename a video has another `mid` (§7): read the library again.

## 9. Routes kept for later milestones

None of these exist in M1 to M3. Such a phone answers each with 404 `not_found` (the paths are not
routed), and `features` does not list them. `/v1/ops` (M4) is now built (§8.15), as are the
mailbox, `put` and `sealed` routes of ROADMAP-5 wave 1 (§8.16 to §8.18) and the backup and remote
routes of wave 2 (§8.20, §8.21). Each one keeps every rule of §8, and private writes
are allowed only in a REAL scope (§8.7).

- **`POST /v1/ops`** (M4): built; see §8.15. It has no global `baseRev`: each op carries its own
  `expect`. Edits through `trySaveEdit` (`edit.save`, M5) stay reserved.
- **`/v1/jobs`** (M6): built; see §8.22.
- **`POST /v1/filekey`** (M7): built; see §8.22.
- **`/v1/catalog`** (M8): Found scenes and Taste ops.

## 10. Logging

- **Phone:** in release builds the desk server writes **no per-request log**. Debug builds MAY
  log `method`, the route **template** (`/v1/media/:mid`), status, byte count, duration, the
  peer's address and the device's fp cut to 8 hex characters.
  - Never in any log: names, URIs or paths, folders, mids, `VideoRef.key`, PINs, codes, proofs,
    `midKey`, full fingerprints, request bodies or query strings.
  - Exceptions are logged by class name only.
- **Phone's break-in log:** a wrong PIN from a PC or TV (M3) is recorded with the time, as phone
  attempts are, and shown as "PC <name>: wrong PIN" or "TV <name>: wrong PIN" (§8.12.5). A PIN
  is never logged anywhere.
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
| Screen capture or screen sharing on the PC | Private windows use `WDA_EXCLUDEFROMCAPTURE` (M3, §8.13). On the TV, `FLAG_SECURE`, and private players' sound can't be captured (`ALLOW_CAPTURE_BY_NONE`). |
| Someone who walks up to an open PC or TV later | The scope ends on idle (at least 1 minute), at 2 hours, on Windows lock or sleep, and when the TV app leaves the screen (§8.7, §8.13). |
| Someone guessing PINs from a paired device | The phone's own counter and backoff (§8.12.2), 5 tries per minute, the break-in log, and the tap on the phone even for a right PIN. |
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
- **M3 (private area, PC and TV), exactly as §8.7 to §8.14 say:**
  - Phone:
    - `DeskScopes` (NONE, PENDING, REAL, DECOY in memory; idle `max(lockAfterMs, 1 min)`, 2 h cap).
    - `POST /v1/unlock` with `Privacy.classify`, the shared `PinAttempts` backoff and the
      keyguard-gated Allow/Deny prompt.
    - `POST /v1/lock` (always 204) and `GET /v1/changes` (25 s long poll, rev suppression).
    - `library?area=private` with `folders` and `vaultFolder`; private mids and thumbnails only
      under REAL; hidden-in-place videos streaming like vault files.
    - `LockCause` with the chained `lockHooks`, the Store `Viewer` overloads, the device kind and
      the break-in log entry.
  - VB Desk: the memory-only `PrivateMirror`, the PIN pad, `SessionWatch` (WTS plus polling),
    `CaptureGuard`, fixed window titles and no crash dumps.
  - VB TV: the PIN pad, lock on stop, leave and screen off, and the private screens under
    `FLAG_SECURE`.
  - The §8.14 tests, including DECOY parity and the phone's own behaviour being unchanged.
- **M4 to M8:** writes through `/ops` with an `expect` per op (built, §8.15), phone renders through `/jobs`, PC renders with
  sealed `.vbv` through `/filekey`, and `/catalog`. Each keeps every rule above, and private
  writes are allowed only in a REAL scope.
