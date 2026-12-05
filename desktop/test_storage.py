import hashlib
import hmac
import http.client
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor

from pcvault_crypto import open_container, seal_container
from pcvault_render import private_workspace
from pcvault_storage import VaultConflict, VaultStore, make_server


class StorageTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.key = bytes(range(32))
        self.store = VaultStore(self.root / "vault", self.key)
        self.meta = {"name": "personal.mp4", "size": 4}

    def seal(self, data=b"film", meta=None, file_id=None):
        out = io.BytesIO()
        actual_id = seal_container(self.key, self.meta if meta is None else meta,
                                   io.BytesIO(data), out, file_id=file_id)
        return actual_id.hex(), out.getvalue()

    def receive(self, sealed):
        return self.store.receive(io.BytesIO(sealed), len(sealed))

    def test_collisions_and_clip_revisions_are_preserved(self):
        first, a = self.seal()
        dup, b = self.seal(meta=dict(reversed(list(self.meta.items()))))
        other, c = self.seal(b"else")
        changes, d = self.seal(meta={**self.meta, "clips": [{"start": 1, "end": 2}]})
        self.assertEqual([first, first, other, changes], [self.receive(v) for v in [a, b, c, d]])
        reopened = VaultStore(self.root / "vault", self.key)
        self.assertEqual(reopened.ids(), sorted((first, other, changes)))
        self.assertEqual(reopened.path_for(dup), reopened.path_for(first))
        self.assertEqual(reopened.path_for(first).read_bytes(), a)
        self.assertNotIn(b"personal.mp4", reopened.database.read_bytes())
        with self.assertRaises(ValueError):
            VaultStore(self.root / "vault", bytes(32))

    def test_incomplete_or_conflicting_file_never_published(self):
        file_id, sealed = self.seal()
        self.assertRaises(ValueError, self.receive, sealed[:-1])
        self.assertEqual(self.store.ids(), [])
        self.assertEqual(list(self.store.objects.iterdir()), [])
        self.receive(sealed)
        _, different = self.seal(b"else", file_id=bytes.fromhex(file_id))
        self.assertRaises(VaultConflict, self.receive, different)
        self.assertEqual(self.store.path_for(file_id).read_bytes(), sealed)

    def test_folder_import_and_concurrent_retries(self):
        file_id, sealed = self.seal()
        path = self.root / "example.vbv"
        path.write_bytes(sealed)
        with ThreadPoolExecutor(max_workers=4) as pool:
            ids = list(pool.map(self.store.import_file, [path] * 8))
        self.assertEqual(ids, [file_id] * 8)
        self.assertEqual(self.store.ids(), [file_id])
        self.assertEqual(path.read_bytes(), sealed)
        self.assertEqual(len(list(self.store.objects.glob("*.vbv"))), 1)

    def test_a_damaged_previous_copy_is_healed_from_verified_retry(self):
        first, a = self.seal()
        second, b = self.seal()
        self.receive(a)
        self.store.path_for(first).unlink()
        self.assertEqual(self.receive(b), second)
        self.assertEqual(self.store.path_for(first), self.store.path_for(second))
        with self.store.path_for(first).open("rb") as src:
            plain = io.BytesIO()
            _, meta = open_container(self.key, src, plain)
            self.assertEqual((plain.getvalue(), meta), (b"film", self.meta))

    def test_restart_recovers_a_published_envelope_without_an_index_entry(self):
        file_id, sealed = self.seal()
        (self.store.objects / (file_id + ".vbv")).write_bytes(sealed)
        reopened = VaultStore(self.store.root, self.key)
        self.assertEqual(reopened.ids(), [file_id])
        self.assertEqual(reopened.path_for(file_id).read_bytes(), sealed)

    def test_missing_catalog_cannot_rebind_existing_files_to_a_wrong_key(self):
        file_id, sealed = self.seal()
        self.receive(sealed)
        self.store.database.unlink()
        with self.assertRaisesRegex(ValueError, "could not be verified"):
            VaultStore(self.store.root, bytes(32))
        restored = VaultStore(self.store.root, self.key)
        self.assertEqual(restored.path_for(file_id).read_bytes(), sealed)

    def test_restart_clears_abandoned_staging_but_preserves_active_work(self):
        with private_workspace(self.store.incoming) as active:
            active_file = active / "upload.partial"
            active_file.write_bytes(b"active")
            script = ("import os, sys; from pcvault_render import private_workspace; "
                      "lease = private_workspace(sys.argv[1]); work = lease.__enter__(); "
                      "(work / 'upload.partial').write_bytes(b'interrupted'); os._exit(0)")
            subprocess.run([sys.executable, "-c", script, str(self.store.incoming)],
                           cwd=Path(__file__).resolve().parent, check=True)
            self.assertEqual(len(list(self.store.incoming.glob("job-*"))), 2)
            VaultStore(self.store.root, self.key)
            self.assertEqual(active_file.read_bytes(), b"active")
            self.assertEqual(list(self.store.incoming.glob("job-*")), [active])

    def test_v1_upload_with_confirmed_receipt(self):
        file_id, sealed = self.seal()
        server = make_server(self.store, port=0, name="test receiver")
        with server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            def request(method, path, body=None, headers=None):
                conn = http.client.HTTPConnection(*server.server_address, timeout=5)
                try:
                    conn.request(method, path, body=body, headers=headers or {})
                    response = conn.getresponse()
                    return response.status, response.read()
                finally:
                    conn.close()
            try:
                def mac(data):
                    return hmac.new(self.store.net, data, hashlib.sha256).hexdigest()
                nonce = bytes(range(16))
                code, body = request("GET", "/vbv/1/hello?nonce=" + nonce.hex())
                self.assertEqual(code, 200)
                self.assertEqual(json.loads(body), {"name": "test receiver", "proof": mac(b"server" + nonce)})
                tag = mac(b"itempersonal.mp4|4")
                stamp = str(int(time.time() * 1000))
                headers = {"X-VBV-Item": tag, "X-VBV-Time": stamp,
                           "X-VBV-Auth": mac(b"put" + bytes.fromhex(file_id) + tag.encode() + stamp.encode())}
                path = "/vbv/1/file/" + file_id
                self.assertEqual(request("PUT", path, sealed)[0], 403)
                status, body = request("PUT", path, sealed[:-1], headers)
                self.assertEqual((status, body), (422, b""))
                self.assertEqual(self.store.ids(), [])
                status, body = request("PUT", path, sealed, headers)
                self.assertEqual(status, 201)
                self.assertEqual(json.loads(body)["proof"], mac(b"stored" + bytes.fromhex(file_id)))
                self.assertEqual(self.store.path_for(file_id).read_bytes(), sealed)
                self.assertEqual(request("HEAD", "/vbv/1/item/" + tag)[0], 404)
            finally:
                server.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()
