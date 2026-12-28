# LL1 local USB protocol

[Documentation](../README.md#documentation) · [Radio frames](luna-radiolink.md#radio-wire-format) · [Android commissioning](phone-pairing.md) · [Signed USB update](usb-update.md)

[Session](#tracking-session) · [Telemetry](#live-reports) · [Settings](#changing-settings) · [Diagnostics](#bench-diagnostics) · [Provisioning](#setup-and-maintenance)

This is the [source firmware interface](../firmware/main/usb.cpp). Do not assume the signed 0.1.0 bundle implements every verb. Use one client per port. **Do not log raw streams:** they can contain credentials and coordinates.

## Framing

- USB Serial/JTAG CDC ACM, 115200 baud, no modem-line reset. ASCII tokens separated by one space, LF only. Normal LL1 input: at most 127 bytes including LF. [Update transfer](usb-update.md#wire-protocol) uses a separate parser.
- `n` is a fresh, nonzero 16-digit lowercase hexadecimal nonce. Reuse it only within the intended exchange. It binds messages to a session, not a physical device.
- A restart can emit `LL1 BOOT`. Invalid input can produce `LL1 ERROR`. A full output queue can suppress a reply. Silence is never a successful transaction.

## Tracking session

Only an **armed Receiver** exports live positions, and only after `HELLO`. Expect the same nonce in every response. `HELLO` replaces the previous session and clears its request, pending output and peer permission. `INFO` also ends live tracking on the port.

```mermaid
sequenceDiagram
    participant H as Host
    participant R as Receiver
    participant T as Transmitter
    H->>R: LL1 HELLO n
    R-->>H: READY and local CAPS lines
    T->>R: Authenticated report
    R-->>H: P or S
    opt Explicit fast-mode check
        H->>R: LL1 PROBE n
        R-->>H: QUEUED
        T->>R: Next eligible report
        R->>T: PROBE in command window
        T-->>R: Matched PEER
        R-->>H: LL1 PEER n CFG2
    end
```

This build enqueues all three handshake lines in one driver write:

```text
LL1 READY n
LL1 CAPS n CFG1
LL1 CAPS n CFG2
```

`READY` establishes USB, not RF contact. `CAPS` describes **only the Receiver**. Older Receivers may advertise fewer capabilities. `LL1 PROBE n` changes no settings. Only an authenticated matching `LL1 PEER n CFG2` result enables `CONFIG2` for this session. A new probe clears previous permission.

## Live reports

```text
LL1 P n settings counter unix_ms lat_e7 lon_e7 rssi snr10
LL1 S n settings counter rssi snr10
```

`P` carries one measurement; `S` establishes contact only. Numeric fields are decimal. Coordinates use degrees scaled by 10,000,000, RSSI is in dBm and SNR in tenths of a dB. The Receiver authenticates the packet. Android also checks the session, counter and clock. [Contact and fix age](architecture.md#contact-and-fix-age) advance independently.

### Settings tokens

The same `settings` field appears in `P`, `S` and `APPLIED`. Do not confuse USB tokens with the [one-byte RF IDs](luna-radiolink.md#settings-and-persistence).

| Form | Example | Meaning |
|---|---|---|
| `1`, `10` or `300` | `10` | Complete CLI preset, not just the reporting period |
| `gpsMs:seconds:sf` | `30000:10:10` | Other CFG1 settings: **seconds** for LoRa |
| `MgpsMs:radioMs:sf` | `M200:800:7` | CFG2 settings: **milliseconds** for LoRa |
| `UgpsMs:radioMs:sf` | `U200:800:7` | `S` only: unverified fast cadence or reconfiguration |

A status sent during reconfiguration can still show the old CFG1 token. **No report is an acknowledgement.**

## Changing settings

One request at a time. Use positive decimal integers without leading zeros. `M` and `U` are output prefixes, never command arguments.

| Host request | Operation |
|---|---|
| `LL1 GET n` | Read current settings, including a custom combination. |
| `LL1 SET n period` | Restore the entire [CLI preset](pairing.md#setup-station-profiles): `1`, `10` or `300`. |
| `LL1 CONFIG n gpsMs:seconds:sf` | Apply CFG1. Also used when returning from CFG2. |
| `LL1 CONFIG2 n gpsMs:radioMs:sf` | Apply one of the [12 fast combinations](faster-tracking.md#settings) after a successful probe. |

Android requires a matching session, capabilities, reported settings, a valid change and [explicit confirmation](architecture.md#tracker-settings). The two CONFIG formats reject each other’s combinations.

1. Expect `LL1 QUEUED n` within **5 s**. Firmware starts the RF request only if the USB driver accepts this line. Acceptance does not prove that the host read it.
2. Expect `LL1 APPLIED n settings` matching the request within **930 s of sending**. The Receiver’s own timeout is 930 s. Reports can interleave. A probe ends in `PEER` instead of `APPLIED`.
3. On `LL1 FAILED n`, timeout or disconnect, treat the result as **unknown**. Reconnect, wait for a fresh report and check state before retrying. Do not infer success from a changed map.

### When USB stops reading

```mermaid
flowchart TD
    A{"QUEUED fits?"} -->|No| B["Reject before RF"]
    A -->|Yes| C["Run one request"]
    C --> D{"Result fits?"}
    D -->|Yes| E["Resume telemetry"]
    D -->|No| F["Retry USB for up to 2.5 s"]
    F -->|Accepted| E
    F -->|Expired| G["Drop result and clear peer permission"]
```

The single pending result (`APPLIED`, `FAILED` or `PEER`) blocks new tracking requests and takes priority over [expiring telemetry](luna-radiolink.md#latest-position-priority). A line already handed to the driver cannot be recalled. No queue policy guarantees delivery to the phone.

## Bench diagnostics

**Source only.** `LL1 STATS n metric` reads one local aggregate on an armed board. It needs no tracking session and causes no radio exchange. Use a fresh nonce and a dedicated trusted client. Do not interrupt a maintenance handshake. Example request with an illustrative nonce:

```text
LL1 STATS 01ab23cd45ef6789 LINK
```

Timing responses use `LL1 STATS n metric count totalMs maxMs extra`. Divide `totalMs` by `count` only for nonzero counts. The last field is metric-specific.

| Metric | What each timing sample covers | `extra` |
|---|---|---|
| `GNSS` (T) | Scheduler start or wake to the first fresh fix | UART discard events, not bytes or failed acquisitions |
| `TX` | Driver transmit call including staging, wait and finish, excluding skipped slots | Failed attempts |
| `SAVE` | A `Board::persist` operation including commit and readback, not every flash operation | Failed operations |
| `RECOVERY` (R) | End of an SF change attempt, or restart with a candidate, to a non-configuring report on the listening SF | `1` if still pending, otherwise `0` |

`LINK` has a different layout, useful on R:

```text
LL1 STATS n LINK missedSlots applied failed refusedUsb expiredUsb
```

In order: missed command slots, successful SETs, failed SET requests, requests refused because `QUEUED` would not fit, and terminal results that expired waiting for USB. A failed SET count does not prove that the Transmitter kept the old settings.

**Limits:** [RAM only](../firmware/main/diagnostics.hpp), since boot, including zeroes for unused metrics. Timer wake starts a new boot. These are not percentiles, airtime measurements, packet-loss estimates or a route log. USB itself can inhibit [sleep](tracker-power.md#maintenance-while-asleep).

## Setup and maintenance

Use the [Android wizard](phone-pairing.md) or [Setup Station](pairing.md). Never paste a key or password into terminal history. These are message forms, not a manual pairing recipe.

| Request | Successful reply | Preconditions |
|---|---|---|
| `LL1 INFO n` | `LL1 INFO n role state proof` | Opens setup; ends any live session. |
| `LL1 STAGE n role keyhex` | `LL1 STAGED n` | `NEW` after `INFO`; role `T` or `R`. |
| `LL1 ARM n` | `LL1 ARMED n` | Fresh `INFO` and supervised pair verification. |
| `LL1 WIFI n password` | `LL1 SAVED n` | Armed, owner-keyed board after fresh `INFO` on this port. Does not start Wi-Fi. |
| `LL1 VERSION n` | `LL1 VERSION n role state build keyed` | Read-only. Does not grant provisioning access. |

`role` is `N`, `T` or `R`. `state` is `NEW`, `STAGED` or `ARMED`. For `NEW`, `proof` is `-`; otherwise it is lowercase HMAC-SHA256 under the pair key over the ASCII nonce. Compare the same fresh challenge on both boards. Only the provisioning tool and both radios handle the fresh key.

[USB maintenance](usb-update.md#wire-protocol) requires `UPDATE`, physical consent and a newer signed package. For an already sleeping Transmitter, [wait for the timer](tracker-power.md#maintenance-while-asleep).
