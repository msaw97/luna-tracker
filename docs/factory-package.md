# Luna RadioLink first installation package

A `.lunafactory` is for a **destructive first installation over USB** on a stock 8 MiB XIAO ESP32S3. It includes a bootloader and replaces the partition layout. It is **not** an [OTA update](ota.md), a backup or an in-place migration. Expect to lose all existing firmware, roles, keys, settings and counters. Read the [A/B warning](luna-radiolink.md#ab-firmware-layout) first. Never restore an old radio key after resetting counters. Do not use this on secure-boot, flash-encrypted or otherwise modified boards.

## Produce the file and its separate pin

Use a trusted workstation, reviewed Luna RadioLink source, [ESP-IDF v5.5.2 for ESP32-S3](luna-radiolink.md#build-and-installation-boundary) and its Python environment with `cryptography`. Follow [OTA initial setup](ota.md#initial-setup) to create and back up the owner's key pair **once**, outside the checkout. Only `owner.pub` (a raw 65-byte uncompressed P-256 point) goes into this build. Neither this tool nor Android needs the private key or its passphrase.

From the checkout root, choose a **new, unused** build directory and a positive `LUNA_BUILD` up to `2147483647`. Use the same image on both boards. The first configure downloads the pinned RadioLib archive. These commands do not connect to a board:

```sh
cd firmware
keys="$HOME/.local/share/luna-ota"
build=build/factory-1
test ! -e "$build" &&
  idf.py -B "$build" -DLUNA_BUILD=1 -DLUNA_OTA_PUBLIC_KEY="$keys/owner.pub" build &&
  python factory_package.py --build-dir "$build" --public "$keys/owner.pub" \
    --out "$build/luna-link-1.lunafactory"
```

The generator refuses to overwrite a file. On success it prints **one 64-digit SHA-256 hex string** for the complete final file. Retain that pin on the trusted workstation with the intended build and owner. Different builds can have different hashes even for the same source.

Copy only the `.lunafactory` to the phone. Obtain the pin **independently**, e.g. directly from the trusted build terminal or via a separately authenticated channel. Paste all 64 hexadecimal digits, without spaces, prefix, filename or newline. Never use a hash supplied alongside an untrusted file, calculated from the downloaded copy, or suggested by its provider. If the pin is missing or differs, **stop**. The pin authorizes these exact bytes, not any other build. It does not identify a board or prove the code is safe. Commission with fresh pairing material only after installation. Use signed `.luna` packages for subsequent updates.

## Format and checks

The generator checks the fresh build's `sdkconfig` (including rollback) and reads only the following IDF images in order. Never mix files from different builds or substitute flash dumps. The package starts with ASCII `LUNAFAC1` and four big-endian unsigned 32-bit fields: build, bootloader byte count, app byte count, and the byte offset **inside the app** of the owner point. Then the four unmodified files follow, with no compression, paths, flash addresses, optional entries or trailer:

| Build-relative file | Fixed flash offset | Requirement |
|---|---:|---|
| `bootloader/bootloader.bin` | `0x0000` | S3 bootloader, at most `0x8000` bytes |
| `partition_table/partition-table.bin` | `0x8000` | Exact `0xc00`-byte IDF output for [partitions.csv](../firmware/partitions.csv), including MD5 record and padding |
| `ota_data_initial.bin` | `0xe000` | Exactly `0x2000` bytes of `ff` |
| `luna-link.bin` | `0x10000` | Keyed `luna-link` app, version `ll1-<build>`, at most `0x300000` bytes |

`FactoryImage.read(input, expectedSha256)` requires the full pin, bounded lengths and exact EOF. Use that validated in-memory snapshot, not a second read of the document. Both tools check ESP32-S3 image framing, flash parameters, descriptors, embedded IDF v5.5.2 versions, segment checksums, appended SHA-256 digests, the fixed table, erased metadata and an embedded P-256 point in application data. The generator matches the supplied owner public key. **The point is not an Android trust anchor.** Neither these consistency checks nor the pin can detect an untrustworthy build environment or prove that a binary implements rollback or uses the key correctly.

Offline checks: `python -B tests/test_factory_package.py` from `firmware/` and Android's `FactoryImageTest` use the same synthetic package hash. No board or real credentials are needed.
