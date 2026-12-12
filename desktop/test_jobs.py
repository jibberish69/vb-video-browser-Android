import hashlib
import hmac
import http.client
import io
import json
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

from pcvault_crypto import net_key, open_container, seal_container
from pcvault_jobs import ChangedSource, CutJobs, JobConflict
from pcvault_storage import VaultStore, make_server
from vb_vault import export_phone_copy, extract_mp4


class PhonePreferenceTests(unittest.TestCase):
    def test_preference_is_local_to_the_vault_and_invalid_values_fall_back(self):
        with tempfile.TemporaryDirectory() as tmp:
            key = secrets.token_bytes(32)
            jobs = CutJobs(Path(tmp) / "first", key)
            self.assertEqual(jobs.desktop_phone_height(), 720)
            jobs.remember_desktop_phone_height(1080)
            self.assertEqual(CutJobs(jobs.root, key).desktop_phone_height(), 1080)
            self.assertEqual(CutJobs(Path(tmp) / "second", key).desktop_phone_height(), 720)
            for invalid in (None, "720", 720.0, 2160):
                with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                    jobs.remember_desktop_phone_height(invalid)
                with self.assertRaises(ValueError):
                    jobs.run(None, "a" * 32, "b" * 32, 0, 100, android_height=invalid)
            self.assertEqual(jobs.desktop_phone_height(), 1080)
            pref = jobs.root / "desktop-phone-height"
            pref.write_bytes(b"1080junk")
            self.assertEqual(jobs.desktop_phone_height(), 720)
            jobs.remember_desktop_phone_height(720)
            self.assertEqual(pref.read_bytes(), b"720")


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires FFmpeg")
class RoundTrip(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.key = secrets.token_bytes(32)
        self.net = net_key(self.key)
        self.store = VaultStore(self.root / "vault", self.key)
        self.jobs = CutJobs(self.store.root / "edits", self.key)
        self.server = make_server(self.store, port=0, cut_handler=self.jobs.handle)
        thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.original = self.root / "test video.mp4"
        subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=160x90:r=30:d=2",
                        "-f", "lavfi", "-i", "sine=duration=2", "-c:v", "libx264", "-c:a", "aac",
                        str(self.original)], check=True)

    def http(self, verb, path, body, headers):
        conn = http.client.HTTPConnection(*self.server.server_address[:2], timeout=30)
        try:
            conn.request(verb, path, body, headers)
            reply = conn.getresponse()
            return reply.status, reply.headers, reply.read()
        finally:
            conn.close()

    def upload(self):
        movie = self.original.read_bytes()
        meta = {"name": self.original.name, "size": len(movie)}
        envelope = io.BytesIO()
        file_id = seal_container(self.key, meta, io.BytesIO(movie), envelope)
        tag = hmac.digest(self.net, b"item" + meta["name"].encode() + b"|" + str(len(movie)).encode(), "sha256").hex()
        stamp = str(int(time.time()*1000))
        auth = hmac.digest(self.net, b"put"+file_id+tag.encode()+stamp.encode(), "sha256").hex()
        status, _, body = self.http("PUT", "/vbv/1/file/"+file_id.hex(), envelope.getvalue(),
                                    {"X-VBV-Time":stamp, "X-VBV-Auth":auth, "X-VBV-Item":tag})
        self.assertEqual(status, 201)
        self.assertEqual(json.loads(body)["proof"], hmac.digest(self.net, b"stored"+file_id,"sha256").hex())
        return file_id.hex()

    def post(self, data, valid=True):
        body = json.dumps(data, separators=(",", ":")).encode()
        stamp = str(int(time.time()*1000))
        auth = hmac.digest(self.net, b"cut"+stamp.encode()+body, "sha256").hex()
        return self.http("POST","/vbv/1/cut",body,{"X-VBV-Auth":auth if valid else "0"*64,"X-VBV-Time":stamp})

    def test_upload_render_return_reopen_and_retry(self):
        prior = hashlib.sha256(self.original.read_bytes()).digest()
        source = self.upload()
        job_id = secrets.token_hex(16)
        data = dict(source=source, jobId=job_id, startMs=300, endMs=1300)
        self.assertEqual(self.post(data, valid=False)[0],403)
        status, headers, mobile = self.post(data)
        self.assertEqual(status,200)
        phone_file = io.BytesIO()
        fid, meta = open_container(self.key,io.BytesIO(mobile),phone_file)
        self.assertEqual(headers["X-VBV-Result"],hmac.digest(self.net,b"cut-result"+bytes.fromhex(job_id)+fid,"sha256").hex())
        self.assertEqual(meta["size"],len(phone_file.getvalue()))
        self.assertEqual(meta["durationMs"],1000)
        (self.root/"mobile.mp4").write_bytes(phone_file.getvalue())
        master_id = (self.jobs.results/job_id/"master-id").read_text()
        extract_mp4(self.store,master_id,self.root/"master.mp4")
        portable = self.root / "transfer.vbv"
        export_phone_copy(self.jobs, master_id, portable)
        self.assertEqual(portable.read_bytes(), mobile)
        with self.assertRaises(FileExistsError):
            export_phone_copy(self.jobs, master_id, portable)
        damaged = self.jobs.results / job_id / "android.vbv"
        damaged.write_bytes(mobile[:-1])
        with self.assertRaises(ValueError):
            export_phone_copy(self.jobs, master_id, self.root / "damaged.vbv")
        self.assertFalse((self.root / "damaged.vbv").exists())
        self.assertFalse(list(self.root.glob(".vb-export-*")))
        damaged.write_bytes(mobile)
        for name in ("master.mp4","mobile.mp4"):
            subprocess.run(["ffmpeg","-v","error","-i",str(self.root/name),"-f","null","-"],check=True)
        with self.assertRaises(FileExistsError):
            extract_mp4(self.store, master_id, self.root/"master.mp4")
        self.assertEqual(len(self.store.ids()),2)
        with patch("pcvault_jobs.render_cut",side_effect=AssertionError("already rendered")):
            self.assertEqual(self.post(data)[2],mobile)
            self.assertEqual(self.post(dict(data,endMs=1500))[0],409)
        self.assertEqual(self.store.ids(), VaultStore(self.store.root,self.key).ids())
        self.assertEqual(prior,hashlib.sha256(self.original.read_bytes()).digest())

    def test_registered_pc_source_is_read_locally_and_revision_checked(self):
        source = self.jobs.register(self.original)
        job_id = secrets.token_hex(16)
        result = self.jobs.run(self.store,source,job_id,300,1300)
        with result.open("rb") as stream:
            _, meta = open_container(self.key,stream)
        self.assertIn("test video",meta["name"])
        self.original.write_bytes(b"new revision")
        with self.assertRaises(ChangedSource):
            self.jobs.run(self.store, source, secrets.token_hex(16), 300, 1300)

    def test_desktop_1080p_and_android_default_have_distinct_retry_signatures(self):
        hd = self.root / "HD.mp4"
        subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                        "color=blue:s=1920x1080:r=12:d=1", "-c:v", "libx264", str(hd)],
                       check=True, timeout=30)
        source = self.jobs.register(hd)
        desktop, android = secrets.token_hex(16), secrets.token_hex(16)
        high = self.jobs.run(self.store, source, desktop, 0, 750, android_height=1080)
        with high.open("rb") as stream:
            _, info = open_container(self.key, stream)
        self.assertEqual((info["width"], info["height"]), (1920, 1080))
        self.jobs.remember_desktop_phone_height(1080)
        status, _, mobile = self.post(dict(source=source, jobId=android, startMs=0, endMs=750))
        self.assertEqual(status, 200)
        _, info = open_container(self.key, io.BytesIO(mobile))
        self.assertEqual((info["width"], info["height"]), (1280, 720))
        original = hmac.digest(self.jobs.index_key, f"{source}/0/750".encode(), "sha256")
        self.assertEqual((self.jobs.results / android / "request").read_bytes(), original)
        with patch("pcvault_jobs.render_cut", side_effect=AssertionError("unexpected re-render")):
            reopened = CutJobs(self.jobs.root, self.key)
            self.assertEqual(reopened.run(self.store, source, desktop, 0, 750, android_height=1080), high)
            self.assertEqual(reopened.run(self.store, source, android, 0, 750).read_bytes(), mobile)
            with self.assertRaises(JobConflict):
                reopened.run(self.store, source, desktop, 0, 750)
            with self.assertRaises(JobConflict):
                reopened.run(self.store, source, android, 0, 750, android_height=1080)
