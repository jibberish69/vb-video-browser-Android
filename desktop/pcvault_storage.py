"""Verified encrypted storage and VB Player's v1 LAN receiver."""
import hashlib
import hmac
import http.server
import json
import os
from pathlib import Path
import re
import shutil
import socket
import sqlite3
import stat
import threading
import time
from contextlib import closing

from pcvault_crypto import net_key, open_container
from pcvault_render import private_workspace, reap_workspaces


class VaultConflict(ValueError):
    """A file ID already identifies different data."""


def _fsync_directory(path):
    if os.name != "nt":
        fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def _file_matches(path, digest, size):
    try:
        if path.stat().st_size != size:
            return False
        with path.open("rb") as source:
            result = hashlib.sha256()
            for block in iter(lambda: source.read(1024 * 1024), b""):
                result.update(block)
        return hmac.compare_digest(result.digest(), digest)
    except FileNotFoundError:
        return False


class _Capture:
    """Tee exactly one length-framed envelope to disk as it is verified."""
    def __init__(self, source, target, length):
        self.source, self.target, self.remaining = source, target, length
        self.digest = hashlib.sha256()

    def read(self, size):
        if self.remaining == 0 or size == 0:
            return b""
        if size < 0:
            raise ValueError("An explicit read size is required")
        data = self.source.read(min(self.remaining, size))
        if not data:
            raise ValueError("Incomplete encrypted file")
        if self.target is not None:
            self.target.write(data)
        self.digest.update(data)
        self.remaining -= len(data)
        return data


class _ContentHash:
    def __init__(self):
        self.digest = hashlib.sha256()

    def write(self, data):
        self.digest.update(data)
        return len(data)


class VaultStore:
    """Only authenticated ciphertext and opaque index values are persisted."""
    def __init__(self, root, key):
        if len(key) != 32:
            raise ValueError("A 32-byte vault key is required")
        self.root = Path(root)
        self.key = key
        self.net = net_key(key)
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.objects = self.root / "objects"
        self.objects.mkdir(mode=0o700, exist_ok=True)
        self.database = self.root / "catalog.sqlite3"
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            db.execute("CREATE TABLE IF NOT EXISTS vault (id INTEGER PRIMARY KEY CHECK(id=1), key_check BLOB NOT NULL)")
            db.execute("CREATE TABLE IF NOT EXISTS items (revision BLOB PRIMARY KEY, file_id TEXT UNIQUE NOT NULL, digest BLOB NOT NULL, size INTEGER NOT NULL)")
            db.execute("CREATE TABLE IF NOT EXISTS aliases (id TEXT PRIMARY KEY, revision BLOB NOT NULL REFERENCES items(revision))")
            check = hmac.digest(self.net, b"desktop vault key check v1", "sha256")
            current = db.execute("SELECT key_check FROM vault WHERE id=1").fetchone()
            if current is None:
                # A lost index must never bind an existing encrypted collection to a wrong key.
                self._confirm_existing_key()
                db.execute("INSERT INTO vault VALUES (1, ?)", (check,))
            elif not hmac.compare_digest(check, current[0]):
                raise ValueError("This folder belongs to a different vault key")
        self.incoming = self.root / ".incoming"
        self.incoming.mkdir(mode=0o700, exist_ok=True)
        reap_workspaces(self.incoming)
        self._recover_published()

    def _confirm_existing_key(self):
        had_envelopes = False
        for path in self.objects.glob("*.vbv"):
            if path.is_symlink() or not re.fullmatch("[0-9a-f]{32}", path.stem):
                continue
            had_envelopes = True
            with path.open("rb") as source:
                try:
                    file_id, _ = open_container(self.key, source)
                except ValueError:
                    continue
            if file_id.hex() == path.stem:
                return
        if had_envelopes:
            raise ValueError("The saved files could not be verified with this vault key")

    def _recover_published(self):
        # A sudden exit between the atomic file rename and the SQLite commit can leave
        # a verified envelope in objects/. Rebuild that one index entry without ever
        # copying/deleting the only file or needing a second file's worth of disk.
        with closing(self._connect()) as db:
            for path in self.objects.glob("*.vbv"):
                if path.is_symlink() or not re.fullmatch("[0-9a-f]{32}", path.stem):
                    continue
                if db.execute("SELECT 1 FROM aliases WHERE id=?", (path.stem,)).fetchone():
                    continue
                with path.open("rb") as source:
                    length = os.fstat(source.fileno()).st_size
                    try:
                        checked = self._inspect(source, None, length, path.stem, None)
                    except ValueError:
                        # Leave an unknown or damaged file alone. It was never acknowledged.
                        continue
                self._publish(path, *checked, length)

    def _connect(self):
        db = sqlite3.connect(self.database, timeout=60)
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA synchronous=FULL")
        return db

    def ids(self):
        with closing(self._connect()) as db:
            return [row[0] for row in db.execute("SELECT file_id FROM items ORDER BY file_id")]

    def path_for(self, file_id):
        if not isinstance(file_id, str) or not re.fullmatch("[0-9a-f]{32}", file_id):
            raise ValueError("Invalid vault file ID")
        with closing(self._connect()) as db:
            row = db.execute("SELECT file_id FROM items JOIN aliases USING(revision) WHERE aliases.id=?", (file_id,)).fetchone()
        if not row:
            raise KeyError(file_id)
        path = self.objects / (row[0] + ".vbv")
        if not path.is_file():
            raise FileNotFoundError("The indexed encrypted file is missing")
        return path

    def import_file(self, path):
        """Import an encrypted folder export or render and return its canonical ID."""
        with Path(path).open("rb") as source:
            st = os.fstat(source.fileno())
            if not stat.S_ISREG(st.st_mode):
                raise ValueError("Expected a regular encrypted file")
            return self.receive(source, st.st_size)

    def receive(self, source, length, *, expected_id=None, expected_tag=None):
        if length < 60:
            raise ValueError("Invalid envelope length")
        if length > shutil.disk_usage(self.objects).free:
            raise OSError("Insufficient space for the encrypted import")
        with private_workspace(self.incoming) as workspace:
            temporary = workspace / "upload.partial"
            fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "wb") as target:
                checked = self._inspect(source, target, length, expected_id, expected_tag)
                target.flush()
                os.fsync(target.fileno())
            return self._publish(temporary, *checked, length)

    def _inspect(self, source, target, length, expected_id, expected_tag):
        body = _Capture(source, target, length)
        content = _ContentHash()
        file_id_bytes, meta = open_container(self.key, body, content)
        if body.remaining:
            raise ValueError("Unverified trailing data")
        file_id = file_id_bytes.hex()
        if expected_id is not None and not hmac.compare_digest(file_id, expected_id):
            raise ValueError("Envelope ID disagrees with request")
        if expected_tag is not None:
            title, size = meta.get("name"), meta.get("size")
            if not isinstance(title, str) or type(size) is not int:
                raise ValueError("Missing item metadata")
            tag = hmac.digest(self.net, b"item" + title.encode() + b"|" + str(size).encode(), "sha256").hex()
            if not hmac.compare_digest(tag, expected_tag):
                raise ValueError("Envelope metadata disagrees with request")
        encoded = json.dumps(meta, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode()
        revision = hmac.digest(self.net, b"desktop revision v1" + content.digest.digest() + hashlib.sha256(encoded).digest(), "sha256")
        return file_id, revision, body.digest.digest()

    def _publish(self, temporary, file_id, revision, digest, length):
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            previous = db.execute("SELECT revision FROM aliases WHERE id=?", (file_id,)).fetchone()
            if previous and previous[0] != revision:
                raise VaultConflict("An existing file ID has different contents")
            existing = db.execute("SELECT file_id, digest, size FROM items WHERE revision=?", (revision,)).fetchone()
            if existing and _file_matches(self.objects / (existing[0] + ".vbv"), existing[1], existing[2]):
                canonical = existing[0]
            else:
                canonical = file_id
                path = self.objects / (file_id + ".vbv")
                # An interrupted publish can leave a fully verified envelope ahead of its index.
                # Preserve an unrelated file already occupying that ID.
                if path.exists() and not previous and not _file_matches(path, digest, length):
                    raise VaultConflict("An unrelated encrypted file already occupies this ID")
                if temporary != path:
                    os.replace(temporary, path)
                _fsync_directory(self.objects)
                db.execute("""INSERT INTO items(revision,file_id,digest,size) VALUES(?,?,?,?)
                              ON CONFLICT(revision) DO UPDATE SET file_id=excluded.file_id,digest=excluded.digest,size=excluded.size""",
                           (revision, file_id, digest, length))
            db.execute("INSERT OR IGNORE INTO aliases VALUES (?, ?)", (file_id, revision))
        return canonical


class _VaultServer(http.server.ThreadingHTTPServer):
    daemon_threads = True
    def __init__(self, *args):
        self.slots = threading.BoundedSemaphore(8)
        super().__init__(*args)

    def process_request(self, request, client_address):
        if not self.slots.acquire(False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()


def make_server(store, host="127.0.0.1", port=8788, name="PC vault", *, cut_handler=None):
    """Return a context-manageable HTTP server. LAN use requires binding a chosen interface."""
    class Receiver(http.server.BaseHTTPRequestHandler):
        timeout = 45

        def log_message(self, *args):
            # Private requests and token-bearing query strings must stay out of access logs.
            pass

        def reply(self, code, value=None):
            payload = json.dumps(value).encode() if value is not None else b""
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if payload and self.command != "HEAD":
                self.wfile.write(payload)

        def do_GET(self):
            match = re.fullmatch(r"/vbv/1/hello\?nonce=([0-9a-f]{32})", self.path)
            if not match:
                self.reply(404)
                return
            nonce = bytes.fromhex(match[1])
            proof = hmac.digest(store.net, b"server" + nonce, "sha256").hex()
            self.reply(200, {"name": name, "proof": proof})

        def do_HEAD(self):
            # A legacy tag identifies a name and byte count only. Require a verified upload.
            self.reply(404)

        def do_POST(self):
            if self.path == "/vbv/1/cut" and cut_handler is not None:
                cut_handler(self, store)
            else:
                self.reply(404)

        def do_PUT(self):
            match = re.fullmatch(r"/vbv/1/file/([0-9a-f]{32})", self.path)
            if not match:
                self.reply(404)
                return
            file_id = match[1]
            def header(key, pattern):
                values = self.headers.get_all(key, [])
                return values[0] if len(values) == 1 and re.fullmatch(pattern, values[0]) else None
            tag = header("X-VBV-Item", "[0-9a-f]{64}")
            stamp = header("X-VBV-Time", "[0-9]{1,16}")
            auth = header("X-VBV-Auth", "[0-9a-f]{64}")
            if not tag or not stamp or not auth or abs(int(time.time() * 1000) - int(stamp)) > 300_000:
                self.reply(403)
                return
            authenticated = b"put" + bytes.fromhex(file_id) + tag.encode() + stamp.encode()
            if not hmac.compare_digest(hmac.digest(store.net, authenticated, "sha256").hex(), auth):
                self.reply(403)
                return
            length = header("Content-Length", "[0-9]{1,19}")
            if length is None or "Transfer-Encoding" in self.headers:
                self.reply(400)
                return
            try:
                store.receive(self.rfile, int(length), expected_id=file_id, expected_tag=tag)
            except VaultConflict:
                self.reply(409)
                return
            except (ValueError, EOFError, socket.timeout):
                self.reply(422)
                return
            except (OSError, sqlite3.Error):
                self.reply(503)
                return
            proof = hmac.digest(store.net, b"stored" + bytes.fromhex(file_id), "sha256").hex()
            self.reply(201, {"proof": proof})
    return _VaultServer((host, port), Receiver)
