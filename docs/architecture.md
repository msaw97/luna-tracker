# Luna Link architecture

**Unreleased.** No hardware tests have been performed on `feature/radiolib`. See the [firmware build and protocol](luna-link.md) and [field checklist](field-test.md).

## Hardware and firmware

```text
L76K ── RMC, 9600 baud ──► Transmitter ── LoRa reports ──► Receiver ── LL1 over USB ──► Android
```

Both ends use a Seeed XIAO ESP32S3 with a Wio-SX1262 and **the same firmware image**: native C++20 on ESP-IDF 5.5.x with RadioLib 8.0.0. The Setup Station assigns the roles, not the build.

- The **Transmitter** reads the L76K over UART. At each reporting opportunity it sends a position if it has a new usable fix, otherwise a status report.
- The **Receiver** checks the authenticity and counter of incoming datagrams before forwarding reports to the USB host. The radio link is direct, with no mesh or relays. See [radio settings and airtime](radio-evidence.md).
- The **Android phone** powers the Receiver in USB host mode. Its own location and heading help the walker find the last reported point. They never substitute for the Transmitter’s position.

## Setup Station

With antennas attached, install the [firmware](luna-link.md) on both boards. Use the [Setup Station](pairing.md) over two separate USB connections to provision two fresh boards with their roles and a new shared key. Verify the staged pair before arming it. Arming enables radio operation; a successful USB check alone does not establish radio contact.

To change the reporting profile, connect the **Receiver** to the Setup Station over USB. It sends a request to the Transmitter over LoRa after receiving a report. A queued request is not confirmation: wait for the Transmitter’s acknowledgement. If it times out, the outcome is unknown. The phone neither configures the radios nor installs firmware.

## Android reception

1. On resume or attachment while the app is visible, Android looks for exactly one USB Serial/JTAG CDC ACM device (`303a:1001`). This ID alone does not identify a Receiver. The app needs Android USB permission.
2. A foreground service opens the port and sends `LL1 HELLO` with a fresh nonce. Only a provisioned, armed Luna Link Receiver returns `LL1 READY` with that nonce. This starts a USB session, not a radio contact. The nonce ties replies to the session; it does not authenticate USB hardware.
3. The app accepts `P` (position) and `S` (status) reports for that session with increasing counters. Both carry the reporting period **T** from the authenticated radio packet. Android waits for a report rather than assuming a default period.

### Contact and fix age

**Contact** is time since the last accepted `P` or `S`. **Fix age** starts at the GNSS measurement time in `P`, in Unix milliseconds. Android checks the timestamp against the session start and phone clock, then ages the fix using elapsed time. Only valid coordinates with a newer, in-session timestamp update the point. Status reports and repeated measurements cannot refresh it.

| Profile | Period T | Stale fix at age ≥ 2T | Radio silence after ≥ 3T without contact |
|---|---:|---:|---:|
| `active` | 1 s | 2 s | 3 s |
| `walk` (default) | 10 s | 20 s | 30 s |
| `eco` | 300 s | 600 s | 900 s |

A USB disconnect takes precedence over radio silence, and radio silence over a stale fix. The period is not a GNSS sampling rate or a delivery guarantee. Reporting is fixed, not adaptive.

## Offline use

Tracking needs no Setup Station, SIM, internet service or account. The app shows live session data, not sample points or saved walks. MapLibre renders [local PMTiles](offline-maps.md); without a pack, positions still appear on a blank background. Only explicit map downloads and [APK updates](installation.md#in-app-updates) use the network.
