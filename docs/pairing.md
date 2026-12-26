# Setup Station guide

[← Documentation](../README.md#documentation) · [Profiles](#setup-station-profiles) · [Pairing steps](#supervised-sequence) · [Live observation](#live-observation) · [Hardware card](#offline-hardware-card) · [Recovery](#failure-and-recovery)

Use [luna](../tools/station.py) to inspect, pair and monitor two boards over USB. The [pairing engine](../tools/pair.py) uses Meshtastic Python 2.7.11. The supervised write sequence, readback and two-way bench RF test have passed on [one physical pair](field-test.md#recorded-observations). It does not flash firmware, perform a factory reset, create a backup or require a phone.

## Before USB

1. With power off, fit both 868 MHz antennas and check the board connectors against the [Seeed assembly guide](https://wiki.seeedstudio.com/xiao_esp32s3_&_wio_SX1262_kit_for_meshtastic/). Check the Transmitter’s GNSS assembly. Separate the radios by several metres. Never commission the kit on a dog.
2. Use a local terminal on the Setup Station. Close other serial clients. Identify the Transmitter and Receiver by connecting one at a time. A socket-based alias follows the **USB socket**, not the board. Recheck paths after every reboot.
3. For pairing, use two `SEEED_XIAO_S3` boards running Meshtastic `2.7.15.567b8ea`. Start with factory `CLIENT` roles, one factory primary, no other active channels, region `UNSET`, no fixed position, no admin delegation and no power saving. An existing matched Luna pair can also be reconfigured.
4. Secure backups separately before writing. Keep raw exports, debug logs, device IDs, channel keys and coordinates out of Git, the Nix store, shell history and screenshots. Never print a channel QR on either device.

Follow the [Linux installation guide](installation.md) first. For the commands below, use the installed CLI or open a shell in the repository root:

```sh
nix develop
```

## Inspect one board on Linux

Run `luna --help` or `luna COMMAND --help` for options. `luna status --offline` checks the runtime and packaged assets without USB. `luna devices` discovers matching boards; `luna setup usb` generates [host USB configuration](installation.md#identify-the-sockets), not radio settings. The optional [Android tools](installation.md#android-tools) are not needed for pairing. Use a running Meshtastic device, not a bootloader. `ports` checks the paths, permissions, USB model and distinct device numbers **without opening serial ports**. `status` opens only the requested board(s), reads the [local snapshot](../tools/probe.py) and checks compatibility. Neither changes settings or sends a mesh test.

```sh
luna ports
luna status tracker
luna status receiver
luna status --json
```

The default aliases are `/dev/luna-tracker` and `/dev/luna-receiver`. Without aliases, pass verified paths after each command, e.g. `luna status receiver --receiver /dev/ttyACM1`. Never infer roles from the enumeration order. The CLI expects a Seeed USB CDC device (`2886:0059`) and the board/firmware above. A port marked `ready` may still be busy or running different firmware.

`status` without a role checks both boards independently. A missing Receiver does not prevent a Transmitter readback but makes the combined check fail. The output omits coordinates, node identifiers, channel names and keys. A factory board can still show `CLIENT` and `UNSET` regardless of its intended role.

| Field | Interpretation |
|---|---|
| `position.internal_position_candidate` | An internal, non-fixed position is present. It may be cached. |
| `position.reported_age_s` | Check `position.age_source`: `timestamp` is the measurement timestamp; `time` is only a fallback, not proof of freshness. |
| `tx_setting` | Configured transmit flag, not proof of radio transmission or reception. |

## Setup Station profiles

Choose **one profile for the entire sequence**. Start with `walk`. These settings are requests, not measured rates. The CLI has no `active` profile: [phone modes](architecture.md#tracking-modes-on-the-phone) are simulated separately.

| CLI profile | GPS interval | Regular report | Adaptive Reporting | Device telemetry |
|---|---:|---:|---|---:|
| `walk` (default) | 30 s | 60 s | Off | 900 s |
| `trail` | 30 s | 120 s | ≥30 s **and** ≥75 m | 900 s |
| `eco` | 120 s | 300 s | Off | 1800 s |

The built-ins use `LONG_FAST` and 5 dBm. The CLI selects `EU_868`, slot 1, with duty-cycle enforcement. When Adaptive Reporting is off, the [effective minimum interval](radio-evidence.md#adaptive-reporting) equals the regular period even if the preview shows a different `smart_s`.

```sh
luna profiles
luna preview --profile walk --json
```

`profiles` and `preview` run offline. A local JSON file can replace the profile name. Use the exact public fields and limits in [presets.py](../tools/presets.py), never a radio export. The CLI rejects extra fields, duplicate keys and invalid values before opening either port.

## Supervised sequence

Read the [pairing diagram](architecture.md#2-at-home-pairing-on-the-setup-station) first. Confirm the physical roles with `luna ports` and `luna status`. `luna inspect` opens both devices together. It checks two distinct node identities and rejects unrelated private channels. It does not generate a key or change settings.

```sh
luna inspect
```

**Planned phone update:** Only `luna inspect` and `luna verify` accept `2.7.26.54e0d8d` Beta on either or both boards. You can update one board at a time and check the version shown for each role. All configuration checks still apply. `status`, `watch`, `stage`, `arm` and `test` still require `2.7.15.567b8ea`. Passing `verify` does **not** approve the Beta for field use.

Commands below assume the default aliases and `walk`. When using another profile, supply `--profile NAME` on `stage`, `arm`, `test`, `verify` and `watch receiver`.

**Do not automate the sequence.** Close any emulator using the Receiver before starting. After a write, let both boards finish saving, restart both, verify the USB paths and start a fresh invocation. Disconnecting USB may not restart a battery-powered Transmitter. Confirm operation in Poland, antenna gain and applicable power and [airtime limits](radio-evidence.md#airtime-budget) before enabling transmission.

**Wait for both commits during `stage`.** On these XIAOs, individual USB reads took about 20 s, consistent with the [firmware's slow polling path](https://github.com/meshtastic/firmware/blob/567b8ea/src/SerialConsole.cpp#L89-L96). Allow about 3–4 minutes after confirmation at that pace. Each step runs on both USB ports in parallel; the next step waits for both replies. The CLI waits up to 45 s per local admin response, including session setup. `USB OK` means the target boards acknowledged that command. It does **not** confirm persistence. A queue update alone does not count. Keep both boards connected until the command exits, even if the first board restarts automatically. On a timeout or rejection, follow [recovery](#failure-and-recovery) instead of advancing.

| Run separately | Confirmation | What to check before continuing |
|---|---|---|
| `luna inspect` | Read only | Confirm the physical roles, firmware and existing settings. Inspection does not verify that a requested profile is installed. |
| `luna stage` | `STAGE` | Create one private primary with a random 32-byte key for two factory nodes, or reuse the matching key. Set `TRACKER` and `CLIENT_MUTE`. Disable GPS, position sharing, TX, relaying, Bluetooth and MQTT. Do not select a new region. Restart both. |
| `luna arm` | `EU868` | Read back both configurations and the private channel **before** selecting the region. The [first region choice can force TX on](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/AdminModule.cpp#L773-L810). Enable `EU_868` and TX, not GPS. Restart both. |
| `luna test` | `TEST` | Recheck both boards. Exchange six unique non-location messages, alternating directions at least 15 s apart. Each peer must receive its message directly within 25 s. A local ACK does not count. |
| Same invocation, only after 6/6 | `TRACK` | Save the Transmitter as a Receiver favorite. Enable GNSS and precise private position reports **only on the Transmitter**. Restart both. |
| `luna verify` | Read only | Check both configurations, the matching private primary and the unique external favorite. Optionally [generate the hardware card](#offline-hardware-card) in this step. |

The peer check matches the source, broadcast destination, private channel index, application and payload. It requires negative RSSI, an unchanged one-hop limit and no MQTT. Record the reported RSSI and SNR for both directions. Passing `verify` confirms settings, not GPS freshness, operating range or runtime.

## Live observation

Use one [monitor](../tools/monitor.py) at a time. Both modes listen without requesting a position, editing settings or sending test traffic. Run the first on the GPS-enabled Transmitter; run the second **only after `verify`**, with the Transmitter on battery.

```sh
luna watch tracker --seconds 300
luna watch receiver --seconds 600
```

- **Tracker:** counts valid, locked [firmware GPS publications](https://github.com/meshtastic/firmware/blob/567b8ea/src/gps/GPS.cpp#L1059-L1073). Reads only the measurement timestamp, lock state and reported satellite count. If firmware logging is unavailable, the result is inconclusive, not proof of a GPS fault.
- **Receiver:** checks the local profile, private primary and unique external favorite. Counts unique decoded packets with RF metadata from that peer on channel 0, excluding MQTT. Displays radio silence separately from fix age. `from_start_m` is displacement from the first accepted position, not path length. Neither a favorite nor an RF packet proves the sender’s identity.
- **Both:** synchronize the Setup Station clock first. Only strictly increasing measurements dated within the test count as new fixes. Summary age statistics describe fixes **at arrival**, not time spent without updates. The [50 m test](field-test.md#3-prove-live-positions-on-the-setup-station) still requires a person to move the Transmitter and assess the result.

`--json` emits an array for `devices`, a single object for `ports`, `status`, `profiles` and `preview`, or one JSON object per event for `watch`. No files are recorded automatically. Exit codes: `0` success (`watch`: at least two new fixes), `1` access/read failure, `2` invalid arguments or refused operation, `3` inconclusive observation, `130` interrupted.

## Offline hardware card

After restarting both boards, run this **instead of** the final `luna verify`, using the same profile:

```sh
luna verify --setup-html "$HOME/Luna-setup.html"
```

Only a successful verification creates a **new** standalone HTML file. Copy it to the phone and open it locally. **Sprzęt** shows the verification time, each board’s firmware version and role, and the shared region, slot, modem and power. The export excludes coordinates, node IDs, secrets, channel names and raw packets. It never overwrites an existing file.

Generate a new copy after reconfiguration. Only the [hardware card](architecture.md#hardware-and-firmware) reads this snapshot. The file does not install an app, poll live firmware or control the radios.

## Failure and recovery

- **Interrupted initial USB read:** the CLI opens both ports in parallel. On a transient serial connection failure it closes both, waits three seconds and retries the initial snapshots once, before any confirmation. It never retries a write or an RF test.
- **Port busy or missing:** close other serial clients. Exit picocom with `Ctrl+A`, then `Ctrl+X`. After USB re-enumeration, a service can retain an obsolete device binding; recheck the path in a local terminal and refresh the binding before retrying.
- **Unexpected board, firmware, role, incomplete readback or mismatched private pair:** stop. Do not bypass identity or region checks. A firmware change requires a compatibility review. A matching name is not proof of ownership.
- **Interrupted write:** there is no atomic commit across devices. A timeout does not imply rollback. Allow saves to finish, restart both and inspect. Restage a known pair with its last working public profile if necessary. A partially completed first stage can resume only while both nodes remain `UNSET`. Do not merge unrelated devices.
- **Missing peer receipt or favorite:** check antennas, RF metadata and fresh peer information. Repeat from staging if necessary. A favorite is a selection hint, not authentication. Protect the Receiver like the Transmitter: both hold the private channel key, and private payloads do not hide RF metadata.

[← Documentation](../README.md#documentation) · [Next: bench and field checks →](field-test.md#field-checklist)
