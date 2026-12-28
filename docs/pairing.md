# Luna RadioLink Setup Station

[Documentation](../README.md#documentation) · [Installation](installation.md#nix-environment) · [Radio firmware](luna-radiolink.md) · [Android USB setup](phone-setup.md)

Use the Linux CLI to assign roles, verify the pairing and arm **two new boards running the same [Luna RadioLink firmware](luna-radiolink.md)**. The Setup Station does not flash, erase, back up or rekey boards.

**Pairing on Android instead?** Follow [USB setup on the phone](phone-setup.md) to provision and maintain one board at a time. Never switch tools or sessions mid-pairing.

**Test scope:** Offline tests used fake serial ports for the CLI sequence, including failures and refusals, and synthetic sockets for USB rules. They did not test physical provisioning, radio reception or guest USB passthrough.

## Without hardware

For [first-time setup](installation.md#nix-environment), prepare the Nix environment. Android tools are optional. With the Nix inputs already cached, run these commands from the repository root:

```sh
nix develop --offline --command python -B -m unittest discover -s tools
nix develop --offline
luna --help
luna status --offline --json
luna profiles
```

The first command runs the tests. The second opens the development shell. Run the last three there to check CLI help, the local environment and the available presets.

## Before USB

**Work on a bench, never on an animal.** An armed board can transmit real reports as soon as it boots.

1. With power off, fit **both 868 MHz antennas** and check the Transmitter's GNSS assembly.
2. Use a trusted local Linux computer, direct data cables and **Konsole**. Close other serial clients and stop any guest using USB.
3. Protect the host. The initial transfer is **plaintext on both local USB links**. Do not capture USB traffic, run a serial logger or record the terminal. Disable crash dumps, unencrypted swap and hibernation.
4. [Identify and label the sockets](installation.md#identify-the-sockets) one at a time. `luna devices` lists candidates. `luna setup usb` generates host rules for review. It does not install them or provision boards.

| Physical board | CLI socket | Default alias |
|---|---|---|
| Transmitter (`T`) | `tracker` | `/dev/luna-tracker` |
| Receiver (`R`) | `receiver` | `/dev/luna-receiver` |

An administrator can instead provide `tracker` and `receiver` inside `/dev/luna-ports/`. The aliases follow **sockets, not boards**. Recheck them after moving a cable or hub.

## Inspect one board on Linux

For one connected board, use only its `status` command. The combined checks require both boards.

**Sleeping Transmitter:** Leave USB connected and wait for the timer to wake it before checking the port. Allow one cycle (up to 300 s). **BOOT does not wake it from deep sleep.**

```sh
luna ports
luna status tracker
luna status receiver
luna status --json
```

| Check | What it establishes |
|---|---|
| `luna ports` | Both aliases point to distinct CDC ACM devices with the expected USB model and permissions. It opens neither port. |
| `luna status tracker` or `luna status receiver` | The board answers a read-only `INFO` request with `N / NEW`, or the expected role and `STAGED` or `ARMED`. |
| `luna status --json` | Reports both boards' individual results. It does not compare pair proofs. |

Only `ports` and `status` accept diagnostic port overrides. For example, use `luna status receiver --receiver /dev/ttyACM1` only **after** identifying that port. Pairing and live operations require the aliases.

### What USB checks cannot prove

- ROM mode and unrelated devices can also use USB Serial/JTAG `303a:1001`. A ready port does not identify the firmware or role. Even a valid reply does not authenticate the physical board. Use only trusted boards.
- One `INFO` reply cannot prove that the boards share a key. Even a verified pair does not prove radio reception.

The station opens each serial port exclusively at 115200 baud without driving RTS/DTR for reset. It accepts a `LL1 BOOT` banner only before an `INFO` or `HELLO` reply. A restart during a write or live session stops the operation.

## Supervised sequence

- Connect both boards. Run **one command at a time**. Do not move cables during a command.
- For changes, use interactive Konsole without redirecting input, output or errors.
- Type the exact confirmation at the prompt, never as a command argument. Press Enter without typing anything to cancel before a write.

Start with `luna inspect`. Only two `NEW` boards need staging. If a previous attempt was partial or uncertain, [stop and arrange recovery](#failure-and-recovery) regardless of the displayed state.

```mermaid
flowchart TD
    I["luna inspect"] -->|"Both NEW"| S["Stage both boards"]
    S --> V["Verify STAGED"]
    I -->|"Matched STAGED"| V
    V --> A["Arm only if safe and authorized"]
    A --> F["Verify ARMED"]
    I -->|"Matched ARMED"| F
    I -->|"Mismatch or uncertainty"| X["Stop and review recovery steps"]
```

| Command | Type at the prompt | Check before continuing |
|---|---|---|
| `luna inspect` | — | For a new pair, expect **two NEW** boards. Never restage a matched pair. |
| `luna stage` | `STAGE` | Recheck the physical roles before confirming. Expect **STAGED** on both. The radios are not armed yet. |
| `luna verify` | — | Expect **STAGED** with verified roles and matching proofs. This read-only check can be repeated after a restart. |
| `luna arm` | `EU868` | Confirm only if [EU868 operation is authorized and safe](radio-evidence.md) and both antennas are fitted. **Real transmissions can start now.** |
| `luna verify` | — | Expect **ARMED**. Check again after a restart. A matching armed pair needs no further write. |

### What the station verifies

- **Staging:** The station generates one fresh 32-byte random key in memory, sends it directly to both boards and checks both staged proofs against it. The boards retain their pairing. The station keeps no key file.
- **Pair checks:** Each check uses the same fresh, nonzero challenge on both ports. The station compares the full HMAC-SHA256 proofs in constant time. It does not print or export keys, proofs, nonces, serial numbers or positions.
- **Arming:** The station independently verifies the pair, arms the Receiver first and waits for its acknowledgement. Only then does it arm the Transmitter and verify both boards again.

### Failure and recovery

**Before any write:** Stop if a reply is missing or unexpected. Check for ROM mode, incompatible firmware, a busy port, bad power or a wrong socket. Never approve a change based on a USB ID alone.

**After partial, failed or uncertain provisioning, stop.** Treat either board as potentially armed.

- Do not retry one board, restore an old snapshot, mix pairs or attempt a rekey.
- Both boards need a full clean provisioning procedure outside the CLI. The station has no recovery write or override.
- Start again only with two `NEW` boards and a fresh key.

## OTA password (optional)

For [Wi-Fi updates](ota.md), set a separate WPA2 SoftAP password on each OTA-enabled board. The password survives A/B firmware updates. Saving it does **not** start Wi-Fi.

**Choose a unique random password per board.** Use 16–63 ASCII letters or digits, not all the same. Never reuse the radio pairing key or any other key. The password travels over plaintext USB and is **not encrypted on the board**. The station sends no pairing key during this step.

1. Connect **one ARMED board** to its labeled socket. If the Transmitter is asleep, keep USB connected and wait up to 300 s for the timer to wake it.
2. In Konsole, run `luna ota-password tracker` or `luna ota-password receiver` for the connected board. Use the same command later to rotate its password.
3. After the station checks the role and state, type `OTA`. Enter the password twice at the hidden prompts. Never supply it as an argument, environment variable or file.
4. Expect `SAVED`. Otherwise stop. There is no automatic retry.

To start the access point, follow the [antenna and power precautions](ota.md#update-from-the-phone). **While the board is awake**, hold the physical **BOOT** button for 3–10 seconds, then release it. BOOT cannot wake it from deep sleep.

## Live observation

After successful verification, connect **only the armed Receiver** to the station. Keep the Transmitter powered and operational. Leave both antennas attached. The default observation window is 300 seconds. Allow longer for `eco`:

```sh
luna watch receiver --seconds 660
```

`watch` checks `R / ARMED` and opens a fresh `HELLO` session. `READY` confirms only the USB session. **`watch` sends no radio request.** No reports during the window means the result is inconclusive (exit code 3).

The station accepts position and status reports with strictly increasing positive counters. It displays the report type, period, RSSI and SNR, plus the GPS interval and spreading factor (SF) for custom settings. It never displays coordinates, timestamps or counters.

| Settings | Timing and configuration fields in `--json` |
|---|---|
| Setup Station preset | `period_s` |
| Custom CFG1 | `period_s`, `gps_ms`, `sf` |
| [CFG2](faster-tracking.md) | `period_ms` instead of `period_s`, plus `gps_ms`, `sf` and `gps_rate_verified` |

`gps_rate_verified` tells you whether the configured fast GPS rate is currently verified. It does not indicate a position fix. A position report does not guarantee fix accuracy.

## Setup Station profiles

`luna profiles` lists the three **Setup Station presets** and their LoRa reporting periods. The Android app uses three sliders instead of presets.

| Preset | GPS sampling interval | LoRa reporting period | Spreading factor |
|---|---:|---:|---|
| `active` | 1 s | 1 s | SF7 |
| `walk` (default) | 1 s | 10 s | SF7 |
| `eco` | 300 s | 300 s | SF7 |

Stop `watch` first. Leave only the armed Receiver on USB and keep the Transmitter powered. Unlike `watch`, both commands below send a radio request.

| Command | Type at the prompt | Effect |
|---|---|---|
| `luna profile get` | `GET` | Ask the Transmitter for its current settings, including custom values. |
| `luna profile set walk` | `TRACK` | Restore the **entire** `walk` preset, including GPS and SF. The CLI accepts only `active`, `walk` or `eco` for `SET`. |

**`QUEUED` is not success.** Keep the session open. A new `HELLO` session replaces the previous one.

```mermaid
flowchart TD
    Q["QUEUED: one request from the CLI"] --> W["Receiver waits for a report"]
    W --> R["Receiver sends a radio request"]
    R -->|"No reply, attempts left"| W
    R -->|"Matching APPLIED"| C["Settings confirmed"]
    R -->|"FAILED"| U["Outcome unknown"]
```

The CLI waits up to 21 minutes after queueing. The Receiver can make up to three radio attempts, possibly 300 seconds apart. Only a matching `APPLIED` confirms the settings.

On `FAILED`, interruption, disconnect or timeout, the result is unknown. Do not retry automatically. Check with a new supervised `get` and observe subsequent reports.

### Custom settings on Android

[Android → Map → Settings](architecture.md#tracker-settings) has three sliders under **Tracker**: GPS sampling interval, LoRa transmission interval and LoRa spreading factor. Moving the sliders only previews changes. Only Android sends custom `CONFIG` or `CONFIG2` requests, after explicit confirmation.

- Update both boards first. The signed **0.1.0** bundle is not this branch's firmware and does not support CFG2. Fast tracking needs compatible firmware on both radios and a successful compatibility check.
- Do not downgrade to pre-CFG1 firmware after custom changes. Before returning from CFG2 to CFG1, restore `walk` and verify both boards and subsequent reports.

## Android and AVD handoff

Stop station clients before handing the Receiver to a phone or Android virtual device (AVD). Use this branch's local APK. By default, `luna emulator start` takes no USB device. `luna emulator install` targets the booted `Luna_API_36` guest, never a phone.

For [experimental USB host passthrough](installation.md#isolated-usb-host-image-experimental), prepare the separate USB-host guest and its shell environment first. The stock image lacks USB host support. The station needs serial access **and** permission for the specific raw Receiver USB node. Never grant blanket USB access.

1. With the guest stopped, run `luna emulator start --receiver` in Konsole. Confirm `RECEIVER` only for the verified socket. The CLI checks `R / ARMED` and selects the bus and physical port, never the USB model alone. Handoff can reset the board.
2. After boot, run `luna emulator check` in another shell configured for that guest. This checks USB host support and device visibility, not app permission, firmware or radio reception.
3. Install the local debug APK with `luna emulator install` and grant Android USB access separately.
