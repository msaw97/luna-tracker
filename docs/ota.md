# Luna RadioLink firmware updates over Wi-Fi

**OTA (over the air)** lets Android send a local, signed `.luna` file to **one** radio without a data cable. This is separate from the [Android app updater](installation.md#in-app-updates). No internet or firmware server is needed. The phone does not sign firmware, change the partition table or install a bootloader.

**First installation still requires USB.** [Android USB setup](phone-setup.md) can install a [factory package](factory-package.md), provision a pair and set Wi-Fi passwords. For later updates to compatible boards, [USB](usb-update.md) also accepts the same signed `.luna` file without using Wi-Fi. A board must already run an OTA-enabled Luna RadioLink build with the [A/B layout](luna-radiolink.md#ab-firmware-layout), your public key, an armed role and a Wi-Fi password. Neither an earlier A/B build nor a default build without a key provides the Wi-Fi service. These are experimental instructions, not a record of hardware tests.

**Update both boards before using custom settings.** After a custom change, do not downgrade either board to pre-CFG1 firmware: it ignores the [new NVS settings](luna-radiolink.md#settings-and-persistence).

## Update from the phone

Once [initial setup](#initial-setup) is complete and you have a [signed package](#build-a-new-update):

1. Open **Equipment → Luna RadioLink · update over Wi-Fi**. Use the [version bundled with the APK](bundled-firmware.md), or import a signed local `.luna` file manually. Select **Transmitter (T)** or **Receiver (R)**. The same image works on both; update them separately.
2. Stop tracking. Work on a bench, never on an animal. Use stable power, both 868 MHz antennas and the correct **2.4 GHz Wi-Fi antenna** for the selected XIAO. Disconnect serial clients. Keep the board powered throughout, including the restart.
3. While the selected board is awake, hold **BOOT** for about **4 seconds** (accepted range 3–10 s) and release. Do not hold it during reset or power-up. With both GPS and LoRa set to 5 minutes, use the Transmitter’s awake window. Only activate one board. Normal LoRa handling on this board pauses.
4. Open Wi-Fi settings from the card. Join **`Luna-Link-T`** or **`Luna-Link-R`** with that board's WPA2 password. Choose to stay connected **without internet**. Return to the app. You have **180 seconds** from activation for checks and one upload attempt. A check does not extend the window.
5. Select **Check current build (read only)**. The app compares the running and selected builds. If an upgrade is available, select **Review radio update**, confirm the role and newer build, then **Upload firmware**. A changed role or build on reconnect blocks transfer. Stay connected. The board restarts after the attempt or when the window expires.
6. **Selected for trial boot is not success yet.** After restart, activate the same access point again, rejoin it and check the running build. Let the read-only window expire, wait for the restart, then check normal operation, including reception. A successful boot does not prove a GNSS fix or working radio link.

If interrupted, keep power on. The result is unknown until checked. Do not blindly retry, erase the board or restore old counters. If the previous build is running, investigate the package, power and [startup checks](luna-radiolink.md#ab-firmware-layout). If neither build starts, stop and arrange supervised USB recovery.

## Initial setup

Use a trusted workstation with the [ESP-IDF environment](luna-radiolink.md#build-and-installation-boundary) and Python `cryptography` (tested with 44.0.3). Run the build and packaging commands from `firmware/`. The first CMake configure in each fresh build directory needs the pinned RadioLib archive.

```sh
cd firmware
keys="$HOME/.local/share/luna-ota"
install -d -m 700 "$keys"
python ota_package.py keygen --private "$keys/owner.pem" --public "$keys/owner.pub"
idf.py -B build/owner-1 -DLUNA_BUILD=1 -DLUNA_OTA_PUBLIC_KEY="$keys/owner.pub" build
```

- Generate **one** dedicated owner key for this pair. Choose a strong, unique passphrase at the hidden prompts. Keep the encrypted private key (PKCS8, mode `0600`, in your own `0700` directory) and a secure backup outside Git, the Nix store, the phone and both boards. Only the public key goes into firmware. Never pass the private key to CMake. Losing the signing key or its passphrase means new packages cannot be signed for these boards.
- Build directories cache the public key path and revision. Use a fresh directory per build. A fresh `idf.py build` without `LUNA_OTA_PUBLIC_KEY` deliberately disables both Wi-Fi and USB updates.
- Arrange a supervised **clean installation** on both boards with this build's bootloader, partition table, initial OTA metadata and app. Read the [layout warning](luna-radiolink.md#ab-firmware-layout) first. Do **not** copy just the app onto an existing installation. These commands do not flash hardware.
- Follow [Android commissioning](phone-setup.md) for all steps on the phone. Alternatively, use [Setup Station commissioning](pairing.md#supervised-sequence) to stage, verify and arm the pair. Then [set a separate WPA2 password](pairing.md#ota-password-optional) for each board from the Linux development shell in Konsole: `luna ota-password tracker` and `luna ota-password receiver`, one board at a time. Confirm `OTA` manually. Use independent random 16–63 character ASCII alphanumeric passwords, not the radio key or signing passphrase. The password persists in unencrypted `llstate`; the command does not start Wi-Fi.

## Build a new update

Review the source and build only compatible firmware. Keep the same public key, board, A/B layout, radio protocol and persistent state format. Increment `LUNA_BUILD` every time (positive decimal, maximum `2147483647`). Never reuse a build number for a different image. From `firmware/`:

```sh
keys="$HOME/.local/share/luna-ota"
idf.py -B build/owner-2 -DLUNA_BUILD=2 -DLUNA_OTA_PUBLIC_KEY="$keys/owner.pub" build
python ota_package.py sign --private "$keys/owner.pem" \
  --image build/owner-2/luna-link.bin --out build/owner-2/luna-link-2.luna
python ota_package.py verify --public "$keys/owner.pub" \
  --package build/owner-2/luna-link-2.luna
```

Expect `Verified Luna RadioLink ll1-2.` The tool refuses to overwrite output files. It checks the ESP32-S3 application descriptor, appended ESP digest and presence of the owner point. This does not establish that the source is trustworthy or the hardware configuration is correct. Sign only trusted builds.

## What the checks cover

- Android checks length, application type, build and SHA-256, then sends the same bytes from memory. It uses a direct Wi-Fi socket, not DNS, cellular fallback or a proxy. The SSID and status banner are not device attestation. Only join the intended WPA2 access point. There is no separate TLS channel.
- The board checks role, a strictly newer revision than the running one, the owner's signature and the app descriptor before erasing the inactive slot. It verifies the image digest using the buffered prefix and flash readback of the body before writing the bootable prefix last. ESP-IDF validates the image before boot selection. The active slot, `llstate`, bootloader and partition table are not update targets.
- [Trial boot and rollback](luna-radiolink.md#ab-firmware-layout) require a working previous image. This is not hardware secure boot, flash encryption or hardware anti-rollback. Protect physical and USB access. A correct signature does not detect a functional bug in a signed build.

## Wire format and offline checks

The single-client SoftAP serves TCP `192.168.4.1:41261`. The board immediately sends `LL1 OTA <T|R> <build>` terminated by LF. Close for a read-only check, or send `LL1 PUT <T|R>` with LF followed by the exact package. `LL1 REBOOT` means selected for trial only. Treat `LL1 ERROR`, timeout or disconnect as unconfirmed. There is no automatic retry.

A `.luna` package starts with `LUNAOTA1` (8 ASCII bytes), build and image length (two big-endian unsigned 32-bit integers), then SHA-256 of the entire application (32 bytes). The next 64 bytes are the ECDSA P-256/SHA-256 signature over the first 48 bytes, fixed-width big-endian `R || S`. The rest is the exact ESP-IDF application (288 bytes to 3 MiB). The embedded public key is a 65-byte uncompressed SEC1 point.

Run `python -B tests/test_ota_package.py` in `firmware/` and the [host tests](../README.md#quick-start-without-devices) from the root. The host receiver uses real signature verification with fake slots; `firmware/build/host/transfer_test PUBLIC_FILE PACKAGE_FILE` also accepts an actual test package newer than build 1. None of these checks exercises the physical access point, flash or bootloader. Use the [bench checklist](field-test.md#ab-bench-checks) separately.
