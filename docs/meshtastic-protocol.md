# Meshtastic USB protocol

[`RadioSession`](../android/app/src/main/java/pl/lunatracker/app/protocol/RadioSession.kt) is the read-only Android protocol boundary. There is no simulation path. On activity resume or USB attachment while resumed, [transport](../android/app/src/main/java/pl/lunatracker/app/transport/LinkPolicy.kt) tries to connect only from `IDLE`, `MISSING` or `DETACHED`. It requires exactly one XIAO (`2886:0059`) and rechecks Android’s USB grant before opening CDC ACM. A deliberate stop, denial or failed handshake requires [explicit retry](installation.md#connect-the-receiver).

## Session sequence

1. On a new USB connection call `request()` once and write the returned frame. Each call resets the decoder, selection, counters and fix. The only output is `ToRadio.want_config_id` (field 3, uint32), with a new nonzero nonce excluding `69420` (skip node database). No configuration writes, position requests or mesh sends.
2. Feed ordered read chunks with `SystemClock.elapsedRealtime()` in milliseconds and current Unix **seconds**. `94 c3` and an unsigned big-endian size precede 1–512 protobuf bytes. The scanner accepts fragmented or consecutive frames and skips serial text and invalid lengths. A plausible truncated body cannot be distinguished from an incomplete read; time out and restart the session rather than scanning inside payloads.
3. Wait for `FromRadio.config_complete_id` (7) matching the nonce. A different completion discards the preceding records. The service times out after 30 s. No startup `packet`, cached `NodeInfo.position`, log or queue status counts as live evidence.
4. On successful validation, the session automatically selects the sole non-self favorite and becomes `ready`. No UI confirmation is needed. The next frame can count even in the same USB read. Later node updates and duplicate completions cannot change the sender. Discard the session on detach; select afresh on reconnect.

## Startup checks and error codes

`Snapshot.error` is null or **one** of these codes. A non-null error ends processing until a new request. Map codes to localized text; never show parser exceptions, radio logs or raw frames.

| Code | Meaning |
|---|---|
| `RECEIVER` | Missing/invalid local identity, wrong or missing `Config.device.role` (`CLIENT_MUTE` = 1), or damaged startup protobuf. |
| `CHANNEL` | Cannot verify private channel 0, or another enabled channel was reported. |
| `FAVORITE` | Missing, invalid or ambiguous external favorite, or an incomplete reported node list. |
| `REBOOTED` | Reboot or new local identity after startup; reconnect and recheck selection. |

`MyNodeInfo.my_node_num` and `NodeInfo.num` are uint32. Count distinct favorites (`NodeInfo.is_favorite`, field 10) excluding the Receiver. Zero and broadcast are invalid IDs. Missing or zero `MyNodeInfo.nodedb_count` is allowed. A nonzero count must match the distinct node records; startup storage is capped at 1,024 entries.

The primary may omit its zero index. Require `PRIMARY` (1), name `LUNA`, a non-uniform 32-byte PSK and no uplink/downlink, as in [`private_primary`](../tools/pair.py). Disabled slots need not be sent. A missing or masked key cannot prove privacy: an empty or uniform value fails closed. The [Android 16 USB Host guest](field-test.md#recorded-observations) passed startup and received fresh LoRa fixes through a paired physical Receiver on 2026-12-24. No key bytes or identifiers were recorded. This is a profile check, not peer authentication or a substitute for Setup Station verification. Key bytes are inspected in place, never copied into state. Completed frame storage is cleared, including on decode failure. The caller owns its USB read buffer and must not log it.

Optional startup `FromRadio.metadata` (13) provides `DeviceMetadata.firmware_version` (1). Keep a bounded, version-shaped label only for a successfully validated Receiver; do not infer the remote firmware or use metadata to establish the role.

At startup, read the Receiver’s `Config.position.position_broadcast_secs` (`FromRadio.config` 5 → `position` 2 → field 1). The Setup Station writes the same regular period to both boards. `Snapshot.reportSeconds` accepts **60–1,800 s** inclusive. Missing or out-of-range values leave it null; `warningPeriodSeconds` then defaults to **60 s** for warnings only. This is neither Transmitter readback nor measured cadence. GPS sampling and Adaptive Reporting minima do not set it.

## Live evidence

- Like [`monitor.py`](../tools/monitor.py), require the selected sender, channel 0, decoded packet, negative RSSI, no MQTT and a nonzero fixed32 packet ID. Reject PKI traffic, explicit non-LoRa transports and nonzero `rx_time` older than the matching completion. Missing transport and receipt time are allowed. Deduplicate the last 1,024 accepted IDs in insertion order, not numeric order.
- Any such packet advances `contactMs` and `packets`. Missing or nonfinite SNR stays unknown. Only `Data.portnum = POSITION_APP` (3) can change `fix`. Require both optional sfixed32 coordinates in range (degrees × 10⁷), not `(0,0)`, `LOC_INTERNAL` (2) and a positive, strictly advancing `Position.timestamp` (7, unsigned fixed32) between session completion and receipt. Never substitute `Position.time` (4) or arrival time.
- `Fix.receivedMs` is monotonic receipt time. `Fix.ageMs(elapsedMs)` adds the initial measurement delay to monotonic time since receipt. Repeated, late, future and pre-session measurements cannot refresh it. `measurements` counts accepted fixes; `fixGapMs` measures the gap between their arrivals. [Warn](plan.md#loss-of-contact) at fix age ≥2T and radio silence ≥3T since the last accepted packet (or readiness before the first), where T is `warningPeriodSeconds`. Contact alone cannot refresh a stale point.

## Wire reference and offline checks

The [small decoder](../android/app/src/main/java/pl/lunatracker/app/protocol/Meshtastic.kt) follows the [Client API](https://meshtastic.org/docs/development/device/client-api/) and local Meshtastic Python **2.7.11** descriptors (`mesh_pb2`, `config_pb2`, `channel_pb2`, `portnums_pb2`). It uses `protobuf-javalite:4.32.1` with fixed-depth `CodedInputStream` limits. Unknown fields are skipped, groups rejected and state updated only after a complete decoded frame. No generated schema tree is bundled.

[`RadioSessionTest`](../android/app/src/test/java/pl/lunatracker/app/protocol/RadioSessionTest.kt) uses JUnit 4 with synthetic clocks and wire bytes, including independent Python-serialized fixtures. From `android/`, run `./gradlew --offline testDebugUnitTest --tests 'pl.lunatracker.app.protocol.*'` with cached dependencies. No USB device, real coordinates or private keys are required.

## Firmware maintenance

The walk decoder remains read-only. [Firmware maintenance](../android/app/src/main/java/pl/lunatracker/app/firmware/) is an explicit, mutually exclusive operation. Worker I/O is serialized with the Receiver service; auto-open on resume and device attach is inhibited. A non-exported connected-device foreground service consumes a one-shot in-memory job after Android grants USB access. It cannot be resumed by replaying an intent. No application update is launched during maintenance.

- Require one `2886:0059` device. A separate nonce-bound session validates `DeviceMetadata.hw_model` (81), firmware, `Config.device.role` (1 or 5), report period, private primary and local node list. Check the Receiver’s sole external favorite. The local `NodeInfo.user.macaddr` is used in memory for matching the ESP32-S3 base MAC, not for authentication. No raw frames, keys, IDs or location history are saved.
- Use the XIAO [1200 bps CDC transition](https://github.com/meshtastic/firmware/blob/567b8ea/boards/seeed-xiao-s3.json). Enumerate again and request a new Android grant as needed. Only [S3 ROM USB-OTG](https://github.com/espressif/esp-idf/blob/v5.4.2/tools/cmake/dfu.cmake) or USB Serial/JTAG (`303a:0009` or `303a:1001`) is considered. Match the chip, security state, identity and partition table before installation. The initial test and the actual write each make the round trip, including a new Meshtastic readback. No flash writes in the test. Temporary watchdog/reset register changes are not persisted.
- The APK pins the [Meshtastic XIAO-S3 app0 image](https://release.meshtastic.org/2.7.26.54e0d8d/firmware-seeed-xiao-s3-2.7.26.54e0d8d.mt.json) by exact length (2,141,696 bytes) and SHA-256 `506cf14241a70be1447adef3bb66eebf7680a5b212acde0cfc4796077af0fb97`. The app does not delegate trust to a server-supplied URL or checksum. Only `app0` at `0x10000` (capacity `0x330000`) is written. Never write the partition table, bootloader, app1, OTA state, NVS or filesystem. Settings migration by new firmware is a separate risk.
- Native [ESP32-S3 ROM serial protocol](https://docs.espressif.com/projects/esptool/en/latest/esp32s3/advanced-topics/serial-protocol.html), no RAM stub. ROM MD5 checks the 0xc00-byte layout at `0x8000` and the written bytes, not publisher authenticity. No automatic retries of failed writes. Require a matching board, role, period, Receiver favorite, private channel checks and expected firmware after reset. This does not establish pairwise key equality or RF/GNSS operation. See [field checks](installation.md#usb-firmware-updates).

Run `./gradlew --offline :app:testDebugUnitTest --tests 'pl.lunatracker.app.firmware.*'` in `android/`. Optionally set `LUNA_TEST_FIRMWARE` to the absolute path of the approved application binary and add `--rerun-tasks` to exercise a complete transfer against a fake ROM. No unit test downloads firmware, opens USB or programs hardware.
