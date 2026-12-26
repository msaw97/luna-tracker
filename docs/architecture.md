# System architecture

[← Documentation](../README.md#documentation) · [Hardware](#hardware-and-firmware) · [Pairing](#2-at-home-pairing-on-the-setup-station) · [Android](#3-android-from-a-packet-to-the-map) · [Tracking modes](#tracking-modes-on-the-phone)

These four diagrams describe the intended system. The [browser simulator](luna-lab.html) demonstrates the interface; the [test record](field-test.md#recorded-observations) shows which parts have actually run on hardware.

## 1. On a walk

```mermaid
flowchart TD
    subgraph Transmitter[Transmitter]
        GPS[Quectel L76K] -->|GNSS over UART| T[XIAO ESP32-S3 - TRACKER]
        Cell[Li-Po 1S - 1000 mAh] -->|Power| T
        T <-->|SPI| TX[Wio-SX1262]
    end
    TX -->|Private LoRa channel - EU_868| RX
    subgraph Receiver[Receiver]
        RX[Wio-SX1262] <-->|SPI| R[XIAO ESP32-S3 - CLIENT_MUTE]
    end
    R <-->|Meshtastic Protobuf over USB CDC| Phone[Android phone - USB host]
    Phone -->|USB power| R
```

- **Transmitter:** the Quectel L76K determines Luna’s position. The XIAO sends it on a private Meshtastic channel. The LoRa arrow shows the direction of position reports; both radios can transmit and receive.
- **Receiver:** its own GPS and position sharing are disabled. It passes received packets to the phone over USB.
- **Android phone:** any model that supports USB host mode (OTG) and can power the Receiver is a candidate. Its location is used locally for distance and direction, never as Luna’s position. Test USB operation under screen lock on each model.

The walk requires no SIM, account, internet connection or Setup Station. The app uses `INTERNET` only for user-requested [map downloads](offline-maps.md), [app updates](installation.md#in-app-updates) and [firmware downloads](installation.md#usb-firmware-updates), never for tracking or tile requests.

## 2. At home: pairing on the Setup Station

The Setup Station connects to both boards over separate USB ports. Pairing establishes a private channel **before** enabling radio traffic and checks reception in both directions **before** sharing positions. For prerequisites, operator prompts and recovery use the [Setup Station guide](pairing.md).

```mermaid
sequenceDiagram
    participant T as Transmitter
    participant M as Setup Station
    participant R as Receiver
    T->>M: inspect - identity and configuration
    R->>M: inspect - identity and configuration
    M->>T: stage - private primary, GPS and TX off
    M->>R: stage - same channel, GPS and TX off
    Note over T,R: Restart both and read back both via USB
    M->>T: arm - EU_868, TX on
    M->>R: arm - EU_868, TX on
    Note over T,R: Restart both and verify settings before RF test
    loop Three rounds, no coordinates
        T->>R: Unique test message over LoRa
        R->>T: Unique test message over LoRa
    end
    alt Six direct peer receipts and operator approval
        M->>R: Mark transmitter as favorite
        M->>T: Enable GNSS and private position reports
        Note over T,R: Restart both
        T->>M: verify - read tracker firmware and settings
        R->>M: verify - read receiver firmware, settings and favorite
        opt Both verified and offline card requested
            M->>M: Embed hardware card in a new offline HTML file
        end
    else Any missed packet or no approval
        Note over T,R: Stop without enabling position sharing
    end
```

## 3. Android: from a packet to the map

On resume or USB attachment while visible, the app [tries to connect](installation.md#connect-the-receiver) to one XIAO. Android USB permission is required. Each session checks the Receiver role and private channel, then selects the sole non-self favorite without a sender prompt. Missing or ambiguous favorites block tracking.

The [native client](meshtastic-protocol.md) keeps two independent clocks. **Radio contact** advances on a new packet from the selected Transmitter. **Position age** depends on the last valid GPS measurement. A Receiver heartbeat, duplicate or cached point cannot make an old position current. Room storage and hardware card import are planned.

```mermaid
flowchart TD
    USB[USB foreground service] --> Decode[Frame and decode FromRadio]
    Decode -->|Initial snapshot| Setup[Validate Receiver and select sole external favorite]
    Decode -->|Live packets| Filter[Check sender, channel and duplicates]
    Setup -->|Selected sender| Filter
    Setup -->|Warning period| State
    Filter -->|Any new tracker packet| Radio[Last radio contact]
    Filter -->|New valid position only| Fix[Last known fix and measurement time]
    Fix --> DB[(Room - local walk history)]
    Fix --> State[Tracking state - StateFlow]
    Radio --> State
    USB -->|Attach or detach| State
    Sensors[Phone location and heading] --> State
    State --> Map[Map]
    Map --> Modes[Tracking modes - preview only]
    State --> Find[Find]
    State --> Status[Connection details and alerts]
    Packs[Bundled map, explicit download or file import] --> Tiles[(Local PMTiles)]
    Tiles --> Map
    Card[(Setup Station snapshot)] --> Hardware[Hardware and firmware]
    Specs[Manufacturer specifications] --> Hardware
```

A packet without a valid GNSS timestamp can update contact, not the fix. [Warnings](plan.md#loss-of-contact) use the Receiver’s regular report interval **T** (60–1,800 s; fallback 60 s): stale fix at **2T**, radio silence at **3T**. The Setup Station writes the same period to both radios. It is not a measured rate or a phone setting.

### Hardware and firmware

The Android **Sprzęt** tab separates passive Receiver information from the explicit [USB firmware updater](installation.md#usb-firmware-updates) and the APK updater. Maintenance owns the USB port exclusively; its direct readback of either role is never a live tracking session. The hardware reference and simulator distinguish the following sources:

| Source | What it tells you |
|---|---|
| Manufacturer specifications | The [Seeed Studio kit](https://www.seeedstudio.com/Wio-SX1262-with-XIAO-ESP32S3-p-5982.html) supports 862–930 MHz. Its quoted 2–5 km with a U.FL antenna is not a measured range for this pair. The [L76K specifications](https://wiki.seeedstudio.com/get_start_l76k_gnss/#specification) describe satellite positioning, not radio delivery. |
| [Setup Station snapshot](pairing.md#offline-hardware-card) | Firmware and role for each board, common radio settings and verification time. The [channel frequency](radio-evidence.md#airtime-budget) is calculated from those settings. Accessory models come from the design, not automatic detection. The plain simulator uses examples. |
| [Field measurements](field-test.md#field-checklist) | Usable range, position age and runtime require physical tests. Do not infer them from the hardware model or configuration. |

## 4. Adaptive Reporting and radio profiles

Adaptive Reporting (AR) allows a position report **before the regular interval**. Both the minimum time and the minimum straight-line displacement from the last transmitted point must be met. The distance is neither total travel nor distance to the phone.

### Tracking modes on the phone

In the [simulator](luna-lab.html), open **Mapa → Tryb**. Each mode has an independent AR switch, initially off. **Zastosuj zmiany** simulates a request and readback. The simulator remembers only confirmed choices until reload, then resets to Spacer. No radio settings change.

| Mode | GPS target | AR off: fixed report | AR on: regular report | AR on: early report | AR on: illustrative TX time* |
|---|---:|---:|---:|---:|---:|
| Spacer (default) | 30 s | 60 s | 60 s | ≥30 s and ≥75 m | 1.1–2.1% |
| Aktywny (fastest) | 1 s, continuous GNSS | 10 s | 30 s | ≥10 s and ≥25 m | 2.1–6.4% |
| Eco | 120 s | 300 s | 300 s | ≥120 s and ≥150 m | 0.2–0.5% |

In Aktywny, keep AR off for the fastest **fixed** updates. AR keeps the same peak rate on the move but reduces traffic when displacement is small. GPS timing never changes with the switch.

\* Estimated share of each hour spent transmitting positions, using the [55-byte airtime example](radio-evidence.md#airtime-budget). All three modes model `EU_868`, `LONG_FAST`, 5 dBm. These are targets, not measured rates. The [Setup Station profiles](pairing.md#setup-station-profiles) are separate: `trail` is a bench experiment, and **Aktywny** is outside the CLI limits.

### When to send a report

```mermaid
flowchart TD
    Check[Tracker checks position] --> Fix{Usable position?}
    Fix -->|No| Wait[Wait for another check]
    Fix -->|Yes| Due{First report or regular interval due?}
    Due -->|Yes| Send[Attempt private LoRa report]
    Due -->|No| AR{Adaptive Reporting enabled?}
    AR -->|No| Wait
    AR -->|Yes| Time{Minimum time elapsed?}
    Time -->|No| Wait
    Time -->|Yes| Moved{Displacement threshold reached?}
    Moved -->|No| Wait
    Moved -->|Yes| Send
    Send --> Anchor[Update reference point and timer]
```

**Example:** in Spacer with AR on, a fix 90 m away after 30 s can trigger an early report. Running a 100 m loop and ending only 10 m from the previous point does not qualify at that check. At 60 s the regular report is due regardless of displacement.

Each send attempt resets the reference point and timer. Try the sliders in **Symulacja warunków transmisji** to explore the rule. The [firmware notes](radio-evidence.md#adaptive-reporting) explain why a send attempt does not guarantee a fresh position on the phone.

[← Documentation](../README.md#documentation) · [Next: configure the radios →](pairing.md)
