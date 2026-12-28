# Luna RadioLink radio settings and airtime

[Documentation](../README.md#documentation) · [LL1 frames](luna-radiolink.md#radio-wire-format) · [Power policy](tracker-power.md) · [Field tests](field-test.md)

**Design figures, not measurements.** The 8% report budget is a project constraint, not regulatory certification. No range, accuracy or battery-life claims follow from these calculations.

## Radio settings

Both Wio-SX1262 radios use the same [Luna RadioLink firmware](luna-radiolink.md). Android [Settings](architecture.md#tracker-settings) can change GPS sampling (G), reporting (T) and spreading factor (SF). Higher SF trades longer packets for better sensitivity, not guaranteed range. The [Setup Station presets](pairing.md#setup-station-profiles) all use SF7.

| Parameter | Value |
|---|---|
| EU centre frequency | 869.525 MHz |
| LoRa modulation | SF5–10, 250 kHz bandwidth, coding rate 4/5 |
| Framing | 16-symbol preamble, explicit header, payload CRC enabled |
| Configured transmit power | 5 dBm |
| Datagram size | Exactly 40 bytes, including protocol overhead |

This is a direct link. There are no relays. Before arming, check local frequency, bandwidth, radiated power and duty-cycle rules for the installation. Account for antenna gain and losses. A power setting is not a measurement of radiated power, and a holdoff is not a compliance test.

## RX Boosted Gain

**Receiver only, source firmware.** The USB-powered Receiver enables boosted gain in standby at startup and after each SF change. No Android action is required.

1. [RadioLib 8.0.0](https://github.com/jgromes/RadioLib/blob/8.0.0/src/modules/SX126x/SX126x_config.cpp#L297-L313) requests warm-start retention.
2. The [board driver](../firmware/main/main.cpp) reads SX1262 register `0x08AC` and requires `0x96`.
3. A mismatch fails startup or retuning rather than reporting success.

The aim is better reception of weak reports, potentially at a higher cost to the phone battery. It does **not** boost the battery-powered Transmitter's receive windows for commands. TX power, frame size, duty-cycle limits and listening windows are unchanged. Register readback is not a measurement of sensitivity or range. See the [comparison plan](field-test.md#reception-and-latest-position).

## Airtime budget

Android and firmware limit regular reports to **8%** of T. At SF7 one symbol lasts `2^7 / 250000 = 0.512 ms`; 68 payload symbols plus `16 + 4.25` preamble symbols give **45.184 ms**. Minimum T below is the shortest [available interval](luna-radiolink.md#settings-and-persistence) within budget, before alignment with G.

| SF | Airtime (ms) | Upper bound (ms) | TX holdoff (ms) | Post-report RX window (ms) | Min T (s) |
|---|---:|---:|---:|---:|---:|
| 5 | 14.752 | 15 | 173 | 140 | 0.2 |
| 6 | 25.664 | 30 | 360 | 300 | 0.4 |
| 7 | 45.184 | 50 | 600 | 400 | 0.8 |
| 8 | 85.248 | 90 | 1080 | 500 | 2 |
| 9 | 160.256 | 170 | 2040 | 600 | 3 |
| 10 | 300.032 | 310 | 3720 | 800 | 5 |

### Why the windows overlap

The holdoff prevents a **second transmission**, not listening. At SF7 the Transmitter can listen for 400 ms within its 600 ms holdoff. Do not add these times together.

```mermaid
sequenceDiagram
    participant T as Transmitter
    participant R as Receiver
    T->>R: Report at SF7
    Note over T: TX ends, holdoff starts
    Note over R: DIO1 marks receipt
    R->>T: Optional command starts at 100 to under 200 ms
    Note over T: Listen for up to 400 ms
    Note over T: Eligible to transmit after 600 ms
    T-->>R: Reply if a command was accepted
```

- **Bound check:** at startup and retune, RadioLib’s estimate must fall between calculated airtime minus 1 ms and the [upper bound](../firmware/main/settings.hpp).
- **SF6–10:** the holdoff is 12 × the upper bound. **SF5:** `ceil(11.5 × 15 ms) = 173 ms`, giving a nominal ceiling of `15 / (15 + 173) < 8%`.
- **Every attempt:** use the SF of that transmission, including commands, replies and failures. Observe a holdoff at startup too. [Command slots](luna-radiolink.md#commands-and-sf-recovery) vary with SF.

### Fastest setting

At **0.2 s** SF7 would use 22.592% airtime and SF6 would use 12.832%. Only SF5 is allowed (7.376%). There is just 12 ms of scheduling margin above 15 + 173 ms. An ACK consumes a TX opportunity and defers the next report. Verify on-air duration, actual gaps, command reliability and separate total duty cycles on hardware; do not infer them from the scheduler.

### CLI presets at SF7

For one report every **T** seconds, without interruptions:

| CLI preset | T | Reports per hour | Calculated airtime per hour | Share |
|---|---:|---:|---:|---:|
| `active` | 1 s | 3,600 | 162.6624 s | 4.5184% |
| `walk` (default) | 10 s | 360 | 16.2662 s | 0.4518% |
| `eco` | 300 s | 12 | 0.5422 s | 0.0151% |

These figures exclude [commands, retries and acknowledgements](luna-radiolink.md#commands-and-sf-recovery). Count them separately for each radio when evaluating total transmit time.

## What to measure

- **Radio:** record actual airtime per device, gaps between accepted reports, RSSI and SNR over a defined route. One reception does not establish reliable range. A counter gap alone is not a count of lost reports: other messages and restarts can also advance counters.
- **GNSS:** compare positions against known points. Millisecond timestamp resolution does not establish clock accuracy, spatial accuracy or the rate of new fixes. Track [fix age separately from contact](architecture.md#contact-and-fix-age).
- **Power:** measure Transmitter runtime and phone drain while the phone powers the Receiver. Check [GNSS standby and deep sleep](luna-radiolink.md#sampling-and-power) separately; report spacing alone does not determine either.

Use the [field checklist](field-test.md) for each G/T/SF combination and mounting arrangement. The [USB TX counter](usb-protocol.md#bench-diagnostics) includes driver work, so it cannot substitute for measured on-air duration.
