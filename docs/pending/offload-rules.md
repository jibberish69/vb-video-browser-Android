# Item 11: rules between phone and PC, version 2 (overrides DESK.md §8.23 where they differ)

Public videos only. "Phone file" = the video on the phone. "PC copy" = the file in offload/.

## Deleting the PC copy
D1. The phone sends `store.delete` only if one of these is true at that moment:
    (a) the phone file is still there, public or private, and is what the PC copy was made from;
    (b) a brought-back file is whole-hash checked against sha256, synced to disk, published and recorded;
    (c) the owner chose, in a dialog of its own, to delete this video for good.
    Turning private is never a reason by itself. A video whose only copy is on the PC can't be hidden:
    the phone says so and offers to bring it back first.
D2. `store.delete` carries the sha256 the phone means; the PC deletes nothing on a mismatch.
D3. Giving up on a lost video is a different request: `store.forget` {store, id, sha256}. The PC scans, and
    drops the record only if the file is missing (not away, not elsewhere). If the file is there it does
    nothing and lists it. The phone cancels a queued forget as soon as an inventory lists the id as ok,
    unchecked or damaged.
D4. A deletion is done only when an inventory lists the id under `deleted`. Until then the phone asks again.
    `deleted` keeps an id until the phone acknowledges it (in its next plan, `ackDeleted`).
D5. An id is retired from the moment its deletion is first asked. It is never proof of anything again; a new
    move of the same video gets a new id.

## Deleting the phone file
P1. All of these, checked right before the delete, and again right before Android's prompt opens:
    - its whole hash equals the plan's sha256, computed after the PC said `stored`; or size, modified time and
      MediaStore generation are unchanged since such a hash. Below Android 11, where there is no generation,
      hash again;
    - a passed challenge for this id from the current store PC, in this process, under 1 hour ago by
      SystemClock.elapsedRealtime, made after `stored`;
    - the newest inventory (by epoch and seq) lists it as `ok` with the same sha256, and nothing newer says otherwise;
    - no deletion of this id was ever asked;
    - it is still public, not in use, and Store.saveNow() returned true with the moved record.
P2. A prompt left open: the checks run again when it returns, before anything counts as done. Ask for a few
    videos at a time, and prefer Android's trash, so a late change can still be taken back. If the PC copy
    turned out not ok meanwhile, bring the file back from the trash or tell the owner how, at once.

## Inventory (PC to phone)
I1. `{epoch, seq, folder, files:[{id, state, sha256, bytes, checkedAt}], deleted:[id]}`. epoch: random, new each
    time VB Desk starts. seq: increasing. Built and sent under one lock. The phone ignores an older seq of the
    same epoch, and an epoch it has already seen replaced.
I2. state: ok, unchecked, damaged, missing, away, elsewhere (in another phone's folder on this PC), unknown.
    Only an explicit `missing` means lost, and even that is shown as "can't be found", never acted on.
    An id that isn't listed means nothing.
I3. The plan gains `expect: [id...]`: every id the phone believes is there. The PC answers each one in `files`.
    While any of them is away, elsewhere or unknown, the PC takes no new videos and says why.
I4. missing only if this folder has the video's own record; otherwise away or unknown.
I5. The inventory also goes out when the folder can't be opened or read: folder:false, states away. freeBytes is
    left out when it can't be read.
I6. A fetch that fails says what is known: `missing` only when the folder is open and the file isn't in it;
    otherwise `away` or `io`. No fetch error ever means lost.

## Settled after questions from 3A
S1. Names everywhere, events, plan and inventory: `fileId`, `size`, `sha256`. Not `id` or `bytes`. `expect`,
    `deleted`, `forgotten`, `ackDeleted` and `ackForgotten` are lists of fileId. One name each, no aliases:
    neither half has shipped.
S2. A forget is confirmed under its own list, `forgotten`, not under `deleted`, and acknowledged with
    `ackForgotten`. The phone leaves the id out of `expect` from the moment the owner gives up, and puts it back
    if the forget is cancelled (D3). A forget is not a deletion: cancelling it un-retires the id.
S3. A forget for an id that is away, elsewhere or unknown (a dead or lost drive) is also confirmed under
    `forgotten`: the PC keeps a small note of it, stops counting it when it decides whether to take new videos,
    and deletes nothing. If the file turns up later, the PC keeps it, lists it with its true state, and shows it
    on its own screen as a found video. A phone that no longer knows the id never asks for its deletion by itself.
    This replaces the last part of D3's "only if the file is missing (not away, not elsewhere)": the record of a
    file that may still exist becomes a note, and is never the reason to delete the file.
S4. `expect`: every id the PC said it stored and whose record or move the phone still relies on: checked, moved,
    brought back but not yet asked to delete. Not: only offered, or waiting for deletion.
S5. store.delete and store.forget go as public-class events, addressed to the store PC only, with no name, title
    or path in them. The PC accepts them without a scope, from the owning phone only.
S6. Android 10 and older, no trash: after Android's permission every check runs again, with a whole hash and a
    PC challenge made after the permission, and only then the delete. If the PC can't be reached, nothing is
    deleted. Android 11 and later: the file is hashed again in Recently deleted before the move counts as done;
    until the PC has confirmed, it shows as waiting, and the owner is told not to empty Recently deleted.
S7. MediaStore generation counts only together with an unchanged MediaStore.getVersion; otherwise hash again.

## Settled after questions from 3B
S8. Only one VB Desk runs at a time for a Windows user. A second start shows the first one's window, or says VB
    Desk is already open, and quits before it opens a folder or talks to a phone. Rule I1 stays as it is.
S9. A store.delete that is right (D1, D2) but whose file is `missing` is confirmed under `forgotten`: the PC
    deletes nothing and leaves a note, as in S3. While the file is away, elsewhere or unknown, or the folder can't
    be opened, nothing is confirmed and the phone goes on asking quietly; the owner can stop waiting, which sends
    store.forget. The phone takes `forgotten` as the end of a deletion too, and says that a copy may still be on
    that drive if the PC last called it away.
S10. A store.delete or store.forget whose sha256 isn't the PC's own changes nothing. The PC lists the id in `files`
    with its own sha256, also when `expect` doesn't have it. The phone then stops asking, keeps its record, never
    uses that id as proof, and shows the video under trouble; the owner may drop the record there.
S11. `expect` is always sent, [] when empty. An id under `forgotten` may also be in `files`: `files` says what is there.

## Settled after the second review of 991f423 (these override anything above that differs)
S12. D1 is about NOW, at every ask, not only the first. (a) and (b) hold only while the phone's file is published,
    not in Recently deleted, and unchanged by S7 or hashed whole again. A trashed file is restored first. If that no
    longer holds, the phone withdraws the delete and keeps relying on the PC copy.
    New case (d): a newer id of the same video (same sha256) has passed P1 and is listed `ok` in the newest inventory.
S13. store.delete and store.forget are never sticky. The phone withdraws one as soon as its reason ends. The PC
    drops one it has held for more than 2 minutes, checked when it starts and again right before the file goes
    (after any hashing). Measure with the monotonic clock AND the wall clock, and drop if either says too old or the
    wall clock went back: a sleeping laptop can stop the monotonic one. The phone just asks again.
    While a store.delete may still be running (not confirmed, and withdrawn or last sent less than 5 minutes ago),
    VB Player itself doesn't delete, trash or replace the phone's file, and says why.
S14. An id for which a store.delete was ever queued stays retired for good, also when the wait is given up (S9) or a
    forget is cancelled. S2 and D3 un-retire only an id that never had one.
S15. Two ids, same sha256: before deleting one, the PC checks that every other id with that sha256 whose deletion
    wasn't asked is present and hashes right. If one isn't, the file is renamed to that id instead, and the asked id
    is confirmed under `deleted`. A renamed file found on disk goes first to an id whose deletion wasn't asked.
S16. A delete or forget for an id the PC has no trace of (no record, .part, note or file): only with the folder
    open, its list readable and nothing `away`, the PC retires the id, refuses it from then on, and confirms it
    under `forgotten`. Otherwise it confirms nothing. This narrows S9's "unknown".
S17. A given-up video that turns up is checked against the sha256 and size in its note, never given a new hash.

## As built on the PC (8080272), accepted
S15 also counts an id whose deletion was asked as needing a good copy, but last: the phone may have withdrawn it.
S13: a whole read made for a deletion counts for 15 minutes while the file is unchanged, so that a big file can be
    deleted at a later ask. S13 is about videos kept on the PC, not saved renders.
S18. Any id with a given-up note is refused if offered again: the phone gets `failed` and uses a new id.
