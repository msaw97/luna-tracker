# Install the Setup Station on Linux

[← Documentation](../README.md#documentation) · [Nix](#nix-environment) · [Android](#android-tools) · [Sockets](#identify-the-sockets) · [Linux](#linux-with-udev) · [NixOS](#nixos-module) · [Verification](#verify-access)

The Setup Station is a local CLI. Nix provides its dependencies. The host provides USB, the CDC ACM driver, udev and permissions. You can try the CLI without any boards or administrator access. The commands below do not commission radios.

## Nix environment

Use a current [Nix installation](https://nixos.org/download/#nix-install-linux) on `x86_64-linux` or `aarch64-linux`. Enable `nix-command` and `flakes` in Nix. If they are disabled, the following sets them for this terminal only:

```sh
export NIX_CONFIG="${NIX_CONFIG:-}
extra-experimental-features = nix-command flakes"
```

Enter the repository root and run:

```sh
nix develop
```

This is the only bootstrap step. The first run may download dependencies. The shell includes `luna`, Python with Meshtastic, pyserial and pyudev, and picocom. No global installation, `pip`, phone or radio is needed. Use `nix develop` again in a new terminal, or review [.envrc](../.envrc) and enable `direnv` with `direnv allow`.

Run `luna setup` to check the station and get the next step for USB. With two unassigned boards it offers interactive socket selection. Use `luna status --offline` to skip USB entirely. Missing Android tools do not block radio work.

| Task | Command from the repository root |
|---|---|
| Run once outside the shell | `nix run . -- devices` |
| Build without installing | `nix build .#luna-cli` then `./result/bin/luna --help` |
| Install the CLI into your user profile | `nix profile install .#luna-cli` |
| Run without any hardware | `luna status --offline` and `luna preview --profile walk` |
| Test the local CLI, offline diagnostics and USB rules | `nix flake check` |

Keep [flake.lock](../flake.lock) with the sources. Nix uses Git-tracked files in a Git checkout. If developing with untracked files, use `nix run path:. -- status --offline`, `nix flake check path:.` and `nix develop path:.`. Keep device backups, private data and traces **outside** this tree: a path input may copy even ignored files to the Nix store. The default shell does not download the Android SDK, flash firmware or generate maps.

## Android tools

Optional, on `x86_64-linux` only. From the same `nix develop` shell:

```sh
luna setup android
luna status android
```

Review the [Android SDK license](https://developer.android.com/studio/terms) before typing `ACCEPT`. Press Enter to cancel. Only the explicit setup command downloads the toolchain: JDK 17, SDK platform 36, Build Tools 36.0.0 and platform tools including ADB. No phone, Android Studio, emulator or global SDK configuration is needed. This prepares tools, not an APK.

Nix keeps a local link at `${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker/android`. Repeating setup with the tools present does not download them again. The interactive Nix shell activates `JAVA_HOME`, `ANDROID_HOME`, the tools on `PATH` and the Nix build of AAPT2 for Gradle. Later `nix develop` sessions pick them up automatically. If using direnv, reload it after setup or enter `nix develop` again.

`luna status android` checks the Luna toolchain files without starting ADB, scanning USB or downloading anything. It exits with `1` when unavailable. Add `--json` for details. See [local builds](plan.md#delivery) for the native client.

## Android APK

After `luna setup android`, run `luna apk` from a `nix develop` session started in the checkout root. The first build downloads the pinned Gradle distribution and Android dependencies. Later `luna apk --offline` uses the Gradle cache. The command builds and checks the signature, package and launcher of `android/app/build/outputs/apk/debug/app-debug.apk`. `pl.lunatracker.app.debug` is for local testing, not distribution. No phone, GitHub account or emulator is required to build.

### Offline maps

Local debug and unsigned release APKs include **Pomorskie (88 MB)** if [tools/pomorskie.py](../tools/pomorskie.py) has generated `android/build/bundled/maps/pomorskie.pmtiles` before the build. CI does not include it. Tracking works without a map.

On **Mapa**, tap **Import mapy** to open **Mapy offline**. The app keeps [offline maps](offline-maps.md) in private storage.

- **Pobierz** downloads and activates a BBBike pack. Choose a Polish province, a European country (including Ukraine) or a listed city. Only pack downloads, explicit [app updates](#in-app-updates) and [firmware downloads](#usb-firmware-updates) use `INTERNET`, never tracking or tile rendering.
- **Użyj** switches to a saved or bundled map.
- **Z pliku** imports an unpacked Shortbread `.pmtiles` file.

### Connect the Receiver

1. Finish [supervised pairing](pairing.md#supervised-sequence) and close other serial clients. Fit antennas before power. Attach only the Receiver via USB OTG and open the app, or plug it in while the app is visible. The app checks for one XIAO on resume and attachment.
2. Grant Android USB access. Notifications are optional and show packet count and radio timing. The foreground service [checks the Receiver role and private primary](meshtastic-protocol.md) and automatically selects the sole favorite other than the Receiver. Missing or ambiguous favorites stop startup. There is no sender prompt.
3. **Rozłącz** stops the session. After a deliberate stop, USB denial or failed startup, fix the cause and retry with **Łączność → Połącz przez USB**. After a cable detach the app can reconnect automatically. Each session repeats the checks.

**Łączność** separates unique packets from new GPS measurements. It shows fix age at receipt, satellite count when available and, from the second fix, time between arrivals. This gap is not the GNSS sampling interval. [Warnings](plan.md#loss-of-contact) use the Receiver’s regular report interval (60–1,800 s; fallback 60 s), not a manual setting. A fix is stale at twice that interval; radio silence starts at three times the interval.

**Szukaj** (Find) uses optional, foreground-only precise phone GPS and a reliable compass on a physical phone. Without a heading it shows the true bearing; without both positions there is no distance or arrow. **Sprzęt** separates the design from live Receiver readback. Transmitter firmware requires its own [direct USB check](#usb-firmware-updates), not a LoRa packet. **Tryb** is a preview, not a radio control. No walk history is stored yet. See the [field checks](field-test.md) before relying on tracking.

### Install on a phone over USB

Use the signed APK from `luna deploy` without GitHub. Connect just one unlocked phone to the Setup Station with a USB data cable, enable USB debugging in Android developer options and authorize only your own computer. From a fresh `nix develop` in the project root, run `luna install`. It checks the release signature, package, launcher and local checksum before calling ADB. Confirm the displayed model with `INSTALL`. The command installs or updates `pl.lunatracker.app` and opens the app. It does not rebuild, uninstall, clear data or request a downgrade. Do not remove an existing installation to fix a signing mismatch.

Alternatively, copy **only** `android/build/delivery/luna.apk` to the phone's Downloads folder using USB file transfer and open it in the file manager. This does not require ADB. Follow the Android installer prompts and device policies. Do not transfer the signing key.

After installation, turn off USB debugging when no longer needed. Disconnect the computer. With no board attached, tapping **Connect via USB** should report a missing board or USB host. With antennas in place, attach just the Receiver directly via USB OTG and check that the app [connects automatically](#connect-the-receiver). A factory `CLIENT` should be rejected, not presented as a verified Receiver. See the [native checklist](field-test.md#6-repeat-with-the-native-luna-client).

## Public Android releases

The QR and updater use the same public `msaw97/luna-tracker` repository. No GitHub account or Setup Station is needed on the phone. Before changing visibility, review the entire Git history and Actions logs for signing material, radio exports and location data. Use [GitHub Actions](#github-actions) for automatic releases or the manual steps below. Both paths must use the same release key.

1. **For a new app only:** from a fresh `nix develop` shell in the project root, run `luna setup signing`. Confirm `CREATE` only if you have no existing signing key for this app. Enter a strong unique password twice at the hidden `keytool` prompts. The command creates `${XDG_DATA_HOME:-$HOME/.local/share}/luna-tracker/release.p12` (PKCS12, RSA 3072, alias `luna`, owner-only permissions) without overwriting existing files. Back up this key securely offline and store the password separately. This is not your SSH key. For an existing app, restore its original key instead.

2. **Manual releases only:** increment `versionCode` above the last installed release and update `versionName` in `android/app/build.gradle.kts`. Do not mix manual and automatic version counters. Run `luna deploy` (or `luna deploy --offline` with a populated Gradle cache) and enter the key password only at the signing prompt. Use `--keystore PATH` for an existing private key file with alias `luna` outside the checkout. This builds the release, prompts for signing locally and generates `luna.apk`, `luna.apk.sha256`, `luna-update.json` and `install.png` under `android/build/delivery/`. It does **not** check repository visibility, upload, create a tag or invite anyone.
3. In the same `luna-tracker` repository, attach `luna.apk`, its checksum and `luna-update.json` together to a new **published full release marked Latest**. Keep the APK filename constant. Drafts and prereleases do not work for this link. The [QR target](https://docs.github.com/en/repositories/releasing-projects-on-github/linking-to-releases) is `https://github.com/OWNER/luna-tracker/releases/latest/download/luna.apk`. It contains no token, invitation or radio data.
4. Scan the QR in a signed-out phone browser before printing. Open the download and confirm the Android installer. If needed, allow installs for this source only, then revoke the permission. Follow any device-specific restrictions.

**If the QR returns 404**, run `luna qr --check`. It checks the public repository, the published full Latest release and the uploaded, nonempty `luna.apk` and `luna.apk.sha256` assets in order, without logging in. Making the repository public does not create a release. A workflow artifact is not a release asset. Success writes `android/build/delivery/install.png`; failure leaves the previous QR untouched. This command checks metadata only. The public release workflow also downloads and compares the actual APK.

To prepare the QR alone, run `luna qr`. This writes `android/build/delivery/install.png` without using the SDK, signing key or network. Both `luna qr` and `luna deploy` derive the GitHub repository from the local SSH or HTTPS `origin`. Use `--repo OWNER/luna-tracker` if the origin uses a custom SSH alias. Check the target before sharing: a valid QR does not mean the APK has been published.

### USB firmware updates

**Experimental, not validated on a physical phone/board.** This is separate from the Android APK updater. Only paired `SEEED_XIAO_S3` boards with exact Meshtastic `2.7.15.567b8ea` → `2.7.26.54e0d8d` **Beta** are eligible. No factory reset, arbitrary files, downgrades, LoRa updates or two-board USB hubs. The Beta is not a GPS/range upgrade. After updating, the Setup Station restricts this build to [inspection and verification](pairing.md); its pairing writes are not enabled.

1. On a bench, fit the antenna before power. Keep the board accessible for **RESET**. Start with the Receiver alone on the phone using a data cable. Close other serial clients. Choose **Sprzęt → Firmware przez USB → Test USB bez zapisu**. This stops tracking, requests fresh Meshtastic settings, switches to the ESP32-S3 ROM and returns without writing flash. Allow USB access at each enumeration. Wait for the return check. **Stop here for first hardware validation**; verify that normal tracking resumes using **Łączność → Połącz przez USB**. Test the Transmitter separately.
2. **Pobierz firmware** downloads one pinned 2.1 MB application image on request; the verified private copy works offline for either board. Downloading never installs. A test and its board identity are held in memory only. If you switch boards, run the test again.
3. Only for a supervised upgrade with a current private backup, stable power, working USB test and a computer available for recovery: check the role and version shown, choose **aktualizuj firmware**, review the Beta warning and confirm **Zainstaluj firmware**. Keep the app open and USB attached. Grant USB access again. Do not press buttons while writing. If prompted **after** verification, briefly press RESET to return to Meshtastic. Do not treat 100% as a successful restart.
4. Check the post-restart result. Before the second update, reconnect the Receiver and verify live contact and fresh GNSS positions. Use `luna inspect` and `luna verify` on the Setup Station for full paired checks. Repeat with the other board. Recheck GNSS reception over LoRa, particularly the L76K after the Transmitter upgrade.

**Recovery:** If download mode fails before writing, press RESET and check the cable, permissions and normal Meshtastic communication. If a write fails or the app is killed during programming, do not assume recovery, pairing or automatic rollback. Use a computer and the [Meshtastic ESP32 instructions](https://meshtastic.org/docs/getting-started/flashing-firmware/esp32/) with the correct Seeed XIAO ESP32-S3 target; use BOOT + RESET for manual download mode if needed. Avoid full erase, factory images and repeated blind writes. If flash verification passed but restart checks failed, inspect the running version and settings before considering another write.

See the [firmware protocol and offline tests](meshtastic-protocol.md#firmware-maintenance).

### In-app updates

Use the [permanent QR](install.png) or [same link](https://github.com/msaw97/luna-tracker/releases/latest/download/luna.apk) for first installation or for an older app without the updater. The repository path is fixed in the client and QR. If moving the repository, update both together.

1. Open **Sprzęt → Sprawdź aktualizacje** (Equipment → Check for updates). The app checks only on request, without login or tokens. It sends no coordinates or radio configuration.
2. The app reads the published full GitHub **Latest** release and `luna-update.json`. It compares the numeric Android `versionCode`, not the tag, version string or date. A missing manifest, access failure or network error is *not* reported as up to date. Earlier releases without the manifest remain accessible through the browser.
3. For a newer release tap **Pobierz i zainstaluj**. Use Wi-Fi if needed. Android may require **Allow from this source** for Luna Tracker. Confirm installation in the system installer, then reopen Luna Tracker. Revoke the source permission afterwards if desired. Updating interrupts active tracking. Never uninstall to bypass a signature mismatch. The `.debug` package cannot update to the release package; its browser option installs a separate app.

The app downloads the exact APK asset ID from the checked release (limit 256 MiB). It checks length, SHA-256, version, non-debug package `pl.lunatracker.app` and the installed signing certificates before handing the private cached file to the Android installer with a temporary read grant. The installer enforces package signing as well. The checksum alone does not establish publisher identity. Only the installer requires the optional Android install permission.

### GitHub Actions

[Android workflow](../.github/workflows/android.yml) · [CI versioning](../.github/android-version.gradle)

- **Pull request:** opening, reopening or pushing commits runs Android lint, unit test tasks and both APK builds. In the run's **Artifacts** section, download `luna-debug` for installation or `luna-unsigned` for the unsigned release build. Artifacts expire after seven days. The debug package is separate from the release package; temporary runner debug keys may differ. No release key, tag or `Latest` update is used by the PR build.
- **Push to `main`**, including a merged PR: after the checks, a clean runner signs the unsigned APK without checking out project code. It verifies the signature and publishes `luna.apk`, `luna.apk.sha256`, `luna-update.json` and `install.png` under `android-N` in `msaw97/luna-tracker` only. Only the current `main` tip can become `Latest`; obsolete builds and published runs are skipped. For a public release, the runner downloads the permanent QR target without credentials and compares it byte for byte with the signed APK. A failed download check does not unpublish the release.
- **Manual retry:** choose **Actions → Android → Run workflow → main**. A new run gets a new number. Re-running an existing run keeps its number and does not replace a published release. Inspect any incomplete draft before retrying.

**Before the first release:** a green build alone does not create a `Latest` link. Missing signing secrets fail the public release job with a setup link in the run summary. Only a push to a still-private repository with no releases and neither secret configured can skip publication with a warning. Invalid keys or passwords fail signing. The workflow never generates a replacement key.

**One-time setup before enabling publication:**

1. Use `main` as the default branch. Allow Actions and the workflow's requested `contents: write` permission for the release job. The built-in GitHub token is sufficient; do not create a personal access token. Protect `main` and review workflow changes.
2. In **Settings → Environments**, create `android-release`. Under deployment branches and tags allow **only the `main` branch**, not PR refs or tags. Keep signing local if you cannot restrict deployment.
3. Use the original backed-up PKCS12 key (alias `luna`, same key and store password). For a new app only, [create and back up the key](#public-android-releases) first. `nix develop` includes GitHub CLI. Git over SSH does not log the CLI in: run `gh auth login` if needed. From the repository root, confirm that `gh repo view --json nameWithOwner,visibility` shows the intended public repository.
4. After restricting `android-release`, set both **environment secrets**. This sends the Base64-encoded `.p12` directly to GitHub CLI, then prompts for the keystore password. Adjust `key` if the original key is elsewhere. Base64 is not encryption. Never paste either value into issues, chat, logs or a QR.

   ```sh
   key="${XDG_DATA_HOME:-$HOME/.local/share}/luna-tracker/release.p12"
   test -s "$key" && base64 -w 0 "$key" | gh secret set LUNA_KEYSTORE_BASE64 --env android-release &&
     gh secret set LUNA_KEYSTORE_PASSWORD --env android-release
   gh secret list --env android-release
   ```

5. Confirm both names are listed, then push to `main` or start a manual run. Verify the signed assets, run `luna qr --check` and try the signed-out browser check above. No Android device is needed for CI, and building does not test physical USB or RF.

`N` is the GitHub workflow run number, not the commit count. CI sets `versionCode = N + 1` and appends `+N` to the version name. Gaps from PR builds are expected. Keep the workflow identity stable; if migrating an existing app or resetting the counter, ensure the new code exceeds all shipped codes before publishing. The CI init script is not loaded by `luna apk` or `luna deploy`.

## Android emulator

Optional on an x86-64 Linux desktop with KVM. Run `luna setup emulator` after `luna setup android`. Review the SDK terms before the first download. This installs the Android Emulator and Android 16 AOSP x86-64 image separately and creates `Luna_API_36` under the Luna state directory. Repeated setup does not wipe user data. `luna status emulator --offline` checks files only. `luna status emulator` also checks the display, KVM and optional raw USB access, without opening serial ports.

- Build with `luna apk`. `luna emulator start` opens the virtual phone without USB. After Android boots, run `luna emulator install` in another development shell. It verifies the local debug APK, requires the running `Luna_API_36` on `emulator-5560`, installs with `-r` and opens the app. It does not wipe the guest, grant permissions or fall back to a physical phone. Test navigation and [map import](offline-maps.md) even before pairing.
- On a host without a desktop session, use `luna emulator start --headless`. This requires KVM but not Wayland, X11 or audio. The default headless renderer is SwiftShader; `--host-gpu` explicitly requests host rendering with access to the DRM render node. Node access does not prove that the graphics driver or guest works. `luna status emulator` treats the display and render node as optional. ADB operations still target `emulator-5560` and check `Luna_API_36` before installing or querying the guest. `--headless` does not grant USB access or skip the host’s passthrough prompt.
- To test real hardware, close the emulator and other serial clients. Prepare the [USB Host guest](#isolated-usb-host-image-experimental) and verify the [socket assignments](#identify-the-sockets) and antennas. Run `luna emulator start --receiver` and confirm only if the Receiver is in the labeled socket. Handoff may reset the board and temporarily detach its Linux serial driver. The existing serial rules alone do not grant raw USB access. Do not run the emulator as root or grant access to all devices with this VID/PID.
- After boot, run `luna emulator check` in another development shell. It checks the named AVD, Android USB host feature and the current device list in `UsbHostManager`. On Android 16 AOSP, `lsusb` can be empty even when Android sees the Receiver. Past connections and grants are not counted. This is not proof of USB permission, the board role, RF or GPS. Only after the check passes, run `luna emulator install` and grant USB access when the app [connects automatically](#connect-the-receiver). Direct passthrough is experimental; if unavailable use a physical OTG phone. Phone GPS is deliberately disabled in the emulator. No simulated positions are used.

### Isolated USB host image (experimental)

The pinned Android 16 AOSP phone kernel supports xHCI, but its stock framework does not start `UsbHostManager`. To enable it in an independent development AVD, close the stock guest and run the following from the repository root in `nix develop`, after `luna setup emulator`:

```sh
bash tools/usb_host_avd.sh  # once; requires several GiB of temporary disk space
export XDG_STATE_HOME="${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker/usb-host/state"
luna emulator start --headless  # no USB; expect USB host: yes, zero XIAO devices
```

The [builder](../tools/usb_host_avd.sh) only accepts the tested system image. It adds the Android USB host feature declaration to the dynamic vendor partition in a **copy**, rebuilds its verity tree and signs the development image with a disposable key. It neither edits the SDK nor uses the APK signing key. Keep the image local. Exit the shell to return to the stock AVD. Use the `export` once in each new development shell for this guest. Both guests use the same ADB port; run only one at a time.

The framework check without a Receiver is expected to return a nonzero exit code. This image supplies no device or location data. Stop the guest and use the supervised `--receiver` procedure above for physical testing, never while the Setup Station is using either radio for pairing.

On [2026-12-24](field-test.md#recorded-observations) this guest received fresh GNSS fixes over LoRa through a physical XIAO, rendered the marker on bundled Pomorskie and downloaded and activated Gdańsk. This was not a physical phone, screen lock or field accuracy test.

## Identify the sockets

1. Follow the [hardware precautions](pairing.md#before-usb), including fitting both antennas before power. Close other serial clients.
2. Connect just the Transmitter. Run `luna devices`. Identify its socket by `ID_PATH`, not the serial device number. Add the Receiver and rerun `luna devices`. Label both sockets and boards. Neither enumeration nor rule generation opens a serial port.
3. Run `luna setup usb` for interactive selection, or pass **both** current ports as shown below. The examples assume the Transmitter is `/dev/ttyACM0` and the Receiver is `/dev/ttyACM1`. Substitute your own verified paths. The CLI will not guess from enumeration order.

Both installation methods use [the same template](../nix/usb/luna.rules.in). It matches only USB `2886:0059` on the two selected sockets. Aliases follow sockets, **not boards**. Recheck roles after changing cables, hubs or ports. No serial numbers, channel keys or coordinates are required. If the ports are already accessible, you may skip persistent aliases and pass `--tracker` and `--receiver` to each command.

## Linux with udev

Use this path on a non-NixOS host with systemd-udev. Run as your normal user. Generate a new file outside the repository and review both lines:

```sh
luna setup usb --tracker /dev/ttyACM0 --receiver /dev/ttyACM1 --output "$HOME/99-luna.rules"
cat "$HOME/99-luna.rules"
```

`setup usb` never overwrites a file, invokes `sudo` or changes the host. Existing `luna setup --tracker … --receiver …` commands also work. The default group is `luna`. Use an existing dedicated system group via `--group NAME` if preferred. Do not grant world access to serial ports.

**Administrator step, once per host.** The following example assumes a new `luna` group and a new rules file. If either exists, inspect it first. Skip group creation if the intended group already exists. Adapt account management to your distribution. Do not run `luna` as root.

```sh
sudo groupadd --system luna
sudo usermod -aG luna "$(id -un)"
sudo install -o root -g root -m 0644 "$HOME/99-luna.rules" /etc/udev/rules.d/99-luna.rules
sudo udevadm control --reload-rules
```

Log out and back in to pick up group membership. Reconnect both boards to the same sockets. To undo, remove only the rules file you installed, reload rules, reconnect and undo only the group membership you added.

## NixOS module

Do not install rules manually. The flake exports `nixosModules.default` (USB and CLI) and `nixosModules.usb` (only USB). The standalone [USB module](../nix/usb/default.nix) also works without importing the rest of the application. An example local input for the system flake is `inputs.luna.url = "path:/absolute/path/to/luna-tracker";`. Point it to a clean source tree. Add `luna` to the outputs arguments and include `luna.nixosModules.default` in your host's `modules` list. Keep the system's lock file and refresh the input deliberately after updates.

Generate the machine-specific module with the CLI from `nix develop`:

```sh
luna setup usb --format nixos --tracker /dev/ttyACM0 --receiver /dev/ttyACM1
```

Review and copy the printed settings into the host configuration. The result has this shape, with your actual two paths:

```nix
{
  hardware.luna = {
    enable = true;
    trackerPath = "pci-0000:01:00.0-usb-0:1:1.0";
    receiverPath = "platform-usb-0:2.3:1.0";
  };
  users.users.YOUR_USER.extraGroups = [ "luna" ];
}
```

Replace `YOUR_USER`. The module creates `luna` by default; `hardware.luna.group` may instead refer to an existing group in `users.groups`. Review and rebuild the system using your normal workflow. Log in again if group membership changed, then reconnect the boards. A sandboxed service needs its own explicit access to the two aliases; the module does not change service isolation.

## Verify access

```sh
luna devices
luna ports
luna status
luna inspect
```

`devices` lists recognized XIAOs even if the current process cannot open the ports. `ports` checks the two aliases and permissions without opening them. `status` checks the environment and opens each requested radio to read firmware and settings. `inspect` checks the pair together, without writing. Use `luna status tracker` for one board. A successful USB check is not an RF or GPS test.

- **No devices:** check data cables, normal firmware mode, CDC ACM support and host USB passthrough.
- **No `ID_PATH`:** run on the host with udev available. The generator refuses an unknown or duplicate socket.
- **Missing alias or denied access:** check group membership, reconnect to the original socket and review the [recovery guide](pairing.md#failure-and-recovery). Do not relax permissions on all serial devices. A service with a private `/dev` may provide a filtered `/dev/luna-ports/` directory with `tracker` and `receiver` device links that update on reconnect. When the directory exists, `luna` uses it instead of potentially stale per-device binds. Raw USB passthrough separately needs the current Receiver bus/address inside the service, not a bind of the entire host USB tree.

[← Documentation](../README.md#documentation) · [Next: supervised pairing →](pairing.md#supervised-sequence)
