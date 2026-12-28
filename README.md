# Luna Tracker · Luna RadioLink

[Documentation](#documentation) · [Try without devices](#quick-start-without-devices) · [Bench checklist](docs/field-test.md) · [Troubleshooting](docs/field-test.md#isolate-a-fault)

**Luna Tracker** plots the position of a GPS unit on Luna’s harness. **Luna RadioLink** carries authenticated reports directly to a USB receiver. Prepare the map in advance. Tracking needs no internet, SIM, account, gateway or third-party app.

```mermaid
flowchart LR
    T["Transmitter + L76K"] -->|LoRa| R["Receiver"]
    R -->|USB reports| P["Android phone"]
    P -->|USB power| R
    P --> M["Offline map"]
```

> **Experimental branch.** No field validation yet. The [public APK and QR](docs/installation.md#public-android-releases) follow GitHub Latest, not this branch. Building the app does **not** rebuild either radio.

| What you want to test | What to use |
|---|---|
| Android UI, maps or offline previews | [Build the branch APK](docs/installation.md#android-apk). The emulator has no simulated tracking source. |
| First installation from the APK | Check **Equipment → Firmware**. Local and PR builds default to **0.1.0**. [Published APKs](docs/bundled-firmware.md#github-actions-and-local-approval) use approved firmware. |
| Fast tracking, adaptive power, boosted reception or USB diagnostics | Use the branch APK and the **same [source build](docs/luna-radiolink.md#build-and-installation-boundary) on both boards**. Do not mix in an older radio installation. |

## Documentation

### Set up and use the tracker

| Task | Start here |
|---|---|
| Identify the boards and check wiring | [System architecture](docs/architecture.md) · [Connections and pinout](docs/luna-radiolink.md#board-connections) |
| Install and pair from Android | [Choose a USB operation](docs/phone-setup.md) · [Pair and verify](docs/phone-pairing.md) |
| Set up from Linux | [Nix and USB access](docs/installation.md) · [Setup Station](docs/pairing.md) |
| Prepare a walk | [Offline maps](docs/offline-maps.md) · [Optional route history](docs/offline-maps.md#route-history) · [Field checklist](docs/field-test.md#field-checklist) |
| Interpret the map | [USB, radio contact and fix age](docs/architecture.md#contact-and-fix-age) · [Diagnose a missing position](docs/field-test.md#isolate-a-fault) |

**Before powering either board:** fit both 868 MHz antennas. Check [local radio limits](docs/radio-evidence.md#radio-settings) before arming. A USB ID does not identify a role or firmware. Keep keys, device exports and real locations outside Git and the Nix store.

### Configure and measure

On Android, **Map → Settings** (**Ustawienia**) has three sliders: GPS interval, LoRa interval and spreading factor. Defaults: **1 s / 10 s / SF7**. Moving a slider sends nothing. Named presets belong to the [Setup Station CLI](docs/pairing.md#setup-station-profiles).

| Question | Guide |
|---|---|
| How do I confirm a change? | [Tracker settings](docs/architecture.md#tracker-settings) · [Fast tracking and compatibility](docs/faster-tracking.md) |
| When does the battery-powered unit sleep? | [GNSS, CPU and radio power](docs/tracker-power.md) · [Connecting while asleep](docs/tracker-power.md#maintenance-while-asleep) |
| How fast can I send? | [Airtime by SF](docs/radio-evidence.md#airtime-budget) · [Supported combinations](docs/faster-tracking.md#settings) |
| What should I measure? | [Bench checks](docs/field-test.md#settings-bench-checks) · [USB counters](docs/usb-protocol.md#bench-diagnostics) · [Range and endurance](docs/field-test.md#measure-range-and-endurance) |

### Build, update and maintain

**First installation can erase the whole board.** Check the [8 MiB A/B layout](docs/luna-radiolink.md#ab-firmware-layout) first. Never use a factory erase as a routine update. Decide on an [owner key](docs/ota.md#initial-setup) before building: the default build disables both signed update paths.

| Task | Reference |
|---|---|
| Build ESP32-S3 firmware and review LL1 | [Build and radio protocol](docs/luna-radiolink.md) · [Local USB protocol](docs/usb-protocol.md) |
| Prepare a clean board or plan recovery | [Factory package and independent pin](docs/factory-package.md) · [Android installation](docs/phone-setup.md#first-installation-and-recovery) |
| Update a working, owner-keyed board | [Signed USB update](docs/usb-update.md) · [Wi-Fi OTA](docs/ota.md) |
| Build or publish Android | [Emulator](docs/installation.md#android-emulator) · [Validation plan](docs/plan.md) · [Bundle radio firmware](docs/bundled-firmware.md#publisher-only-create-a-release) · [Release APK](docs/installation.md#public-android-releases) |

## Quick start without devices

From the repository root, inspect the Setup Station offline:

```sh
nix develop
luna status --offline
luna profiles
```

Use `nix flake check` for the station and USB rules. For Android, run `luna setup android` once, then `luna apk`. To launch the app locally, run `luna setup emulator` once, then `luna emulator`.

In a separate shell, run the portable C++ firmware tests. These use synthetic data, not a radio or an ESP32-S3 toolchain.

```sh
nix develop .#link --command bash -ec '
  cmake -S firmware/tests -B firmware/build/host -G Ninja
  cmake --build firmware/build/host
  ctest --test-dir firmware/build/host --output-on-failure'
```

The [Android workflow](.github/workflows/android.yml) calls the [firmware workflow](.github/workflows/firmware.yml) for host tests, Python packaging tests and both ESP32-S3 builds (with and without OTA). Changed firmware requires [local approval](docs/bundled-firmware.md#github-actions-and-local-approval) before APK publication. CI does not establish range, runtime or safe installation on hardware.
