# Set up Luna RadioLink on Linux and Android

**Unreleased, with no hardware tests performed.** Build the APK from `feature/radiolib`. See [bundled radio firmware](bundled-firmware.md) for the two reviewed public inputs required before releasing from `main`. Until the branch is merged and released, the public `docs/install.png` QR and GitHub **Latest** point to the app for different firmware on `main`.

[Linux tools](#nix-environment) · [USB access](#identify-the-sockets) · [Firmware build](luna-radiolink.md) · [Provisioning](pairing.md) · [Android APK](#android-apk) · [Emulator](#android-emulator) · [Delivery](#public-android-releases)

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

The first run may download dependencies. The shell supplies `luna`, Python with pyserial and pyudev, and the CLI tools. The last two commands need no USB devices. The shell does not install an Android SDK, generate maps or flash boards. Re-enter it in each terminal, or review [.envrc](../.envrc) before enabling direnv.

| Task | Command from the repository root |
|---|---|
| Run the CLI once without entering the shell | `nix run . -- status --offline` |
| Build the CLI | `nix build .#luna-cli` then `./result/bin/luna --help` |
| Install it in your user profile | `nix profile install .#luna-cli` |
| Check the CLI and USB rules | `nix flake check` |

Keep [flake.lock](../flake.lock) with the sources. A Git flake excludes untracked files. If developing with new files, use `nix develop path:.` or `nix flake check path:.` only on a clean source tree: even ignored files may enter the Nix store. Keep private data, keys and USB traces outside the checkout.

## Identify the sockets

1. Read the [firmware layout warning](luna-radiolink.md) before connecting hardware. Use clean, dedicated boards. Do not apply the application image alone as an upgrade. With power off, check connectors, battery polarity and the L76K revision (reset on D2, not D10). **Fit both 868 MHz antennas before applying power.** Separate the boards by several metres. Use data cables and close other serial clients.
2. Connect only the intended Transmitter. Run `luna devices` and note its udev `ID_PATH`. Connect the intended Receiver and repeat. Label both boards and sockets. The CLI calls the Transmitter socket `tracker`.
3. Run `luna setup usb` for interactive selection or pass both verified ports as below. The examples assume `/dev/ttyACM0` for the Transmitter and `/dev/ttyACM1` for the Receiver. **Use your actual paths.** Enumeration order is not a role assignment.

Linux supplies the CDC ACM driver, udev and permissions. The [rules](../nix/usb/luna.rules.in) match ESP32-S3 USB Serial/JTAG `303a:1001` on the two selected sockets. The same ID can appear in download mode or with unrelated firmware. Aliases follow **sockets**, not boards. Recheck them after changing ports, cables or hubs.

### Linux with udev

On a non-NixOS host, generate a new file as your normal user. Review both lines before installing it:

```sh
luna setup usb --tracker /dev/ttyACM0 --receiver /dev/ttyACM1 --output "$HOME/99-luna.rules"
cat "$HOME/99-luna.rules"
```

`setup usb` does not install rules or overwrite files. The following administrator steps assume a new group and rules file. Check for existing rules first. Skip group creation if `luna` exists, or use `--group` when generating rules for another dedicated group. Do not run `luna` as root.

```sh
sudo groupadd --system luna
sudo usermod -aG luna "$(id -un)"
sudo install -o root -g root -m 0644 "$HOME/99-luna.rules" /etc/udev/rules.d/99-luna.rules
sudo udevadm control --reload-rules
```

Log out and back in, then reconnect the boards to the same sockets. To undo, remove only the rules and group membership you added, reload rules and reconnect.

### NixOS module

Use the flake’s `nixosModules.default` (USB and CLI) or `nixosModules.usb` ([USB only](../nix/usb/default.nix)) instead of installing rules manually. With the project as an input named `luna`, include the chosen module in the host’s `modules` list. Generate the socket-specific configuration:

```sh
luna setup usb --format nixos --tracker /dev/ttyACM0 --receiver /dev/ttyACM1
```

Review and include the printed `hardware.luna` settings. Add `luna` to your user’s `extraGroups` or use an existing group with `hardware.luna.group`. Rebuild, log in again and reconnect the boards.

### Verify access

`luna devices` lists candidates. `luna ports` checks `/dev/luna-tracker` and `/dev/luna-receiver` and their permissions without opening either port. Explicit port overrides on `ports` and `status` are for diagnostics only. If discovery fails, check data cables, CDC ACM and udev `ID_PATH`. For access errors, check group membership and socket assignments rather than opening all serial devices to everyone.

Build the [Luna RadioLink firmware](luna-radiolink.md) once for both boards. For later Wi-Fi updates, [set up the owner key](ota.md#initial-setup) before building the first image. With that image running on each board, `luna status` queries them over USB. Follow the [Setup Station guide](pairing.md) in an interactive Konsole terminal to inspect, provision and arm a **fresh pair**. Check [radio limits](radio-evidence.md) before arming. USB success is not a radio test.

## Android tools

Optional, on `x86_64-linux` only. From `nix develop` in the checkout root:

```sh
luna setup android
luna status android
```

Review the [Android SDK license](https://developer.android.com/studio/terms) before typing `ACCEPT`. Setup provides JDK 17, SDK 36, Build Tools 36.0.0 and platform tools including ADB. No phone, Android Studio or emulator is required. `status android` checks the local toolchain without starting ADB or scanning USB.

The tools are linked under `${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker/android`. The shell sets `JAVA_HOME`, `ANDROID_HOME`, `PATH` and Gradle’s AAPT2 override. Re-enter `nix develop` or reload direnv if needed.

## Android APK

Run `luna apk` to build and check the debug APK’s signature, package and launcher. The first build downloads Gradle and dependencies. Later, `luna apk --offline` uses the Gradle cache. The output is `android/app/build/outputs/apk/debug/app-debug.apk` (`pl.lunatracker.app.debug`), separate from the signed release app.

To change the language offline, open **Map → Settings → App** and choose **System**, **Polski** or **English**.

**Equipment** has three sections:

- **Software** — Luna Tracker on the phone and, after an online check, the latest GitHub release.
- **Firmware** — the [bundled Luna RadioLink version](bundled-firmware.md) and each radio’s last USB or Wi-Fi reading.
- **Hardware** — separate component lists for the receiver and transmitter, followed by receiver connection status and live reception statistics when connected.

### Offline maps

Optionally [generate Pomorskie](offline-maps.md) **before** building. Local builds include `android/build/bundled/maps/pomorskie.pmtiles` if present (about 88 MB). CI omits it.

On **Map → Offline maps**, choose **Download** for a BBBike pack, **Use** for a saved or bundled map, or **From file** for an extracted Shortbread `.pmtiles` archive. Maps stay in app-private storage. Tracking works without a map. Only explicit pack downloads and [app updates](#in-app-updates) need internet. Neither tracking nor tile rendering needs a network.

### Install on a phone over USB

Use Android 8.0 (API 26) or later. For a branch test, copy `app-debug.apk` to the phone and open it in the file manager, or use `adb install -r android/app/build/outputs/apk/debug/app-debug.apk` with exactly one authorized test phone connected. Allow installation only from a trusted source and follow device policy.

For a [locally signed release](#public-android-releases), run `luna install` with one unlocked phone connected by data cable and USB debugging enabled. Authorize only your own computer. The CLI verifies the release APK and checksum. Confirm the displayed model with `INSTALL` to install or update `pl.lunatracker.app` and launch it. This does not rebuild or clear data. Alternatively, copy only `android/build/delivery/luna.apk` to the phone and open it there. Never transfer the signing key or uninstall a working app to bypass a signature mismatch.

Turn off debugging when finished and disconnect the computer before attaching the Receiver.

### Connect the Receiver

1. Complete [Android USB setup](phone-setup.md) or [Setup Station provisioning](pairing.md). Use a phone that supports USB host mode (OTG) and can power the Receiver. With antennas in place, attach **only the Receiver** via a data cable. Open the app or attach the board while the app is visible.
2. Grant Android USB access to your Receiver. Notifications are optional. The foreground service opens CDC ACM (`303a:1001`) and sends `LL1 HELLO` with a fresh nonce. Only a provisioned, armed Receiver replies `LL1 READY` with that nonce. Check the running firmware, role, cable and permissions if the handshake fails.
3. Check **Connection** for radio reports and fix age. `READY` alone is not contact. After a cable detach the app can reconnect automatically. After deliberate disconnect, denial or failed startup, fix the cause and select **Connection → Connect via USB**.

The phone reads [Luna RadioLink reports](architecture.md#contact-and-fix-age) over USB. [Equipment → USB setup](phone-setup.md) handles first installation, pairing and maintenance separately from tracking. For subsequent updates, use [USB](usb-update.md) or [Wi-Fi](ota.md). After updating both boards, use [Map → Settings](architecture.md#tracker-settings) to review and confirm custom changes. The [Setup Station](pairing.md#setup-station-profiles) retains the three presets. **Find** can use precise foreground phone location and heading; neither is needed for reception. Check [screen lock and recovery](field-test.md) on the intended phone.

## Android emulator

On x86-64 Linux with KVM, run `luna setup emulator` after Android setup. This prepares the Android 16 AOSP x86-64 image and `Luna_API_36` without wiping an existing guest. `luna status emulator --offline` checks files only. `luna status emulator` also checks KVM, display and optional raw USB access.

From the development shell, run:

```sh
luna emulator
```

This builds and verifies the current checkout’s debug APK, opens an Android window if needed, waits for boot, then installs and opens Luna Tracker. The terminal is free to use again. Run the same command after edits to update the app in the running emulator without clearing its data. Close the emulator window to stop Android. Use `luna emulator --offline` to build from the Gradle cache.

Only `Luna_API_36` on `emulator-5560` is accepted. The command does not pass through USB devices, grant permissions or fall back to a phone. You can check navigation, missing-Receiver handling and map import. The app does not use emulator phone location or supply test positions.

For startup logs or manual control, `luna emulator start` runs only Android in the foreground. Use `luna emulator start --headless` without a desktop (SwiftShader by default; `--host-gpu` requires render-node access). In a second development shell, `luna emulator install` installs and opens an existing debug APK built with `luna apk` once Android has booted.

### Isolated USB host image (experimental)

The stock pinned AOSP image lacks the Android USB host feature. To prepare a separate guest, close the stock emulator and run the [builder](../tools/usb_host_avd.sh) from the checkout root after emulator setup. Allow several GiB of temporary space.

```sh
bash tools/usb_host_avd.sh
export XDG_STATE_HOME="${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker/usb-host/state"
luna emulator start --headless
```

The builder modifies a copy of the pinned image and uses a disposable development key, not the APK key. Keep it local. Run the `export` **once per fresh shell** used for this guest. Exit the shell to return to the stock AVD. Both guests use the same ADB port. Without a Receiver, `luna emulator check` should report USB host support but return nonzero.

For experimental passthrough, stop the guest and close other serial clients. Verify the armed Receiver’s socket and antenna. The host needs read/write access to that **specific raw USB device** in addition to the serial alias. Do not grant blanket USB access or run the emulator as root.

Run `luna emulator start --receiver` in Konsole and confirm the handoff only for the Receiver. This may reset the board. After boot, use `luna emulator check` in another guest-configured shell, then `luna emulator install` and grant Android USB access. The check confirms guest visibility, not app permission, role or reception. Use a physical OTG phone for field testing.

## Public Android releases

**For release maintainers.** The public QR and updater follow GitHub **Latest**, not the checked-out branch. Do not use them to install this unreleased client. The following describes the existing APK delivery process, not board firmware distribution.

- **Signing:** restore the original PKCS12 key for an existing app. Only for a new app, run `luna setup signing` and confirm `CREATE`. The default is `${XDG_DATA_HOME:-$HOME/.local/share}/luna-tracker/release.p12`, alias `luna`. Back it up offline and store the password separately.
- **Local delivery:** for a manual release, increase `versionCode` above shipped versions and update `versionName` in [the app build](../android/app/build.gradle.kts). Do not mix manual and CI counters. Run `luna deploy` (or `luna deploy --offline` with a populated Gradle cache). Use `--keystore PATH` for an existing key outside the checkout. The command signs locally and prepares `luna.apk`, `luna.apk.sha256`, `luna-update.json` and `install.png` under `android/build/delivery/`. It does not upload them.
- **Publication:** use [GitHub Actions](#github-actions) or attach the matching files to a published full release marked **Latest**. The stable QR points to `https://github.com/msaw97/luna-tracker/releases/latest/download/luna.apk`. A draft, prerelease or workflow artifact is not a substitute.
- **QR checks:** `luna qr` generates a QR offline from `origin` or `--repo OWNER/REPO`. `luna qr --check` checks public release and asset metadata, not APK contents. Verify the download in a signed-out browser before sharing.

### In-app updates

**Equipment → Software → Check for updates** reads the public GitHub Latest release and `luna-update.json` on request. The app compares numeric `versionCode`, not the tag or date. A missing manifest or failed check is not evidence that the app is current. No coordinates or radio configuration are sent.

For a newer release, **Download and install** checks the APK’s length, SHA-256, version, package and signing certificates before handing it to the Android installer. Confirm installation, reopen the app and revoke source permission if granted temporarily. Updating interrupts tracking. The debug package cannot update in place to the release package.

### GitHub Actions

The [Android workflow](../.github/workflows/android.yml) runs lint, unit tests and both builds. Pull requests produce `luna-debug` and `luna-unsigned` artifacts for seven days, without publication. Only a push or manual workflow run on the current `main` tip in `msaw97/luna-tracker` can publish. A separate runner signs the APK, publishes `android-N` and checks the public download against the signed APK for a public repository.

1. Protect `main`. Allow the release job `contents: write`. Restrict the `android-release` environment to the `main` branch only, not tags or pull requests.
2. Set **environment secrets** `LUNA_KEYSTORE_BASE64` (the Base64-encoded original PKCS12 file) and `LUNA_KEYSTORE_PASSWORD` (same store and key password). Base64 is not encryption. Keep both out of logs, chat and Git. The workflow never creates a replacement key.
3. [CI versioning](../.github/android-version.gradle) uses the workflow run number `N`: `versionCode = N + 1`, with `+N` appended to the version name. Re-running a job keeps its number and does not replace a published release. Inspect incomplete drafts before starting another run. A successful build alone does not publish an APK.
