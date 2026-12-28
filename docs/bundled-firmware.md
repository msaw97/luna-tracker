# Luna RadioLink firmware in the APK

[Documentation](../README.md#documentation) · [Android USB setup](phone-setup.md) · [USB updates](usb-update.md) · [Wi-Fi updates](ota.md)

**The APK bundles signed radio firmware 0.1.0 (`ll1-1`), not the current branch firmware.** Building the Android app alone does not rebuild the radio image. The bundled release lacks [CFG2 fast tracking](faster-tracking.md) and the [current Transmitter power policy](tracker-power.md).

## On the phone

Open **Equipment → Firmware**. Use the same image for both roles, **one radio at a time**. Check the board model, intended build, power and antennas before proceeding.

| Task | Where to go | What changes |
|---|---|---|
| First installation, migration or supervised recovery | [USB → Open USB setup → Install Luna RadioLink](phone-setup.md#first-installation-and-recovery) | **Erases all 8 MiB**, including pairing. Test the ROM before approving an erase. Pair both boards again with a fresh key. |
| Signed USB update | [USB → Open USB setup → Update over USB](usb-update.md) | Writes the inactive app slot after a version check, approval and physical BOOT gesture. |
| Signed Wi-Fi update | [Wi-Fi → select a role → join the radio](ota.md#update-from-the-phone) | Writes the inactive app slot using the same signed update. |

**Never use first installation to update a working radio.** For either update, check the running build again after restart. Selection for trial boot is not success.

### Read the version comparison

- **Overview:** the bundled release appears separately from the Transmitter and Receiver. Each role starts as **Not read**. The app keeps the last USB or Wi-Fi reading in memory and compares it with the bundle. It does not infer a version from tracking or a trial boot. The USB overview also shows a comparison after reading a compatible radio.
- **Update screen:** the app compares the running build with the selected package, including a manually imported `.luna`. Only this screen allows approval, and only for a strictly newer build. There is no automatic retry or downgrade.
- **Build numbers:** for the `0.1.x` line, Android displays LL1 build `N` as `0.1.(N − 1)`. For example, `ll1-1` is `0.1.0` and `ll1-2` is `0.1.1`. The signed ESP image retains `ll1-N`. USB, Wi-Fi and comparisons use the positive integer `N`, not the display string.

A reading neither identifies a board nor authorizes a write. Even a compatible `ARMED` radio will reject an update signed for a different owner key. You can import files from the correct owner. Only a [manual factory import](factory-package.md) requires an independent SHA-256 pin.

## Publisher only: create a release

For an **app-only release**, reuse the two public inputs in `android/radio` without accessing the owner key. For **new radio firmware**, keep the original owner key and use the next unused build number.

### Local NixOS build station

Use the installed ESP-IDF 5.5.2 toolchain, cached RadioLib, Nix Android shell and Gradle dependencies. Review the **current checkout**. Run one command privately in an interactive terminal at its root.

| Existing project | Command |
|---|---|
| App-only build or retry if only Gradle failed | `bash firmware/prepare_android.sh apk` |
| New firmware with the same keys, if 2 is the next unused build | `bash firmware/prepare_android.sh 2` |
| Existing keys, build 1 never published and no previous bundle | `bash firmware/prepare_android.sh 1` |

Before a new firmware build, archive the previous `android/radio` directory outside the checkout. The script requires a new output directory and a build higher than the release in `HEAD`. Check other branches and private distributions too. Never reuse a released number.

**First release only, with no owner keys and no previous bundle:**

```sh
bash firmware/prepare_android.sh first
```

`first` creates an encrypted owner key, builds `ll1-1` and asks for the password again to sign. Never use it if keys already exist. **Never send passwords in chat.** Keep the password safe and securely back up `~/.local/share/luna-ota/{owner.pem,owner.pub}`.

`first` and numeric builds write both public inputs. `apk` reuses them. All modes run Android unit tests and build debug and release APKs. The debug APK is for local testing. The release APK is unsigned until the separate [Android signing step](installation.md#public-android-releases). The script does not use a device, commit or publish.

### Alternative: trusted ESP-IDF workstation

Start with a [fresh build containing the owner public key](factory-package.md#produce-the-file-and-its-separate-pin). From the repository root, generate a **new** `android/radio` directory, then run the Android tests and release build:

```sh
keys="$HOME/.local/share/luna-ota"
python firmware/android_bundle.py --build-dir /path/to/fresh-idf-build \
  --private "$keys/owner.pem" --public "$keys/owner.pub" --out android/radio
(cd android && ./gradlew -PrequireBundledFirmware=true :app:testDebugUnitTest :app:assembleRelease)
```

### Review the two public inputs together

| File | Contents |
|---|---|
| `android/radio/ll1.lunafactory` | Complete factory package, including the public verification point in the ESP app |
| `android/radio/release.properties` | Positive `build`, `factorySha256` and hex-encoded `otaHeader` (112-byte `LUNAOTA1` header including the signature) |

Compare the factory pin independently with the trusted publisher output before approving the release. Include **only these two files** as radio inputs. Never commit the private key, build directory, password, test fixtures or provisioning data. The Android workflow requires a bundle on `main`. A clean development checkout without `android/radio` supports manual files, but an incomplete bundle fails the build.

## Trust boundary

```mermaid
flowchart LR
    F["Validated factory package"] --> I["Full USB installation"]
    F --> A["Exact ESP app bytes"]
    A --> U["Signed .luna for USB or Wi-Fi"]
    H["Signed header from release.properties"] --> U
```

The publisher signs the header fields containing the build, length and digest of the exact app bytes in the validated factory package. Gradle checks both digests, build and sizes, then verifies the signature with the embedded public point. Only the factory package becomes a radio asset.

Android checks the factory pin and reconstructs the byte-identical `.luna` in memory. The running radio authenticates the update independently with its own installed key.

**The trusted APK signer and publisher review authorize the factory image.** A consistent bundle alone cannot establish trust. The update signature does not cover the bootloader, and a replacement APK could supply its own pins. Do not install unverified APKs.

The JVM suite exercises the real release when supplied. Verify on spare hardware before deployment: JVM and emulator tests cannot establish USB, Wi-Fi, radio, power-loss or rollback behavior.
