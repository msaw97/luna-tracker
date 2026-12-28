# Luna RadioLink first installation package

[Documentation](../README.md#documentation) · [Android USB setup](phone-setup.md) · [Firmware in the APK](bundled-firmware.md) · [Signed updates](ota.md)

A `.lunafactory` is for **destructive first installation or supervised recovery over USB** on a stock 8 MiB XIAO ESP32S3. It includes the bootloader and replaces the partition layout. It is not a backup, an in-place migration or a signed `.luna` update.

> **Installation erases all 8 MiB**, including firmware, roles, keys, settings and counters. Read the [A/B layout warning](luna-radiolink.md#ab-firmware-layout) first. Do not use this package on boards with secure boot, flash encryption or other modifications. Pair both boards with a fresh key after installation. Never restore an old radio key after resetting counters.

If the trusted APK already includes the intended release, go straight to [first installation and recovery](phone-setup.md#first-installation-and-recovery). Only a **manual factory import** needs a separate SHA-256 pin. For a working, commissioned radio, use a signed update over [USB](usb-update.md) or [Wi-Fi](ota.md#update-from-the-phone) instead.

## Produce the file and its separate pin

### Publisher: build on a trusted workstation

Review the source. Use [ESP-IDF v5.5.2 for ESP32-S3](luna-radiolink.md#build-and-installation-boundary) and its Python environment with `cryptography`. If you do not have an owner key pair, use the [initial setup](ota.md#initial-setup) key generation step **once** and back up the keys outside the checkout. Only `owner.pub`, a raw 65-byte uncompressed P-256 point, goes into this build. Neither the factory tool nor Android needs the private key or its passphrase.

Choose an **unused** build directory and a positive `LUNA_BUILD` up to `2147483647`. Build 1 here is an example for a new owner, not a way to reproduce the APK's signed `0.1.0` release. Use the same image on both boards.

Run from the checkout root. The first configure downloads the pinned RadioLib archive. These commands do not connect to a board:

```sh
cd firmware
keys="$HOME/.local/share/luna-ota"
build=build/factory-1
test ! -e "$build" &&
  idf.py -B "$build" -DLUNA_BUILD=1 -DLUNA_OTA_PUBLIC_KEY="$keys/owner.pub" build &&
  python factory_package.py --build-dir "$build" --public "$keys/owner.pub" \
    --out "$build/luna-link-1.lunafactory"
```

The generator refuses to overwrite a file. On success it prints one **64-digit SHA-256 hex string** for the complete final file. Keep this pin with the build number and owner on the trusted workstation. Even builds from the same source can have different hashes.

### Manual import: verify the exact file

```mermaid
flowchart LR
    F["Factory file on phone"] --> C{"SHA-256 matches?"}
    P["Pin from a separate trusted channel"] --> C
    C -->|"No"| S["Stop"]
    C -->|"Yes"| T["Test ROM without writing flash"]
```

1. Copy only the `.lunafactory` to the phone. Obtain the pin **independently**, directly from the trusted build terminal or through a separately authenticated channel.
2. In [Android USB setup](phone-setup.md#first-installation-and-recovery), enter all 64 hexadecimal digits without spaces, prefix, filename or newline, then select the file.
3. **Stop if the pin is missing or differs.** Never use a hash supplied alongside an untrusted file, suggested by its provider or calculated from the downloaded copy. A match authorizes only those bytes. It does not identify the board or prove the code is safe.

## Format and checks

The generator checks the fresh build's `sdkconfig`, including rollback support. Never mix files from different builds or substitute flash dumps.

The 24-byte header starts with ASCII `LUNAFAC1`, followed by four unsigned 32-bit big-endian fields in order: build, bootloader byte count, app byte count and offset of the owner point **within the app**. The four unmodified files follow in this order. The package contains no compression, paths, flash addresses, optional entries or trailer.

| Build-relative file | Fixed flash offset | Requirement |
|---|---:|---|
| `bootloader/bootloader.bin` | `0x0000` | S3 bootloader, at most `0x8000` bytes |
| `partition_table/partition-table.bin` | `0x8000` | Exact `0xc00`-byte IDF output for [partitions.csv](../firmware/partitions.csv), including MD5 record and padding |
| `ota_data_initial.bin` | `0xe000` | Exactly `0x2000` bytes of `ff` |
| `luna-link.bin` | `0x10000` | Keyed `luna-link` app, version `ll1-<build>`, at most `0x300000` bytes |

- **Android:** `FactoryImage.read(input, expectedSha256)` requires the full pin, bounded lengths and exact EOF. Use the validated in-memory snapshot. Do not reopen the document.
- **Both tools:** check ESP32-S3 image framing, flash parameters, descriptors, embedded IDF v5.5.2 versions, segment checksums, appended SHA-256 digests, the fixed table, erased metadata and an embedded P-256 point in application data. The generator also matches the point against the supplied owner public key.
- **Limits:** the point is **not an Android trust anchor**. Neither these checks nor the pin can detect an untrustworthy build environment or prove that a binary implements rollback or uses the key correctly.

For an offline check, run `python -B tests/test_factory_package.py` from `firmware/`. Android's `FactoryImageTest` uses the same synthetic package hash. Neither test needs a board or real credentials.
