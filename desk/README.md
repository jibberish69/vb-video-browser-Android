# 🖥 VB Desk

The Windows app for VB Player: your phone's **public** videos on a PC, a player, and a wall of 1 to
12 tiles looping your clips. The phone stays the only place your library lives; VB Desk talks to
it over the home Wi-Fi with pinned mutual TLS (the protocol and threat model are in
[`docs/DESK.md`](../docs/DESK.md), the plan in [`docs/DESK-PLAN.md`](../docs/DESK-PLAN.md)).

The private area isn't on the desktop yet (that's M3), so nothing private is ever shown or sent.

## On Windows

1. Install **VLC 3.x, 64-bit** from videolan.org (the usual installer). VB Desk plays through it;
   without it, VB Desk still opens and says VLC is missing.
2. Install a **JDK 17 or newer** (for example Temurin 17, 64-bit).
3. From the repository's root folder:

   ```
   ./gradlew -p desk run          # start VB Desk
   ./gradlew -p desk packageMsi   # build an installer in desk/build/compose/binaries/main/msi/
   ```

   (`gradlew.bat -p desk run` in a Windows command prompt.)

### Without building it

The `VB-Desk-1.0.0-windows.zip` build holds one jar with the Windows parts and
`Start VB Desk.bat` (from `desk/windows/`). Install VLC 3.x and Java 17 or newer (both 64-bit),
unzip, and double-click `Start VB Desk.bat`. The jar is built on any machine with
`./gradlew -p desk -Pvbdesk.windows packageUberJarForCurrentOS` (its file name says the build
machine's OS, but with `-Pvbdesk.windows` the parts inside are the Windows x64 ones).

## Pairing

On the phone: VB Player → Settings → 🖥 Desktop access → turn it on → 🤝 Pair a PC. It shows an
address, a code and its fingerprint. In VB Desk, type the address, check that the fingerprint
VB Desk shows is the one on the phone, then type the code. VB Desk's own fingerprint is shown too,
and the phone shows it once paired.

## What it keeps on the PC

In `%APPDATA%\VB Desk` (`~/.config/vbdesk` on a non-Windows development machine):

- `identity.p12`: this PC's key and certificate (EC P-256), with its password in
  `identity.pw.dpapi`, sealed by Windows DPAPI for your Windows user. If DPAPI can't be used,
  VB Desk says so and saves nothing, rather than saving the password unsealed.
- `phones.json.dpapi`: the paired phone's fingerprint, name and address, sealed the same way.

Nothing about any video is written to disk: the library, the names and the pictures stay in
memory. libVLC gets the phone's bytes through callbacks, never a link, runs without a media
library, recent list or log, and the window title never names a video. The JVM writes no crash
dump or hs_err file.

## Tests

```
./gradlew -p desk test
```

Plain JVM tests, headless (no window, no libVLC): pairing proofs against the DeskMath test
vectors, PhoneClient against a local mutual-TLS stand-in for the phone (including a phone with the
wrong fingerprint), the loopback links (token, Range passed through, refusals), the wall's queue,
and the identity and phone list on disk. CI runs them on Linux and Windows
(`.github/workflows/vb-desk.yml`).

This build is apart from the Android one: the root `settings.gradle.kts` doesn't include it. It
compiles a few of the phone's own plain files as they are (`data/Models.kt`, `player/Logic.kt`,
`util/Format.kt`, `net/HttpCore.kt`, `net/Bridge.kt`, `desk/core/*`), with two small stubs for
Android's `Parcelable` and `@Parcelize`.

## Still to check by hand

- The M2 gate: CPU with 9 wall tiles on a real Windows PC. Starting it with the environment
  variable `VBDESK_VLC=links` plays through the loopback links instead of callbacks, to compare
  the two (with a system proxy set in Windows, check then that nothing reaches the proxy).
