# Luna RadioLink v1 (LL1)

[Documentation](../README.md#documentation) · [Architecture](architecture.md) · [USB reference](usb-protocol.md) · [Radio timing](radio-evidence.md) · [Bench checks](field-test.md)

[Build](#build-and-installation-boundary) · [Flash layout](#ab-firmware-layout) · [Pinout](#board-connections) · [Settings](#settings-and-persistence) · [Frames](#radio-wire-format) · [SF recovery](#commands-and-sf-recovery) · [Power](#sampling-and-power)

One application binary serves two roles: **T**, the battery-powered Transmitter, and **R**, the USB-powered Receiver. They communicate directly. There is no mesh, online service or simulated walk mode. This reference describes source code, not a field-validated release.

## Build and installation boundary

| Goal | Required environment or guide |
|---|---|
| Run tests without hardware | [Host tests](../README.md#quick-start-without-devices). Neither Nix shell installs the ESP cross-toolchain. |
| Build with signed USB and Wi-Fi updates | [Owner key and initial setup](ota.md#initial-setup). Decide **before** building the first image. |
| Build with **both update paths disabled** | Use the default build below. |

Activate [ESP-IDF v5.5.2](https://docs.espressif.com/projects/esp-idf/en/v5.5.2/esp32s3/get-started/index.html), its ESP32-S3 tools and Python environment. On NixOS the vendor binaries need a compatible FHS environment or patched loader. From the repository root with a fresh build directory:

```sh
cd firmware
idf.py build
```

CMake selects `esp32s3` and pins [RadioLib 8.0.0](https://github.com/jgromes/RadioLib/releases/tag/8.0.0) by SHA-256, using its native ESP-IDF HAL. First configure requires HTTPS. `sdkconfig.defaults` enables bootloader rollback and 1 kHz FreeRTOS ticks. An existing `build/sdkconfig` overrides new defaults. When switching from the single-slot build, use a fresh directory, e.g. `idf.py -B build/ab build`. Building never programs a device.

**Compatibility literals:** keep `luna-link` as the ESP-IDF project name, `luna-link.bin` as the filename and `Luna-Link-T` / `Luna-Link-R` as OTA SSIDs. Installed firmware checks the project name during updates.

## A/B firmware layout

> **Never install `luna-link.bin` alone on an existing board.** This [8 MiB layout](../firmware/partitions.csv) is incompatible with the original radios and the single-slot Luna RadioLink prototype. Slot A starts at the same address but overlaps the previous `llstate`. A runtime check cannot undo a write. Back up the old system privately and plan recovery before destructive migration.

| Partition | Offset | Size | Purpose |
|---|---:|---:|---|
| `nvs` | `0x9000` | 20 KiB | System settings |
| `otadata` | `0xe000` | 8 KiB | Boot selection and validation state |
| `app0` / `ota_0` | `0x10000` | 3 MiB | Slot A, initial image |
| `app1` / `ota_1` | `0x310000` | 3 MiB | Slot B, initially empty |
| `llstate` | `0x610000` | 512 KiB | Shared pair key, role, settings, armed state, counters and optional Wi-Fi password |
| `storage` | `0x690000` | 1408 KiB | Reserved, not formatted or mounted |
| Unallocated | `0x7f0000` | 64 KiB | End of flash |

### First installation versus update

- **First installation:** on a clean board use the matching bootloader, partition table, blank `ota_data_initial.bin` and application from one build. Generated `flash_args` includes all four, but does not erase unrelated data. Use [Android USB setup](phone-setup.md) and a [trusted factory package](factory-package.md). A starts valid; there is no previous image or factory fallback.
- **Working pair:** use [signed USB](usb-update.md) or [Wi-Fi OTA](ota.md) on an armed, owner-keyed board. Both paths authenticate the package, write the inactive slot, verify it and select it through [ESP-IDF OTA](https://docs.espressif.com/projects/esp-idf/en/v5.5.2/esp32s3/api-reference/system/ota.html). Overwriting `otadata` resets slot selection. Overwriting the running image removes rollback protection.

### Trial boot

```mermaid
flowchart TD
    A["Verified update in inactive slot"] --> B["Bootloader: NEW to PENDING_VERIFY"]
    B --> C{"Startup checks pass?"}
    C -->|Yes| D["Confirm before tracking or sleeping"]
    C -->|Failure or reset| E{"Previous valid slot?"}
    E -->|Yes| F["Roll back if possible"]
    E -->|No| G["Stop without erasing state"]
```

[Startup checks](../firmware/main/ota.cpp) validate the layout before opening `llstate`, initialize the USB driver and load state. An armed board must also start its radio and either Receiver listening or Transmitter GNSS UART. No phone, satellite fix or radio peer is required. Unknown state or failed rollback stops normal operation. A later fault in a confirmed image does not trigger automatic rollback.

Both versions must understand shared state. **Never copy a provisioned image, restore old counters or erase `llstate` during an update.**

## Board connections

Fit an 868 MHz antenna to **each board before applying power**. Use the L76K revision with reset on D2, **not D10** (SPI conflict). `NEW` and `STAGED` keep the radio off. `ARMED` persists through reset: powering T can transmit real positions.

| Connection | ESP32-S3 GPIO or interface |
|---|---|
| Wio-SX1262 SCK / MISO / MOSI | 7 / 8 / 9 |
| NSS / DIO1 / RESET / BUSY | 41 / 39 / 42 / 40 |
| RX enable | 38; also DIO2 RF switch and DIO3 TCXO at 1.8 V |
| L76K TX → UART1 RX | 44 (D7), 9600 or 115200 8N1 |
| UART1 TX → L76K RX | 43 (D6), volatile PCAS configuration |
| L76K wake | 1, high while awake |
| USB | Built-in USB Serial/JTAG CDC ACM (`303a:1001`) |
| BOOT | 0, active low. Use [maintenance gestures](ota.md#update-from-the-phone) only while awake. |

## Settings and persistence

Android has **three sliders**. The [firmware settings table](../firmware/main/settings.hpp) encodes each valid combination as one RF byte. The longer interval must be an integer multiple of the shorter. Reports must fit the [8% airtime budget and TX holdoff](radio-evidence.md#airtime-budget).

| CFG1 input | Ordered values |
|---|---|
| GPS interval G, ms | `1000, 5000, 10000, 30000, 60000, 300000` |
| LoRa period T, s | `1, 2, 3, 5, 10, 15, 30, 60, 120, 300` |
| Spreading factor SF | `7, 8, 9, 10` |

### RF IDs

| ID | Encoding |
|---|---|
| `0` | GET and PROBE only |
| `1`, `2`, `3` | CLI presets `active` (`1000:1:7`), `walk` (`1000:10:7`, default), `eco` (`300000:300:7`) |
| `4–243` | CFG1 index `4 + (g * 10 + r) * 4 + (sf - 7)`. GPS and radio indices `g` and `r` start at zero. Reject unused IDs, invalid combinations and preset aliases. |
| `244–255` | Only the explicit [CFG2 extension table](faster-tracking.md#settings) |

### NVS records

[Startup](../firmware/main/main.cpp) validates the legacy state even if an override exists. Invalid state stops startup. Both settings records pack `(candidateId << 8) | currentId` in a single u64 commit. A nonzero candidate is valid only on R and must use a different SF.

| Key | Rule |
|---|---|
| `profile` | Required legacy value 1–3. Setup writes `2`; later changes leave it untouched. |
| `settings1` | CFG1 only. Fall back to `profile` only if this record is absent. |
| `settings2` | Overrides the validated CFG1 record. At least one ID must be CFG2. Commit the complete CFG1 record **before** erasing and checking this override. If power fails before the erase, the override still wins. |
| `restore1` | Optional marker for [GNSS restoration](faster-tracking.md#gnss) after an interrupted rate change. |

**Update both boards before using custom settings.** Never downgrade to pre-CFG1 after custom changes: the older slot would read the stale `profile` key. Before returning from CFG2 to CFG1 firmware, [restore 1 s / 10 s / SF7 and verify both boards](faster-tracking.md#radio-and-recovery).

## Radio wire format

All datagrams are exactly **40 bytes**. Integers are big-endian. The [codec](../firmware/main/link.cpp) uses mbedTLS AES-256-GCM, not serialized C++ structs. The clear header is authenticated as additional data. The type and timing remain observable.

| Offset | Bytes | Contents |
|---|---:|---|
| 0 | 1 | Version in high nibble, type in low nibble |
| 1 | 8 | Sender counter, 1 through 2⁶³−1 |
| 9 | 15 | Encrypted body: settings ID followed by 14 bytes below |
| 24 | 16 | Full GCM tag |

| Type (hex) | Sender | Body after settings ID |
|---|---|---|
| `11` POSITION | T | Signed latitude E7 and longitude E7 (4 bytes each), Unix seconds (4), millisecond remainder (2) |
| `12` STATUS | T | 14 zero bytes, no new fix |
| `13` GET / `14` SET | R | Counter of report opening the window (8), six zeros |
| `15` APPLIED / `16` ERROR | T | Command counter (8), six zeros; ID represents current state |
| `17` PROBE | R | Report counter (8), six zeros; no settings write |
| `18` PEER | T | PROBE counter (8), six zeros; supports CFG2 |
| `19` CONFIGURING | T | 14 zero bytes, old settings during verification, no new command slot |
| `1A` UNVERIFIED | T | 14 zero bytes, CFG2 without recently verified cadence |

### Authentication and replay protection

- Radio key: HMAC-SHA256 of the fixed ASCII label `Luna Link v1 radio` under the random 32-byte pair key. The label is a protocol literal, not a display name.
- IV: ASCII `LL1T` or `LL1R` followed by the sender counter (8 bytes). Each sender reserves blocks of 256 counters durably **before use**. Reboot skips unused values.
- The peer persists each accepted high-water mark before exposing any effect. Gaps are valid; replays are not. Flash wear at high report rates needs testing. Neither position nor status requires an ACK. A disconnected R can resume with a newer frame.

### Commands and SF recovery

The [Transmitter](../firmware/main/node.cpp) listens briefly after a successful report. Each of up to three attempts requires a fresh eligible report and counter. The slot starts at R’s DIO1 receive edge. Service time, NVS writes and SPI staging all consume the slot. Recheck before TX launch with a 2 ms margin. Skip missed slots; never extend them.

| SF | Target start after receipt | Exclusive deadline |
|---|---:|---:|
| 5 | 45 ms | 90 ms |
| 6 | 80 ms | 175 ms |
| 7–10 | 100 ms | 200 ms |

```mermaid
sequenceDiagram
    participant R as Receiver
    participant T as Transmitter
    T->>R: Report on old SF
    R->>R: Save current and candidate IDs
    R->>T: SET on old SF
    T->>T: Check reference, commit and read back
    T-->>R: Attempt APPLIED on old SF
    T->>T: Switch even if ACK transmission fails
    alt Matching APPLIED received
        R->>R: Save new ID, clear candidate and retune
    else ACK missing
        R->>R: Alternate only while handover is unresolved
    end
```

- **Repeated SET:** unchanged settings need no further settings write. Both ends still respect the [SF-specific holdoff](radio-evidence.md#airtime-budget).
- **Matched ERROR with unchanged settings:** allow a full dwell on the old SF for confirmation by a normal report.
- **Missing confirmation:** after the command holdoff plus 900 ms, alternate SFs. Add 15 s for verification if either settings ID is CFG2. Dwell on each SF for its own report period plus 6 s. A restart tries the current SF first.
- **Resolution:** a matching authenticated report other than CONFIGURING resolves the candidate even without USB. It does **not** acknowledge a command. Ordinary loss of coverage never starts a scan.

### Sampling and power

A due sample uses only the latest valid [RMC](../firmware/main/gnss.cpp), at most 2500 ms old and newer than the last reported fix. Otherwise T sends STATUS. Faster samples are not buffered; slower ones align with reports. A verified void stream can yield STATUS, never a position. CFG2 without matching cadence sends UNVERIFIED.

See [Transmitter power management](tracker-power.md) for cold start, adaptive wake lead, light sleep and timer sleep. [Fast GNSS](faster-tracking.md#gnss) changes the physical output rate; ordinary sampling intervals do not.

### Latest-position priority

| Stage | Behavior under load |
|---|---|
| T | Recheck GNSS after a slow counter reservation. An incomplete UART drain invalidates the fix and cadence. No catch-up bursts or position retransmission. |
| R | [Continuous RX](../firmware/main/radio_rx.hpp) with [boosted gain](radio-evidence.md#rx-boosted-gain). Do not restart RX after a successful read: that could clear a second interrupt during a flash write. Process at most two frames per pass. Missing timing evidence after a bounded wait causes a discard and RX restart. |
| USB | Offer telemetry to an idle driver after servicing command deadlines. Retain one pending position and the latest subsequent status. A newer measurement supersedes both. A non-advancing measurement while a newer one is pending counts only as status. Send position first, with increasing counters. |
| Android | Process every delivered line. If the UI stalls, show the newest cumulative snapshot. Opt-in history receives every accepted fix, not reports lost upstream. Status never refreshes [fix age](architecture.md#contact-and-fix-age). |

Unsent reports expire `min(2 × T, 2500 ms)` after reception. Session replacement and settings confirmation discard superseded data. Good RF reception does not guarantee delivery to Android.

## Local USB interface

The [LL1 USB reference](usb-protocol.md) covers framing, [HELLO and capabilities](usb-protocol.md#tracking-session), [position and status tokens](usb-protocol.md#live-reports), [settings acknowledgements](usb-protocol.md#changing-settings), [bench counters](usb-protocol.md#bench-diagnostics) and [commissioning](usb-protocol.md#setup-and-maintenance). A USB nonce binds a session, not a physical device.

## Trust and limits

Use trusted USB equipment, phones and workstations. Initial provisioning uses plaintext USB. This prototype does not enable flash encryption or secure boot. Physical access can expose keys. There is no remote key recovery. Never restore an old NVS snapshot under a live pair key. Partial provisioning requires supervised recovery with fresh keys if the pair cannot be verified.

GNSS input and the phone clock are trusted. A valid packet does not prove location accuracy or rule out delayed delivery. [Test on a bench, then with a person](field-test.md) before relying on the tracker outdoors.
