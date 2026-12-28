# Luna RadioLink radio settings and airtime

**Design figures, not measurements.** This branch is unreleased and has not been tested on hardware. Neither the radio settings nor the GNSS timestamps establish usable range, position accuracy or battery life.

## Radio settings

Both Wio-SX1262 radios use the same [Luna RadioLink firmware](luna-radiolink.md). Android [Settings](architecture.md#tracker-settings) can change GPS sampling (G), reporting (T) and spreading factor (SF). Higher SF trades longer packets for better sensitivity, not guaranteed range. The [Setup Station presets](pairing.md#setup-station-profiles) all use SF7.

| Parameter | Value |
|---|---|
| EU centre frequency | 869.525 MHz |
| LoRa modulation | SF7–10, 250 kHz bandwidth, coding rate 4/5 |
| Framing | 16-symbol preamble, explicit header, payload CRC enabled |
| Configured transmit power | 5 dBm |
| Datagram size | Exactly 40 bytes, including protocol overhead |

This is a direct link. There are no relays. Before arming, check local frequency, bandwidth, radiated power and duty-cycle rules for the installation. Account for antenna gain and losses. A power setting is not a measurement of radiated power, and a holdoff is not a compliance test.

## Airtime budget

Android and firmware limit regular reports to **8%** of T. At SF7 one symbol lasts `2^7 / 250000 = 0.512 ms`; 68 payload symbols plus `16 + 4.25` preamble symbols give **45.184 ms**. Minimum T below is the shortest [available interval](luna-radiolink.md#settings-and-persistence) within budget, before alignment with G.

| SF | Airtime (ms) | Upper bound (ms) | TX holdoff (ms) | Post-report RX window (ms) | Min T (s) |
|---|---:|---:|---:|---:|---:|
| 7 | 45.184 | 50 | 600 | 400 | 1 |
| 8 | 85.248 | 90 | 1080 | 500 | 2 |
| 9 | 160.256 | 170 | 2040 | 600 | 3 |
| 10 | 300.032 | 310 | 3720 | 800 | 5 |

On startup and retune, firmware checks RadioLib’s airtime estimate against [these bounds](../firmware/main/settings.hpp) (calculated airtime minus 1 ms through the upper bound). Each radio delays transmission by **12 × the upper bound** at startup and after every transmit attempt, including commands, replies and failures. The holdoff uses the SF of that attempt. The Transmitter listens after each successful report for the window shown.

At **0.2 s** even SF7 would use 22.592% airtime and an SF10 packet would outlast the interval. This and the unsupported 5 Hz GPS option are for comparison only.

For the three SF7 presets, one report every **T** seconds gives:

| Profile | T | Reports per hour | Calculated airtime per hour | Share |
|---|---:|---:|---:|---:|
| `active` | 1 s | 3,600 | 162.6624 s | 4.5184% |
| `walk` (default) | 10 s | 360 | 16.2662 s | 0.4518% |
| `eco` | 300 s | 12 | 0.5422 s | 0.0151% |

These figures exclude [commands, retries and acknowledgements](luna-radiolink.md#commands-and-sf-recovery). Count them separately for each radio when evaluating total transmit time.

## What to measure

- **Radio:** record actual airtime per device, gaps between accepted reports, RSSI and SNR over a defined route. One reception does not establish reliable range. A counter gap alone is not a count of lost reports: other messages and restarts can also advance counters.
- **GNSS:** compare positions against known points. Millisecond timestamp resolution does not establish clock accuracy, spatial accuracy or the rate of new fixes. Track [fix age separately from contact](architecture.md#contact-and-fix-age).
- **Power:** measure Transmitter runtime and phone drain while the phone powers the Receiver. Check [GNSS standby and deep sleep](luna-radiolink.md#sampling-and-power) separately; report spacing alone does not determine either.

Use the [field checklist](field-test.md) to record results separately for each G/T/SF combination and mounting arrangement.
