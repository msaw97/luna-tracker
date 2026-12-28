# Luna RadioLink architecture

[Documentation](../README.md#documentation) · [Firmware build and protocol](luna-radiolink.md) · [Android USB setup](phone-setup.md) · [Field checklist](field-test.md)

**Experimental.** This page describes the current source, not a field-validated release.

A USB handshake starts a session. An accepted radio report establishes contact. Only a new, valid GPS measurement updates Luna’s position.

## Hardware and firmware

Both boards use a Seeed XIAO ESP32S3 with a Wio-SX1262 and **the same firmware image**: native C++20 on ESP-IDF 5.5.2 with RadioLib 8.0.0. Provisioning assigns the roles. The LoRa link is direct, with no mesh or relays.

| Component | Responsibility |
|---|---|
| Transmitter | Sends PCAS commands to the L76K and reads RMC sentences over UART. When sampling and reporting coincide, it sends the latest fix if fresh and newer than the last one sent. Otherwise it sends status, including between slow GPS samples. |
| Receiver | Uses [RX Boosted Gain](radio-evidence.md#rx-boosted-gain), checks each radio packet’s authenticity and counter, then forwards accepted reports over USB using LL1. |
| Android phone | Powers the Receiver in USB host mode. The phone’s location and heading guide the walker to Luna’s last reported point. They never substitute for Luna’s position. |

**The [0.1.0 bootstrap in local and PR builds](bundled-firmware.md) predates the current source.** It lacks [CFG2 fast tracking](faster-tracking.md), boosted reception, [latest-position priority](luna-radiolink.md#latest-position-priority) and [adaptive power management](tracker-power.md). At slower sampling rates, the current Transmitter firmware learns how early to wake the GNSS module without changing the selected intervals, spreading factor or transmit power.

## Provisioning

1. Fit both 868 MHz antennas **before applying power**. For two fresh boards, follow the [firmware installation instructions](luna-radiolink.md) and check the [A/B layout](luna-radiolink.md#ab-firmware-layout). Do not use first installation to update a working radio.
2. Assign roles and a new shared key. Use [Android](phone-setup.md) with one USB OTG cable, one board at a time, or the [Setup Station](pairing.md) with two separate USB connections.
3. Verify the staged pair and check local radio limits before arming. Arming enables radio operation. A successful USB check alone does not establish radio contact.

For a signed update, connect the phone to one radio over [USB](usb-update.md) or that radio’s temporary [Wi-Fi access point](ota.md). Tracking pauses on that radio during the update.

## Tracker settings

Open **Map → Settings → Tracker** (**Mapa → Ustawienia → Lokalizator**). Android uses three sliders, not profiles. Only Android offers custom changes. The Setup Station can query settings and restore [three presets](pairing.md#setup-station-profiles).

| Slider | Default | Effect |
|---|---:|---|
| GPS sampling interval (G) | 1 s | How often the Transmitter samples for a fix. Faster samples do not queue up for the next report. |
| LoRa transmission interval (T) | 10 s | How often the Transmitter aims to send a position or status report. |
| LoRa spreading factor (SF) | SF7 | A higher SF can help with weak signals but takes more airtime. |

The longer interval must be a multiple of the shorter. The [airtime budget](radio-evidence.md#airtime-budget) also limits how short T can be. [CFG2](faster-tracking.md) supports specific combinations down to 0.2 s. **Reporting every 0.2 s requires SF5** and trades link margin for speed. These are targets, not delivery guarantees.

### Preview and apply

1. **Compare offline.** Sliders, **Defaults** and **Try: …** suggestions only edit the preview. Suggestions keep SF and adjust LoRa first. If no LoRa interval works, they can also change GPS.
2. **Connect the Receiver over USB.** Wait for `READY`, the `CFG1` capability and a report. A change must be valid and differ from the reported values. **Use reported values** discards edits and follows incoming reports.
3. **For CFG2**, tap **Check compatibility**. The Receiver must advertise `CFG2`. After a report, it sends a read-only probe and waits for a matching authenticated reply from the Transmitter. Both checks must pass in this USB session. Moving a slider never starts a probe.
4. Tap **Apply**, compare the reported and proposed values, then confirm **Apply**. Keep USB connected. Only then does Android send `CONFIG` or `CONFIG2`. The Receiver waits for a report before sending the command over LoRa.

```mermaid
sequenceDiagram
    participant App as Android
    participant RX as Receiver
    participant TX as Transmitter
    App->>RX: CONFIG or CONFIG2
    RX-->>App: QUEUED
    TX->>RX: Next eligible report
    RX->>TX: SET in the command window
    TX-->>RX: APPLIED
    RX-->>App: APPLIED with matching settings
```

Only a matching `APPLIED` confirms the change. Neither `QUEUED` nor a report is confirmation. **If the request fails, times out or is interrupted, the outcome is unknown.** Reconnect and check the next report before retrying.

## Android reception

1. On resume or USB attachment while the app is visible, Android looks for exactly one USB Serial/JTAG CDC ACM device (`303a:1001`). This ID alone does not identify a Receiver. The app needs Android USB permission.
2. A foreground service opens the port and sends `LL1 HELLO` with a fresh nonce. Only a provisioned, armed Luna RadioLink Receiver returns `LL1 READY` with that nonce. The nonce ties replies to the session. It does not authenticate USB hardware.
3. Android accepts position (`P`) and status (`S`) reports for this session with increasing counters. Both carry G, T and SF from the authenticated radio packet. Android uses those settings, not the slider preview.

```mermaid
flowchart TD
    Check{"Valid report?"} -->|No| Ignore["Ignore report"]
    Check -->|Yes| Contact["Update contact time and settings"]
    Contact --> Fix{"New valid fix?"}
    Fix -->|Yes| Move["Update point and fix time"]
    Fix -->|No| Keep["Keep last point and its age"]
```

[Latest-position priority](luna-radiolink.md#latest-position-priority) limits delays when USB or the phone is busy. The Receiver keeps at most one unsent position and the latest subsequent status. Android processes each delivered report but can skip obsolete screen updates. Skipping a redraw does not drop accepted fixes from the live trail or enabled history. Neither can recover a point lost on the radio or USB link.

### Contact and fix age

- **Contact** measures time since Android accepted the last `P` or `S`. A status report can end radio silence without providing a fix.
- **Fix age** starts at the GNSS measurement time in `P` (Unix milliseconds), not at receipt. Android checks the coordinates and requires a newer timestamp within the session, no later than the phone’s current time. It then ages the fix using elapsed time. Status and repeated measurements cannot refresh it.

| Example | G | T | Stale fix: age ≥ 2 × max(G, T) | Radio silence: no contact ≥ 3T |
|---|---:|---:|---:|---:|
| CFG2, SF5 | 0.2 s | 0.2 s | 0.4 s | 0.6 s |
| CFG2, SF7 | 0.2 s | 0.8 s | 1.6 s | 2.4 s |
| Station `active` | 1 s | 1 s | 2 s | 3 s |
| Station `walk` (default) | 1 s | 10 s | 20 s | 30 s |
| Station `eco` | 300 s | 300 s | 600 s | 900 s |
| Custom example | 30 s | 10 s | 60 s | 30 s |

At the defaults, suppose a fix arrives as it is measured. Two status reports follow, then reports stop:

```mermaid
sequenceDiagram
    participant RX as Receiver
    participant App as Android
    RX->>App: 0 s · P with a new fix
    RX->>App: 10 s · S
    RX->>App: 20 s · S
    Note over App: Fix stale, contact current
    Note over RX,App: No reports for 30 s
    Note over App: 50 s · Radio silence
```

A USB disconnect takes precedence over radio silence, and radio silence over a stale fix.

## Offline use

Tracking needs no Setup Station, SIM, internet service or account. **Map** and **Find** use live session data only. Optional [route history](offline-maps.md#route-history) never supplies a live position. MapLibre renders [local PMTiles](offline-maps.md). Without a pack, positions still appear on a blank background.

Only explicit map downloads and [APK updates](installation.md#in-app-updates) require internet access. Radio firmware updates use USB or local Wi-Fi.
