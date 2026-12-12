# VB Player PC vault

Use your PC to receive encrypted Android videos, cut one range from an original on either device, and save a PC master and a smaller private phone copy. The companion works alongside your existing Video Browser PC library. Register an ordinary PC file to cut it from Android without uploading it from the phone.

## Start on Windows

The Windows CI artifact, **VB-PC-Vault-Windows**, contains an unsigned desktop application. Extract the whole ZIP to a folder and open **VB-PC-Vault.exe** with its accompanying files. Receiving and importing vault videos works without Python installed. For cutting and playback, install a full FFmpeg build with libx264. Put ffmpeg.exe, ffprobe.exe and ffplay.exe on PATH and reopen the companion.

To run from source instead, install Python 3.12 with Tcl/Tk. From this desktop directory in PowerShell, run

```powershell
py -3.12 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe vault_gui.py
```

On Android, open VB Player’s real private area, then PC vault. Create the key if needed. Save the passphrase-protected backup or record the 34 words. In the Windows app, select a folder private to your Windows user and unlock it using either backup. Compare the key fingerprint shown by the two devices. The key is entered again after reopening the desktop app. The separate Video Browser 2.4 APK opens the browser interface and cannot send these vault jobs.

## Cut directly on the PC

Unlock the vault and select a video. Use **Find by name or ID** to search or narrow the list to vault videos, registered PC sources, or finished masters. Choose **Make a cut…** and enter the start and end in seconds or clock time. For example, `1:03.250` means one minute and 3.250 seconds. For a vault video exported from VB Player, select an enabled clip from **Saved phone clip** to fill in both times. The list uses the clips included with that export. **Cut duration** updates as you select a clip or type. Adjusting a time clears the clip selection and leaves the original saved clip intact.

Under **Phone copy**, choose 720p for a smaller file or 1080p for more detail when the source allows it. The phone video fits within 1280 × 720 or 1920 × 1080, with those limits reversed for portrait video. Smaller videos keep their size. Each PC vault remembers the limit after a successful desktop cut. The initial choice is 720p. Changing it leaves previous cuts and phone requests alone.

The PC keeps the source, saves the encrypted master and phone copy, and selects the finished master.

Select **Save encrypted phone copy…** to put the verified `.vbv` on a USB drive or another folder. On the phone, open **Private → PC vault → Edit a video on the PC… → Import an encrypted PC video from a folder**. Both devices must use the same vault key. This also works for completed cuts requested over Wi-Fi. To export an unencrypted MP4 from a master, select **Save video copy…** and confirm the export. The same command saves the original format for an imported vault video.

## Make a cut from Android

1. On the PC, select its home network interface and start the Wi-Fi receiver. Use the displayed address on the phone. A private-network Windows Firewall permission may be needed for an inbound connection. No router port forwarding is needed.
2. For a PC original, register the file and copy the source ID. For a phone original, send it from VB Player’s private area over Wi-Fi. The phone preselects the last confirmed upload. You can also export encrypted files on the phone and import them into the PC vault from a folder.
3. Open the PC cut screen in VB Player. Enter the source ID when needed and the start and end in seconds. Choose **Render and save both copies**. The PC keeps the master in its vault. Android imports the verified smaller copy into **Private → Saved from other apps**. A saved request can retrieve the same cut after an interruption. Existing files and ordinary originals are preserved.
4. Refresh the PC vault window to find the master. Select it and export a normal MP4 only when you want a plaintext copy. The phone can also import a completed encrypted video from a folder.

An Android request renders one precise range from SDR video. It encodes an H.264 master at source dimensions and an H.264 phone copy fitted to 720p, with AAC when the input has audio. The CLI also supports a standalone PC cut. An upload in progress may need to restart if Android exits. Repeat uploads consume network bandwidth. Verified identical data and metadata occupy one catalog entry. Plaintext render scratch space is needed on the PC and is cleaned after a normal render or on a subsequent cleanup after interruption. Returned videos have the same app-private storage protection as other VB Player private videos. A full encrypted Android vault, a seekable PC preview inside the cut form, and multi-range remote projects are separate features.

## Command line

Run these from the same directory with the virtual environment's Python. Omitting `--backup` prompts privately for recovery words. A backup passphrase is also entered at a hidden prompt. The default vault folder is `VB-PC-Vault` in your home directory. Use the same `--root` for each invocation if you select another folder.

```powershell
.\.venv\Scripts\python.exe vb_vault.py --backup phone.vbkey serve --listen (Read-Host "PC Wi-Fi address")
.\.venv\Scripts\python.exe vb_vault.py --backup phone.vbkey register "D:\Videos\Example.mp4"
.\.venv\Scripts\python.exe vb_vault.py --backup phone.vbkey import .\incoming\example.vbv
.\.venv\Scripts\python.exe vb_vault.py --backup phone.vbkey jobs
.\.venv\Scripts\python.exe vb_vault.py --backup phone.vbkey cut --source "D:\Videos\Example.mp4" --start-ms 1100 --end-ms 4400 --master master.mp4 --android-copy phone.vbv
```

The Wi-Fi service exposes only vault operations and registered source IDs. By default the CLI binds to loopback. Specify the PC's private interface to accept phone requests. The desktop GUI uses the existing HTTP protocol over a trusted LAN. The CLI can serve HTTPS with `--cert` and `--tls-key` when Android trusts the configured certificate. See the [wire protocol](../docs/PC-VAULT.md) for what the network can observe.

Run `python -m unittest discover -s . -v` from this directory to check encryption interoperability, desktop storage, render boundaries and the HTTP round trip.

### Play a phone video on this laptop

1. In the phone's private library, select one or more local videos and open
   **Send to the PC vault**. For a video outside VB Player's private library,
   first add a copy there using the app's normal private import.
2. Unlock VB PC Vault on the laptop with the matching backup, select the
   laptop's address on trusted Wi-Fi or a private Tailscale network, and start
   the receiver. Enter that address on the phone and tap **Send encrypted to
   laptop**. The phone retains its original.
3. Select the received item on the laptop and choose **Play on this PC**.
   FFplay (from the full FFmpeg build) handles compatible MP4/MOV,
   Matroska/WebM, and AVI containers. Playback is local to the laptop via a
   temporary loopback listener. The vault asset stays encrypted and the app
   does not write a plaintext playback file. Stop playback or lock the vault
   to close that listener. An explicit **Save video copy** operation writes an
   unencrypted copy to a location you select and does not replace a file.

Wait for the encrypted upload to finish before playing. Use the address
shown in the receiving PC Vault window. The Movies & TV service has a
separate address.
