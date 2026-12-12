# VB PC Vault | Clip studio

Cut, rearrange and repeat sections from one video. Keep the original, an editable draft and two encrypted outputs. The phone copy is sized for playback, and the master keeps the source resolution with even-pixel padding where needed.

## Open the app

For the portable Windows app, extract the whole ZIP into a new folder and open **VB-PC-Vault.exe**. Keep the accompanying files together. This preview is unsigned. You do not need Python for the portable app.

Editing needs FFmpeg and FFprobe. Playing a clip also needs FFplay. Install a full build with libx264, AAC, ALAC, the concat demuxer, scdet and the gradients filter. Choose **Video tools** or **Set up video tools**, select the trusted FFmpeg folder or its bin directory, check all three paths and click **Apply**. This choice lasts until the app closes. To use the same installation each time, put ffmpeg.exe, ffprobe.exe and ffplay.exe on PATH or under `ffmpeg\bin` beside the executable or source launcher. Restart the app after installing them. The media tools are separate installations. You can receive and import encrypted videos without them.

To run the source on Windows, install Python 3.12 with Tcl/Tk, pip and the Python launcher. Extract the source to a writable folder, open the desktop directory and run **Start-VB-Vault.cmd**. Setup asks before installing the cryptography package in a private environment inside that directory.

On Linux with Python 3.12+, Tk and the media tools installed, run `python3 -I vault_start.py` in a desktop session. You can also use a virtual environment on either platform. Run `python -m pip install -r requirements.txt` inside it and then `python vault_gui.py`.

## Try it without a phone

Choose **Try sample video** on the locked screen. The app creates three short animated scenes locally in a separate temporary vault. The receiver, imports and external edit versions are disabled during the demo. Double-click the selected video. Choose **Find scenes**, then **Scan video** and **Add selected**. You can also load the three premarked clips with **Add all** instead. Select the last scene, click **Up**, set **Plays** to 2 and click **Update clip**. The original runs nine seconds. The new sequence runs twelve. Choose **Render sequence** and play the selected result. **End demo** or closing the app removes the temporary project during normal shutdown. Any ordinary movie copy you explicitly save elsewhere stays there.

## Start a real project

Choose the private PC vault folder and open the matching phone key backup, or enter the 34 recovery words. Compare the fingerprint with the one on your phone. Keep the recovery information private. A new PC vault must use the same key as the phone for encrypted transfers.

**Add PC video** registers the original in place. It remains an ordinary file in its existing location. The registration records its content revision. Register the video again if it changes. **Import .vbv** verifies an encrypted phone export and adds it to the vault. You can also receive a video over a trusted private network. Upload the entire video before playing or editing.

Use Ctrl+F to search by title or ID, sort by a column heading, or select **Drafts only** to resume an edit. Double-click a row or press Enter with a video selected. **Make a cut** remains available for a quick single range.

## Find and review scenes

Turn on **Frames** to show a filmstrip of the current timeline view. Click a thumbnail to move to the sampled time. Zoom in to refresh the filmstrip for a smaller area.

**Find scenes** checks the whole video or just the selection for changes between shots. Raise sensitivity for more suggestions or increase the shortest scene length to ignore rapid changes. These two settings and the filmstrip preference are remembered per vault. Scanning stops at 47 boundaries or times out after at most ten minutes. Try a shorter selection for long videos. Detected cuts are suggestions and may miss gradual changes or pick up flashes.

Click the scenes to keep or use **Invert** to reverse the selection. Append to your sequence or replace it. Review the cuts and undo if needed. Canceling a scan or closing the review leaves the sequence alone.

## Make an edit

Drag the gold playhead or the two selection handles. Zoom in to five or fifteen seconds, one minute or five minutes for finer placement. Fit shows the whole source. Use **Set In** and **Set Out**, the I and O keys, or type seconds or a clock time such as `1:03.250`. Press Enter in a time field to seek there. Out is exclusive. The frame buttons step by a nominal frame interval, which can differ from actual timings on variable-frame-rate video.

Choose **Add clip** to append the selection. **Next range** starts a new selection at the current Out point. **Full** selects the entire video. **Reset** returns to the selected clip or the initial range. To change an existing clip, select its row, edit the times, name or play count, and choose **Update clip**. The editor checks for unapplied changes before saving, switching clips, rendering or closing.

Use **Saved clips** to load an enabled clip included with the video, or **Add all** to append all eligible clips in their stored order. A phone export must contain the clip metadata. The desktop app cannot recover edits that never left the phone. A rendered sequence also carries a clip marker for each play in the encrypted movie metadata so it can be re-edited on this PC.

For a highlights reel, add only the material to keep. To remove unwanted scenes instead, add only the scenes to remove and choose **Keep gaps** once. It keeps everything outside those intervals in source order. It combines overlapping exclusions and ignores repeat counts. Undo restores your previous list.

Move rows up or down, duplicate, remove or split at the playhead. **Plays** ranges from 1 to 9. A split preserves the playback order of repeated sections. The strip above the rows shows their relative lengths. Click it to jump to that point in the sequence. The limit is 48 plays and 12 hours of output per sequence. Use one source video at a time.

**Preview clip** and **Play sequence** open FFplay. A new player opens for each section, so there can be a pause between scenes in preview. Use **Stop** in Clip studio to end a loop or the entire preview. Render for a continuous result. **Settings & keys** lets you choose jump length, new selection length, loop behavior, autosave, timeline color and the phone copy size. It also lists keyboard shortcuts. Settings are saved per vault. No media title, key or edit time goes into the preferences file.

## Keep your edits

**Save draft** or Ctrl+S saves one encrypted working draft for the source. Reopen that source to continue. Autosave is optional and applies after changes to the sequence. It does not save every keystroke. Undo and redo retain up to 100 changes in the current session.

**Versions → Earlier drafts** keeps up to five distinct previous saves, including autosaves. Pick a version and review its duration and clip count before restoring it. If the current draft fails verification, normal saving is disabled. Restoring a verified draft after confirmation preserves a separate copy of the damaged file and enables saving again.

Choose **Versions → Save encrypted copy** for a separate, verified `.vbedit` snapshot. Give each version a new filename. The app refuses to overwrite an existing file. **Versions → Restore encrypted copy** checks the key, source ID and duration before replacing the sequence with your confirmation. Undo can reverse the restore. Preserve the original video, its vault catalog and matching key. A different upload of the same movie may have a different ID. A version contains editing decisions only. Keep an independent backup of the vault and key.

## Render and transfer

**Mute both exports** removes the audio from both new videos for this render. Preview audio and the original are unchanged. The main window shows the render stage and elapsed time. **Cancel render** stops an in-progress sequence render and cleans up unfinished work. Wait for cleanup before exiting.

**Render sequence** saves the working draft when available, then creates an encrypted master and a 720p or 1080p maximum phone copy. Smaller sources are not enlarged. Both outputs use H.264 and AAC when audio exists. The renderer supports SDR. The selected input must contain readable frames in every range. The visual editor supports common self-contained MP4/MOV, MKV/WebM and AVI files. Damaged, unsupported or atypical files may fail. The editor can preview material without writing a decrypted movie to disk. Rendering uses temporary unencrypted disk space, including a decoded copy of an encrypted source. Use a private computer with sufficient free space. Temporary files are normally removed when the render finishes. Interrupted work can remain until a later cleanup.

Select the completed master and choose **Save encrypted phone copy**. In a compatible VB Player private area, use the PC vault option to import an encrypted PC video from a folder. This transfers a rendered video. Android project restoration and remote multi-range editing are outside this package. **Save video copy** creates a regular unencrypted file after confirmation.

To receive from the phone, select this PC's trusted private network address and start the receiver only while needed. Enter its displayed address in VB Player. A loopback address works only on this computer. The desktop receiver uses HTTP with encrypted video envelopes and authenticated requests. Sizes, timing, opaque IDs and requested cut times can be visible on the network. Keep the receiver off public networks. The local preview listener is separate and temporary. See the [transfer protocol](../docs/PC-VAULT.md) for details. Close the editor and choose **Lock** to clear the catalog and stop listening after active jobs finish.

## Single cuts and phone transfers

Unlock the vault and select a video. Use **Find by name or ID** to search or narrow the list to vault videos, registered PC sources, or finished masters. Choose **Make a cut…** and enter the start and end in seconds or clock time. For example, `1:03.250` means one minute and 3.250 seconds. For a vault video exported from VB Player, select an enabled clip from **Saved phone clip** to fill in both times. The list uses the clips included with that export. **Cut duration** updates as you select a clip or type. Adjusting a time clears the clip selection and leaves the original saved clip intact.

Under **Phone copy**, choose 720p for a smaller file or 1080p for more detail when the source allows it. The phone video fits within 1280 × 720 or 1920 × 1080, with those limits reversed for portrait video. Smaller videos keep their size. Each PC vault shares the size between Clip studio and Make a cut after a successful desktop render. The initial choice is 720p. Changing it leaves previous cuts and phone requests alone.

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
