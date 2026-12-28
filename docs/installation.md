# Set up Luna RadioLink on Linux and Android

[Documentation](../README.md#documentation) · [Radio firmware](luna-radiolink.md) · [Setup Station](pairing.md) · [Android USB setup](phone-setup.md)

Set up the Linux CLI and install Luna Tracker on a phone or emulator. If you only want to try the app, skip USB setup and go from the [Nix environment](#nix-environment) to [Android tools](#android-tools).

**Experimental, not field-validated.** Build the APK from this checkout. The public [QR code](install.png) follows GitHub **Latest**, not the checked-out branch. Do not use it to test these changes.

**Gradle alone does not rebuild the radio firmware.** Local and PR APKs default to 0.1.0. [CI releases](bundled-firmware.md#github-actions-and-local-approval) use approved firmware. Check the bundled and running versions separately. Fast tracking needs compatible firmware on both radios.

[Linux tools](#nix-environment) · [USB access](#identify-the-sockets) · [Firmware build](luna-radiolink.md) · [Provisioning](pairing.md) · [Android tools](#android-tools) · [Android APK](#android-apk) · [Emulator](#android-emulator) · [Delivery](#public-android-releases)

## Nix environment

Use [Nix](https://nixos.org/download/) on `x86_64-linux` or `aarch64-linux`. Enable `nix-command` and `flakes`. From the repository root:

```sh
# If needed, enable flakes for this terminal only.
export NIX_CONFIG="${NIX_CONFIG:-}
extra-experimental-features = nix-command flakes"
nix develop
luna status --offline
luna profiles
```

The first run may download dependencies. The last two commands check the environment and list the Setup Station presets without using USB.

- The shell provides `luna`, Python with pyserial and pyudev, and the CLI tools. It does not install an Android SDK, generate maps or flash boards.
- Run `nix develop` in each terminal, or review [.envrc](../.envrc) before enabling direnv.

| Task | Command from the repository root |
|---|---|
| Run the CLI once without entering the shell | `nix run . -- status --offline` |
| Build the CLI | `nix build .#luna-cli` then `./result/bin/luna --help` |
| Install it in your user profile | `nix profile install .#luna-cli` |
| Check the CLI and USB rules | `nix flake check` |

Keep [flake.lock](../flake.lock) with the sources. A Git flake excludes untracked files. To include new files, use `nix develop path:.` or `nix flake check path:.` **only on a clean source tree**. Even ignored files may enter the Nix store. Keep private data, keys and USB traces outside the checkout.

## Identify the sockets

**Before applying power:**

- Read the [firmware layout warning](luna-radiolink.md). Use clean, dedicated boards. Never install the application image alone as an upgrade.
- With power off, check the connectors, battery polarity and L76K revision. Reset must be on D2, not D10.
- **Fit both 868 MHz antennas.** Separate the boards by several metres. Use data cables and close other serial clients.

The CLI calls the Transmitter socket `tracker`. The [udev rules](../nix/usb/luna.rules.in) assign aliases to **sockets, not boards**. Swapping the boards does not move the aliases.

```mermaid
flowchart LR
    T["Transmitter"] --> TS["Socket labeled tracker"] --> TA["/dev/luna-tracker"]
    R["Receiver"] --> RS["Socket labeled receiver"] --> RA["/dev/luna-receiver"]
    TA --> P["luna ports"]
    RA --> P
```

1. Connect only the intended Transmitter. Run `luna devices` and note its udev `ID_PATH`.
2. Connect the intended Receiver and repeat. Label both boards and sockets. Recheck them after changing ports, cables or hubs.
3. Run `luna setup usb` for interactive selection, or pass both verified ports as shown below. Choose **one** method: [Linux with udev](#linux-with-udev) or the [NixOS module](#nixos-module).

**Use your actual paths.** The examples assume `/dev/ttyACM0` for the Transmitter and `/dev/ttyACM1` for the Receiver. Enumeration order does not determine the role.

Linux supplies the CDC ACM driver, udev and permissions. The rules match ESP32-S3 USB Serial/JTAG `303a:1001` on the selected sockets. The same ID can appear in download mode or with unrelated firmware.

### Linux with udev

On a non-NixOS host, generate a new file as your normal user. Review both lines before installing it:

```sh
luna setup usb --tracker /dev/ttyACM0 --receiver /dev/ttyACM1 --output "$HOME/99-luna.rules"
cat "$HOME/99-luna.rules"
```

`setup usb` neither installs rules nor overwrites files. **Do not run `luna` as root.** Before the administrator steps below:

- Check for existing rules. The example assumes a new rules file and group.
- Skip group creation if `luna` already exists. To use another dedicated group, specify `--group` when generating the rules and use that group for membership.

```sh
sudo groupadd --system luna
sudo usermod -aG luna "$(id -un)"
sudo install -o root -g root -m 0644 "$HOME/99-luna.rules" /etc/udev/rules.d/99-luna.rules
sudo udevadm control --reload-rules
```

Log out and back in, then reconnect the boards to the same sockets. To undo the change, remove only the rules and group membership you added, reload the rules and reconnect.

### NixOS module

Use the flake module instead of installing rules manually. With the project as an input named `luna`, add `nixosModules.default` (USB and CLI) or `nixosModules.usb` ([USB only](../nix/usb/default.nix)) to the host's `modules` list.

Generate the configuration for your sockets:

```sh
luna setup usb --format nixos --tracker /dev/ttyACM0 --receiver /dev/ttyACM1
```

1. Review and include the printed `hardware.luna` settings.
2. Add `luna` to your user's `extraGroups` or use an existing group with `hardware.luna.group`.
3. Rebuild, log in again and reconnect the boards.

### Verify access

| Check | What to expect | If it fails |
|---|---|---|
| `luna devices` | The intended boards appear as candidates. | Check data cables, CDC ACM and udev `ID_PATH`. |
| `luna ports` | Checks that `/dev/luna-tracker` and `/dev/luna-receiver` point to distinct devices with the right permissions, without opening either port. | Check socket assignments and group membership. Do not grant everyone access to all serial devices. |
| `luna status` | Once Luna RadioLink is running on both boards, each replies over USB. | Check the firmware, role and socket. A USB reply does not prove radio reception. |

Use explicit port overrides on `ports` and `status` only for diagnostics.

**Sleeping Transmitter:** Leave USB connected and wait for the timer to wake it before checking the port. Allow one cycle (up to 300 s). **BOOT does not wake it from deep sleep.**

For a fresh pair:

1. For later signed USB or Wi-Fi updates, [set up the owner key](ota.md#initial-setup) **before** building the first image. A default build without the key disables both update paths.
2. Build the [Luna RadioLink firmware](luna-radiolink.md) once and install the same complete build on both boards. Check `luna status`.
3. Follow the [Setup Station guide](pairing.md) in an interactive Konsole terminal to inspect, provision and arm the pair. Check [radio limits](radio-evidence.md) before arming.

## Android tools

Optional for the Linux CLI. Android development requires `x86_64-linux`, but not a phone, Android Studio or an emulator.

From `nix develop` in the checkout root, run the following commands. Review the [Android SDK license](https://developer.android.com/studio/terms) before typing `ACCEPT` at the setup prompt.

```sh
luna setup android
luna status android
```

- **Setup** provides JDK 17, SDK 36, Build Tools 36.0.0 and platform tools including ADB. The links are under `${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker/android`.
- **Status** checks the local toolchain without starting ADB or scanning USB.
- **Shell** sets `JAVA_HOME`, `ANDROID_HOME`, `PATH` and Gradle's AAPT2 override. Re-enter `nix develop` or reload direnv if needed.

## Android APK

1. If you want a bundled map, [generate Pomorskie](offline-maps.md) **before building**. Local builds include `android/build/bundled/maps/pomorskie.pmtiles` if present (about 88 MB). CI omits it.
2. Run `luna apk` to build the debug APK and check its signature, package and launcher. The first build downloads Gradle and dependencies. Later, `luna apk --offline` uses the Gradle cache.
3. [Install on a phone](#install-on-a-phone-over-usb) or use the [Android emulator](#android-emulator). The debug APK is `android/app/build/outputs/apk/debug/app-debug.apk`. Its package, `pl.lunatracker.app.debug`, is separate from the signed release app.

To change the language offline, open **Map → Settings → App** and choose **System**, **Polski** or **English**.

| Under **Equipment** | What you can check |
|---|---|
| **Software** | Luna Tracker on the phone and, after an online check, the latest GitHub release. |
| **Firmware** | The [bundled Luna RadioLink version](bundled-firmware.md) and each radio's last USB or Wi-Fi reading. |
| **Hardware** | Separate component lists for the Receiver and Transmitter, Receiver connection status and live reception statistics when connected. |

### Offline maps

Tracking works without a map. To add or select one, open **Map → Offline maps**.

| Choose | To use |
|---|---|
| **Download** | A BBBike pack downloaded over the internet |
| **Use** | A saved or bundled map |
| **From file** | An extracted Shortbread `.pmtiles` archive |

Maps stay in app-private storage. Only explicit pack downloads and [app updates](#in-app-updates) need internet. Tracking and tile rendering work offline.

### Install on a phone over USB

Use Android 8.0 (API 26) or later. Allow installation only from a trusted source and follow device policy. For USB debugging, connect exactly one unlocked test phone by data cable and authorize only your own computer.

| Build | Install from the computer | Install with the phone's file manager |
|---|---|---|
| Branch test | With USB debugging enabled, run `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`. | Copy `app-debug.apk` to the phone and open it. |
| [Locally signed release](#public-android-releases) | With USB debugging enabled, run `luna install`. Check the displayed model before typing `INSTALL`. | Copy only `android/build/delivery/luna.apk` to the phone and open it. |

`luna install` verifies the release APK and checksum, installs or updates `pl.lunatracker.app` and launches it. It does not rebuild the APK or clear data.

**Never transfer the signing key or uninstall a working app to bypass a signature mismatch.** Turn off debugging when finished and disconnect the computer before attaching the Receiver.

### Connect the Receiver

1. Complete [Android USB setup](phone-setup.md) or [Setup Station provisioning](pairing.md). Do not switch tools during pairing.
2. Use a phone that supports USB host mode (OTG) and can power the Receiver. With both antennas fitted, attach **only the Receiver** via a data cable. Open the app or attach the board while the app is visible.
3. Grant Android USB access to your Receiver. Notifications are optional. Open **Connection** to check [radio reports and fix age](architecture.md#contact-and-fix-age).

The foreground service opens CDC ACM (`303a:1001`) and sends `LL1 HELLO` with a fresh nonce. Only a provisioned, armed Receiver replies `LL1 READY` with that nonce. **`READY` confirms USB, not radio contact.**

```mermaid
flowchart TD
    H{"Matching LL1 READY?"} -->|"No"| U["Check firmware, role, cable and USB access"]
    H -->|"Yes"| R{"Radio report received?"}
    R -->|"No"| W["USB connected, no confirmed radio contact"]
    R -->|"Status"| S["Contact, no new fix"]
    R -->|"Position"| P["Check the age of the fix"]
```

- **Reconnect:** The app can reconnect automatically when you plug the cable back in. If you disconnected in the app, denied permission or had a startup failure, fix the cause and select **Connection → Connect via USB**.
- **Maintain the radios:** [Equipment → USB setup](phone-setup.md) handles first installation, pairing and maintenance separately from tracking. For later updates use [USB](usb-update.md) or [Wi-Fi](ota.md).
- **Change settings:** Update both boards first. [Map → Settings](architecture.md#tracker-settings) has three **Tracker** sliders: GPS interval, LoRa interval and spreading factor. Moving them sends nothing. Review and confirm changes explicitly. Only the [Setup Station](pairing.md#setup-station-profiles) offers `active`, `walk` and `eco` presets.
- **Check the phone:** **Find** can use precise foreground phone location and heading. Neither is needed for reception. Test [screen lock and recovery](field-test.md) on the intended phone.

## Android emulator

On x86-64 Linux with KVM, complete [Android setup](#android-tools) first. Use the emulator to check navigation, missing-Receiver handling and map import. The app does not use emulator phone location or provide test positions.

| Task | Command | Result |
|---|---|---|
| Prepare the guest | `luna setup emulator` | Sets up the Android 16 AOSP x86-64 image and `Luna_API_36` without wiping an existing guest. |
| Check files only | `luna status emulator --offline` | Checks the local tools, image and virtual device files. |
| Check the host too | `luna status emulator` | Also checks KVM, the display and optional raw USB access. |

From the development shell, run:

```sh
luna emulator
```

This builds and verifies the checkout's debug APK, opens an Android window if needed, waits for boot, then installs and opens Luna Tracker. You can use the terminal again. Only `Luna_API_36` on `emulator-5560` is accepted. The command does not pass through USB devices, grant permissions or fall back to a phone.

- **After edits:** Run the same command to update the running guest without clearing app data. Use `luna emulator --offline` to build from the Gradle cache. Close the emulator window to stop Android.
- **For startup logs or manual control:** `luna emulator start` runs only Android in the foreground. Without a desktop, use `luna emulator start --headless`. It uses SwiftShader by default; `--host-gpu` requires render-node access.
- **To install an existing debug APK:** Build it with `luna apk`. Once Android boots, run `luna emulator install` in a second development shell to install and open it.

### Isolated USB host image (experimental)

The pinned stock AOSP image lacks the Android USB host feature. To prepare a separate guest, finish emulator setup and close the stock emulator. Both guests use the same ADB port.

Allow several GiB of temporary space. From the checkout root, run the [builder](../tools/usb_host_avd.sh) and start the separate guest:

```sh
bash tools/usb_host_avd.sh
export XDG_STATE_HOME="${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker/usb-host/state"
luna emulator start --headless
```

The builder modifies a copy of the pinned image and uses a disposable development key, not the APK key. Keep it local. Run the `export` **once per fresh shell** used for this guest. Exit the shell to return to the stock AVD.

**Check without a Receiver:** In a second shell configured for this guest, `luna emulator check` should report USB host support but return a nonzero exit code.

**To test Receiver passthrough:**

1. Stop the guest and close other serial clients. Verify the armed Receiver's socket and antenna.
2. Check that the host user has read/write access to that **specific raw USB device** as well as the serial alias. Never grant blanket USB access or run the emulator as root.
3. Run `luna emulator start --receiver` in Konsole and confirm the handoff only for the Receiver. This may reset the board.
4. After boot, run `luna emulator check` in another shell configured for the guest. Then run `luna emulator install` and grant Android USB access.

The check confirms guest visibility, not app permission, role or reception. Use a physical OTG phone for field testing.

## Public Android releases

**For release maintainers.** This process delivers the APK, not standalone board firmware. The public QR and updater follow GitHub **Latest**, not the checked-out branch. Do not use them to install this unreleased client.

Before releasing from `main`, review the [two required public radio inputs](bundled-firmware.md). Keep the Android signing key separate from the radio owner key.

### Sign and publish the APK

1. **Choose the signing key.** For an existing app, restore the original PKCS12 key. Only for a new app, run `luna setup signing` and confirm `CREATE`. The default path is `${XDG_DATA_HOME:-$HOME/.local/share}/luna-tracker/release.p12`, alias `luna`. Back it up offline and store the password separately.
2. **Choose one version counter.** Use [GitHub Actions](#github-actions) or, for a manual release, increase `versionCode` above shipped versions and update `versionName` in [the app build](../android/app/build.gradle.kts). Do not mix manual and CI counters.
3. **For local delivery**, run `luna deploy` or, with a populated Gradle cache, `luna deploy --offline`. Use `--keystore PATH` for an existing key outside the checkout. The command signs locally and prepares `luna.apk`, `luna.apk.sha256`, `luna-update.json` and `install.png` under `android/build/delivery/`. It does not upload them.
4. **For manual publication**, attach the matching files to a published full release marked **Latest**. A draft, prerelease or workflow artifact is not a substitute.

The stable QR points to `https://github.com/msaw97/luna-tracker/releases/latest/download/luna.apk`.

| QR check | What it does |
|---|---|
| `luna qr` | Generates a QR code offline from `origin` or `--repo OWNER/REPO`. |
| `luna qr --check` | Checks public release and asset metadata, not APK contents. |
| Signed-out browser | Verify the actual download before sharing the QR code. |

### In-app updates

**Updating interrupts tracking.** The debug package cannot update in place to the release package.

1. Select **Equipment → Software → Check for updates**. On request, the app reads GitHub **Latest** and `luna-update.json`. It sends no coordinates or radio configuration.
2. Check the result. The app compares numeric `versionCode`, not the tag or date. A missing manifest or failed check does not mean the app is current.
3. For a newer release, select **Download and install**. The app checks the APK's length, SHA-256, version, package and signing certificates before handing it to the Android installer.
4. Confirm installation, reopen the app and revoke source permission if you granted it temporarily.

### GitHub Actions

The [Android workflow](../.github/workflows/android.yml) runs lint, unit tests and both builds. A successful build alone does not publish an APK.

| Event | Result |
|---|---|
| Pull request | `luna-debug` and `luna-unsigned` artifacts for seven days. No publication. |
| Current `main`, new firmware inputs | Unsigned candidate for [local approval](bundled-firmware.md#github-actions-and-local-approval). No APK publication until approval. |
| Push or manual Android run at current `main` in `msaw97/luna-tracker`, approved firmware | Both ESP32-S3 builds and all tests must pass. A separate runner signs the APK, publishes `android-N` and checks the public download for a public repository. |

Before enabling publication:

1. Protect `main`. Allow the release job `contents: write`. Restrict the `android-release` environment to the `main` branch only, not tags or pull requests.
2. Set **environment secrets** `LUNA_KEYSTORE_BASE64` (the Base64-encoded original PKCS12 file) and `LUNA_KEYSTORE_PASSWORD` (same store and key password). Base64 is not encryption. Keep both out of logs, chat and Git. The workflow never creates a replacement key.
3. Check [CI versioning](../.github/android-version.gradle). For workflow run number `N`, `versionCode = N + 1` and the version name ends in `+N`. Re-running a job keeps its number and does not replace a published release. Inspect incomplete drafts before starting another run.
