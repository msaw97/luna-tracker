# Luna Link v1 (LL1)

[Architecture](architecture.md) · [Setup Station](pairing.md) · [Radio timing](radio-evidence.md) · [Acceptance](field-test.md)

This branch uses its own direct two-board protocol. It has no mesh, Internet dependency, other radio backends or simulated walk mode. The same application binary boots in either role. Host tests and an ESP32-S3 build are not hardware validation.

## Build and installation boundary

Use [ESP-IDF v5.5.2](https://docs.espressif.com/projects/esp-idf/en/v5.5.2/esp32s3/get-started/index.html) with the ESP32-S3 tools and its Python environment. The default CLI development shell and `.#link` host test shell do **not** install this cross-toolchain. On NixOS the vendor binaries need a compatible FHS environment or patched loader. From an activated ESP-IDF environment at the checkout root:

```sh
cd firmware
idf.py build
```

CMake selects `esp32s3`, pins [RadioLib 8.0.0](https://github.com/jgromes/RadioLib/releases/tag/8.0.0) by SHA-256, and builds its native ESP-IDF HAL. First configure requires HTTPS. `sdkconfig.defaults` enables bootloader rollback and 1 kHz FreeRTOS ticks. An existing `build/sdkconfig` overrides new defaults. Use `idf.py -B build/ab build` with a fresh directory if switching from the single-slot build. Building never programs a device. See the [portable host tests](../README.md#quick-start-without-devices).

## A/B firmware layout

**Do not install `luna-link.bin` alone on an existing board.** This [8 MiB layout](../firmware/partitions.csv) is incompatible with both the original radios and the single-slot Luna Link prototype. The start of the first image is unchanged, but slot A now overlaps the former `llstate`. Back up the old system privately and plan recovery before considering a destructive migration. A runtime layout check cannot undo a write.

| Partition | Offset | Size | Purpose |
|---|---:|---:|---|
| `nvs` | `0x9000` | 20 KiB | System settings |
| `otadata` | `0xe000` | 8 KiB | ESP-IDF boot selection and validation state |
| `app0` / `ota_0` | `0x10000` | 3 MiB | Slot A, initial image |
| `app1` / `ota_1` | `0x310000` | 3 MiB | Slot B, initially empty |
| `llstate` | `0x610000` | 512 KiB | Pair key, role, profile, armed state and counters shared by both slots |
| `storage` | `0x690000` | 1408 KiB | Reserved, not formatted or mounted |
| Unallocated | `0x7f0000` | 64 KiB | End of flash |

**First installation** requires a clean board and the matching bootloader, partition table, blank `ota_data_initial.bin` and app from the same build. The generated `flash_args` includes all four, but does not clear unrelated old data. It is **not** an update recipe: overwriting `otadata` resets the slot selection. There is no factory fallback image. The first boot starts A as valid; there is no previous version to recover yet.

**Subsequent updates:** A/B describes how a board boots, not how it receives firmware. There is no wireless or USB image transfer service yet. A future updater must authenticate the image, write only the inactive slot, verify it and select it through [ESP-IDF OTA](https://docs.espressif.com/projects/esp-idf/en/v5.5.2/esp32s3/api-reference/system/ota.html). A direct overwrite of the running image does not provide rollback. Both versions must understand the same persistent state. Never copy a provisioned image, restore old counters or erase `llstate` during an update.

**Trial boot:** the bootloader changes `NEW` to `PENDING_VERIFY`. [Startup checks](../firmware/main/ota.cpp) verify the layout before opening `llstate`. Confirmation requires the USB driver and persistent state to initialize, plus role-specific startup when armed (radio, Receiver listening or Transmitter GNSS UART). No connected phone, satellite fix or radio peer is required. Only after confirmation does normal processing begin, including transmission and Eco sleep. A failed trial requests rollback; a reset before confirmation also lets the bootloader reject the trial. A working previous slot is required. If state is unknown or rollback fails, the app stops without erasing keys or counters. A later fault in an already valid image does not trigger automatic rollback.

## Board connections

| Connection | ESP32-S3 GPIO |
|---|---|
| Wio-SX1262 SCK / MISO / MOSI | 7 / 8 / 9 |
| NSS / DIO1 / RESET / BUSY | 41 / 39 / 42 / 40 |
| RX enable | 38; also DIO2 RF switch and DIO3 TCXO at 1.8 V |
| L76K TX → UART1 RX | 44, 9600 8N1; no GNSS configuration writes |
| L76K wake | 1, high while awake |
| USB | Built-in USB Serial/JTAG CDC ACM (`303a:1001`) |

Use the L76K revision with reset on D2, **not D10** (SPI conflict). Fit 868 MHz antennas before powering either board. `NEW` and `STAGED` do not start the radio. Once `ARMED`, the role, RF enable and profile survive a reset. Booting an armed Transmitter can send real positions.

## Radio wire format

All datagrams are exactly 40 bytes. Multi-byte integers are big-endian. The [codec](../firmware/main/link.cpp) uses mbedTLS AES-256-GCM. It never sends C++ structs. The 9-byte clear header is authenticated as additional data. The type and timing are observable; the content is encrypted.

| Offset | Bytes | Contents |
|---|---:|---|
| 0 | 1 | Version in high nibble, type in low nibble |
| 1 | 8 | Sender counter, 1 through 2⁶³−1 |
| 9 | 15 | Encrypted body below |
| 24 | 16 | Full GCM tag |

The first plaintext byte is the profile: `01` active, `02` walk, `03` eco. `GET` uses `00`. Remaining bytes:

| Type | Sender | Body after profile |
|---|---|---|
| `11` POSITION | T | signed latitude E7 and longitude E7 (4 bytes each), Unix seconds (4), millisecond remainder (2) |
| `12` STATUS | T | 14 zero bytes, no new fix |
| `13` GET / `14` SET | R | counter of the report opening this window (8), six zeros |
| `15` APPLIED / `16` ERROR | T | command counter (8), six zeros; profile represents current state |

The radio key is HMAC-SHA256 of the ASCII label `Luna Link v1 radio` under the random 32-byte pair key. IV = ASCII `LL1T` or `LL1R` followed by the sender counter (8 bytes). Each sender reserves blocks of 256 counters durably **before use**. A reboot skips unused values. The receiving peer persists each accepted high-water mark before exposing any effect. Counter gaps are valid; replays are not. Flash wear at high report rates needs endurance testing. Neither uplink fixes nor status reports require an ACK. A disconnected Receiver can resume with a newer frame without joining a network.

The [Transmitter](../firmware/main/node.cpp) opens a 400 ms receive window after each successful report. The Receiver waits approximately 100 ms before a pending command and only sends in that window. The Transmitter checks the reference, persists a changed profile and reads it back before confirming. Repeated SET for an already active profile avoids another profile write. Up to three attempts use fresh counters and new report windows. A missing ACK means **unknown outcome**. Both directions enforce an initial and per-attempt 600 ms holdoff; fixed SF7 radio settings do not switch with the reporting period.

[RMC](../firmware/main/gnss.cpp) must have a valid checksum, fix, UTC and coordinates. A fix older than 2500 ms in the UART parser or already reported becomes STATUS. In Eco, without USB, the Transmitter can put the GNSS in standby and enter timer deep sleep, waking about 20 seconds before the next report. Body movement, satellite visibility, startup and clock drift can affect actual cadence. There is no guaranteed delivery time.

## Local USB interface

ASCII, one space between tokens, LF terminated, at most 127 bytes including LF. Use 115200 baud without modem-line resets. A nonce `n` is 16 lowercase hex digits, nonzero. No spontaneous position export before HELLO. An unrecognized command returns `LL1 ERROR`; a restart may emit `LL1 BOOT`. Do not log streams. Raw USB access is trusted; a nonce binds the session, **not** the physical identity of the attached device.

- `LL1 INFO n` → `LL1 INFO n role state proof`. Role `N/T/R`, state `NEW/STAGED/ARMED`. Proof is `-` for NEW, otherwise lowercase HMAC-SHA256 under the pair key over the ASCII nonce. Compare the same fresh challenge on both boards. Only the Setup Station handles the key.
- `LL1 STAGE n role keyhex` → `LL1 STAGED n`. Only on NEW after INFO, role T or R. `LL1 ARM n` → `LL1 ARMED n` after fresh verification. Use [supervised commissioning](pairing.md), not a terminal history or command-line key.
- `LL1 HELLO n` → `LL1 READY n` only on an armed Receiver. Replaces the previous USB session. Android only sends HELLO.
- Live events: `LL1 P n period counter unix_ms lat_e7 lon_e7 rssi snr10` or `LL1 S n period counter rssi snr10`. Numbers are decimal; period is seconds, RSSI dBm, SNR tenths of dB. The Receiver has already authenticated the radio packet. Android also checks freshness against its session and clock.
- On that same session `LL1 SET n period` or `LL1 GET n` → `LL1 QUEUED n` then `LL1 APPLIED n period` or `LL1 FAILED n`. Reports may interleave. Only one pending command; an idle request expires after 930 seconds.

## Trust and limits

Use trusted USB cables, ports, phones and a trusted Setup Station. The initial transfer is local plaintext USB; this prototype does not enable flash encryption or secure boot. Physical access can expose keys. There is no remote key recovery. Never restore an old NVS snapshot under a live pair key. A failed or partial provisioning requires supervised recovery with fresh keys. The GNSS input itself and the time on the phone are trusted. A valid packet does not prove location accuracy or rule out delayed delivery. Test on a bench and then with a person before relying on this outdoors.
