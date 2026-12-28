"""Package a fresh, owner-keyed Luna RadioLink IDF build for first installation only."""

import struct
import sys
from functools import reduce
from hashlib import sha256
from operator import xor
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric import ec

if __package__:
    from . import ota_package as ota
else:
    import ota_package as ota

MAGIC = b"LUNAFAC1"
HEADER = struct.Struct(">8sIIII")  # build, boot bytes, app bytes, public point offset in app
MAX_BOOT = 0x8000
TABLE_SIZE = 0xC00
# IDF 5.5.2 gen_esp32part.py on partitions.csv, including the MD5 record and FF padding.
TABLE_SHA256 = "8b14c4a5e76c81fa433a30cd98549c518261b6b731251618cf391024cd438822"
BLANK_OTA = b"\xff" * 0x2000


def _read(path: Path, limit: int) -> bytes:
    if path.is_symlink() or not path.is_file():
        raise ota.OtaError("Expected regular IDF build files and an owner public key.")
    data = ota._read(path, limit)
    if not data or len(data) > limit:
        raise ota.OtaError("Empty or oversized input file.")
    return data


def _check_config(build_dir: Path) -> None:
    # Rollback support can't be inferred from an ESP image header. Only package a
    # trusted fresh build, never a set of independently collected binaries.
    lines = set(_read(build_dir / "sdkconfig", 512 * 1024).splitlines())
    required = {
        b'CONFIG_IDF_TARGET="esp32s3"', b'CONFIG_IDF_INIT_VERSION="5.5.2"',
        b'CONFIG_ESPTOOLPY_FLASHSIZE_8MB=y', b'CONFIG_BOOTLOADER_OFFSET_IN_FLASH=0x0',
        b'CONFIG_PARTITION_TABLE_FILENAME="partitions.csv"', b'CONFIG_PARTITION_TABLE_OFFSET=0x8000',
        b'CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE=y', b'CONFIG_BOOTLOADER_LOG_LEVEL_NONE=y',
    }
    forbidden = {
        b'CONFIG_SECURE_BOOT=y', b'CONFIG_SECURE_FLASH_ENC_ENABLED=y',
        b'CONFIG_BOOTLOADER_APP_ANTI_ROLLBACK=y', b'CONFIG_BOOTLOADER_ANTI_ROLLBACK_ENABLE=y',
    }
    if not required <= lines or forbidden & lines:
        raise ota.OtaError("Expected a fresh IDF 5.5.2 Luna RadioLink A/B rollback configuration.")


def _check_esp(image: bytes, boot: bool) -> int:
    """Check IDF framing and return the exclusive end of the first data segment."""
    if (len(image) < 144 or len(image) % 16 or image[0] != 0xE9 or not 1 <= image[1] <= 16
            or image[2:4] != b"\x02\x3f" or image[12:14] != b"\x09\x00" or image[23] != 1):
        raise ota.OtaError("Expected an ESP32-S3 DIO 80 MHz 8 MiB image with digest.")
    # ota.validate_image checks the app digest.
    if boot and sha256(image[:-32]).digest() != image[-32:]:
        raise ota.OtaError("Invalid appended bootloader SHA-256 digest.")
    entry, = struct.unpack_from("<I", image, 4)
    entry_loaded = False
    checksum = 0xEF
    pos = 24
    first_end = 0
    for index in range(image[1]):
        if pos + 8 > len(image) - 33:
            raise ota.OtaError("Truncated ESP segment header.")
        address, size = struct.unpack_from("<II", image, pos)
        pos += 8
        if not size or size % 4 or size > len(image) - 33 - pos:
            raise ota.OtaError("Invalid ESP segment length.")
        # IDF 5.5.2 esp32s3/bootloader.ld: only DRAM (descriptor first) and IRAM.
        if boot and not (0x3FCE2700 <= address <= 0x3FCE7700 - size
                         or 0x403C8700 <= address <= 0x403D2700 - size):
            raise ota.OtaError("Unexpected bootloader segment address.")
        if index == 0:
            first_end = pos + size
            if boot:
                if address >= 0x3FCE7700 or size < 80 or image[32:40] != struct.pack("<II", 0x50, 1):
                    raise ota.OtaError("Expected the IDF ESP32-S3 bootloader descriptor.")
            # IDF reserves whole MMU pages for flash.text before the DROM descriptor.
            elif (not 0x3C000020 <= address <= 0x3E000000 - size or address % 0x10000 != 0x20
                  or size < 256 or image[32:36] != struct.pack("<I", 0xABCD5432)):
                raise ota.OtaError("Missing ESP application descriptor segment.")
        if 0x40370000 <= entry < 0x403E0000 and address <= entry < address + size:
            entry_loaded = True
        checksum = reduce(xor, memoryview(image)[pos:pos + size], checksum)
        pos += size
    if (not entry_loaded or (pos | 15) != len(image) - 33
            or any(image[pos:-33]) or image[-33] != checksum):
        raise ota.OtaError("Invalid ESP entry point, padding or segment checksum.")
    return first_end


def make_package(build_dir: Path, public: Path) -> bytes:
    _check_config(build_dir)
    boot = _read(build_dir / "bootloader/bootloader.bin", MAX_BOOT)
    table = _read(build_dir / "partition_table/partition-table.bin", TABLE_SIZE)
    otadata = _read(build_dir / "ota_data_initial.bin", len(BLANK_OTA))
    app = _read(build_dir / "luna-link.bin", ota.MAX_IMAGE)
    point = _read(public, 65)
    if sha256(table).hexdigest() != TABLE_SHA256 or otadata != BLANK_OTA:
        raise ota.OtaError("Expected the exact Luna RadioLink A/B partition table and erased otadata.")
    try:
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), point)
    except ValueError:
        raise ota.OtaError("Invalid owner public point.") from None
    build = ota.validate_image(app, point)
    _check_esp(boot, boot=True)
    first_end = _check_esp(app, boot=False)
    if boot[40:72] != b"v5.5.2".ljust(32, b"\0") or boot[40:72] != app[144:176]:
        raise ota.OtaError("Expected an IDF v5.5.2 bootloader and application.")
    point_offset = app.find(point, ota.MIN_IMAGE, first_end)
    if point_offset < 0:
        raise ota.OtaError("Missing owner public key in application DROM.")
    header = HEADER.pack(MAGIC, build, len(boot), len(app), point_offset)
    return b"".join((header, boot, table, otadata, app))


def main(argv=None) -> int:
    parser = ota._Parser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--build-dir", type=Path, required=True)
    parser.add_argument("--public", type=Path, required=True, help="owner.pub used for this build")
    parser.add_argument("--out", type=Path, required=True, help="new .lunafactory file")
    args = parser.parse_args(argv)
    try:
        package = make_package(args.build_dir, args.public)
        with ota._new_file(args.out) as output:
            output.write(package)
        print(sha256(package).hexdigest())
        return 0
    except ota.OtaError as error:
        message = str(error)
    except FileExistsError:
        message = "Refusing to overwrite an existing file."
    except OSError:
        message = "File access failed; check locations and permissions."
    print(f"error: {message}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
