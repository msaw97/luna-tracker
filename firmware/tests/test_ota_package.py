"""Offline OTA tests: synthetic applications and short-lived test identities only."""

import io
import secrets
import stat
import struct
import sys
import tempfile
import unittest
import warnings
from contextlib import redirect_stderr, redirect_stdout
from functools import reduce
from hashlib import sha256
from operator import xor
from pathlib import Path
from unittest.mock import patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import (
    decode_dss_signature,
    encode_dss_signature,
)

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ota_package as ota


def application(point, version=b"ll1-42", project=b"luna-link", size=512):
    # One segment containing the 256-byte app descriptor followed by the owner point.
    body = bytearray(size - 32)
    body[:2] = b"\xe9\x01"
    struct.pack_into("<H", body, 12, 9)
    body[23] = 1
    struct.pack_into("<III", body, 24, 0x3C000020, len(body) - 48, 0xABCD5432)
    body[48:48 + len(version)] = version
    body[80:80 + len(project)] = project
    body[288:288 + len(point)] = point
    body[-1] = reduce(xor, body[32:-16], 0xEF)
    return bytes(body) + sha256(body).digest()


def signed_fixture(key, image, build):
    # Independently sign inconsistent metadata to exercise verification after ECDSA.
    header = struct.pack(">8sII32s", b"LUNAOTA1", build, len(image), sha256(image).digest())
    r, s = decode_dss_signature(key.sign(header, ec.ECDSA(hashes.SHA256())))
    return header + r.to_bytes(32, "big") + s.to_bytes(32, "big") + image


class PackageTests(unittest.TestCase):
    def setUp(self):
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.point = ota.public_bytes(self.key.public_key())
        self.image = application(self.point)

    def test_wire_format(self):
        package = ota.sign_package(self.image, self.key)
        self.assertEqual(len(package), 112 + len(self.image))
        self.assertEqual(package[:16], b"LUNAOTA1" + struct.pack(">II", 42, len(self.image)))
        self.assertEqual(package[16:48], sha256(self.image).digest())
        self.assertEqual(package[112:], self.image)
        signature = encode_dss_signature(int.from_bytes(package[48:80], "big"),
                                         int.from_bytes(package[80:112], "big"))
        self.key.public_key().verify(signature, package[:48], ec.ECDSA(hashes.SHA256()))
        self.assertEqual(ota.verify_package(package, self.point), 42)

    def test_build_and_slot_limits(self):
        for build, size in ((1, 512), (2147483647, 3145728)):
            image = application(self.point, f"ll1-{build}".encode(), size=size)
            self.assertEqual(ota.verify_package(ota.sign_package(image, self.key), self.point), build)
        for size in (287, 3145729):
            with self.assertRaises(ota.OtaError):
                ota.sign_package(bytes(size), self.key)
        for version in (b"", b"ll1-", b"ll1-0", b"ll1-01", b"ll1-+1", b"ll1--1", b"ll1-1 ",
                        b"ll1-1.0", b"LL1-1", b"ll1-2147483648", b"ll1-" + b"1" * 28):
            with self.subTest(version=version), self.assertRaises(ota.OtaError):
                ota.sign_package(application(self.point, version), self.key)

    def test_esp_and_owner_checks(self):
        for offset in (0, 12, 13, 23, 32, 35, 54, 80, 89, 288, 352):
            body = bytearray(self.image[:-32])
            body[offset] ^= 1
            with self.subTest(offset=offset), self.assertRaises(ota.OtaError):
                ota.sign_package(bytes(body) + sha256(body).digest(), self.key)
        for image in (self.image[:-32], self.image[:-1] + bytes([self.image[-1] ^ 1]),
                      self.image + b"extra", application(self.point, project=b"luna-link2")):
            with self.assertRaises(ota.OtaError):
                ota.sign_package(image, self.key)
        with self.assertRaises(ota.OtaError):
            ota.sign_package(self.image, ec.generate_private_key(ec.SECP384R1()))

    def test_invalid_packages_and_points(self):
        package = ota.sign_package(self.image, self.key)
        for offset in (0, 11, 15, 16, 47, 48, 80, 111, 112, -1):
            altered = bytearray(package)
            altered[offset] ^= 1
            with self.subTest(offset=offset), self.assertRaises(ota.OtaError):
                ota.verify_package(bytes(altered), self.point)
        for invalid in (self.image, package[:-1], package + b"x", package[:112], b""):
            with self.assertRaises(ota.OtaError):
                ota.verify_package(invalid, self.point)
        other = ota.public_bytes(ec.generate_private_key(ec.SECP256R1()).public_key())
        for point in (other, self.point[:-1], self.point + b"x", b"\x04" + bytes(64),
                      b"\x02" + self.point[1:33], b"\x03" + self.point[1:]):
            with self.assertRaises(ota.OtaError):
                ota.verify_package(package, point)

    def test_valid_signature_does_not_override_image_checks(self):
        for image, build in ((self.image, 43), (application(bytes(65)), 42),
                             (application(self.point, project=b"wrong"), 42), (self.image[:-32], 42)):
            with self.assertRaises(ota.OtaError):
                ota.verify_package(signed_fixture(self.key, image, build), self.point)


class FileTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(dir="/tmp")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.root.chmod(0o700)
        self.private = self.root / "test.pem"
        self.public = self.root / "test.pub"
        self.image = self.root / "test.bin"
        self.package = self.root / "test.luna"
        self.keygen = ("keygen", "--private", self.private, "--public", self.public)
        self.sign = ("sign", "--private", self.private, "--image", self.image, "--out", self.package)
        self.verify = ("verify", "--public", self.public, "--package", self.package)
        self.password = secrets.token_urlsafe()

    def cli(self, args, expected=0):
        log = io.StringIO()
        prompt = patch.object(ota, "_password", return_value=self.password.encode())
        with redirect_stdout(log), redirect_stderr(log), prompt:
            result = ota.main([str(arg) for arg in args])
        self.assertEqual(result, expected)
        self.assertFalse(any(value in log.getvalue() for value in (str(self.root), self.password, "PRIVATE KEY")))

    def test_encrypted_round_trip_and_no_overwrite(self):
        self.cli(self.keygen)
        self.assertEqual(stat.S_IMODE(self.private.stat().st_mode), 0o600)
        pem = self.private.read_bytes()
        self.assertTrue(pem.startswith(b"-----BEGIN ENCRYPTED PRIVATE KEY-----"))
        key = serialization.load_pem_private_key(pem, password=self.password.encode())
        point = self.public.read_bytes()
        self.assertEqual((len(point), point[0]), (65, 4))
        self.assertEqual(point, ota.public_bytes(key.public_key()))
        self.image.write_bytes(application(point))
        self.cli(self.sign)
        self.cli(self.verify)
        self.cli(self.sign, 1)
        self.public.unlink()
        self.cli(self.keygen, 1)
        self.assertTrue(self.private.read_bytes() == pem)
        self.assertFalse(self.public.exists())
        self.public.write_bytes(point + b"x")
        self.cli(self.verify, 1)
        self.private.unlink()
        self.cli(self.keygen, 1)
        self.assertFalse(self.private.exists())

    def test_private_file_policy(self):
        with self.assertRaises(ota.OtaError):
            ota._private_path(ota.CHECKOUT / "not-a-real-key")
        self.root.chmod(0o750)
        self.cli(self.keygen, 1)
        self.assertFalse(self.private.exists())
        self.root.chmod(0o700)
        self.cli(self.keygen)
        self.image.write_bytes(application(self.public.read_bytes()))
        self.private.chmod(0o640)
        self.cli(self.sign, 1)
        self.private.chmod(0o600)
        original = self.private.rename(self.root / "original")
        self.private.symlink_to(original)
        self.cli(self.sign, 1)
        self.private.unlink()
        original.rename(self.private)
        self.password = secrets.token_urlsafe()
        self.cli(self.sign, 1)
        self.assertFalse(self.package.exists())

    def test_invalid_arguments_do_not_echo_paths(self):
        log = io.StringIO()
        with redirect_stderr(log), self.assertRaises(SystemExit):
            ota.main([str(self.private)])
        self.assertFalse(str(self.root) in log.getvalue())

    def test_password_never_falls_back_to_echo(self):
        def no_echo_available(prompt):
            warnings.warn("No terminal echo control", ota.getpass.GetPassWarning)
            return self.password

        with patch.object(sys, "stdin") as stdin, patch.object(ota.getpass, "getpass") as ask:
            stdin.isatty.return_value = False
            with self.assertRaises(ota.OtaError):
                ota._password()
            ask.assert_not_called()
            stdin.isatty.return_value = True
            ask.side_effect = ("", self.password, self.password + "x")
            with self.assertRaises(ota.OtaError):
                ota._password()
            with self.assertRaises(ota.OtaError):
                ota._password(confirm=True)
            ask.side_effect = no_echo_available
            with self.assertRaises(ota.getpass.GetPassWarning):
                ota._password()


if __name__ == "__main__":
    unittest.main()
