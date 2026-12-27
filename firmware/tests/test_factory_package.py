"""Synthetic IDF outputs only. The JVM test independently constructs the same wire vector."""

import io
import struct
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from hashlib import md5, sha256
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import factory_package as factory

# SEC2 P-256 base point (public test data, not an owner credential).
POINT = bytes.fromhex("04" "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"
                      "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")
CONFIG = b'''CONFIG_IDF_TARGET="esp32s3"
CONFIG_IDF_INIT_VERSION="5.5.2"
CONFIG_ESPTOOLPY_FLASHSIZE_8MB=y
CONFIG_BOOTLOADER_OFFSET_IN_FLASH=0x0
CONFIG_PARTITION_TABLE_FILENAME="partitions.csv"
CONFIG_PARTITION_TABLE_OFFSET=0x8000
CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE=y
CONFIG_BOOTLOADER_LOG_LEVEL_NONE=y
'''


def partition_table():
    entries = bytearray()
    for line in (Path(factory.__file__).parent / "partitions.csv").read_text().splitlines():
        if line.startswith("#") or not line:
            continue
        label, kind, subtype, offset, size = map(str.strip, line.split(","))
        sub = {"nvs": 2, "ota": 0, "ota_0": 16, "ota_1": 17, "undefined": 6}[subtype]
        entries += struct.pack("<HBBII16sI", 0x50AA, {"app": 0, "data": 1}[kind], sub,
                               int(offset, 16), int(size, 16), label.encode(), 0)
    entries += b"\xeb\xeb" + b"\xff" * 14 + md5(entries).digest()
    return bytes(entries).ljust(0xC00, b"\xff")


def image(boot=False, point=POINT, version=b"ll1-42", project=b"luna-link", idf=b"v5.5.2", extra=0,
          drom=0x3C000020):
    if boot:
        descriptor = struct.pack("<II32s56x", 0x50, 1, idf)
        segments = [(0x3FCE2820, descriptor), (0x403C8700, bytes(24)), (0x403CB700, bytes(16))]
    else:
        descriptor = struct.pack("<I12x32s32s32x32s112x", 0xABCD5432, version, project, idf)
        segments = [(drom, descriptor + point.ljust(96, b"\0")),
                    (0x40374000, bytes(32)), (0x420001B0, bytes(16 + extra))]
    body = bytearray(struct.pack("<4BI4xH9xB", 0xE9, len(segments), 2, 0x3F, segments[1][0] + 4, 9, 1))
    checksum = 0xEF
    for address, data in segments:
        body += struct.pack("<II", address, len(data)) + data
        for value in data:
            checksum ^= value
    body += bytes(15 - len(body) % 16) + bytes([checksum])
    return bytes(body) + sha256(body).digest()


class FactoryPackageTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.boot = self.root / "bootloader/bootloader.bin"
        self.table = self.root / "partition_table/partition-table.bin"
        self.ota = self.root / "ota_data_initial.bin"
        self.app = self.root / "luna-link.bin"
        self.config = self.root / "sdkconfig"
        self.public = self.root / "owner.pub"
        self.boot.parent.mkdir()
        self.table.parent.mkdir()
        self.boot.write_bytes(image(boot=True))
        self.table.write_bytes(partition_table())
        self.ota.write_bytes(b"\xff" * 8192)
        self.app.write_bytes(image())
        self.config.write_bytes(CONFIG)
        self.public.write_bytes(POINT)

    def package(self):
        return factory.make_package(self.root, self.public)

    def test_wire_vector_hash_and_exclusive_output(self):
        out = self.root / "test.lunafactory"
        args = ["--build-dir", str(self.root), "--public", str(self.public), "--out", str(out)]
        stdout, stderr = io.StringIO(), io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            self.assertEqual(factory.main(args), 0)
            self.assertEqual(factory.main(args), 1)
        expected = (struct.pack(">8sIIII", b"LUNAFAC1", 42, 224, 496, 288) + image(boot=True)
                    + partition_table() + b"\xff" * 8192 + image())
        self.assertEqual(out.read_bytes(), expected)
        self.assertEqual(stdout.getvalue(), sha256(expected).hexdigest() + "\n")
        self.assertEqual(sha256(expected).hexdigest(),
                         "bcb144187f3ba31b6ad24a49c625856e7c718aec5c6362b27b228316c526b0aa")
        self.assertNotIn(str(self.root), stderr.getvalue())

    def test_descriptor_follows_flash_text_on_idf_552(self):
        for address in (0x3C030020, 0x3C090020):
            self.app.write_bytes(image(drom=address))
            self.assertTrue(self.package().endswith(image(drom=address)))
        for address in (0x3BFF0020, 0x3C030024, 0x3E000020):
            self.app.write_bytes(image(drom=address))
            with self.assertRaises(ValueError):
                self.package()
        self.boot.write_bytes(image(boot=True, idf=b"v5.5.3"))
        self.app.write_bytes(image(idf=b"v5.5.3"))
        with self.assertRaises(ValueError):
            self.package()

    def test_inclusive_maximum_app_and_build(self):
        self.app.write_bytes(image(version=b"ll1-2147483647", extra=0x300000 - 496))
        self.assertEqual(struct.unpack_from(">III", self.package(), 8), (2147483647, 224, 0x300000))

    def test_rejects_noncanonical_inputs(self):
        for path, invalid in [
            (self.table, [b"\0" + partition_table()[1:], partition_table()[:-1] + b"\0"]),
            (self.ota, [bytes(8192), b"\xff" * 8191 + b"\0"]),
            (self.boot, [image(), image(boot=True, idf=b"other"), bytes(0x8001)]),
            (self.app, [image(boot=True), image(point=b""), image(version=b"ll1-01"),
                        image(project=b"luna-link2"), bytes(0x300001)]),
            (self.public, [POINT[:-1], b"\x04" + bytes(64)]),
            (self.config, [CONFIG.replace(b"ROLLBACK_ENABLE=y", b"ROLLBACK_ENABLE=n"),
                           CONFIG + b"CONFIG_SECURE_FLASH_ENC_ENABLED=y\n"]),
        ]:
            original = path.read_bytes()
            if path != self.config:
                invalid.append(original + b"x")
            for value in invalid + [b""]:
                path.write_bytes(value)
                with self.subTest(path=path.name, size=len(value)), self.assertRaises(ValueError):
                    self.package()
            path.write_bytes(original)

    def test_esp_structure_checksum_and_digest(self):
        for path in (self.boot, self.app):
            original = path.read_bytes()
            offsets = [0, 1, 2, 3, 5, 12, 13, 23, 27, 31, 32, -34, -33, -1]
            if path == self.boot:
                offsets.append(163)  # third segment address, separate from the entry point
            for offset in offsets:
                changed = bytearray(original)
                changed[offset] ^= 0x80
                if offset != -1:
                    changed[-32:] = sha256(changed[:-32]).digest()
                path.write_bytes(changed)
                with self.subTest(path=path.name, offset=offset), self.assertRaises(ValueError):
                    self.package()
            path.write_bytes(original)


if __name__ == "__main__":
    unittest.main()
