# Setup Station guide

[← Documentation](../README.md#documentation) · [Profiles](#setup-station-profiles) · [Pairing steps](#supervised-sequence) · [Hardware card](#offline-hardware-card) · [Recovery](#failure-and-recovery)

Use the Setup Station to inspect one board or pair two boards over USB. [The pairing tool](../tools/pair.py) uses Meshtastic Python 2.7.11 and has been tested with simulated peers, **not yet on a physical pair**. It does not flash firmware, perform a factory reset, create a backup or require a phone.

## Before USB

1. With power off, fit both 868 MHz antennas and check the board connectors against the [Seeed assembly guide](https://wiki.seeedstudio.com/xiao_esp32s3_&_wio_SX1262_kit_for_meshtastic/). Check the Transmitter’s GNSS assembly. Separate the radios by several metres. Never commission the kit on a dog.
2. Use a local terminal on the Setup Station. Close other serial clients. Identify the Transmitter and Receiver by connecting one at a time. A socket-based alias follows the **USB socket**, not the board. Recheck paths after every reboot.
3. For pairing, use two `SEEED_XIAO_S3` boards running Meshtastic `2.7.15.567b8ea`. Start with factory `CLIENT` roles, one factory primary, no other active channels, region `UNSET`, no fixed position, no admin delegation and no power saving. An existing matched Luna pair can also be reconfigured.
4. Secure backups separately before writing. Keep raw exports, debug logs, device IDs, channel keys and coordinates out of Git, the Nix store, shell history and screenshots. Never print a channel QR on either device.

Run the [offline checks](../README.md#run-the-tools-without-hardware) first. For the commands below, open a shell in the repository root:

```sh
nix develop path:.
```

## Inspect one board on Linux

[probe.py](../tools/probe.py) reads a local Meshtastic USB snapshot. It does not change settings or send a mesh test message. Use a running Meshtastic device, not a bootloader.

```sh
python tools/probe.py --port /dev/luna-tracker
```

The default is `/dev/luna-tracker`. If that alias is not configured, substitute a verified device path such as `/dev/ttyACM0`. The output omits coordinates, device identifiers, channel names and keys.

| Field | Interpretation |
|---|---|
| `position.internal_position_candidate` | An internal, non-fixed position is present. It may be cached. |
| `position.reported_age_s` | Based on the position timestamp if available, otherwise the reported time. The fallback need not be the GPS measurement time. |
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
python tools/pair.py preview --profile walk
```

`preview` is the default and the only phase that runs without USB. A local JSON file can replace the profile name. Use the exact public fields and limits in [presets.py](../tools/presets.py), never a radio export. The CLI rejects extra fields, duplicate keys and invalid values before opening either port.

## Supervised sequence

Read the [pairing diagram](architecture.md#2-at-home-pairing-on-the-setup-station) first. Set both variables to **verified, distinct ports**. `/dev/luna-receiver` is an example, not an installed alias. The helper below runs one phase at a time; the last line only inspects the devices.

```sh
TX_PORT=/dev/luna-tracker
RX_PORT=/dev/luna-receiver
PROFILE=walk
luna() {
  python tools/pair.py --tracker "$TX_PORT" --receiver "$RX_PORT" --profile "$PROFILE" "$@"
}
luna inspect
```

**Do not automate the sequence.** After a write, let both boards finish saving, restart both, verify the USB paths and start a fresh invocation. Disconnecting USB may not restart a battery-powered Transmitter. Confirm operation in Poland, antenna gain and applicable power and [airtime limits](radio-evidence.md#airtime-budget) before enabling transmission.

| Run separately | Confirmation | What to check before continuing |
|---|---|---|
| `luna inspect` | Read only | Confirm the physical roles, firmware and existing settings. Inspection does not verify that a requested profile is installed. |
| `luna stage` | `STAGE` | Create one private primary with a random 32-byte key for two factory nodes, or reuse the matching key. Set `TRACKER` and `CLIENT_MUTE`. Disable GPS, position sharing, TX, relaying, Bluetooth and MQTT. Do not select a new region. Restart both. |
| `luna arm` | `EU868` | Read back both configurations and the private channel **before** selecting the region. The [first region choice can force TX on](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/AdminModule.cpp#L773-L810). Enable `EU_868` and TX, not GPS. Restart both. |
| `luna test` | `TEST` | Recheck both boards. Exchange six unique non-location messages, alternating directions at least 15 s apart. Each peer must receive its message directly within 25 s. A local ACK does not count. |
| Same invocation, only after 6/6 | `TRACK` | Save the Transmitter as a Receiver favorite. Enable GNSS and precise private position reports **only on the Transmitter**. Restart both. |
| `luna verify` | Read only | Check both configurations, the matching private primary and the unique external favorite. Optionally [generate the hardware card](#offline-hardware-card) in this step. |

The peer check matches the source, broadcast destination, private channel index, application and payload. It requires negative RSSI, an unchanged one-hop limit and no MQTT. Record the reported RSSI and SNR for both directions. Passing `verify` confirms settings, not GPS freshness, operating range or runtime.

## Offline hardware card

After restarting both boards, run this **instead of** the final `luna verify`, using the helper and profile above:

```sh
luna verify --setup-html "$HOME/Luna-setup.html"
```

Only a successful verification creates a **new** standalone HTML file. Copy it to the phone and open it locally. **Sprzęt** shows the verification time, each board’s firmware version and role, and the shared region, slot, modem and power. The export excludes coordinates, node IDs, secrets, channel names and raw packets. It never overwrites an existing file.

Generate a new copy after reconfiguration. Only the [hardware card](architecture.md#hardware-and-firmware) reads this snapshot. The file does not install an app, poll live firmware or control the radios.

## Failure and recovery

- **Port busy or missing:** close other serial clients. Exit picocom with `Ctrl+A`, then `Ctrl+X`. After USB re-enumeration, a service can retain an obsolete device binding; recheck the path in a local terminal and refresh the binding before retrying.
- **Unexpected board, firmware, role, incomplete readback or mismatched private pair:** stop. Do not bypass identity or region checks. A firmware change requires a compatibility review. A matching name is not proof of ownership.
- **Interrupted write:** there is no atomic commit across devices. A timeout does not imply rollback. Allow saves to finish, restart both and inspect. Restage a known pair with its last working public profile if necessary. A partially completed first stage can resume only while both nodes remain `UNSET`. Do not merge unrelated devices.
- **Missing peer receipt or favorite:** check antennas, RF metadata and fresh peer information. Repeat from staging if necessary. A favorite is a selection hint, not authentication. Protect the Receiver like the Transmitter: both hold the private channel key, and private payloads do not hide RF metadata.

[← Documentation](../README.md#documentation) · [Next: bench and field checks →](field-test.md#field-checklist)
