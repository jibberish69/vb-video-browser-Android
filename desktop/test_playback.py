import hashlib
import hmac
import json
import time
import http.client
import io
import os
import shutil
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

from pcvault_crypto import CHUNK, VaultError, seal_container
from pcvault_playback import EncryptedVideo, Playback, playback_server, range_bounds
from pcvault_storage import VaultStore, make_server

try:
    from vault_gui import VaultWindow
except ImportError as exc:
    if exc.name not in ("tkinter", "_tkinter"):
        raise
    VaultWindow = None


class PlaybackTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.store = VaultStore(self.root / "vault", bytes(range(32)))

    def import_bytes(self, data):
        envelope = self.root / "source.vbv"
        with envelope.open("wb") as out:
            seal_container(self.store.key, {"name": "fixture.mp4", "size": len(data)}, io.BytesIO(data), out)
        return self.store.import_file(envelope)

    def start_video(self, data, ident=None):
        if ident is None:
            ident = self.import_bytes(data)
        video = EncryptedVideo(self.store, ident)
        srv = playback_server(video, "test-secret")
        worker = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": .01}, daemon=True)
        worker.start()
        def close():
            srv.closing.set()
            srv.shutdown()
            srv.server_close()
            worker.join()
        self.addCleanup(close)
        return ident, video, srv

    def request(self, server, headers=None, path="/test-secret", method="GET"):
        with self.subTest(method=method, headers=headers):
            c = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=4)
            try:
                c.request(method, path, headers=headers or {})
                r = c.getresponse()
                return r.status, dict(r.getheaders()), r.read()
            finally:
                c.close()

    def test_ranges_recover_cross_chunk_and_tail_without_plaintext_files(self):
        data = b"\0\0\0\x20ftypisom\0\0\0\0" + bytes(range(256)) * 4096 + b"last"
        ident, _, srv = self.start_video(data)
        before = hashlib.sha256(self.store.path_for(ident).read_bytes()).hexdigest()
        for start, last in ((0, 15), (CHUNK - 10, CHUNK + 10), (len(data) - 8, len(data) - 1)):
            code, headers, body = self.request(srv, {"Range": f"bytes={start}-{last}"})
            self.assertEqual(code, 206)
            self.assertEqual(headers["Content-Range"], f"bytes {start}-{last}/{len(data)}")
            self.assertEqual(headers["Cache-Control"], "no-store")
            self.assertEqual(body, data[start:last + 1])
        code, headers, body = self.request(srv, method="HEAD")
        self.assertEqual((code, int(headers["Content-Length"]), body), (200, len(data), b""))
        self.assertEqual(srv.server_address[0], "127.0.0.1")
        self.assertEqual(hashlib.sha256(self.store.path_for(ident).read_bytes()).hexdigest(), before)
        self.assertEqual(list(self.root.rglob("*.mp4")), [])

    def test_wrong_url_wrong_host_and_unsatisfiable_ranges(self):
        _, _, srv = self.start_video(b"\0\0\0\x20ftypisom\0\0\0\0" + b"1234")
        self.assertEqual(self.request(srv, path="/other")[0], 404)
        self.assertEqual(self.request(srv, {"Host": "attacker.invalid"})[0], 404)
        for value in ("bytes=9-2", "bytes=999-", "bytes=0-2,4-6", "bytes=-0"):
            self.assertEqual(self.request(srv, {"Range": value})[0], 416)
        self.assertEqual(range_bounds("bytes=-10", 100), (90, 100, True))
        self.assertEqual(range_bounds("bytes=95-120", 100), (95, 100, True))

    def test_player_launch_excludes_proxy_and_report_settings(self):
        ident = self.import_bytes(b"\0\0\0\x20ftypisom\0\0\0\0" + b"video")
        settings = {"http_proxy": "unused", "HTTPS_PROXY": "unused", "ALL_PROXY": "unused", "FFREPORT": "unused"}
        with patch.dict(os.environ, settings), patch("pcvault_playback.shutil.which", return_value="ffplay"), \
                patch("pcvault_playback.subprocess.Popen") as launch:
            session = Playback(self.store, ident)
            try:
                env = launch.call_args.kwargs["env"]
                self.assertFalse({key.lower() for key in env} & {key.lower() for key in settings})
                self.assertIn("FFREPORT", os.environ)
            finally:
                session.close()

    def test_modified_file_never_returns_a_damaged_chunk(self):
        data = b"\0\0\0\x20ftypisom\0\0\0\0" + b"x" * CHUNK
        ident = self.import_bytes(data)
        movie = EncryptedVideo(self.store, ident)
        with self.store.path_for(ident).open("r+b") as f:
            f.seek(-2, os.SEEK_END)
            byte = f.read(1)
            f.seek(-1, os.SEEK_CUR)
            f.write(bytes([byte[0] ^ 1]))
        with self.assertRaises(VaultError):
            list(movie.blocks(CHUNK, len(data)))

    @unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg required for decode smoke test")
    def test_real_mp4_with_trailing_metadata_decodes_over_loopback(self):
        output = self.root / "fixture.mp4"
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                        "color=blue:s=32x32:r=12:d=1", "-c:v", "mpeg4", str(output)],
                       check=True, timeout=25)
        data = output.read_bytes()
        self.assertGreater(data.index(b"moov"), data.index(b"mdat"))
        output.unlink()
        sealed = io.BytesIO()
        file_id = seal_container(self.store.key, {"name": "fixture.mp4", "size": len(data)}, io.BytesIO(data), sealed)
        mac = lambda value: hmac.digest(self.store.net, value, "sha256").hex()
        tag = mac(f"itemfixture.mp4|{len(data)}".encode("ascii"))
        stamp = str(int(time.time() * 1000))
        headers = {"X-VBV-Item": tag, "X-VBV-Time": stamp,
                   "X-VBV-Auth": mac(b"put" + file_id + tag.encode() + stamp.encode())}
        with make_server(self.store, port=0) as receiver:
            worker = threading.Thread(target=receiver.serve_forever,
                                      kwargs={"poll_interval": .01}, daemon=True)
            worker.start()
            connection = http.client.HTTPConnection(*receiver.server_address, timeout=5)
            try:
                connection.request("PUT", "/vbv/1/file/" + file_id.hex(), sealed.getvalue(), headers)
                reply = connection.getresponse()
                self.assertEqual(reply.status, 201)
                self.assertEqual(json.load(reply)["proof"], mac(b"stored" + file_id))
            finally:
                connection.close()
                receiver.shutdown()
                worker.join()
        _, _, srv = self.start_video(data, file_id.hex())
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-protocol_whitelist", "http,tcp", "-ss", "0.4",
                        "-f", "mov", "-i", f"http://127.0.0.1:{srv.server_port}/test-secret", "-f", "null", "-"],
                       check=True, timeout=25)
        self.assertFalse(output.exists())

    @unittest.skipUnless(VaultWindow, "Tk components unavailable")
    def test_playback_of_vault_video_requires_explicit_click_and_can_stop(self):
        w = MagicMock()
        w.playback = None
        w.closing = False
        w.selected.return_value = ("Vault video", "ab" * 16)
        VaultWindow.toggle_playback(w)
        w.task.assert_called_once()
        started = w.task.call_args.args[2]
        session = MagicMock()
        started(session)
        self.assertIs(w.playback, session)
        VaultWindow.stop_playback(w)
        session.close.assert_called_once()
        self.assertIsNone(w.playback)
