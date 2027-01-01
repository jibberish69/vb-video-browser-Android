import base64
import contextlib
import hashlib
import io
import json
from pathlib import Path
import secrets
import tempfile
import unittest
from unittest import mock

from pcvault_backup import SegmentedVideo, import_backup, mask, mask_key, private_videos
from pcvault_crypto import VaultError, open_container, seal_container
from pcvault_storage import VaultStore
import vb_vault

KEY = bytes(range(32))
# Two masked 1 KiB segments as the phone sends them, with two videos of which the second goes across both.
# SealedSourceTest.theSegmentsThePythonVaultIsTestedWithAreWhatThePhoneSends checks that it still does.
SEGMENTS = {"a0" * 16: (
    "m0aZujKNVe7/cZIGf4EfXdD4eVL8iQ+UOtTzEdFEE9+rnktF4MggpukBC+zcW6zb/KeO1wHgG8yVRbkP4LNubLsvi/MKrcyDSGi4"
    "6CR852P403KIDOGdtyODiLamGc796VuywLL82sgteITnC0LhKnyCJM7h6qPKYZ9wLWmEY0TJYbmlKoEEv6h/wq6nZP3A+/9EbeNi"
    "v3tj6NLmB0KQtmCWsO6/Ry3m28iqEvD1aM8k/08O3ep4DSP+icBG2lxH188YTi3O8VX2khkbgBP8qlju4fD1SxZlhs8UyJpv5u1R"
    "h/SbOw8inFwraO9O0ndaH0V3NU7j2ryQP1OvGSF7Q9Q5kFLXnvWgSI2jgBlTiHY50cyI5il9WH/ozVRJAr1k1ryKqPycOnJe7vSN"
    "QKDg0aFCpE/mVL3CAWe3IIZEDFsnjGJdq5HKti27Od2urg9OuaTmx2j+YnhMhwY3GyFstftyQ7+bqg6Zq87NPnB5PcTm6VitYdbX"
    "nJhLNakLT1sH8owSe8MnWFlnGK6AUXwu//8C5JN/XYldapLnFlYXqKk9b0aga+u/NewZMUY99eQOJ/xkRTful1SImuP2FDVB+vcG"
    "20bQOn6vE9hF+PD2XEJWd809pf7c8lOC4rU3N6NrPulVtUo7FLUooY8dp1mteKSmo31U4SamdmvIzV5K7ygKLzMHox1pmCClSYQF"
    "MZDi8I48O5TWiJUFgjAVN/U7GE1tdmsdfpY/hAo0U3jcoSr4nGGkAAIz11B9KAxXyHS9xE55MIBRUTvxCx5wr2GUmVcEDxsWPOmJ"
    "Z6ej+0OeF5sn8OgToRN7LvqIjb7HjJ52R7rh9TUC+Q/t7svf8BZELHcnnkw9HtOvA4+FPz7bwJbKcMKe9MiIEa3R2UMxCuWWFFkd"
    "a3+h+WMX32uG87c+YYDSJER/IuipL0u8rVug7sFFvD2dAl/6wyfUddS92KnEn1wX8gwRa5akT+X8SoOMUc98NNO6W98hY/owLZr6"
    "Q6zvVPIFow2j3t1kTSeB1WerIQu/gKnrgj99DJ8vOLwk+QbgZ7lWk6p9GGh84Mj12T6Ymm0TxN4ithP4d8MH5aO9t9dX9McjqqeX"
    "YSS1FZos6tpEMAdMBAKp3J0SoLyT2SQxO4BrmWlpNM8aIMYHPVKtQBluE4qIm4ZNUaRL2+KFtq+pqYHVZX4gqgqgQ/c1rva6pNIT"
    "C82Kda0A8dOyos3Tn8n4an0yeAprYOkbDhPubibgw+1No1gkUtFqAFgR92Ng+eG8o8ufO1RnZgzpPW6WIQxPs6CG7Lr5zxmJw8bN"
    "oVuCg/xdvVUs8X9BEGd+fEj7Jee6XMqLM0+88boGSKsC+WHHrz4Dud4HxjK3t7dp5Q=="), "b1" * 16: (
    "j4SjeeREQh/Qq0o5BjVzOUz7na3xFc4XtEI6g7JY+vypVYm5gpLVUvlu5w2YQltIu3IwuuUzMx56HhZmcCkX/vquI58Nnk5RzZmH"
    "jJ9BooLNi15W0yzC9B+FN8y5fxkWnOL90PY9siI+GCHuCqqgSC+xnmbzSXdQvd3a+y0kBhmf7ASr+5RtH7THVkwd1ZQonRJ9vnRr"
    "v3UKVI1hCpkqN0kHROSic+nKShHANmq0knxTRXLe4ZWZSBb3/6VWkPC42S+XgaWEqgVu1JJhR2wn7HR0bNc9kAMM3VFiy8JVsZWA"
    "UZ6dGWC8EuJ2lXxAJKcQHAtnPslJxqmySTV3Mv6W+Ier/ycFBtr56B0hpVgdmUaAHBUpjFwijr6xW8pnZ3ZTGx+t8SgKh+HKAhbV"
    "42w5AQrT4f/LvcXkCRUM6prT45u5OO605GzxNHbFqvauSnEablnvJwJfTnebVJgAefJXTn37gZZ8pPA8GUs3wAcIw6ZEKn6mEgjV"
    "bP7gDe2iK1APCZf7XAOtvh5f6+R4uuJ3o9w0oHM0rhgJ/+pceAClnJN4du/KHykwEQznq5ADfYQRcyIEdhyGWX61zxRQppll2g4M"
    "U7NXCX9bcrpFMPICu3ihD5B/0FbQwOMruLBMV+WVKTKr9ef2Qov6ID+pA/JcJtBeR4bnz82OR0MY/ie54e9pGpUNexbhklRyk42y"
    "A17wg0+I8cyscZeioDxZtf6rNfYA1pV4pnvLeoiSOUIxeF6B2j6Eym4rBKy7xyMRYO4cNsR/kQBYyiM7/wKrD8fM6Chhfq/aGr2H"
    "aezqrRHtHrjsYX+C2pL4jSoNgKIkpGr9SJpc4+OCOeSimmTUGxnkbxf1TKOevTgLHBywxpPFrmMjQErFo3R0sQVPae9Oi8mhqsuC"
    "7Ib1tgWukV0Q8ajvbGQrvtipGTQxoiBiOorCgbhMHORC7To9B41P31BCL119O4EPMuKvE1wsn87sDdLK06680h9a8/63UZzVlCGg"
    "/lZPx78OnPvdRdQMGR33iWnpub8PrfKXCTYOdxAGkDXaDyWqzl73hoQEMmL7bjybJ0GP5ZhyDmvYGWod9lS7nSTy+IEEYiQABYxg"
    "RItB3xhxwH+OnxTZzAsgGVwIagmnn5ChUzZCAP1PAiQGyeUQKeFFOoANehqr7oijI+/uJ0L5VzAj0m6h7tpcoZvAP2Dx8fpiMLnl"
    "2Qee6+KrTj6WjWxkjF7fNoSDeY4tfJpJeZH7z1UF44tL5ZklacIhyXl5vrchYQoY1hYkyz+3d3Z2BljrT5e42J5j0Jo/1i1yCJUi"
    "Ej6Tc4W0wmahc/IGF+crpne+MHV9Ewf0/hj9/YZg1LJvVGBBOVg+YGYLjGO7p1PzmA==")}
SHA = {"a0" * 16: "ec4f4e057626b982669e943e15644a3f48ccc0f39855881f060862c86eaa263c",
       "b1" * 16: "81e1b8adcb737bae2a55ccb63fd5338079e11c75cc423d2a84d2b08615baf1f5"}
VIDEOS = [
    {"id": bytes(range(96, 112)).hex(), "size": 700, "sealed": 788, "p": [["a0" * 16, 0, 788, 0, 1]]},
    {"id": bytes(range(112, 128)).hex(), "size": 500, "sealed": 588,
     "p": [["a0" * 16, 788, 236, 0, 1], ["b1" * 16, 0, 352, 236, 1]]},
]
PLAIN = [bytes((j * 7 + i) % 256 for j in range(n)) for i, n in enumerate((700, 500))]


def backup_folder(root, sets, segments):
    folder = Path(root) / "phone"
    for name in ("seg", "sealed", "sets"):
        (folder / "backup" / name).mkdir(parents=True)
    for name, data in segments.items():
        (folder / "backup" / "seg" / (name + ".seg")).write_bytes(data)
    for n, records in enumerate(sets, 1):
        body, sealed = json.dumps({"v": 1, "at": n, **records}).encode() + b" " * 1000, io.BytesIO()
        file_id = secrets.token_bytes(16)
        seal_container(KEY, {"name": "records", "kind": "vb-records", "v": 1}, io.BytesIO(body), sealed, file_id=file_id)
        (folder / "backup" / "sealed" / (file_id.hex() + ".vbv")).write_bytes(sealed.getvalue())
        (folder / "backup" / "sets" / f"set-2026010{n}-000000-abcd.json").write_text(
            json.dumps({"v": 1, "n": n, "setId": f"set-{n}", "sealedRecords": file_id.hex()}))
    return folder


class BackupTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.segments = {name: base64.b64decode(data) for name, data in SEGMENTS.items()}

    def test_the_phones_segments_open_and_show_nothing_without_the_key(self):
        for name, data in self.segments.items():
            self.assertEqual(SHA[name], hashlib.sha256(data).hexdigest())
            self.assertNotIn(b"VBV1", data)
        folder = backup_folder(self.root, [{"videos": VIDEOS}], self.segments)
        store = VaultStore(self.root / "vault", KEY)
        self.assertEqual([(v["id"], v["id"], None) for v in VIDEOS], list(import_backup(store, folder)))
        for i, video in enumerate(VIDEOS):
            out = io.BytesIO()
            with (self.root / "vault" / "objects" / (video["id"] + ".vbv")).open("rb") as source:
                _, metadata = open_container(KEY, source, out)
            self.assertEqual(PLAIN[i], out.getvalue())
            self.assertEqual({"name": f"v{i}.mp4", "size": len(PLAIN[i])}, metadata)

    def test_the_mask_comes_off_from_any_offset(self):
        key, data = mask_key(KEY, b"s" * 16), secrets.token_bytes(5000)
        whole = mask(key, 0, data)
        for at in (0, 1, 15, 16, 17, 4097):
            self.assertEqual(data[at:], mask(key, at, whole[at:]))
        self.assertNotEqual(key, mask_key(KEY, b"t" * 16))
        for size in (1, 7, 16, 100, 5000):
            source = SegmentedVideo(KEY, backup_folder(self.root / str(size), [], self.segments) / "backup" / "seg", VIDEOS[1])
            self.assertEqual(588, len(b"".join(iter(lambda: source.read(size), b""))))

    def test_a_segment_4220_sent_unmasked_opens_and_one_video_can_be_in_both_kinds(self):
        first = "a0" * 16
        segments = dict(self.segments)
        segments[first] = mask(mask_key(KEY, bytes.fromhex(first)), 0, segments[first])
        self.assertEqual(b"VBV1", segments[first][:4])
        bare = [{**v, "p": [p[:4] if p[0] == first else p for p in v["p"]]} for v in VIDEOS]
        store = VaultStore(self.root / "vault", KEY)
        self.assertEqual([None, None], [error for _, _, error in import_backup(store, backup_folder(self.root, [{"videos": bare}], segments))])

    def test_newest_or_named_backup_and_the_command(self):
        folder = backup_folder(self.root, [{"videos": VIDEOS[:1]}, {"videos": VIDEOS}, {}], self.segments)
        self.assertEqual([], private_videos(KEY, folder))
        self.assertEqual(VIDEOS[:1], private_videos(KEY, folder, "set-1"))
        with self.assertRaises(FileNotFoundError):
            private_videos(KEY, folder, "set-9")
        with self.assertRaises(VaultError):
            private_videos(bytes(32), folder)
        args = vb_vault.parser().parse_args(["import-backup", str(folder), "--set", "set-2"])
        self.assertEqual((folder, "set-2"), (args.folder, args.set))

    def test_a_damaged_video_doesnt_keep_the_others_back_and_is_reported(self):
        damaged = dict(self.segments)
        first = "a0" * 16
        damaged[first] = damaged[first][:100] + bytes([damaged[first][100] ^ 1]) + damaged[first][101:]
        # The first video is damaged, the second is fine, the third is in a segment that is gone, the last is no record at all.
        gone = {"id": "c2" * 16, "size": 1, "sealed": 89, "p": [["c2" * 16, 0, 89, 0, 1]]}
        folder = backup_folder(self.root, [{"videos": [*VIDEOS, gone, "nonsense"]}], damaged)
        command = ["--root", str(self.root / "vault"), "--backup", "key", "import-backup", str(folder)]
        for _ in range(2):  # The same again: nothing is skipped the second time either.
            out = io.StringIO()
            with (mock.patch.object(vb_vault, "restore_key_file", return_value=KEY), mock.patch("getpass.getpass", return_value=""),
                  contextlib.redirect_stdout(out), self.assertRaises(SystemExit) as end):
                vb_vault.main(command)
            lines = out.getvalue().splitlines()
            self.assertEqual(4, len(lines))
            self.assertEqual(VIDEOS[1]["id"], lines[1])
            for line, name in ((lines[0], VIDEOS[0]["id"]), (lines[2], gone["id"]), (lines[3], "video 4")):
                self.assertTrue(line.startswith(f"FAILED {name}: "), line)
            self.assertNotIn(end.exception.code, (None, 0))
            for name in (VIDEOS[0]["id"], gone["id"], "video 4"):
                self.assertIn(name, str(end.exception.code))
            self.assertEqual([VIDEOS[1]["id"]], list(VaultStore(self.root / "vault", KEY).ids()))

    def test_a_whole_backup_ends_without_an_error(self):
        folder = backup_folder(self.root, [{"videos": VIDEOS}], self.segments)
        out = io.StringIO()
        with (mock.patch.object(vb_vault, "restore_key_file", return_value=KEY), mock.patch("getpass.getpass", return_value=""),
              contextlib.redirect_stdout(out)):
            vb_vault.main(["--root", str(self.root / "vault"), "--backup", "key", "import-backup", str(folder)])
        self.assertEqual([v["id"] for v in VIDEOS], out.getvalue().split())

    def test_damage_and_bad_records_are_refused(self):
        damaged = dict(self.segments)
        last = "b1" * 16
        damaged[last] = damaged[last][:100] + bytes([damaged[last][100] ^ 1]) + damaged[last][101:]
        store = VaultStore(self.root / "vault", KEY)
        for name, segments in (("a", damaged), ("b", {**self.segments, last: self.segments[last][:50]})):
            [(video, asset, error)] = import_backup(store, backup_folder(self.root / name, [{"videos": VIDEOS[1:]}], segments))
            self.assertEqual((VIDEOS[1]["id"], None), (video, asset))
            self.assertTrue(error)
        self.assertEqual([], list(store.ids()))
        for pieces in ([["../../x", 0, 588, 0, 1]], [["a0" * 16, 0, 500, 0, 1]], [["a0" * 16, 0, 588, 5, 1]], [["a0" * 16]], None):
            with self.assertRaises(VaultError):
                SegmentedVideo(KEY, self.root, {**VIDEOS[1], "p": pieces})


if __name__ == "__main__":
    unittest.main()
