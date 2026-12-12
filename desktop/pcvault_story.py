"""Non-destructive edits for one video, with encrypted draft recovery."""
from collections import deque
from contextlib import contextmanager
from dataclasses import asdict, dataclass, replace
from itertools import chain
import json
import os
from pathlib import Path
import re
import secrets
import shutil

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from vb_vault import _new_output
from pcvault_crypto import _derive
from pcvault_jobs import Busy, _atomic_file, _id, _render_lock, _sync_directory


MAX_RANGES = 48
MAX_TOTAL_MS = 12 * 60 * 60 * 1000
MAX_REPEAT = 9
MAX_NAME = 240
_MAX_DRAFT_BYTES = 64 * 1024
_MAGIC = b"VBS1"
_HISTORY_LIMIT = 5
_REVISION = re.compile(r"[0-9a-f]{16}-[0-9a-f]{16}\.vbedit")


def _check_duration(duration):
    if type(duration) is not int or not 0 < duration <= 1 << 53:
        raise ValueError("The video needs a positive duration in milliseconds.")


class _DurationChanged(ValueError):
    """The active draft is authentic but belongs to a different video duration."""


@dataclass(frozen=True, slots=True)
class Part:
    """A source time range, including start and excluding end, in milliseconds."""
    start: int
    end: int
    name: str = ""
    repeat: int = 1

    def __post_init__(self):
        if type(self.start) is not int or type(self.end) is not int or not 0 <= self.start < self.end:
            raise ValueError("Choose an end after the start, in whole milliseconds.")
        if type(self.repeat) is not int or not 1 <= self.repeat <= MAX_REPEAT:
            raise ValueError(f"Choose 1 to {MAX_REPEAT} plays per clip.")
        if (type(self.name) is not str or len(self.name) > MAX_NAME
                or any(ord(c) < 32 or 0xd800 <= ord(c) <= 0xdfff for c in self.name)):
            raise ValueError(f"Use a single line of at most {MAX_NAME} characters for the clip name.")


class Story:
    """Immutable snapshots make validation, bulk edits and undo all-or-nothing."""

    def __init__(self, duration_ms, parts=()):
        _check_duration(duration_ms)
        self._duration = duration_ms
        self._parts = self._checked(parts)
        self._past = deque(maxlen=100)
        self._future = []

    @property
    def duration_ms(self):
        return self._duration

    @property
    def parts(self):
        return self._parts

    @property
    def ranges(self):
        return tuple((p.start, p.end) for p in self.parts for _ in range(p.repeat))

    @property
    def total_ms(self):
        return sum((p.end - p.start) * p.repeat for p in self.parts)

    @property
    def can_undo(self):
        return bool(self._past)

    @property
    def can_redo(self):
        return bool(self._future)

    def _checked(self, parts):
        result = []
        count = total = 0
        try:
            for part in parts:
                if type(part) is not Part:
                    raise ValueError("Expected a storyboard clip.")
                if part.end > self.duration_ms:
                    raise ValueError("The clip extends past the end of the video.")
                count += part.repeat
                total += (part.end - part.start) * part.repeat
                if count > MAX_RANGES:
                    raise ValueError(f"Use up to {MAX_RANGES} clips, including repeats.")
                if total > MAX_TOTAL_MS:
                    raise ValueError("Keep the finished video within 12 hours, including repeats.")
                result.append(part)
        except TypeError:
            raise ValueError("Expected a sequence of storyboard clips.") from None
        return tuple(result)

    def _commit(self, parts):
        current = self._checked(parts)
        if current == self._parts:
            return False
        self._past.append(self._parts)
        self._parts = current
        self._future.clear()
        return True

    def _index(self, index):
        if type(index) is not int or not 0 <= index < len(self.parts):
            raise ValueError("Select a clip in the storyboard.")
        return index

    def add(self, part):
        return self.extend((part,))

    def extend(self, parts):
        return self._commit(chain(self.parts, parts))

    def replace(self, index, part):
        self._index(index)
        return self._commit(self.parts[:index] + (part,) + self.parts[index + 1:])

    def delete(self, index):
        self._index(index)
        return self._commit(self.parts[:index] + self.parts[index + 1:])

    def move(self, index, new_index):
        self._index(index)
        self._index(new_index)
        changed = list(self.parts)
        changed.insert(new_index, changed.pop(index))
        return self._commit(changed)

    def duplicate(self, index):
        part = self.parts[self._index(index)]
        return self._commit(self.parts[:index] + (part, part) + self.parts[index + 1:])

    def split(self, index, at_ms):
        part = self.parts[self._index(index)]
        if type(at_ms) is not int or not part.start < at_ms < part.end:
            raise ValueError("Place the playhead inside the selected clip to split it.")
        # A repeated AB must remain AB AB, not AA BB, after a split.
        halves = (replace(part, end=at_ms, repeat=1), replace(part, start=at_ms, repeat=1))
        return self._commit(self.parts[:index] + halves * part.repeat + self.parts[index + 1:])

    def invert(self):
        """Keep each uncovered source interval once, in chronological order."""
        gaps = []
        cursor = 0
        for part in sorted(self.parts, key=lambda p: p.start):
            if cursor < part.start:
                gaps.append(Part(cursor, part.start))
            cursor = max(cursor, part.end)
        if cursor < self.duration_ms:
            gaps.append(Part(cursor, self.duration_ms))
        if not gaps:
            raise ValueError("These clips cover the entire video. There are no gaps to keep.")
        return self._commit(gaps)

    def restore(self, story):
        if not isinstance(story, Story) or story.duration_ms != self.duration_ms:
            raise ValueError("Select a draft for the same source.")
        return self._commit(story.parts)

    def clear(self):
        return self._commit(())

    def undo(self):
        if not self.can_undo:
            return False
        self._future.append(self._parts)
        self._parts = self._past.pop()
        return True

    def redo(self):
        if not self.can_redo:
            return False
        self._past.append(self._parts)
        self._parts = self._future.pop()
        return True


class Drafts:
    """A working draft and five distinct prior encrypted drafts per source."""

    def __init__(self, root, key):
        if not isinstance(key, (bytes, bytearray)) or len(key) != 32:
            raise ValueError("A 32-byte vault key is required.")
        self._cipher = AESGCM(_derive(key, b"", b"vb-pc-storyboard-v1"))
        self.folder = Path(root).absolute() / "drafts"
        self.folder.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.cleanup_pending = False

    def _path(self, source_id):
        path = self.folder / (_id(source_id) + ".vbedit")
        if (self.folder.is_symlink() or self.folder.is_junction()
                or path.is_symlink() or (path.exists() and not path.is_file())):
            raise ValueError("Expected a regular draft file in the vault.")
        return path

    def save(self, source_id, story):
        self._write(source_id, story, recovery=False)

    def recover(self, source_id, story):
        """Explicitly restore a verified version, preserving any damaged file."""
        _id(source_id)
        if (type(story) is not Story or not hasattr(story, "_snapshot")
                or self._decode(source_id, story.duration_ms, story._snapshot).parts != story.parts):
            raise ValueError("Select an unchanged, verified draft for this video.")
        self._write(source_id, story, recovery=True)

    def _versions(self, source_id, create=False):
        root = self.folder.parent / "draft-history"
        folder = root / _id(source_id)
        for directory in (root, folder):
            if directory.is_symlink() or directory.is_junction():
                raise ValueError("Expected a local draft history folder.")
            if create and not directory.exists():
                directory.mkdir(mode=0o700, exist_ok=True)
                _sync_directory(directory.parent)
        return folder

    @contextmanager
    def _writer(self, source_id):
        # Serialize the read/archive/replace cycle across desktop app instances.
        folder = self._versions(source_id, create=True)
        guard = folder / ".lock"
        if guard.is_symlink() or (guard.exists() and not guard.is_file()):
            raise ValueError("Expected a regular draft lock file.")
        try:
            with _render_lock(guard):
                yield folder
        except Busy:
            raise ValueError("Another window is saving this draft. Try again.") from None

    @staticmethod
    def _files(folder):
        try:
            return sorted((p for p in folder.iterdir() if _REVISION.fullmatch(p.name)), reverse=True)
        except FileNotFoundError:
            return []

    def _read_versions(self, source_id, duration_ms, files):
        for path in files:
            try:
                saved = self.read_copy(source_id, duration_ms, path)
                modified = path.stat().st_mtime
            except (ValueError, OSError):
                # Never prune a file whose identity and contents we cannot verify.
                continue
            yield path, modified, saved

    def _archive(self, source_id, path, active, folder, files):
        # Retry after a failed active-file replacement without accumulating copies.
        newest = next(self._read_versions(source_id, active.duration_ms, files[:1]), None)
        if newest and newest[2]._snapshot == active._snapshot:
            return
        # Keep an ordering even when filesystem dates have low resolution.
        seq = int(files[0].name[:16], 16) + 1 if files else 1
        if seq >= 1 << 64:
            raise ValueError("Cannot allocate a new draft version.")
        version = folder / f"{seq:016x}-{secrets.token_hex(8)}.vbedit"
        timestamp = path.stat().st_mtime_ns
        with _new_output(version) as target:
            target.write(active._snapshot)
            target.seek(0)
            if target.read() != active._snapshot:
                raise ValueError("Could not verify the archived draft.")
        os.utime(version, ns=(timestamp, timestamp))
        _sync_directory(folder)
        files.insert(0, version)

    def history(self, source_id, duration_ms):
        """Return distinct prior versions, newest first, even if the active file is damaged."""
        _check_duration(duration_ms)
        files = self._files(self._versions(source_id))
        try:
            active = self.load(source_id, duration_ms)
        except (OSError, ValueError):
            active = None
        seen = {active.parts} if active else set()
        result = []
        for _, timestamp, saved in self._read_versions(source_id, duration_ms, files):
            if saved.parts not in seen:
                seen.add(saved.parts)
                result.append((timestamp, saved))
                if len(result) == _HISTORY_LIMIT:
                    break
        return result

    def _write(self, source_id, story, recovery):
        path = self._path(source_id)
        blob = self._encode(source_id, story)
        with self._writer(source_id) as folder:
            files = self._files(folder)
            try:
                active = self.load(source_id, story.duration_ms)
            except _DurationChanged:
                raise
            except ValueError:
                if not recovery:
                    raise
                # A corrupt file may be larger than the read limit. Preserve every
                # byte in a new, opaque file before attempting atomic replacement.
                self._path(source_id)
                damaged = folder / (secrets.token_hex(16) + ".damaged")
                with path.open("rb") as original, _new_output(damaged) as target:
                    shutil.copyfileobj(original, target)
                _sync_directory(folder)
                active = None

            if active and active.parts != story.parts:
                self._archive(source_id, path, active, folder, files)

            # A failed replacement must not evict any of the prior five edits.
            # An extra copy after a crash is hidden by history() and pruned on save.
            _atomic_file(path, blob)
            # A Windows reader can temporarily deny deletion. The working draft
            # is already committed. Retry cleanup even on an unchanged save.
            pending = False
            seen = {story.parts}
            removed = False
            for version, _, saved in self._read_versions(source_id, story.duration_ms, files):
                if saved.parts in seen or len(seen) > _HISTORY_LIMIT:
                    try:
                        version.unlink(missing_ok=True)
                        removed = True
                    except OSError:
                        pending = True
                else:
                    seen.add(saved.parts)
            if removed or self.cleanup_pending:
                try:
                    _sync_directory(folder)
                except OSError:
                    pending = True
            self.cleanup_pending = pending

    def _encode(self, source_id, story):
        _id(source_id)
        if type(story) is not Story:
            raise ValueError("Expected a storyboard to save.")
        data = {"durationMs": story.duration_ms, "parts": [asdict(part) for part in story.parts]}
        raw = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        nonce = secrets.token_bytes(12)
        sealed = self._cipher.encrypt(nonce, raw, _MAGIC + bytes.fromhex(source_id))
        blob = _MAGIC + nonce + sealed
        if len(blob) > _MAX_DRAFT_BYTES:
            raise ValueError("The draft is too large to save.")
        return blob

    def backup(self, source_id, story, destination):
        """Write and authenticate a complete new file before publishing it."""
        destination = Path(destination)
        if destination.suffix.lower() != ".vbedit":
            raise ValueError("Use .vbedit for an encrypted clip draft.")
        blob = self._encode(source_id, story)
        with _new_output(destination) as target:
            target.write(blob)
            target.seek(0)
            restored = self._decode(source_id, story.duration_ms, target.read(_MAX_DRAFT_BYTES + 1))
            if restored.parts != story.parts:
                raise ValueError("Could not verify the draft copy.")

    def read_copy(self, source_id, duration_ms, path):
        path = Path(path)
        _check_duration(duration_ms)
        _id(source_id)
        if path.suffix.lower() != ".vbedit" or path.is_symlink() or not path.is_file():
            raise ValueError("Select an encrypted clip draft for this video.")
        with path.open("rb") as stream:
            return self._decode(source_id, duration_ms, stream.read(_MAX_DRAFT_BYTES + 1))


    def load(self, source_id, duration_ms):
        _check_duration(duration_ms)
        path = self._path(source_id)
        try:
            with path.open("rb") as stream:
                blob = stream.read(_MAX_DRAFT_BYTES + 1)
        except FileNotFoundError:
            return None
        return self._decode(source_id, duration_ms, blob)

    def _decode(self, source_id, duration_ms, blob):
        if not 32 <= len(blob) <= _MAX_DRAFT_BYTES or not blob.startswith(_MAGIC):
            raise ValueError("The draft is damaged or in an unsupported format.")
        try:
            raw = self._cipher.decrypt(blob[4:16], blob[16:], _MAGIC + bytes.fromhex(source_id))
        except InvalidTag:
            raise ValueError("This draft could not be verified for this video and vault key.") from None
        try:
            data = json.loads(raw.decode("utf-8"))
            if (type(data) is not dict or set(data) != {"durationMs", "parts"}
                    or type(data["durationMs"]) is not int or type(data["parts"]) is not list):
                raise ValueError
            parts = []
            for part in data["parts"]:
                if type(part) is not dict or set(part) != {"start", "end", "name", "repeat"}:
                    raise ValueError
                parts.append(Part(**part))
        except (TypeError, ValueError, RecursionError):
            raise ValueError("The draft contains invalid clip data.") from None
        if data["durationMs"] != duration_ms:
            raise _DurationChanged("The video duration has changed. The saved draft was left untouched.")
        story = Story(duration_ms, parts)
        # Keep the authenticated bytes with the loaded snapshot. Recovery can
        # verify source, key, duration and edits again before replacing anything.
        story._snapshot = blob
        return story

    def delete(self, source_id):
        path = self._path(source_id)
        with self._writer(source_id):
            try:
                path.unlink()
            except FileNotFoundError:
                return False
            _sync_directory(path.parent)
            return True
