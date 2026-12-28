"""Offline signing and verification of Luna RadioLink ESP32-S3 application images."""

import argparse
import getpass
import os
import re
import stat
import struct
import sys
import warnings
from contextlib import contextmanager
from hashlib import sha256
from pathlib import Path

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import (
    decode_dss_signature,
    encode_dss_signature,
)

CHECKOUT = Path(__file__).resolve().parents[1]
MIN_IMAGE = 288
MAX_IMAGE = 3 * 1024 * 1024
MAGIC = b"LUNAOTA1"
SIGNED_HEADER = struct.Struct(">8sII32s")
HEADER_SIZE = SIGNED_HEADER.size + 64


class OtaError(ValueError):
    """An error safe to display without disclosing paths or key material."""


def public_bytes(key: ec.EllipticCurvePublicKey) -> bytes:
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise OtaError("Expected a P-256 owner key.")
    return key.public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)


def validate_image(image: bytes, point: bytes) -> int:
    """Check the application identity and appended ESP digest, and return its build."""
    if not MIN_IMAGE <= len(image) <= MAX_IMAGE:
        raise OtaError("Image is outside the OTA slot size limits.")
    if (image[0] != 0xE9 or struct.unpack_from("<H", image, 12)[0] != 9
            or struct.unpack_from("<I", image, 32)[0] != 0xABCD5432):
        raise OtaError("Expected an ESP32-S3 application image.")
    if image[23] != 1 or sha256(image[:-32]).digest() != image[-32:]:
        raise OtaError("Missing or invalid appended ESP SHA-256 digest.")
    if not image.startswith(b"luna-link\0", 80):
        raise OtaError("Expected project luna-link.")
    version = re.match(rb"ll1-([1-9][0-9]{0,9})\x00", image[48:80])
    if not version or int(version[1]) > 2147483647:
        raise OtaError("Expected version ll1-<build> with build in 1..2147483647.")
    if len(point) != 65 or point[0] != 4 or image.find(point, 0, len(image) - 32) < 0:
        raise OtaError("Image does not contain the owner public key.")
    return int(version[1])


def sign_package(image: bytes, key: ec.EllipticCurvePrivateKey) -> bytes:
    if not isinstance(key, ec.EllipticCurvePrivateKey):
        raise OtaError("Expected a P-256 owner key.")
    build = validate_image(image, public_bytes(key.public_key()))
    header = SIGNED_HEADER.pack(MAGIC, build, len(image), sha256(image).digest())
    r, s = decode_dss_signature(key.sign(header, ec.ECDSA(hashes.SHA256())))
    return header + r.to_bytes(32, "big") + s.to_bytes(32, "big") + image


def verify_package(package: bytes, point: bytes) -> int:
    """Verify the complete package against a trusted raw public point; return the build."""
    if not HEADER_SIZE + MIN_IMAGE <= len(package) <= HEADER_SIZE + MAX_IMAGE:
        raise OtaError("Invalid OTA package size.")
    magic, build, size, digest = SIGNED_HEADER.unpack_from(package)
    image = package[HEADER_SIZE:]
    if magic != MAGIC or size != len(image) or digest != sha256(image).digest():
        raise OtaError("Invalid OTA header, length or image hash.")
    if len(point) != 65 or point[0] != 4:
        raise OtaError("Expected a raw 65-byte uncompressed P-256 public key.")
    try:
        key = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), point)
    except ValueError:
        raise OtaError("Invalid P-256 public point.") from None
    r = int.from_bytes(package[48:80], "big")
    s = int.from_bytes(package[80:112], "big")
    try:
        key.verify(encode_dss_signature(r, s), package[:48], ec.ECDSA(hashes.SHA256()))
    except InvalidSignature:
        raise OtaError("Invalid OTA signature.") from None
    if build != validate_image(image, point):
        raise OtaError("OTA build does not match the application version.")
    return build


def _password(confirm=False) -> bytes:
    if not sys.stdin.isatty():
        raise OtaError("Password entry requires a terminal.")
    # getpass normally falls back to echoed input if it cannot disable echo.
    with warnings.catch_warnings():
        warnings.simplefilter("error", getpass.GetPassWarning)
        password = getpass.getpass("Owner key password: ")
        if not password:
            raise OtaError("An empty password is not allowed.")
        if confirm and password != getpass.getpass("Confirm password: "):
            raise OtaError("Passwords do not match.")
    return password.encode("utf-8")


def _external(path: Path) -> Path:
    path = path.parent.resolve(strict=True) / path.name
    if CHECKOUT in path.parents or path == CHECKOUT:
        raise OtaError("Keep generated keys outside the checkout.")
    return path


def _private_path(path: Path) -> Path:
    path = _external(path)
    info = path.parent.stat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
        raise OtaError("Use an existing, user-owned 0700 directory for the private key.")
    return path


@contextmanager
def _new_file(path: Path, mode=0o644):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, mode)
    try:
        with os.fdopen(fd, "wb") as output:
            if mode == 0o600:
                os.fchmod(fd, mode)
            yield output
    except BaseException:
        path.unlink(missing_ok=True)
        raise


def generate_keys(private: Path, public: Path) -> None:
    private = _private_path(private)
    public = _external(public)
    if private == public or os.path.lexists(private) or os.path.lexists(public):
        raise OtaError("Key outputs must be two new files.")
    encryption = serialization.BestAvailableEncryption(_password(confirm=True))
    key = ec.generate_private_key(ec.SECP256R1())
    pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, encryption)
    with _new_file(private, 0o600) as secret, _new_file(public) as point:
        secret.write(pem)
        point.write(public_bytes(key.public_key()))


def _load_private(path: Path) -> ec.EllipticCurvePrivateKey:
    path = _private_path(path)
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as source:
        info = os.fstat(fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1):
            raise OtaError("Expected a user-owned 0600 private key file without hard links.")
        pem = source.read(16385)
    if len(pem) > 16384 or not pem.startswith(b"-----BEGIN ENCRYPTED PRIVATE KEY-----"):
        raise OtaError("Expected an encrypted PKCS8 PEM private key.")
    return serialization.load_pem_private_key(pem, password=_password())


def _read(path: Path, limit: int) -> bytes:
    with path.open("rb") as source:
        return source.read(limit + 1)  # Size checks must also reject trailing bytes.


class _Parser(argparse.ArgumentParser):
    def error(self, message):
        # argparse's default diagnostics can echo arbitrary command-line values.
        self.print_usage(sys.stderr)
        self.exit(2, "error: invalid arguments; use --help.\n")


def main(argv=None) -> int:
    parser = _Parser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name, options in (("keygen", ("private", "public")),
                          ("sign", ("private", "image", "out")),
                          ("verify", ("public", "package"))):
        command = commands.add_parser(name, allow_abbrev=False)
        for option in options:
            command.add_argument("--" + option, type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        if args.command == "keygen":
            generate_keys(args.private, args.public)
            print("Created OTA owner key pair.")
        elif args.command == "sign":
            image = _read(args.image, MAX_IMAGE)
            package = sign_package(image, _load_private(args.private))
            with _new_file(args.out) as output:
                output.write(package)
            print("Signed OTA package.")
        else:
            package = _read(args.package, HEADER_SIZE + MAX_IMAGE)
            build = verify_package(package, _read(args.public, 65))
            print(f"Verified Luna RadioLink ll1-{build}.")
        return 0
    except OtaError as error:
        message = str(error)
    except FileExistsError:
        message = "Refusing to overwrite an existing file."
    except (getpass.GetPassWarning, EOFError, KeyboardInterrupt):
        message = "Secure terminal input unavailable or cancelled."
    except (ValueError, TypeError, UnsupportedAlgorithm):
        message = "Invalid key or password."
    except (OSError, RuntimeError):
        message = "File access failed; check locations and permissions."
    print(f"error: {message}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
