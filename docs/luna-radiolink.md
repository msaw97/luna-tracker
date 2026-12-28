# Luna RadioLink v1 (LL1)

[Architecture](architecture.md) · [Setup Station](pairing.md) · [Radio timing](radio-evidence.md) · [Acceptance](field-test.md)

This branch uses its own direct two-board protocol. It has no mesh, Internet dependency, other radio backends or simulated walk mode. The same application binary boots in either role. Host tests and an ESP32-S3 build are not hardware validation.

**Compatibility:** The ESP-IDF project name `luna-link`, image filename `luna-link.bin` and OTA SSIDs `Luna-Link-T` and `Luna-Link-R` stay fixed. The bundled signed firmware checks the project name during updates and advertises these Wi-Fi networks.

## Build and installation boundary

Use [ESP-IDF v5.5.2](https://docs.espressif.com/projects/esp-idf/en/v5.5.2/esp32s3/get-started/index.html) with the ESP32-S3 tools and its Python environment. The default CLI development shell and `.#link` host test shell do **not** install this cross-toolchain. On NixOS the vendor binaries need a compatible FHS environment or patched loader. For wireless updates, follow [OTA initial setup](ota.md#initial-setup) instead of the default build. To build **without Wi-Fi updates** from an activated ESP-IDF environment at the checkout root and a fresh build directory:

```sh
cd firmware
idf.py build
```

CMake selects `esp32s3`, pins [RadioLib 8.0.0](https://github.com/jgromes/RadioLib/releases/tag/8.0.0) by SHA-256, and builds its native ESP-IDF HAL. First configure requires HTTPS. `sdkconfig.defaults` enables bootloader rollback and 1 kHz FreeRTOS ticks. An existing `build/sdkconfig` overrides new defaults. Use `idf.py -B build/ab build` with a fresh directory if switching from the single-slot build. Building never programs a device. See the [portable host tests](../README.md#quick-start-without-devices).

## A/B firmware layout

**Do not install `luna-link.bin` alone on an existing board.** This [8 MiB layout](../firmware/partitions.csv) is incompatible with both the original radios and the single-slot Luna RadioLink prototype. The start of the first image is unchanged, but slot A now overlaps the former `llstate`. Back up the old system privately and plan recovery before considering a destructive migration. A runtime layout check cannot undo a write.

| Partition | Offset | Size | Purpose |
|---|---:|---:|---|
| `nvs` | `0x9000` | 20 KiB | System settings |
| `otadata` | `0xe000` | 8 KiB | ESP-IDF boot selection and validation state |
| `app0` / `ota_0` | `0x10000` | 3 MiB | Slot A, initial image |
| `app1` / `ota_1` | `0x310000` | 3 MiB | Slot B, initially empty |
| `llstate` | `0x610000` | 512 KiB | Pair key, role, settings, armed state, counters and optional Wi-Fi password shared by both slots |
| `storage` | `0x690000` | 1408 KiB | Reserved, not formatted or mounted |
| Unallocated | `0x7f0000` | 64 KiB | End of flash |

**First installation** requires a clean board and the matching bootloader, partition table, blank `ota_data_initial.bin` and app from the same build. The generated `flash_args` includes all four, but does not clear unrelated old data. It is **not** an update recipe: overwriting `otadata` resets the slot selection. There is no factory fallback image. The first boot starts A as valid; there is no previous version to recover yet.

For the first install via Android, see [USB setup](phone-setup.md) and the [factory package](factory-package.md). Do not use this destructive path for normal updates.

**Subsequent updates:** [Signed USB updates](usb-update.md) require an armed, owner-keyed board, `LL1 VERSION` support, `LL1 UPDATE` and a short BOOT press after `WAIT`. No Wi-Fi is required. [Wi-Fi OTA](ota.md) requires an owner-keyed build, an armed role, a dedicated password and physical BOOT activation. The board authenticates the signed package, writes only the inactive slot, verifies it and selects it through [ESP-IDF OTA](https://docs.espressif.com/projects/esp-idf/en/v5.5.2/esp32s3/api-reference/system/ota.html). A direct overwrite of the running image does not provide rollback. Both versions must understand the same persistent state. Never copy a provisioned image, restore old counters or erase `llstate` during an update.

**Trial boot:** the bootloader changes `NEW` to `PENDING_VERIFY`. [Startup checks](../firmware/main/ota.cpp) verify the layout before opening `llstate`. Confirmation requires the USB driver and persistent state to initialize, plus role-specific startup when armed (radio, Receiver listening or Transmitter GNSS UART). No connected phone, satellite fix or radio peer is required. Only after confirmation does normal processing begin, including transmission and deep sleep. A failed trial requests rollback; a reset before confirmation also lets the bootloader reject the trial. A working previous slot is required. If state is unknown or rollback fails, the app stops without erasing keys or counters. A later fault in an already valid image does not trigger automatic rollback.

## Board connections

| Connection | ESP32-S3 GPIO |
|---|---|
| Wio-SX1262 SCK / MISO / MOSI | 7 / 8 / 9 |
| NSS / DIO1 / RESET / BUSY | 41 / 39 / 42 / 40 |
| RX enable | 38; also DIO2 RF switch and DIO3 TCXO at 1.8 V |
| L76K TX → UART1 RX | 44, 9600 or 115200 8N1 |
| UART1 TX → L76K RX | 43, volatile PCAS configuration; verify D6 wiring |
| L76K wake | 1, high while awake |
| USB | Built-in USB Serial/JTAG CDC ACM (`303a:1001`) |
| BOOT button | 0, active low; release after a 3–10 s hold while awake for OTA |

Use the L76K revision with reset on D2, **not D10** (SPI conflict). Fit 868 MHz antennas before powering either board. `NEW` and `STAGED` do not start the radio. Once `ARMED`, the role, RF enable and settings survive a reset. Booting an armed Transmitter can send real positions.

## Settings and persistence

[CFG1 settings](../firmware/main/settings.hpp) use these ordered lists. The longer interval must be an integer multiple of the shorter, and reports must fit the [8% airtime budget](radio-evidence.md#airtime-budget). For shorter intervals use only the explicit [CFG2 extension table](faster-tracking.md#settings).

- GPS interval G (`gpsMs`): `1000, 5000, 10000, 30000, 60000, 300000` ms.
- LoRa period T (`seconds`): `1, 2, 3, 5, 10, 15, 30, 60, 120, 300` s.
- Spreading factor (`sf`): `7, 8, 9, 10`.

The RF settings byte is `0` for GET and PROBE only. IDs `1, 2, 3` retain the presets `active` (`1000:1:7`), `walk` (`1000:10:7`, default) and `eco` (`300000:300:7`). For custom settings the decimal ID is `4 + (g * 10 + r) * 4 + (sf - 7)`, with zero-based GPS and radio list indices `g` and `r`. Reject unused IDs, invalid combinations and duplicate encodings of presets.

[Setup](../firmware/main/main.cpp) initializes the required legacy NVS `profile` key (1–3) to `2` (walk); later changes leave it untouched. The optional `settings1` value (u64) stores `(candidateId << 8) | currentId` in one commit. A nonzero candidate is valid only on the Receiver and must use a different SF. Only an **absent** `settings1` falls back to `profile`; invalid state stops startup.

IDs 244–255 are CFG2. Only `settings2` can contain them. It has the same packing, requires at least one extended ID and overrides, but does not replace, the validated legacy record. To retire it, commit the complete CFG1 record first, then erase and check the override. Power loss before the erase leaves the prior override authoritative. **Return to `walk` and check subsequent reports before going back to CFG1**: the older slot cannot retune to SF5/6, decode extended reports or recover a GNSS module left at 115200.

**Update both boards before using CFG1. Do not downgrade to pre-CFG1 firmware after custom changes:** it would read the old profile, not the current settings or recovery candidate. The new NVS and OTA paths are not field-tested.

## Radio wire format

All datagrams are exactly 40 bytes. Multi-byte integers are big-endian. The [codec](../firmware/main/link.cpp) uses mbedTLS AES-256-GCM. It never sends C++ structs. The 9-byte clear header is authenticated as additional data. The type and timing are observable; the content is encrypted.

| Offset | Bytes | Contents |
|---|---:|---|
| 0 | 1 | Version in high nibble, type in low nibble |
| 1 | 8 | Sender counter, 1 through 2⁶³−1 |
| 9 | 15 | Encrypted body below |
| 24 | 16 | Full GCM tag |

The first plaintext byte is the [settings ID](#settings-and-persistence). Types below are hexadecimal.

| Type | Sender | Body after settings ID |
|---|---|---|
| `11` POSITION | T | signed latitude E7 and longitude E7 (4 bytes each), Unix seconds (4), millisecond remainder (2) |
| `12` STATUS | T | 14 zero bytes, no new fix |
| `13` GET / `14` SET | R | counter of the report opening this window (8), six zeros |
| `15` APPLIED / `16` ERROR | T | command counter (8), six zeros; ID represents current state |
| `17` PROBE | R | report counter (8), six zeros; no settings write |
| `18` PEER | T | PROBE counter (8), six zeros; supports CFG2 |
| `19` CONFIGURING | T | 14 zero bytes, old profile while verifying, no new command slot |
| `1A` UNVERIFIED | T | 14 zero bytes, CFG2 profile without recently verified cadence |

The radio key is HMAC-SHA256 of the ASCII label `Luna Link v1 radio` under the random 32-byte pair key. This label is a stable protocol literal, not a display name.

IV = ASCII `LL1T` or `LL1R` followed by the sender counter (8 bytes). Each sender reserves blocks of 256 counters durably **before use**. A reboot skips unused values. The receiving peer persists each accepted high-water mark before exposing any effect. Counter gaps are valid; replays are not. Flash wear at high report rates needs endurance testing. Neither uplink fixes nor status reports require an ACK. A disconnected Receiver can resume with a newer frame without joining a network.

### Commands and SF recovery

The [Transmitter](../firmware/main/node.cpp) listens briefly after each successful report. The Receiver targets 100 ms after receiving that report and skips the opportunity if it cannot start before 200 ms at SF7–10. At SF6 the slot is 80–175 ms and at SF5 it is 45–90 ms. The slot starts at the DIO1 receive edge; service latency, flash time and SPI preparation count against it. Check again before launching TX, leaving a 2 ms margin. Each of up to three attempts needs a fresh report and counter. Both ends observe [SF-specific holdoffs and windows](radio-evidence.md#airtime-budget). The Transmitter checks the reference, commits changed settings and reads them back before acknowledging. Repeating the same SET avoids another settings write.

1. Before sending an SF change, the Receiver saves both current and candidate IDs. The command and acknowledgement use the **old SF**.
2. After committing, the Transmitter attempts the ACK and then switches even if transmission fails. On a matching APPLIED the Receiver saves the new ID, clears the candidate and retunes.
3. On a matching ERROR reporting the unchanged settings, give the old SF one full dwell for a normal report to resolve the candidate. Otherwise, without confirmation the Receiver starts alternating after the command holdoff plus 900 ms. Add 15 s for verification if either settings ID is CFG2. CONFIGURING does not resolve a handover. It listens on each SF for that setting’s **T + 6 s**. A reset resumes with the current SF first. An authenticated report matching the listening SF resolves the candidate even without USB, but does **not** acknowledge the command. Ordinary loss of coverage never starts a scan.

### Sampling and power

At report time a due sample uses only the latest valid [RMC](../firmware/main/gnss.cpp), received within 2500 ms and newer than the last reported fix. Otherwise the Transmitter sends STATUS. Faster samples are not buffered; slower samples align with reports. G ≥ 1 s controls scheduling with a nominal 1 Hz stream. G = 0.2 or 0.5 s also controls the [measured L76K stream](faster-tracking.md#gnss). Without a matching stream, a CFG2 profile reports UNVERIFIED, not a position. A valid cadence of void sentences can still yield STATUS.

**Transmitter power policy (source, not the bundled 0.1.0 image).** The three settings are inputs, not values the firmware adjusts. No motion detection, extra reports or change to SF, RF power or command windows. See [policy](../firmware/main/power.hpp), [scheduler](../firmware/main/node.cpp) and [bench checks](field-test.md#settings-bench-checks).

- **G ≤ 10 s:** keep GNSS running. No assumption that a 5 or 10 s cycle amortizes reacquisition. **G ≥ 30 s:** on a cold boot wait for a fresh fix up to the smaller of G and 45 s if T is at least that long. With shorter T, keep scheduled status reports and normal command windows; try for the first position through the first report at or after this budget. Once running, never delay a report to wait for a fix.
- **GNSS standby:** start with a 20 s lead. After waking, time the first fresh valid RMC and require a fresh fix at the scheduled sample too. Use the maximum of the last four successful leads (measured time + 2 s, clamped to 5–60 s). A miss immediately doubles the lead to at least 45 s, at most 60 s. Only enter standby if this leaves more than 5 s off; otherwise stay awake. After four good continuous samples retry with the conservative 20 s lead. Discard learning when changing settings. GPIO1 requests standby, not a physical power cut.
- **CPU and radio:** T uses dynamic frequency scaling (80 MHz to the configured maximum) and a FreeRTOS queue set for UART, DIO1 and maintenance button events. Timeouts bound UART/USB polling and stop at scheduler deadlines. Only allow tickless Light Sleep during an idle wait of at least 20 ms with GNSS and radio asleep, no held maintenance button and no detected USB host for at least 1 s. The UART uses the crystal clock. The SX1262 sleeps between exchanges; the task can drain GNSS while waiting for TX_DONE. R stays in continuous receive outside commands, without T's CPU sleep policy.
- **Timer deep sleep:** only for equal intervals of 60 or 300 s, at any supported SF, once GNSS is in standby and more than 30 s of sleep remain after allowing for the learned lead and 2 s for reboot. Never during verification, a pending reply, an open command window, USB service or a maintenance gesture. Only a bounded timing hint and its settings ID survive in RTC memory. The regular boot path still validates the image, reloads NVS and enforces the full startup holdoff and a new durable counter reservation. Budget for those extra NVS writes. RTC drift, actual boot latency, reacquisition, current and wake behavior need physical measurements. A host plugged in during deep sleep must wait for wake; USB attached during Light Sleep may require reconnection.

### Latest-position priority

- **Transmitter:** if reserving counters takes time, poll GNSS again before selecting the report. An incomplete UART drain invalidates the fix and cadence immediately. Missed intervals do not build a queue; there is no position retransmission or catch-up burst.
- **Receiver:** [boosted gain](radio-evidence.md#rx-boosted-gain) applies only to R. Authenticate and persist every accepted counter, even when USB is busy. After rearming RX and servicing command deadlines, offer telemetry only to an idle USB driver, without waiting. Keep at most one unsent position and the latest subsequent status. A newer measurement supersedes both. A non-advancing measurement while a newer one is pending counts only as status. Send the position first, never decreasing USB counters.
- **Backpressure:** unsent reports expire at `min(2 × T, 2500 ms)` from radio reception. Session replacement and settings confirmation discard superseded data. Control replies are separate. A line already handed to USB cannot be recalled. Missing telemetry is possible even with excellent RF reception.
- **Android:** the reader processes every received line. If the main thread falls behind, the map and notification receive the newest cumulative snapshot instead of replaying intermediate updates. The opt-in history still receives every fix accepted by Android, not reports lost before delivery. Status cannot reset the [age of a fix](architecture.md#contact-and-fix-age).

## Local USB interface

ASCII, one space between tokens, LF terminated, at most 127 bytes including LF. Use 115200 baud without modem-line resets. A nonce `n` is 16 lowercase hex digits, nonzero. No spontaneous position export before HELLO. An unrecognized command returns `LL1 ERROR`; a restart may emit `LL1 BOOT`. Do not log streams. Raw USB access is trusted; a nonce binds the session, **not** the physical identity of the attached device.

- `LL1 INFO n` → `LL1 INFO n role state proof`. Role `N/T/R`, state `NEW/STAGED/ARMED`. Proof is `-` for NEW, otherwise lowercase HMAC-SHA256 under the pair key over the ASCII nonce. Compare the same fresh challenge on both boards. Only the provisioning tool (Android or Setup Station) and the two radios handle the fresh key.
- `LL1 STAGE n role keyhex` → `LL1 STAGED n`. Only on NEW after INFO, role T or R. `LL1 ARM n` → `LL1 ARMED n` after fresh verification. Use [supervised commissioning](pairing.md), not a terminal history or command-line key.
- `LL1 WIFI n password` → `LL1 SAVED n`. Only on an ARMED, OTA-enabled board after a fresh INFO on that port. Use [Android USB setup](phone-setup.md) or the [hidden Setup Station prompts](pairing.md#ota-password-optional). This sets the password but does not enable the access point.
- [USB maintenance](usb-update.md): `LL1 VERSION n` reports role, state, build and owner-key support without changing the radio configuration. `UPDATE` requires physical consent and a signed, newer package. The [Android pairing wizard](phone-pairing.md) uses the same INFO, STAGE, ARM and WIFI commands as the station.
- `LL1 HELLO n` → `LL1 READY n` only on an armed Receiver. Replaces the previous USB session and clears its request. CFG1 Receivers immediately add `LL1 CAPS n CFG1`; CFG2 adds a separate `LL1 CAPS n CFG2` next. Neither proves Transmitter support.
- `LL1 PROBE n` → `LL1 QUEUED n` then `LL1 PEER n CFG2` only on a matched authenticated radio PEER response, otherwise `LL1 FAILED n`. The permission is session-local and resets on the next HELLO, INFO or probe. No automatic probe.
- Live events: `LL1 P n settings counter unix_ms lat_e7 lon_e7 rssi snr10` or `LL1 S n settings counter rssi snr10`. Numbers are decimal, RSSI in dBm, SNR in tenths of dB. The Receiver authenticates the radio packet. Android also checks freshness against its session and clock.
- Setup Station: `LL1 GET n` queries any settings; `LL1 SET n period` accepts only `1`, `10` or `300` and restores the **whole** corresponding preset.
- Android: `LL1 CONFIG n gpsMs:seconds:sf` (positive decimal integers, no leading zeros) maps to RF SET. Android requires `READY`, `CFG1`, reported settings, a valid change and [explicit confirmation](architecture.md#tracker-settings).
- For CFG2 settings only: `LL1 CONFIG2 n gpsMs:radioMs:sf`, with the same decimal rules, after a successful PROBE. The original CONFIG format rejects all CFG2 settings and vice versa. A return to a CFG1 profile still uses CONFIG or a preset SET.
- One settings request at a time: `LL1 QUEUED n` then `LL1 APPLIED n settings` or `LL1 FAILED n`. Reports can interleave. The Receiver expires the request after 930 s.

In **P, S and APPLIED**, `settings` is one token: `1`, `10` or `300` for the three presets (not RF IDs), `gpsMs:seconds:sf` for other CFG1 settings (e.g. `30000:10:10`), or `MgpsMs:radioMs:sf` for CFG2 (e.g. `M200:800:7`). Only **S** may instead carry `U` in place of `M`, indicating unverified GPS cadence or reconfiguration. A provisional S is never an acknowledgement. Android requires `QUEUED` within 5 s and a matching `APPLIED` within 930 s of sending. Failure or timeout means **unknown outcome**. After a timeout, reconnect for a fresh session and check the next report before retrying.

## Trust and limits

Use trusted USB cables, ports, phones and a trusted Setup Station. The initial transfer is local plaintext USB; this prototype does not enable flash encryption or secure boot. Physical access can expose keys. There is no remote key recovery. Never restore an old NVS snapshot under a live pair key. A failed or partial provisioning requires supervised recovery with fresh keys. The GNSS input itself and the time on the phone are trusted. A valid packet does not prove location accuracy or rule out delayed delivery. Test on a bench and then with a person before relying on this outdoors.
