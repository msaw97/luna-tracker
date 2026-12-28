"""Prepare the two public inputs for a Luna RadioLink Android release, offline."""

import getpass
import sys
from hashlib import sha256
from pathlib import Path

from cryptography.exceptions import UnsupportedAlgorithm

if __package__:
    from . import factory_package as factory
    from . import ota_package as ota
else:
    import factory_package as factory
    import ota_package as ota


def bundle(build_dir: Path, public: Path, key) -> tuple[bytes, str]:
    # Sign the validated factory snapshot, not a second read of luna-link.bin.
    package = factory.make_package(build_dir, public)
    _, build, _, size, offset = factory.HEADER.unpack_from(package)
    image = package[-size:]
    point = image[offset:offset + 65]
    if ota.public_bytes(key.public_key()) != point:
        raise ota.OtaError("The signing key does not match the factory image.")
    update = ota.sign_package(image, key)
    if ota.verify_package(update, point) != build:
        raise ota.OtaError("Mismatched OTA and factory builds.")
    return package, metadata(package, update[:ota.HEADER_SIZE])


def metadata(package: bytes, header: bytes) -> str:
    # The remainder of the .luna is exactly the last `size` bytes of the factory package.
    return (f"build={factory.HEADER.unpack_from(package)[1]}\n"
            f"factorySha256={sha256(package).hexdigest()}\n"
            f"otaHeader={header.hex()}\n")


def write_bundle(out: Path, package: bytes, metadata: str) -> None:
    # Do not overwrite any existing release or copy the build tree into Android.
    out.mkdir()
    with ota._new_file(out / "ll1.lunafactory") as target:
        target.write(package)
    with ota._new_file(out / "release.properties") as target:
        target.write(metadata.encode("ascii"))


def main(argv=None) -> int:
    parser = ota._Parser(description=__doc__, allow_abbrev=False)
    for name in ("build-dir", "public", "private", "out"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        package, metadata = bundle(args.build_dir, args.public, ota._load_private(args.private))
        write_bundle(args.out, package, metadata)
        print(f"Verified factory and signed OTA, ll1-{factory.HEADER.unpack_from(package)[1]}.")
        print(f"Factory SHA-256: {sha256(package).hexdigest()}")
        return 0
    except ota.OtaError as error:
        message = str(error)
    except FileExistsError:
        message = "Use a new output directory."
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
