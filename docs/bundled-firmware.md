# Luna RadioLink firmware in the APK

[Documentation](../README.md#documentation) · [Android USB setup](phone-setup.md) · [USB updates](usb-update.md) · [Wi-Fi updates](ota.md)

**Check Equipment → Firmware before installing.** Local and PR builds use the checked-in 0.1.0 (`ll1-1`) bootstrap by default. It lacks [CFG2](faster-tracking.md) and [adaptive power management](tracker-power.md). Android releases from the [CI approval flow](#github-actions-and-local-approval) use the signed radio release matching the firmware sources. Neither building an APK nor publishing a release changes either board.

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

### GitHub Actions and local approval

```mermaid
flowchart TD
  A[Android workflow] --> B[Host tests + ESP32-S3 with and without OTA]
  A --> C{Current main and approved firmware inputs?}
  C -->|PR| D[Test APK only]
  C -->|No match on main| E[Unsigned candidate; keep Latest unchanged]
  E --> F[Local review and signing]
  F --> G[Radio prerelease, never Latest]
  G --> A
  C -->|Match| H[Verify approval and build APK]
  H --> I[Check APK factory hash]
  B --> I
  I --> J[Sign Android and publish Latest]
```

**One-time setup.** Protect `main` and the `radio-*` tags against unauthorized creation, replacement and deletion. Keep published releases immutable. Configure [Android signing](installation.md#github-actions) separately. On the trusted NixOS station use the existing encrypted owner key, ESP-IDF 5.5.2 Python environment and an authenticated `gh` with repository Contents and Actions read/write access. Do **not** put the radio key or its password in Actions, install a self-hosted runner on the signing station, or run the approval command from a PR checkout.

1. Review the merged source, workflow and signing code. Check out the exact `main` commit in a clean trusted worktree. The [Android workflow](../.github/workflows/android.yml) runs [host tests and ESP32-S3 builds](../.github/workflows/firmware.yml). A standalone **Firmware** run is only a check. No candidate from a PR is eligible.
2. If the firmware inputs changed, the successful Android run leaves **Latest** alone. Its summary gives the command below. The first run proposes `radio-2` (0.1.1); subsequent builds increment the largest `radio-N` tag. Check private distributions too. To skip used numbers, start **Android → Run workflow → main** with a higher `radio_build`. Leave this field empty for ordinary releases.
3. After the entire run succeeds, compare the SHA with your reviewed checkout. In a private terminal run `bash firmware/approve_release.sh RUN_ID FULL_COMMIT` using the two values from the summary. Check the build number and factory hash before typing `radio-N` and unlocking the existing key. This action **publishes** a radio prerelease and requests a new Android run. No files need to be copied into Git.
4. Check the second run. CI verifies the factory approval, source identity and OTA signature before Gradle, then checks the exact factory hash inside the APK before Android signing. Only `android-N` becomes Latest. Check the version under **Equipment → Firmware** and perform the [bench checks](field-test.md) before deployment.

**Reuse and recovery.** The source identity covers `firmware/main`, CMake, partitions, SDK configuration, dependency lock, CI build script and firmware workflow (including the IDF image). App-only changes reuse the approved bytes. A missing or invalid latest radio release is not a reason to fall back to an older one. If the candidate expires after seven days or `main` advances, start a new Android run. For a failed upload inspect any draft first; retry the same command only for the same bytes. The local receipt at `~/.local/state/luna-tracker/radio-approvals/radio-N/` contains only public files. If the prerelease exists but dispatch failed, run Android on `main` with no override. Never reuse a number for different bytes.

**Trust boundary.** GitHub-hosted CI is the builder. The local one-shot signer checks the repository, workflow, event, successful run, current `main` SHA, attempt, archive digest and five expected IDF outputs. It validates the factory package against the original pinned owner point. It does not execute downloaded files or independently reproduce the compiler output. The OTA signature authenticates the app. A separate approval binds the entire factory package, including bootloader, to the repository, commit, source identity and build. Only `ll1.lunafactory` and `approval.json` go to the `radio-N` prerelease. Keep the checked-in bootstrap unchanged; it anchors the owner identity.

### Local NixOS build station

For an **offline build only**, use a separate checkout with the installed ESP-IDF 5.5.2 toolchain, cached RadioLib, Nix Android shell and Gradle dependencies. Do not commit replacement CI bootstrap files. Review the checkout, reserve an unused number across all distributions, and run one command privately at its root.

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
