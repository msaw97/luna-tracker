# Luna Tracker

Luna Tracker is designed to help find Luna outside mobile coverage, without a SIM, account or internet connection. A **Transmitter** on Luna’s harness sends GPS positions over LoRa to a **Receiver**. An **Android phone** with USB host support (OTG) powers the Receiver and displays the last known position. The **Setup Station** is a computer used to pair the radios before a walk.

**Status: prototype, not yet field-validated.** Both radios passed read-only USB inspection. A 310 s observation confirmed [two independent GPS fixes](docs/field-test.md#recorded-observations) on the Transmitter. Physical pairing, two-way RF and locked-screen operation still need supervised tests. The [Android app](docs/installation.md#android-apk) now includes a USB foreground service, a [native Meshtastic client](docs/meshtastic-protocol.md), a [regional offline map](docs/offline-maps.md) and directions to the last received point. It has no simulated source or Internet permission. A successful build is not evidence of live reception.

## Documentation

| I want to… | Start here | Useful sections |
|---|---|---|
| Set up a Linux computer | [Installation](docs/installation.md) | [Nix environment](docs/installation.md#nix-environment) · [USB on Linux](docs/installation.md#linux-with-udev) · [NixOS module](docs/installation.md#nixos-module) |
| Understand the system | [Architecture](docs/architecture.md) | [Hardware and firmware](docs/architecture.md#hardware-and-firmware) · [Tracking modes](docs/architecture.md#tracking-modes-on-the-phone) |
| Connect and configure the radios | [Setup Station CLI](docs/pairing.md) | [Inspect one board](docs/pairing.md#inspect-one-board-on-linux) · [Pair two boards](docs/pairing.md#supervised-sequence) · [Monitor GPS and RF](docs/pairing.md#live-observation) · [Export the hardware card](docs/pairing.md#offline-hardware-card) |
| Integrate and test the kit | [Evidence and field tests](docs/field-test.md) | [Recorded observations](docs/field-test.md#recorded-observations) · [End-to-end checklist](docs/field-test.md#field-checklist) · [Range and endurance](docs/field-test.md#5-measure-range-and-endurance) |
| Understand update rates and radio limits | [Meshtastic firmware notes](docs/radio-evidence.md) | [Adaptive Reporting](docs/radio-evidence.md#adaptive-reporting) · [Airtime budget](docs/radio-evidence.md#airtime-budget) |
| Develop the Android app | [Android design and roadmap](docs/plan.md) | [Walking experience](docs/plan.md#walking-experience) · [Offline maps](docs/plan.md#offline-maps) · [Milestones](docs/plan.md#milestones) · [Android tools](docs/installation.md#android-tools) · [Local builds](docs/plan.md#delivery) |

## Try the simulator

Download or open the local copy of [docs/luna-lab.html](docs/luna-lab.html) in a browser. It needs no installation, hardware or network connection.

- **Mapa → Tryb:** compare **Spacer**, **Aktywny** and **Eco**. Enable **Adaptive Reporting** to try the time and distance thresholds. Applying a change simulates confirmation; it never writes to a radio.
- Choose **Symulacja → Nieaktualna pozycja GPS**, then open **Mapa → Łączność**. Compare the age of the GPS position with the time since the last radio packet. **Szukaj** points to the last known position, even when it is old.
- **Sprzęt:** inspect example hardware and firmware data. The Setup Station can replace these examples with a verified snapshot; the walk remains simulated.

## Quick start

From the repository root on x86-64 or ARM64 Linux, start with [Nix and flakes](docs/installation.md#nix-environment). No GitHub account, phone or radios are required.

```sh
nix develop
luna setup
luna status --offline
```

`nix develop` provides the CLI and its dependencies. `luna setup` checks the local environment and USB aliases. With two unassigned boards it guides you through socket selection. It does not open serial ports, install USB rules or pair radios.

| Task | Command |
|---|---|
| Prepare [Android tools](docs/installation.md#android-tools) on x86-64 Linux, once | `luna setup android` |
| Check the Android tools without a phone | `luna status android` |
| Prepare the optional [Android emulator](docs/installation.md#android-emulator) | `luna setup emulator` then `luna status emulator` |
| Open the virtual phone without taking over USB | `luna emulator start` |
| Build and verify the [Android debug app](docs/installation.md#android-apk) locally | `luna apk` |
| Update only the booted Luna emulator and open the debug app | `luna emulator install` |
| Test a [verified Receiver](docs/pairing.md#supervised-sequence) on the desktop | `luna emulator start --receiver`, then `luna emulator check` in another shell |
| Download a separate [Łódź vector basemap](docs/offline-maps.md) into an existing directory | `python3 tools/map_pack.py "$HOME/Downloads"` |
| [Build PRs and publish signed releases from `main`](docs/installation.md#github-actions) | Configure `android-release` once; push to `main` for an update |
| Create a local [release key](docs/installation.md#private-android-releases) for a new app only | `luna setup signing` |
| Prepare the signed APK, checksum and installation QR locally without uploading | `luna deploy` |
| [Install the local release on a USB phone](docs/installation.md#install-on-a-phone-over-usb) and open it | `luna install` |
| Generate only the installation QR from the GitHub origin, with no signing or network access | `luna qr` |
| Select sockets and generate [USB configuration](docs/installation.md#identify-the-sockets) | `luna devices`, then `luna setup usb` |
| Check access without opening the ports | `luna ports` |
| Read firmware and settings from both radios | `luna status` |
| Preview [requested settings](docs/pairing.md#setup-station-profiles) without hardware | `luna profiles`, then `luna preview --profile walk` |
| Run the local test suite | `nix flake check` |

**Before connecting hardware**, read the [Setup Station checklist](docs/pairing.md#before-usb). Keep private backups, raw device exports, keys and real tracks outside the repository and the Nix store.
