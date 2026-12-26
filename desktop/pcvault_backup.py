"""Private videos out of VB Player's backups on this PC (docs/PC-VAULT.md section 5).

VB Desk keeps them in segments: whole .vbv files end to end, masked so that nothing in
a segment shows without the vault key. The sealed records of a backup say where each lies.
"""
import io
import json
from pathlib import Path
import re

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

from pcvault_crypto import VaultError, _derive, open_container

MAX_RECORDS = 256 << 20
_ID = re.compile("[0-9a-f]{32}")


def mask_key(key: bytes, segment_id: bytes) -> bytes:
    """The key one segment is masked with: its own, never that of a file or of its padding."""
    if len(segment_id) != 16:
        raise VaultError("Expected a 16-byte segment ID")
    return _derive(key, segment_id, b"vbv1 mask")


def mask(segment_key: bytes, offset: int, data: bytes) -> bytes:
    """Mask or unmask data that lies at offset in its segment (AES-256-CTR, counting from 0 at its start)."""
    stream = Cipher(algorithms.AES(segment_key), modes.CTR((offset // 16).to_bytes(16, "big"))).encryptor()
    stream.update(bytes(offset % 16))
    return stream.update(data)


class SegmentedVideo(io.RawIOBase):
    """One sealed video read out of its segments, as the .vbv file it is."""

    def __init__(self, key: bytes, segments: Path | str, video: dict):
        super().__init__()
        self._key, self._folder = key, Path(segments)
        self._index = self._done = 0
        self._file = self._mask = None
        self._pieces, end = [], 0
        try:
            for piece in sorted(video["p"], key=lambda p: p[3]):
                segment, offset, length, at = piece[:4]
                # A fifth number of 1 says the segment is masked. VB Player 4.22.0 masked none and wrote four.
                masked = len(piece) > 4 and piece[4] == 1
                if not _ID.fullmatch(segment) or offset < 0 or length <= 0 or at != end:
                    raise VaultError("Invalid piece of a private video")
                self._pieces.append((segment, offset, length, masked))
                end += length
            if end != video["sealed"]:
                raise VaultError("A piece of a private video is missing")
        except (KeyError, TypeError, IndexError):
            raise VaultError("Invalid private video in the backup") from None
        self.length = end

    def readable(self):
        return True

    def read(self, size=-1):
        if size is None or size < 0:
            return b"".join(iter(lambda: self.read(1 << 20), b""))
        if size == 0 or self._index == len(self._pieces):
            return b""
        segment, offset, length, masked = self._pieces[self._index]
        if self._file is None:
            self._file = (self._folder / (segment + ".seg")).open("rb")
            self._mask = mask_key(self._key, bytes.fromhex(segment)) if masked else None
        at = offset + self._done
        self._file.seek(at)
        data = self._file.read(min(size, length - self._done))
        if not data:
            raise VaultError("A segment of the backup is cut short")
        if self._mask is not None:
            data = mask(self._mask, at, data)
        self._done += len(data)
        if self._done == length:
            self._close_segment()
            self._index, self._done = self._index + 1, 0
        return data

    def _close_segment(self):
        if self._file is not None:
            self._file.close()
        self._file = self._mask = None

    def close(self):
        self._close_segment()
        super().close()


def read_records(key: bytes, path: Path | str) -> dict:
    """Open a backup's sealed records file. Fails with another key, or for a phone that had none then."""
    path = Path(path)
    if path.stat().st_size > MAX_RECORDS:
        raise VaultError("The backup's records are too large")
    plain = io.BytesIO()
    with path.open("rb") as source:
        file_id, metadata = open_container(key, source, plain)
    if metadata.get("kind") != "vb-records" or metadata.get("v") != 1 or file_id.hex() != path.stem:
        raise VaultError("Not the records of a backup")
    try:
        records = json.loads(plain.getvalue().decode("utf-8"))
    except (ValueError, RecursionError):
        raise VaultError("Invalid backup records") from None
    if not isinstance(records, dict) or records.get("v") != 1:
        raise VaultError("Invalid backup records")
    return records


def backups(folder: Path | str) -> list[dict]:
    """The backups in a phone's folder of VB Desk's store, newest first."""
    found = []
    for path in (Path(folder) / "backup" / "sets").glob("set-*.json"):
        entry = json.loads(path.read_text(encoding="utf-8"))
        if entry.get("v") == 1 and _ID.fullmatch(str(entry.get("sealedRecords"))):
            found.append(entry)
    return sorted(found, key=lambda entry: entry["n"], reverse=True)


def private_videos(key: bytes, folder: Path | str, set_id: str | None = None) -> list[dict]:
    """The private videos listed in the newest backup in folder, or in the one named set_id."""
    for entry in backups(folder):
        if set_id in (None, entry["setId"]):
            records = read_records(key, Path(folder) / "backup" / "sealed" / (entry["sealedRecords"] + ".vbv"))
            return records.get("videos") or []
    raise FileNotFoundError("No such backup in this folder")


def open_video(key: bytes, folder: Path | str, video: dict) -> SegmentedVideo:
    """The sealed .vbv of one of private_videos, ready for open_container or VaultStore.receive."""
    return SegmentedVideo(key, Path(folder) / "backup" / "seg", video)


def import_backup(store, folder: Path | str, set_id: str | None = None):
    """Copy every private video of a backup into the vault, each verified in full.

    Gives (ID, asset ID, None) for each as it is done, or (ID, None, why) for one that can't be
    imported: the others still are.
    """
    for number, video in enumerate(private_videos(store.key, folder, set_id), 1):
        name = f"video {number}"
        try:
            if not isinstance(video, dict) or not _ID.fullmatch(str(video.get("id"))):
                raise VaultError("Invalid private video in the backup")
            name = video["id"]
            with open_video(store.key, folder, video) as source:
                asset = store.receive(source, source.length, expected_id=name)
        except FileNotFoundError:
            yield name, None, "A segment of the backup is missing"
        except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
            yield name, None, str(error) or type(error).__name__
        else:
            yield name, asset, None
