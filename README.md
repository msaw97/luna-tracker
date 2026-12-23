# Luna Tracker

Luna Tracker is designed to help find Luna outside mobile coverage, without a SIM, account or internet connection. A **Transmitter** on Luna’s harness sends GPS positions over LoRa to a **Receiver**. An **Android phone** with USB host support (OTG) powers the Receiver and displays the last known position. The **Setup Station** is a computer used to pair the radios before a walk.

**Status: prototype.** The repository contains a Polish browser simulator and Python tools for Meshtastic radios. One Transmitter has returned an internal GPS position over USB. Pairing has been tested with simulated devices only. There is no native APK yet, and field range, runtime and locked-screen USB operation remain unverified.

## Documentation

| I want to… | Start here | Useful sections |
|---|---|---|
| Understand the system | [Architecture](docs/architecture.md) | [Hardware and firmware](docs/architecture.md#hardware-and-firmware) · [Tracking modes](docs/architecture.md#tracking-modes-on-the-phone) |
| Connect and configure the radios | [Setup Station guide](docs/pairing.md) | [Inspect one board](docs/pairing.md#inspect-one-board-on-linux) · [Pair two boards](docs/pairing.md#supervised-sequence) · [Export the hardware card](docs/pairing.md#offline-hardware-card) |
| Check what works on real hardware | [Evidence and field tests](docs/field-test.md) | [Recorded observations](docs/field-test.md#recorded-observations) · [Field checklist](docs/field-test.md#field-checklist) |
| Understand update rates and radio limits | [Meshtastic firmware notes](docs/radio-evidence.md) | [Adaptive Reporting](docs/radio-evidence.md#adaptive-reporting) · [Airtime budget](docs/radio-evidence.md#airtime-budget) |
| Develop the Android app | [Android design and roadmap](docs/plan.md) | [Walking experience](docs/plan.md#walking-experience) · [Offline maps](docs/plan.md#offline-maps) · [Milestones](docs/plan.md#milestones) |

## Try the simulator

Download or open the local copy of [docs/luna-lab.html](docs/luna-lab.html) in a browser. It needs no installation, hardware or network connection.

- **Mapa → Tryb:** compare **Spacer**, **Aktywny** and **Eco**. Enable **Adaptive Reporting** to try the time and distance thresholds. Applying a change simulates confirmation; it never writes to a radio.
- Choose **Symulacja → Nieaktualna pozycja GPS**, then open **Mapa → Łączność**. Compare the age of the GPS position with the time since the last radio packet. **Szukaj** points to the last known position, even when it is old.
- **Sprzęt:** inspect example hardware and firmware data. The Setup Station can replace these examples with a verified snapshot; the walk remains simulated.

## Run the tools without hardware

From the repository root on x86-64 Linux, use Nix with flakes enabled. The first run may download dependencies. Neither command opens a serial port.

```sh
nix flake check path:.
nix develop path:. -c python tools/pair.py preview --profile walk
```

The first command checks the Nix flake, including the Python tests. The second prints a **requested** [Setup Station profile](docs/pairing.md#setup-station-profiles), not the settings of a device. These profiles are separate from the simulator’s tracking modes.

For an interactive shell, run `nix develop path:.` or review [.envrc](.envrc) and enable direnv. The [flake](flake.nix) provides Python, Meshtastic and picocom, not the Android SDK. The explicit `path:.` form also works before the first Git commit.

**Before connecting hardware**, read the [Setup Station checklist](docs/pairing.md#before-usb). Keep private backups, raw device exports, keys and real tracks outside the repository and the Nix store.
