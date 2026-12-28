# Luna RadioLink firmware updates over Wi-Fi

[Documentation](../README.md#documentation) · [Android USB setup](phone-setup.md) · [Firmware in the APK](bundled-firmware.md) · [USB updates](usb-update.md)

Wi-Fi OTA (over the air) sends a signed `.luna` file from Android to **one running radio**. No internet, firmware server or data cable is required. This is separate from the [Android app updater](installation.md#in-app-updates). The phone does not sign firmware, install a bootloader or change the partition table.

**First installation requires USB and erases the entire board.** Use [Android USB setup](phone-setup.md) to install a [factory package](factory-package.md), pair the boards and set Wi-Fi passwords. For later updates, [USB](usb-update.md) accepts the same signed file without Wi-Fi.

## Update from the phone

The radio must be `ARMED`, have a [dedicated WPA2 password](phone-pairing.md#optional-wi-fi-password) and run OTA-enabled firmware with the [A/B layout](luna-radiolink.md#ab-firmware-layout) and the owner's public key. An earlier A/B build alone is not enough. A default build without a key has no update service. These instructions are experimental, not a record of hardware tests.

> **Update both boards before using custom settings.** After a custom change, do not downgrade either board to pre-CFG1 firmware. It ignores the [new NVS settings](luna-radiolink.md#settings-and-persistence).

### Activate Wi-Fi and upload

Stop tracking and disconnect serial clients. Work on a bench, never on an animal. Before applying power, fit both 868 MHz antennas and the correct **2.4 GHz Wi-Fi antenna** for the selected XIAO. Keep power stable through restart.

**Wait for the Transmitter (T) to wake.** With [current branch firmware](tracker-power.md#maintenance-while-asleep), neither USB nor BOOT wakes T from deep sleep. Allow up to one 300 s cycle. If a cable is attached, leave it connected and reconnect while awake only if needed. This policy does not describe the APK's signed `0.1.0` radio release.

1. Open **Equipment → Firmware → Wi-Fi**. Select **Transmitter (T)** or **Receiver (R)**. Use the [bundled release](bundled-firmware.md) or import a signed local `.luna` file. The same image works on both boards. Update them separately.
2. **Only while the selected board is awake**, hold **BOOT** for about **4 seconds** (accepted range 3–10 s) and release. Never hold BOOT through reset or power-up. Activate only one board. Normal LoRa handling on it pauses.
3. Open **Wi-Fi settings** from the card. Join **`Luna-Link-T`** or **`Luna-Link-R`** with that board's WPA2 password. Stay connected **without internet** and return to the app.
4. Select **Check version**. If the selected build is strictly newer, choose **Review radio update**, confirm the role and builds, then select **Upload firmware**. A changed role or build on reconnect blocks transfer. Stay connected.

Each activation gives you **180 seconds** for checks and **one upload attempt**. A check does not extend the window. The board restarts after the attempt or when the window expires.

### Verify after restart

**Selection for trial boot is not success.** Activate the same radio's access point again, rejoin it and select **Check version**. Do not upload again to verify.

```mermaid
flowchart LR
    A["Check and upload"] --> B["Trial restart"]
    B --> C["Rejoin and check only"]
    C --> D["Restart on expiry"]
```

- **Expected build:** let the read-only window expire. After the next restart, test normal operation, including reception. A successful boot does not prove a GNSS fix or a working radio link.
- **Previous build:** investigate the package, power and [startup checks](luna-radiolink.md#ab-firmware-layout).
- **Interrupted or unconfirmed:** keep power on. The result is unknown until checked. Do not blindly retry, erase the board or restore old counters. If neither build starts, stop and arrange supervised USB recovery.

## Initial setup

**For the owner publishing a first image, not for routine phone updates.** If the radios already use a publisher's key, use that publisher's signed releases. Generating a new key will not authorize an update on those radios.

### Create the owner key once

Use a trusted workstation with the [ESP-IDF environment](luna-radiolink.md#build-and-installation-boundary) and Python `cryptography` (tested with 44.0.3). Generate **one dedicated owner key pair** for these boards. Choose a strong, unique passphrase at the hidden prompts. If preparing a [manual factory package](factory-package.md#produce-the-file-and-its-separate-pin), stop after `keygen` and use that guide's build command instead.

```sh
cd firmware
keys="$HOME/.local/share/luna-ota"
install -d -m 700 "$keys"
python ota_package.py keygen --private "$keys/owner.pem" --public "$keys/owner.pub"
idf.py -B build/owner-1 -DLUNA_BUILD=1 -DLUNA_OTA_PUBLIC_KEY="$keys/owner.pub" build
```

- **Private key:** keep the encrypted PKCS8 file (mode `0600`, in your own `0700` directory) and a secure backup outside Git, the Nix store, the phone and both boards. Losing the key or passphrase prevents signing new packages for these boards. Never pass the private key to CMake.
- **Public key:** only `owner.pub` goes into firmware. A fresh `idf.py build` without `LUNA_OTA_PUBLIC_KEY` deliberately disables both Wi-Fi and USB updates.
- **Build directory:** use a fresh one per build. It caches the public key path and revision. The first CMake configure in each directory needs the pinned RadioLib archive. The commands above do not flash hardware.

### Install and commission both boards

Read the [layout warning](luna-radiolink.md#ab-firmware-layout). Arrange a supervised **clean installation** using the bootloader, partition table, initial OTA metadata and app from the same build. **Do not copy just the app onto an existing installation.**

- **Android:** [commission the pair](phone-setup.md#commission-and-maintain), then [set each board's Wi-Fi password](phone-pairing.md#optional-wi-fi-password).
- **Linux:** use the [Setup Station sequence](pairing.md#supervised-sequence) to stage, verify and arm the pair. In the development shell in Konsole, run [the password commands](pairing.md#ota-password-optional) one board at a time: `luna ota-password tracker` and `luna ota-password receiver`. Confirm `OTA` manually.

Use a separate random WPA2 password per board: 16–63 ASCII letters or digits, not all identical. Never reuse the radio key or signing passphrase. The password persists unencrypted in `llstate`. Setting it does not start Wi-Fi.

## Build a new update

**Publisher only.** Review the source. Keep the same public key, board, A/B layout, radio protocol and persistent state format. Increment `LUNA_BUILD` every time (positive decimal, maximum `2147483647`). Never reuse a build number for a different image. From `firmware/`:

```sh
keys="$HOME/.local/share/luna-ota"
idf.py -B build/owner-2 -DLUNA_BUILD=2 -DLUNA_OTA_PUBLIC_KEY="$keys/owner.pub" build
python ota_package.py sign --private "$keys/owner.pem" \
  --image build/owner-2/luna-link.bin --out build/owner-2/luna-link-2.luna
python ota_package.py verify --public "$keys/owner.pub" \
  --package build/owner-2/luna-link-2.luna
```

Expect `Verified Luna RadioLink ll1-2.` The tool refuses to overwrite output files. It checks the ESP32-S3 application descriptor, appended ESP digest and presence of the owner point. These checks do not establish that the source is trustworthy or the hardware configuration is correct. Sign only trusted builds.

## What the checks cover

| Stage | Checks and limits |
|---|---|
| Android | Checks length, application type, build and SHA-256, then sends the same bytes from memory. The radio decides whether to trust the signature. |
| Wi-Fi connection | Android uses a direct Wi-Fi socket without DNS, cellular fallback or a proxy. There is no separate TLS channel. Neither the SSID nor the status banner proves device identity. Join only the intended WPA2 access point. |
| Radio, before erase | Checks role, strictly newer revision, owner signature, app descriptor, stable boot and A/B slots before erasing the inactive slot. |
| Radio, before trial | Verifies the signed digest against the buffered prefix and body read back from flash. Writes the bootable prefix last. ESP-IDF validates the image before boot selection. |

Neither transport targets the active slot, `llstate`, bootloader or partition table. An interruption can leave the inactive slot partially written. [Trial boot and rollback](luna-radiolink.md#ab-firmware-layout) need a working previous image.

Protect physical and USB access. A valid signature cannot detect a functional bug. These checks do not provide hardware secure boot, flash encryption or hardware anti-rollback.

## Wire format and offline checks

### Wi-Fi exchange

The single-client SoftAP serves TCP `192.168.4.1:41261`. All control lines end with LF.

1. The board immediately sends `LL1 OTA <T|R> <build>`.
2. Close the connection for a read-only check. To upload, send `LL1 PUT <T|R>` with LF, then the exact package.
3. `LL1 REBOOT` means selected for trial only. Treat `LL1 ERROR`, timeout or disconnect as unconfirmed. There is no automatic retry.

### Signed `.luna` file for both transports

| Byte offset | Size | Contents |
|---:|---:|---|
| `0` | 8 | ASCII `LUNAOTA1` |
| `8` | 4 | Build, unsigned 32-bit big-endian |
| `12` | 4 | Image length, unsigned 32-bit big-endian |
| `16` | 32 | SHA-256 of the entire application |
| `48` | 64 | ECDSA P-256/SHA-256 signature over the first 48 bytes |
| `112` | 288 bytes to 3 MiB | Exact ESP-IDF application |

The signature uses fixed-width big-endian `R || S` (32 bytes each). The embedded public key is a 65-byte uncompressed SEC1 point.

### Offline checks

Run `python -B tests/test_ota_package.py` in `firmware/` and the [host tests](../README.md#quick-start-without-devices) from the root. The host receiver uses real signature verification with fake slots. `firmware/build/host/transfer_test PUBLIC_FILE PACKAGE_FILE` also accepts an actual test package newer than build 1. None of these checks exercises the physical access point, flash or bootloader. Use the [bench checklist](field-test.md#ab-bench-checks) separately.
