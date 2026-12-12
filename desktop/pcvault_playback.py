"""Seekable, local-only playback of a single authenticated VBV1 asset."""

import hmac
import http.server
import os
import re
import secrets
import shutil
import subprocess
import threading

from media_process import process_options, tool_path
from pcvault_crypto import TAG, _decrypt, _open_header, _read, VaultError


class EncryptedVideo:
    def __init__(self, store, asset_id):
        self.key = store.key
        self.path = store.path_for(asset_id)
        with self.path.open("rb") as source:
            self.file_id, _, self.chunk_size, self.cipher = _open_header(self.key, source)
            if self.file_id.hex() != self.path.stem:
                raise VaultError("Encrypted video does not match the catalog")
            self.offset = source.tell()
            rest = os.fstat(source.fileno()).st_size - self.offset
            span = self.chunk_size + TAG
            self.count = (rest + span - 1) // span
            tail = rest - (self.count - 1) * span
            if not 1 <= self.count <= 0xFFFFFFFF or not TAG <= tail <= span:
                raise VaultError("Incomplete encrypted video")
            self.size = rest - self.count * TAG
        self.mime, self.demuxer = media_type(b"".join(self.blocks(0, min(self.size, 16))))

    def blocks(self, start, stop):
        if not 0 <= start <= stop <= self.size:
            raise ValueError("Invalid video byte range")
        if start == stop:
            return
        with self.path.open("rb") as source:
            first = start // self.chunk_size
            source.seek(self.offset + first * (self.chunk_size + TAG))
            for i in range(first, (stop - 1) // self.chunk_size + 1):
                offset = i * self.chunk_size
                size = min(self.chunk_size, self.size - offset)
                data = _read(source, size + TAG)
                if len(data) != size + TAG:
                    raise VaultError("Incomplete encrypted video")
                block = _decrypt(self.cipher, self.file_id, i, i == self.count - 1, data)
                yield block[max(0, start - offset):min(size, stop - offset)]


def media_type(header):
    if len(header) >= 8 and header[4:8] == b"ftyp":
        return "video/mp4", "mov"
    if header.startswith(b"\x1a\x45\xdf\xa3"):
        return "video/webm", "matroska"
    if header.startswith(b"RIFF") and header[8:12] == b"AVI ":
        return "video/x-msvideo", "avi"
    raise VaultError("Playback supports MP4, MOV, WebM, MKV, and AVI. Save a copy to use another player.")


def range_bounds(value, size):
    if value is None:
        return 0, size, False
    match = re.fullmatch(r"bytes=([0-9]{1,19})?-([0-9]{1,19})?", value)
    if not match or not size or not any(match.groups()):
        raise ValueError("Invalid Range")
    start, last = match.groups()
    if start is None:
        if not int(last):
            raise ValueError("Empty suffix")
        return max(0, size - int(last)), size, True
    a = int(start)
    b = min(size, int(last) + 1) if last is not None else size
    if not a < b:
        raise ValueError("Invalid Range")
    return a, b, True


def playback_server(video, token):
    class Handler(http.server.BaseHTTPRequestHandler):
        timeout = 15

        def log_message(self, *_):
            pass

        def do_HEAD(self):
            self.serve_video(False)

        def do_GET(self):
            self.serve_video(True)

        def serve_video(self, include_body):
            if self.headers.get("Host") != f"127.0.0.1:{self.server.server_port}" or not hmac.compare_digest(
                    self.path.encode("utf-8"), ("/" + token).encode("ascii")):
                self.send_error(404)
                return
            try:
                ranges = self.headers.get_all("Range", [])
                if len(ranges) > 1:
                    raise ValueError("Only one range supported")
                a, b, part = range_bounds(ranges[0] if ranges else None, video.size)
            except ValueError:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{video.size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.send_response(206 if part else 200)
            self.send_header("Content-Type", video.mime)
            self.send_header("Content-Length", str(b - a))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if part:
                self.send_header("Content-Range", f"bytes {a}-{b - 1}/{video.size}")
            self.end_headers()
            if include_body:
                try:
                    for block in video.blocks(a, b):
                        if self.server.closing.is_set():
                            break
                        self.wfile.write(block)
                except (OSError, VaultError):
                    # Abort the response. Never substitute or send bytes that failed authentication.
                    self.close_connection = True

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.closing = threading.Event()
    return server


class Playback:
    def __init__(self, store, asset_id):
        player = tool_path("ffplay")
        if not player:
            raise RuntimeError("FFplay is required for private playback. Choose a full FFmpeg build in Video tools or save a copy.")
        player = os.path.abspath(player)
        video = EncryptedVideo(store, asset_id)
        token = secrets.token_urlsafe(32)
        self.server = playback_server(video, token)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": .05}, daemon=True)
        self.process = None
        self.thread.start()
        try:
            url = f"http://127.0.0.1:{self.server.server_port}/{token}"
            self.process = subprocess.Popen(
                [player, "-hide_banner", "-loglevel", "error", "-autoexit", "-window_title", "VB PC Vault playback",
                 "-protocol_whitelist", "http,tcp", "-f", video.demuxer, url],
                stdout=subprocess.DEVNULL, **process_options(),
            )
        except BaseException:
            self.close()
            raise

    def close(self):
        self.server.closing.set()
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
        if self.process is not None and self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
