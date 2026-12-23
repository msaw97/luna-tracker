# Meshtastic USB protocol

[`RadioSession`](../android/app/src/main/java/pl/lunatracker/app/protocol/RadioSession.kt) is the read-only Android protocol boundary. USB selection, timeouts, permission, reconnect and UI belong to the caller. There is no simulation path in the client.

## Session sequence

1. On a new USB connection call `request()` once and write the returned frame. Each call resets the decoder, selection, counters and fix. The only output is `ToRadio.want_config_id` (field 3, uint32), with a new nonzero nonce excluding `69420` (skip node database). No configuration writes, position requests or mesh sends.
2. Feed ordered read chunks with `SystemClock.elapsedRealtime()` in milliseconds and current Unix **seconds**. `94 c3` and an unsigned big-endian size precede 1–512 protobuf bytes. The scanner accepts fragmented or consecutive frames and skips serial text and invalid lengths. A plausible truncated body cannot be distinguished from an incomplete read; time out and restart the session rather than scanning inside payloads.
3. Wait for `FromRadio.config_complete_id` (7) matching the nonce. A different completion discards the preceding records. No startup `packet`, cached `NodeInfo.position`, log or queue status counts as live evidence.
4. Display `candidate` when `ready`, rendering the unsigned node number from its `Int` bits. Require user confirmation with `confirm(candidate)`. Only packets whose frame began after matching confirmation can count. A new request requires confirmation again. Discard the session on detach.

## Startup checks and error codes

`Snapshot.error` is null or **one** of these codes. A non-null error ends processing until a new request. Map codes to localized text; never show parser exceptions, radio logs or raw frames.

| Code | Meaning |
|---|---|
| `RECEIVER` | Missing/invalid local identity, wrong or missing `Config.device.role` (`CLIENT_MUTE` = 1), or damaged startup protobuf. |
| `CHANNEL` | Cannot verify private channel 0, or another enabled channel was reported. |
| `FAVORITE` | Missing, invalid or ambiguous external favorite, or an incomplete reported node list. |
| `REBOOTED` | Reboot or new local identity after startup; reconnect and recheck selection. |

`MyNodeInfo.my_node_num` and `NodeInfo.num` are uint32. Count distinct favorites (`NodeInfo.is_favorite`, field 10) excluding the Receiver. Zero and broadcast are invalid IDs. Missing or zero `MyNodeInfo.nodedb_count` is allowed. A nonzero count must match the distinct node records; startup storage is capped at 1,024 entries.

The primary may omit its zero index. Require `PRIMARY` (1), name `LUNA`, a non-uniform 32-byte PSK and no uplink/downlink, as in [`private_primary`](../tools/pair.py). Disabled slots need not be sent. A missing or masked key cannot prove privacy: an empty or uniform value fails closed. **Hardware validation pending:** confirm PSK visibility and any nonzero node count on the paired Receiver. This is a profile check, not peer authentication or a substitute for Setup Station verification. Key bytes are inspected in place, never copied into state. Completed frame storage is cleared, including on decode failure. The caller owns its USB read buffer and must not log it.

## Live evidence

- Like [`monitor.py`](../tools/monitor.py), require the confirmed sender, channel 0, decoded packet, negative RSSI, no MQTT and a nonzero fixed32 packet ID. Reject PKI traffic, explicit non-LoRa transports and nonzero `rx_time` older than the matching completion. Missing transport and receipt time are allowed. Deduplicate the last 1,024 accepted IDs in insertion order, not numeric order.
- Any such packet advances `contactMs` and `packets`. Missing or nonfinite SNR stays unknown. Only `Data.portnum = POSITION_APP` (3) can change `fix`. Require both optional sfixed32 coordinates in range (degrees × 10⁷), not `(0,0)`, `LOC_INTERNAL` (2) and a positive, strictly advancing `Position.timestamp` (7, unsigned fixed32) between session completion and receipt. Never substitute `Position.time` (4) or arrival time.
- `Fix.receivedMs` is monotonic receipt time. `Fix.ageMs(elapsedMs)` adds the initial measurement delay to monotonic time since receipt. Repeated, late, future and pre-session measurements cannot refresh it. Keep a stale point historical even after contact resumes. Use the [confirmed period and loss rules](plan.md#loss-of-contact) in the UI, not an assumed radio interval.

## Wire reference and offline checks

The [small decoder](../android/app/src/main/java/pl/lunatracker/app/protocol/Meshtastic.kt) follows the [Client API](https://meshtastic.org/docs/development/device/client-api/) and local Meshtastic Python **2.7.11** descriptors (`mesh_pb2`, `config_pb2`, `channel_pb2`, `portnums_pb2`). It uses `protobuf-javalite:4.32.1` with fixed-depth `CodedInputStream` limits. Unknown fields are skipped, groups rejected and state updated only after a complete decoded frame. No generated schema tree is bundled.

[`RadioSessionTest`](../android/app/src/test/java/pl/lunatracker/app/protocol/RadioSessionTest.kt) uses JUnit 4 with synthetic clocks and wire bytes, including independent Python-serialized fixtures. From `android/`, run `./gradlew --offline testDebugUnitTest --tests 'pl.lunatracker.app.protocol.*'` with cached dependencies. No USB device, real coordinates or private keys are required.
