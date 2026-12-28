# Luna RadioLink architecture

**Unreleased.** No hardware tests have been performed on `feature/radiolib`. See the [firmware build and protocol](luna-radiolink.md) and [field checklist](field-test.md).

## Hardware and firmware

```text
L76K ◄── PCAS / RMC ──► Transmitter ── LoRa reports ──► Receiver ── LL1 over USB ──► Android
```

Both ends use a Seeed XIAO ESP32S3 with a Wio-SX1262 and **the same firmware image**: native C++20 on ESP-IDF 5.5.x with RadioLib 8.0.0. [Android USB setup](phone-setup.md) or the Setup Station assigns the roles, not the build.

- The **Transmitter** reads the L76K over UART. When a sample and report are due together, it sends the latest fix if fresh and new. Otherwise it sends status at report time, including between slow GPS samples.
- The **Receiver** uses [RX Boosted Gain](radio-evidence.md#rx-boosted-gain) and checks the authenticity and counter of incoming datagrams before forwarding reports to the USB host. The radio link is direct, with no mesh or relays.
- The **Android phone** powers the Receiver in USB host mode. Its own location and heading help the walker find the last reported point. They never substitute for the Transmitter’s position.

## Provisioning

With antennas attached, install the [firmware](luna-radiolink.md) on both boards. Use [Android](phone-setup.md) with one USB OTG cable in sequence or the [Setup Station](pairing.md) over two separate USB connections to provision two fresh boards with their roles and a new shared key. Verify the staged pair before arming it. Arming enables radio operation; a successful USB check alone does not establish radio contact.

The station can query settings and select [three presets](pairing.md#setup-station-profiles). Only Android offers custom changes. Separately, the phone can send a signed firmware update to one radio over [USB](usb-update.md) or its temporary [Wi-Fi access point](ota.md). Tracking on that radio is suspended during the update.

## Tracker settings

**Map → Settings** (Polish: **Ustawienia**) replaces Modes with three sliders: GPS sampling interval **G** (default 1 s), LoRa report interval **T** (10 s) and spreading factor **SF** (7). Higher SF can help with weak signals but takes more airtime. The longer interval must be a multiple of the shorter; [airtime limits](radio-evidence.md#airtime-budget) also constrain T. [CFG2](faster-tracking.md) adds specific combinations down to 0.2 s. The fastest report interval requires SF5 and trades link margin for speed.

1. Compare offline. **Defaults** and suggestions only change the preview. A suggestion can also change GPS or SF if no LoRa interval works on the selected row. **Use reported values** discards edits and follows incoming reports.
2. Connect the Receiver over USB and wait for its capabilities and a report. For CFG2, explicitly **check compatibility**. This sends a read-only radio probe after a report. Both the Receiver announcement and a matching authenticated Transmitter reply are required in this USB session. No probe runs just because a slider moved.
3. Tap **Apply**, compare the reported and proposed values, then confirm **Apply**. Only then does Android send `CONFIG` or `CONFIG2`. Keep USB connected: the Receiver waits for a report to send the command over LoRa. Only a matching `APPLIED` confirms it. If interrupted or timed out, the outcome is unknown; reconnect and check the next report before retrying.

## Android reception

1. On resume or attachment while the app is visible, Android looks for exactly one USB Serial/JTAG CDC ACM device (`303a:1001`). This ID alone does not identify a Receiver. The app needs Android USB permission.
2. A foreground service opens the port and sends `LL1 HELLO` with a fresh nonce. Only a provisioned, armed Luna RadioLink Receiver returns `LL1 READY` with that nonce. This starts a USB session, not a radio contact. The nonce ties replies to the session; it does not authenticate USB hardware.
3. The app accepts `P` (position) and `S` (status) reports for that session with increasing counters. Both carry G, T and SF from the authenticated radio packet. Android waits for a report rather than assuming the preview values.

[Latest-position priority](luna-radiolink.md#latest-position-priority) limits the backlog at the Receiver and on the phone. A busy UI skips obsolete screen updates without discarding accepted fixes from the live trail or enabled history. Neither can recover a point lost on the radio or USB link.

### Contact and fix age

**Contact** is time since the last accepted `P` or `S`. **Fix age** starts at the GNSS measurement time in `P`, in Unix milliseconds. Android checks the timestamp against the session start and phone clock, then ages the fix using elapsed time. Only valid coordinates with a newer, in-session timestamp update the point. Status reports and repeated measurements cannot refresh it.

| Settings | G | T | Stale fix: age ≥ 2 × max(G, T) | Radio silence: no contact ≥ 3T |
|---|---:|---:|---:|---:|
| CFG2, SF5 | 0.2 s | 0.2 s | 0.4 s | 0.6 s |
| CFG2, SF7 | 0.2 s | 0.8 s | 1.6 s | 2.4 s |
| `active` | 1 s | 1 s | 2 s | 3 s |
| `walk` (default) | 1 s | 10 s | 20 s | 30 s |
| `eco` | 300 s | 300 s | 600 s | 900 s |
| Custom example | 30 s | 10 s | 60 s | 30 s |

A USB disconnect takes precedence over radio silence, and radio silence over a stale fix. Reporting intervals are targets, not delivery guarantees.

## Offline use

Tracking needs no Setup Station, SIM, internet service or account. Map and Find use live session data only. The optional [route history](offline-maps.md#route-history) never supplies a live position. MapLibre renders [local PMTiles](offline-maps.md); without a pack, positions still appear on a blank background. Only explicit map downloads and [APK updates](installation.md#in-app-updates) need internet. Radio firmware updates support USB and local Wi-Fi.
