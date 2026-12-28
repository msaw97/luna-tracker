# Luna RadioLink Setup Station

**Using Android instead?** Follow [USB setup on the phone](phone-setup.md) for sequential provisioning and maintenance. Never mix tools or sessions mid-pairing.

Use the Linux CLI to provision **two new boards running the same [Luna RadioLink firmware](luna-radiolink.md)**. The `tracker` socket is for the Transmitter (`T`); `receiver` is for the Receiver (`R`). The station does not flash, erase, back up or rekey boards.

**Test scope:** the CLI sequence below was exercised offline with fake serial ports, including failures and refusals. USB rules were checked with synthetic sockets. No physical provisioning, RF or guest passthrough test is implied.

## Without hardware

From the repository root, with the Nix inputs already cached:

```sh
nix develop --offline --command python -B -m unittest discover -s tools
nix develop --offline
luna --help
luna status --offline --json
luna profiles
```

The last three commands run in the development shell. For first-time setup see [Installation](installation.md#nix-environment). Android tools are optional.

## Before USB

1. With power off, fit **both 868 MHz antennas** and check the Transmitter's GNSS assembly. Work on a bench, not on an animal. An already armed board can transmit real reports as soon as it boots.
2. Use a trusted local Linux computer, direct data cables and **Konsole**. Close other serial clients and stop any guest using USB. Do not capture USB traffic, run a serial logger or record a terminal session. Keep crash dumps, unencrypted swap and hibernation off the provisioning host. The initial transfer is plaintext on the two local USB links.
3. [Identify and label the sockets](installation.md#identify-the-sockets) one at a time. `luna devices` lists candidates. `luna setup usb` generates host rules for review; it does not install them or provision boards. Retain the aliases `/dev/luna-tracker` and `/dev/luna-receiver` (or `tracker` and `receiver` inside an administrator-provided `/dev/luna-ports/`). They follow **sockets, not boards**. Recheck after moving a cable or hub.

## Inspect one board on Linux

```sh
luna ports
luna status tracker
luna status receiver
luna status --json
```

`ports` checks both aliases, distinct devices, model and permissions without opening a port. A missing board makes the combined check fail; individual `status` commands work with just that board. Only `ports` and `status` accept diagnostic port overrides, for example `luna status receiver --receiver /dev/ttyACM1` **after** identifying that port. Pairing and live operations use the aliases only.

USB Serial/JTAG `303a:1001` is also used by ROM and unrelated devices. A ready CDC ACM port is not a firmware or role check. The station uses exclusive 115200 baud serial access without driving RTS/DTR for reset. `status` sends read-only `INFO` and checks the Luna RadioLink reply, not the radio path. The station tolerates a `LL1 BOOT` banner before `INFO` or `HELLO` replies only. A restart during a write or live session stops the operation. It reports `N / NEW`, or the socket's assigned role and `STAGED` or `ARMED`. A single response cannot prove that two boards share a key. Even a valid protocol response is not hardware attestation: use only trusted boards.

## Supervised sequence

Use **one command at a time** with both boards connected. Do not move cables during a command. Changes require interactive Konsole with input and output attached to the terminal. Type the exact confirmation at the prompt, not as a command argument. Press Enter to cancel before a write.

| Command | Check before continuing |
|---|---|
| `luna inspect` | Expect **two NEW** boards for a new pair. A matched existing pair needs no staging. |
| `luna stage` | Check the physical roles again, then type `STAGE`. The station generates one fresh 32-byte random key in memory, sends it directly to both boards and checks both staged proofs against it. Expect **STAGED** on both. This does not arm them. |
| `luna verify` | Expect **STAGED** and verified roles and proofs. This read-only check can also be repeated after a restart. |
| `luna arm` | Only if [EU868 operation is authorized and safe](radio-evidence.md), type `EU868`. The station independently verifies the pair, arms the Receiver first, waits for its acknowledgement, arms the Transmitter and verifies both again. **Real transmissions can start now.** |
| `luna verify` | Expect **ARMED**. Recheck after a restart. An already armed matching pair requires no further write. |

Each pair check uses the same fresh, nonzero challenge on both ports. The station compares full HMAC-SHA256 proofs in constant time. No key, proof, nonce, serial number or position is printed or exported. The station keeps no key file; the boards retain their pairing. USB verification is not evidence of radio reception.

### Failure and recovery

- Before any write, a missing or unexpected reply can mean ROM mode, incompatible firmware, a busy port, bad power or a wrong socket. Stop and check the setup. Do not use USB IDs alone to approve a change.
- **After partial, failed or uncertain provisioning, stop.** Do not retry one board, restore an old snapshot, mix pairs or attempt a rekey. Treat either board as potentially armed. Both boards require an explicit external full clean provisioning procedure before starting again from two `NEW` boards with a fresh key. The CLI has no recovery write or override.

## OTA password (optional)

For [OTA updates](ota.md), connect **one ARMED board** to its labeled USB socket. In Konsole run `luna ota-password tracker` or `luna ota-password receiver` once for setup, or again to rotate. After the station checks the role and state, type exactly `OTA`, then enter the password twice at the hidden prompts. Never supply it as an argument, environment variable or file.

Use a **unique random WPA2 SoftAP password per board**, different from the radio pairing key and all other keys. Use 16–63 ASCII letters or digits, not all the same. The password travels over plaintext USB and is **not encrypted on the board**. The station sends no pairing key. Expect `SAVED`; otherwise stop. There is no automatic retry.

The password survives A/B firmware updates. This command does **not** start Wi-Fi. To start the access point, follow the [antenna and power precautions](ota.md#update-from-the-phone), hold the physical **BOOT** button for 3–10 seconds while the board is awake, then release it.

## Live observation

After successful verification, connect only the armed Receiver to the station. The Transmitter needs power and must remain operational. Leave both antennas attached.

```sh
luna watch receiver --seconds 660
```

`watch` checks `R / ARMED`, then opens a fresh `HELLO` session. `READY` confirms only the USB session. The station accepts live position and status reports with strictly increasing positive counters. It displays report type, period, RSSI and SNR, never coordinates, timestamps or counters. For custom settings it also shows GPS interval and SF. `--json` retains `period_s` for presets and adds `gps_ms` and `sf` for custom CFG1 settings. For [CFG2](faster-tracking.md), use `period_ms` instead of `period_s`; `gps_rate_verified` distinguishes the configured fast rate from a currently verified stream. It does not indicate a position fix. A position report is not a guarantee of fix accuracy. No reports in the window gives exit code 3. The default window is 300 seconds; allow longer for eco. No RF request is sent by `watch`.

## Setup Station profiles

`luna profiles` lists the three legacy reporting periods: **active = 1 s**, **walk = 10 s** (default), **eco = 300 s**. All use SF7. GPS sampling is every second for active and walk, every 300 s for eco. Stop `watch` first and leave only the armed Receiver on USB.

- `luna profile get` — type `GET` to query the Transmitter over RF, including custom settings.
- `luna profile set walk` — type `TRACK` to restore the **entire** preset, including GPS and SF. `SET` accepts only `active`, `walk` or `eco` via the CLI.

Only [Android → Map → Settings](architecture.md#tracker-settings) sends custom `CONFIG` or `CONFIG2` requests, after explicit confirmation. Update both boards first; do not downgrade to pre-CFG1 firmware after custom changes.

**QUEUED is not success.** Keep the session open. The Receiver waits for reports and can make up to three attempts, possibly at 300-second intervals. The CLI sends one request and waits up to 21 minutes after queueing. Only a matching `APPLIED` confirms the settings. On `FAILED`, interruption, disconnect or timeout, the result is unconfirmed. Do not automatically retry. Check with a new supervised `get` and observe subsequent reports. Starting another `HELLO` session replaces the previous one.

## Android and AVD handoff

Stop station clients before handing the Receiver to a phone or guest. Use this branch's local APK. `luna emulator start` takes no USB device by default; `luna emulator install` targets the booted `Luna_API_36` guest, not a phone.

For [experimental USB host passthrough](installation.md#isolated-usb-host-image-experimental), prepare the separate USB-host guest and its shell environment first. The stock image lacks USB host support. The station needs serial access **and** permission for the specific raw Receiver USB node. Never grant blanket USB access.

1. With the guest stopped, run `luna emulator start --receiver` in Konsole and confirm `RECEIVER` only for the verified socket. The CLI checks `R / ARMED` and pins passthrough to the bus and physical port, never the USB model alone. Handoff itself can reset the device.
2. After boot, use `luna emulator check` in another shell configured for that guest. This checks USB host support and device visibility, not app permission, firmware or RF. Install the local debug APK with `luna emulator install` and grant Android USB access separately.
