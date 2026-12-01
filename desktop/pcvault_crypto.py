"""Android VBV1 encrypted streams and key recovery (docs/PC-VAULT.md)."""

import hashlib
import hmac
import json
import os
import re
import struct
from pathlib import Path
from typing import BinaryIO

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"VBV1"
HEADER = struct.Struct(">4s16sII")
CHUNK = 1 << 20
MAX_CHUNK = 64 << 20
MAX_META = 4 << 20
MAX_BACKUP = 8192
TAG = 16
META_COUNTER = 0xFFFFFFFF


class VaultError(ValueError):
    """The key, backup or encrypted stream failed validation."""


def _derive(key: bytes, salt: bytes, info: bytes) -> bytes:
    if len(key) != 32:
        raise VaultError("Expected a 256-bit vault key")
    prk = hmac.digest(salt or bytes(32), key, "sha256")
    return hmac.digest(prk, info + b"\x01", "sha256")


def net_key(key: bytes) -> bytes:
    return _derive(key, b"", b"vbv1 net auth")


def fingerprint(key: bytes) -> str:
    return _derive(key, b"", b"vbv1 fingerprint")[:4].hex().upper()


def _chunk_params(file_id: bytes, counter: int, last: bool) -> tuple[bytes, bytes]:
    number = counter.to_bytes(4, "big")
    return file_id[:8] + number, MAGIC + file_id + number + bytes([last])


def _decrypt(cipher: AESGCM, file_id: bytes, counter: int, last: bool, data: bytes) -> bytes:
    nonce, aad = _chunk_params(file_id, counter, last)
    try:
        return cipher.decrypt(nonce, data, aad)
    except InvalidTag:
        raise VaultError("Incorrect key or damaged encrypted file") from None


def _read(source: BinaryIO, limit: int, prefix: bytes = b"") -> bytes:
    """Read up to limit bytes, including prefix, even on short blocking reads."""
    first = source.read(limit - len(prefix))
    if not first or len(first) + len(prefix) == limit:
        return prefix + first
    result = bytearray(prefix)
    result.extend(first)
    while len(result) < limit:
        part = source.read(limit - len(result))
        if not part:
            break
        result.extend(part)
    return bytes(result)


def _write(destination: BinaryIO, data: bytes) -> None:
    # All supported streams are blocking. Observer sinks may return None after
    # consuming a write (e.g. a content hash calculated during receipt).
    view = memoryview(data)
    while view:
        count = destination.write(view)
        if count is None:
            return
        if count <= 0 or count > len(view):
            raise OSError("Incomplete vault stream write")
        view = view[count:]


def _chunks(source: BinaryIO, size: int):
    # One byte of lookahead marks the final chunk, including an exact multiple
    # of the chunk size. Empty inputs still have a final authenticated chunk.
    prefix = b""
    counter = 0
    while True:
        if counter == META_COUNTER:
            raise VaultError("Too many chunks for VBV1")
        block = _read(source, size, prefix)
        prefix = source.read(1) if len(block) == size else b""
        yield counter, not prefix, block
        if not prefix:
            return
        counter += 1


def _open_header(key: bytes, source: BinaryIO):
    header = _read(source, HEADER.size)
    if len(header) != HEADER.size:
        raise VaultError("Truncated VBV1 header")
    magic, file_id, chunk_size, meta_size = HEADER.unpack(header)
    if magic != MAGIC or not 1 <= chunk_size <= MAX_CHUNK or not TAG <= meta_size <= MAX_META:
        raise VaultError("Invalid VBV1 header")
    cipher = AESGCM(_derive(key, file_id, b"vbv1 file"))
    ciphertext = _read(source, meta_size)
    if len(ciphertext) != meta_size:
        raise VaultError("Truncated VBV1 metadata")
    raw = _decrypt(cipher, file_id, META_COUNTER, True, ciphertext)
    try:
        metadata = json.loads(raw.decode("utf-8"))
    except (ValueError, RecursionError):
        raise VaultError("Invalid VBV1 metadata") from None
    if not isinstance(metadata, dict):
        raise VaultError("Expected a VBV1 metadata object")
    return file_id, metadata, chunk_size, cipher


def read_metadata(key: bytes, source: BinaryIO) -> dict:
    """Authenticate the encrypted description for display. The video is not read."""
    return _open_header(key, source)[1]


def open_container(key: bytes, source: BinaryIO, destination: BinaryIO | None = None) -> tuple[bytes, dict]:
    """Verify all chunks, optionally writing plaintext to a staging sink.

    Only publish that sink after this function returns successfully. The caller
    owns the streams and any rollback or cleanup following an exception.
    """
    file_id, metadata, chunk_size, cipher = _open_header(key, source)
    for counter, last, block in _chunks(source, chunk_size + TAG):
        if len(block) < TAG:
            raise VaultError("Incomplete encrypted video")
        plain = _decrypt(cipher, file_id, counter, last, block)
        if destination is not None:
            _write(destination, plain)
    return file_id, metadata


def seal_container(key: bytes, metadata: dict, source: BinaryIO, destination: BinaryIO,
                   *, file_id: bytes | None = None) -> bytes:
    """Write a VBV1 file. An explicitly supplied file ID must be fresh for this key."""
    if file_id is None:
        file_id = os.urandom(16)
    if len(file_id) != 16 or not isinstance(metadata, dict):
        raise VaultError("Invalid VBV1 file ID or metadata")
    raw = json.dumps(metadata, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
    if len(raw) + TAG > MAX_META:
        raise VaultError("VBV1 metadata is too large")
    cipher = AESGCM(_derive(key, file_id, b"vbv1 file"))
    nonce, aad = _chunk_params(file_id, META_COUNTER, True)
    encrypted_meta = cipher.encrypt(nonce, raw, aad)
    _write(destination, HEADER.pack(MAGIC, file_id, CHUNK, len(encrypted_meta)))
    _write(destination, encrypted_meta)
    for counter, last, block in _chunks(source, CHUNK):
        nonce, aad = _chunk_params(file_id, counter, last)
        _write(destination, cipher.encrypt(nonce, block, aad))
    return file_id


def _unhex(fields: dict, field: str, length: int) -> bytes:
    value = fields.get(field)
    if (not isinstance(value, str) or len(value) != length * 2
            or not re.fullmatch(r"[0-9a-fA-F]+", value)):
        raise VaultError("Invalid key backup field: " + field)
    return bytes.fromhex(value)


def restore_key_file(path: Path | str, passphrase: str) -> bytes:
    """Read a phone-generated .vbkey without storing the unwrapped key on disk."""
    with Path(path).open("rb") as backup:
        data = backup.read(MAX_BACKUP + 1)
    if len(data) > MAX_BACKUP:
        raise VaultError("Key backup exceeds 8 KiB")
    try:
        fields = json.loads(data.decode("utf-8"))
    except (ValueError, RecursionError):
        raise VaultError("Invalid key backup") from None
    if (not isinstance(fields, dict) or fields.get("format") != "vbkey1"
            or fields.get("kdf") != "PBKDF2-HMAC-SHA256"):
        raise VaultError("Unrecognized key backup")
    iterations = fields.get("iterations")
    if type(iterations) is not int or not 1000 <= iterations <= 5_000_000:
        raise VaultError("Invalid key backup iteration count")
    salt = _unhex(fields, "salt", 16)
    nonce = _unhex(fields, "nonce", 12)
    sealed = _unhex(fields, "key", 48)
    wrapping_key = hashlib.pbkdf2_hmac("sha256", passphrase.encode("utf-8"), salt, iterations, 32)
    try:
        return AESGCM(wrapping_key).decrypt(nonce, sealed, b"vbkey1")
    except InvalidTag:
        raise VaultError("Incorrect passphrase or damaged key backup") from None


def restore_words(text: str) -> bytes:
    """Restore 32 key bytes and verify the Android recovery phrase checksum."""
    words = re.findall(r"[a-z]+", text.lower())
    if len(words) != 34:
        raise VaultError("Expected 34 recovery words")
    dictionary = Path(__file__).with_name("words.txt").read_text(encoding="ascii").split()
    index = {word: i for i, word in enumerate(dictionary)}
    if len(index) != 256 or len(dictionary) != 256:
        raise VaultError("Invalid installed recovery dictionary")
    try:
        data = bytes(index[word] for word in words)
    except KeyError:
        raise VaultError("Unrecognized recovery word") from None
    key = data[:32]
    if not hmac.compare_digest(data[32:], hashlib.sha256(key).digest()[:2]):
        raise VaultError("Recovery word checksum failed")
    return key
