import base64
import hashlib
import io
import json
import tempfile
import unittest
from pathlib import Path

from pcvault_crypto import (
    CHUNK, HEADER, MAX_BACKUP, MAX_META, VaultError, fingerprint, net_key,
    open_container, restore_key_file, restore_words, seal_container,
)


# Generated independently with Java 21 JCE using the Android VBV1 layout,
# UTF-8 metadata, PBKDF2WithHmacSHA256/PBEKeySpec, and AES/GCM/NoPadding.
KEY = bytes(range(32))
FILE_ID = bytes(range(96, 112))
METADATA = {"name": "café.mp4", "size": 15, "clips": [{"start": 10, "end": 27}], "future": "✓"}
JVM_VBV = base64.b64decode(
    "VkJWMWBhYmNkZWZnaGlqa2xtbm8AEAAAAAAAXRtLhUopeEc6AKrMgyZ15+8pGxWi7275"
    "jofzxX2q+3tGz9600JBtgKhwxR2M/7eNw03N2RgwIUE/SKSnN8y2D3OU8RNeJDxPHjwz8p"
    "0pQ8C9x9lv6gKC6J/ndcjDGVadRwpyXbzT7Qlbt0NBZs+psGDy9KQy9YJcmNlcHpg="
)
BACKUP = {
    "format": "vbkey1", "kdf": "PBKDF2-HMAC-SHA256", "iterations": 310000,
    "salt": "202122232425262728292a2b2c2d2e2f", "nonce": "404142434445464748494a4b",
    "key": ("442548a95fe674d10cbd4a8d82917ab62a54dd885aeb6e6e"
            "5463824757b8b52086d6e4dd33efca7babfdd91a35752776"),
    "fingerprint": "D3D551C3",
}
PHRASE = ("acid actor adult agent air alarm album alley amber anchor angel ankle apple april arch arena "
          "army arrow atlas atom aunt autumn baby badge bacon bag baker ball bamboo banana band bank cocoa april")


class ShortReader(io.BytesIO):
    def read(self, size=-1):
        return super().read(min(size, 3301))


class CryptoTests(unittest.TestCase):
    def test_jvm_golden_file_opens_and_matches_pc_output(self):
        plain = io.BytesIO()
        self.assertEqual((FILE_ID, METADATA), open_container(KEY, ShortReader(JVM_VBV), plain))
        self.assertEqual(b"phone recording", plain.getvalue())
        result = io.BytesIO()
        self.assertEqual(FILE_ID, seal_container(KEY, METADATA, io.BytesIO(plain.getvalue()), result,
                                                 file_id=FILE_ID))
        self.assertEqual(JVM_VBV, result.getvalue())
        self.assertEqual("D3D551C3", fingerprint(KEY))
        self.assertEqual("2f6adfdaf5e2c68c6673d0e5d2faab004165c3e36153296a2087b0ce0a68fd9a", net_key(KEY).hex())

    def test_stream_boundaries_and_random_ids(self):
        for size in (0, 1, CHUNK - 1, CHUNK, CHUNK + 1, 2 * CHUNK, 2 * CHUNK + 1):
            with self.subTest(size=size):
                data = b"v" * size
                dest = io.BytesIO()
                ident = seal_container(KEY, {"size": size}, ShortReader(data), dest)
                plain = io.BytesIO()
                self.assertEqual((ident, {"size": size}), open_container(KEY, ShortReader(dest.getvalue()), plain))
                self.assertEqual(data, plain.getvalue())
        self.assertNotEqual(seal_container(KEY, {}, io.BytesIO(), io.BytesIO()),
                            seal_container(KEY, {}, io.BytesIO(), io.BytesIO()))

    def test_rejects_wrong_key_swapped_chunks_and_missing_or_extra_tail(self):
        buf = io.BytesIO()
        seal_container(KEY, {}, io.BytesIO(bytes(CHUNK) + b"x" * CHUNK + b"tail"), buf)
        data = buf.getvalue()
        head = HEADER.size + 18  # "{}" plus its GCM tag
        stride = CHUNK + 16
        swapped = (data[:head] + data[head + stride:head + 2 * stride]
                   + data[head:head + stride] + data[head + 2 * stride:])
        corruptions = [data[:-1], data[:-20], data + b"x", swapped, data[:head]]
        for damaged in corruptions:
            with self.assertRaises(VaultError):
                open_container(KEY, io.BytesIO(damaged))
        with self.assertRaises(VaultError):
            open_container(b"x" * 32, io.BytesIO(JVM_VBV))
        for meta_size in (0, 15, MAX_META + 1):
            with self.assertRaises(VaultError):
                open_container(KEY, io.BytesIO(HEADER.pack(b"VBV1", FILE_ID, CHUNK, meta_size)))

    def test_restore_java_backup_and_verify_a_real_envelope(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "portable.vbkey"
            path.write_text(json.dumps(BACKUP), encoding="utf-8")
            recovered = restore_key_file(path, "Björk ☃ 東京 🐝")
            self.assertEqual(KEY, recovered)
            self.assertEqual((FILE_ID, METADATA), open_container(recovered, io.BytesIO(JVM_VBV)))
            with self.assertRaises(VaultError):
                restore_key_file(path, "other")
            path.write_bytes(b" " * (MAX_BACKUP + 1))
            with self.assertRaises(VaultError):
                restore_key_file(path, "")

    def test_recovery_words_and_dictionary_order(self):
        words = Path(__file__).with_name("words.txt").read_text().split()
        self.assertEqual("4e35b897bd4fa5d3bd8f764801dd747fee48e4890fd9e70bacc18e823da79467",
                         hashlib.sha256(" ".join(words).encode()).hexdigest())
        numbered = "\n".join(f"{i + 1}. {w.upper()}" for i, w in enumerate(PHRASE.split()))
        recovered = restore_words(numbered)
        self.assertEqual(KEY, recovered)
        self.assertEqual((FILE_ID, METADATA), open_container(recovered, io.BytesIO(JVM_VBV)))
        for bad in (PHRASE + " acid", PHRASE[:-6], PHRASE + "x", PHRASE.replace("actor", "apple")):
            with self.assertRaises(VaultError):
                restore_words(bad)


if __name__ == "__main__":
    unittest.main()
