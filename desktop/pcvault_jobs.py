"""Authenticated requests for one exact cut. Only explicitly selected local sources can be used."""
import contextlib
import hashlib
import hmac
import json
import os
import re
import secrets
import shutil
import tempfile
import time
from pathlib import Path

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from pcvault_crypto import net_key
from pcvault_render import (RenderError, check_cancel, checked_sequence, private_workspace,
                            render_cut, render_sequence, report_progress, sequence_names)


class Busy(Exception):
    pass


class ChangedSource(Exception):
    pass


class JobConflict(Exception):
    pass


def _check_phone_height(height):
    if type(height) is not int or height not in (720, 1080):
        raise ValueError("Choose a 720p or 1080p phone copy.")


def _id(value):
    if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{32}", value):
        raise ValueError("Invalid ID")
    return value


def _sync_directory(path):
    if os.name != "nt":
        fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def _atomic_file(path, data):
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        os.replace(name, path)
        _sync_directory(path.parent)
    finally:
        Path(name).unlink(missing_ok=True)


@contextlib.contextmanager
def _render_lock(path):
    # File locks are released by the OS if the server stops mid-render.
    with path.open("a+b") as handle:
        if path.stat().st_size == 0:
            handle.write(b"0")
            handle.flush()
        handle.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as error:
            raise Busy from error
        yield


def _hash_file(path, copy=None, *, cancel=None):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while block := source.read(1024 * 1024):
            check_cancel(cancel)
            digest.update(block)
            if copy is not None:
                copy.write(block)
    return digest.hexdigest()


class CutJobs:
    def __init__(self, root, key):
        self.root = Path(root).absolute()
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.sources = self.root / "sources"
        self.results = self.root / "results"
        for folder in (self.sources, self.results):
            folder.mkdir(mode=0o700, exist_ok=True)
        self.network_key = net_key(key)
        self.index_key = hmac.digest(key, b"vb-pc-local-source-index-v1", "sha256")
        self.key = key
        # The process holding the render lock is the only writer of these directories.
        try:
            with _render_lock(self.root / "render.lock"):
                self._clear_interrupted()
        except Busy:
            pass

    def _clear_interrupted(self):
        for folder in self.root.glob(".render-*"):
            if folder.is_dir() and not folder.is_symlink() and (folder / ".vb-job").is_file():
                shutil.rmtree(folder)

    def register(self, path):
        """Issue an ID for this revision of an ordinary PC video, without copying it into the vault."""
        path = Path(path).resolve(strict=True)
        if not path.is_file() or path.suffix.lower() == ".vbv":
            raise ValueError("Choose an ordinary local video. Use import for encrypted files.")
        digest = _hash_file(path)
        record = json.dumps({"path": str(path), "sha256": digest}, ensure_ascii=False).encode()
        source_id = hmac.digest(self.index_key, record, "sha256")[:16].hex()
        nonce = secrets.token_bytes(12)
        encrypted = AESGCM(self.index_key).encrypt(nonce, record, bytes.fromhex(source_id))
        _atomic_file(self.sources / source_id, nonce + encrypted)
        return source_id

    def _registered_source(self, source_id):
        blob = (self.sources / _id(source_id)).read_bytes()
        try:
            raw = AESGCM(self.index_key).decrypt(blob[:12], blob[12:], bytes.fromhex(source_id))
            result = json.loads(raw)
            if not isinstance(result, dict) or not all(isinstance(result.get(key), str) for key in ("path", "sha256")):
                raise ValueError("Invalid source record")
            return result
        except InvalidTag:
            raise ValueError("The PC video registration could not be verified.") from None

    def source_name(self, source_id):
        return Path(self._registered_source(source_id)["path"]).name

    def desktop_phone_height(self):
        """This per-vault preference is only used by the desktop cut dialog."""
        try:
            with (self.root / "desktop-phone-height").open("rb") as pref:
                return 1080 if pref.read(5) == b"1080" else 720
        except OSError:
            return 720

    def remember_desktop_phone_height(self, height):
        _check_phone_height(height)
        _atomic_file(self.root / "desktop-phone-height", str(height).encode("ascii"))

    def run(self, store, source_id, job_id, start, end, *, android_height=720):
        source_id, job_id = _id(source_id), _id(job_id)
        if type(start) is not int or type(end) is not int or not 0 <= start < end <= (1 << 53):
            raise ValueError("Choose valid in and out times in milliseconds.")
        _check_phone_height(android_height)
        # Existing jobs and Android requests use the original 720p signature.
        request = f"{source_id}/{start}/{end}"
        if android_height != 720:
            request += f"/{android_height}"
        signature = hmac.digest(self.index_key, request.encode(), "sha256")
        return self._finish(store, source_id, job_id, signature, render_cut, (start, end), android_height)

    def run_sequence(self, store, source_id, job_id, ranges, android_height=720, *,
                     names=None, cancel=None, progress=None, mute=False):
        """Local desktop only. The Android receiver still accepts one cut.

        Progress counts expanded sections, including repetitions. Once the
        encrypted bundle is published, indexing completes even if cancel is set.
        """
        if type(mute) is not bool:
            raise RenderError("Mute must be enabled or disabled.")
        source_id, job_id = _id(source_id), _id(job_id)
        parts = checked_sequence(ranges, android_height)
        labels = sequence_names(parts, names)
        payload = json.dumps([source_id, android_height, parts, labels], separators=(",", ":")).encode("ascii")
        # Keep the original request digest for every existing unmuted edit.
        domain = b"vb-desktop-sequence-muted-v1/" if mute else b"vb-desktop-sequence-v1/"
        signature = hmac.digest(self.index_key, domain + payload, "sha256")
        return self._finish(store, source_id, job_id, signature, render_sequence, (parts,), android_height,
                            names=labels, cancel=cancel, progress=progress, mute=mute)

    def _finish(self, store, source_id, job_id, signature, render, args, android_height, **options):
        final = self.results / job_id
        cancel = options.get("cancel")
        progress = options.get("progress")
        total = len(args[0]) if progress is not None else 0
        report_progress(cancel, progress, 0, total, "Checking source")
        with _render_lock(self.root / "render.lock"):
            self._clear_interrupted()
            if not final.exists():
                with tempfile.TemporaryDirectory(prefix=".render-", dir=self.root) as tmp, contextlib.ExitStack() as stack:
                    working = Path(tmp)
                    (working / ".vb-job").touch()
                    registered = self.sources / source_id
                    if registered.exists():
                        record = self._registered_source(source_id)
                        original = Path(record["path"])
                        source = stack.enter_context(private_workspace()) / original.name
                        with source.open("xb") as output:
                            if not hmac.compare_digest(_hash_file(original, output, cancel=cancel), record["sha256"]):
                                raise ChangedSource
                    else:
                        source = store.path_for(source_id)
                    bundle = working / "complete"
                    bundle.mkdir(mode=0o700)
                    render(source, *args, bundle / "master.vbv", android_copy=bundle / "android.vbv",
                           key=self.key, android_height=android_height, **options)
                    _atomic_file(bundle / "request", signature)
                    # This rename is the commit point. Never report cancellation
                    # after it or remove a previously completed job on a retry.
                    report_progress(cancel, progress, total, total, "Saving to vault")
                    os.replace(bundle, final)
                    _sync_directory(self.results)
            elif not hmac.compare_digest((final / "request").read_bytes(), signature):
                raise JobConflict
            else:
                report_progress(cancel, progress, total, total, "Using saved copies")
            # The two sealed files are published together. A retry after a crash here
            # re-indexes the identical master without creating or rendering another one.
            if not (final / "android.vbv").is_file():
                raise FileNotFoundError("Previously rendered phone copy is missing")
            if not (final / "master-id").exists():
                master_id = store.import_file(final / "master.vbv")
                _atomic_file(final / "master-id", master_id.encode("ascii"))
            else:
                store.path_for((final / "master-id").read_text(encoding="ascii"))
            (final / "master.vbv").unlink(missing_ok=True)
        return final / "android.vbv"

    def handle(self, handler, store):
        # Authenticate the bounded body and freshness before decoding any request fields.
        try:
            headers = handler.headers
            if headers.get("Transfer-Encoding") or len(headers.get_all("Content-Length", [])) != 1:
                raise ValueError
            length = int(headers["Content-Length"])
            timestamp = headers.get("X-VBV-Time", "")
            if not 0 < length <= 4096 or not re.fullmatch("[0-9]{13}", timestamp):
                raise ValueError
            body = handler.rfile.read(length)
            if len(body) != length:
                raise ValueError
            proof = hmac.digest(self.network_key, b"cut" + timestamp.encode("ascii") + body, "sha256").hex()
            actual = headers.get("X-VBV-Auth", "")
            if not re.fullmatch("[0-9a-fA-F]{64}", actual) or not hmac.compare_digest(actual.lower(), proof) or abs(time.time()*1000-int(timestamp)) > 300_000:
                handler.send_error(403, "Check pairing and device clocks")
                return
            data = json.loads(body)
            if not isinstance(data, dict) or set(data) != {"source", "jobId", "startMs", "endMs"}:
                raise ValueError
            path = self.run(store, data["source"], data["jobId"], data["startMs"], data["endMs"])
        except Busy:
            handler.send_error(503, "PC is rendering. Retry the same job.")
            return
        except (ChangedSource, JobConflict):
            handler.send_error(409, "Source revision or job parameters changed")
            return
        except (FileNotFoundError, KeyError):
            handler.send_error(404, "Source or required PC program unavailable")
            return
        except RenderError:
            handler.send_error(422, "PC could not render this source or range")
            return
        except (ValueError, TypeError, UnicodeError):
            handler.send_error(400, "Invalid cut or unsupported source")
            return
        except Exception:
            handler.send_error(500, "PC could not finish the cut")
            return
        with path.open("rb") as result:
            header = result.read(20)
            if len(header) != 20 or header[:4] != b"VBV1":
                handler.send_error(500, "Stored result unavailable")
                return
            result.seek(0)
            proof = hmac.digest(self.network_key, b"cut-result" + bytes.fromhex(data["jobId"]) + header[4:], "sha256")
            handler.send_response(200)
            handler.send_header("Content-Type", "application/octet-stream")
            handler.send_header("Cache-Control", "no-store")
            handler.send_header("Content-Length", str(os.fstat(result.fileno()).st_size))
            handler.send_header("X-VBV-Result", proof.hex())
            handler.end_headers()
            shutil.copyfileobj(result, handler.wfile, length=1024 * 1024)
