# Luna Link radio settings and airtime

**Design figures, not measurements.** This branch is unreleased and has not been tested on hardware. Neither the radio settings nor the GNSS timestamps establish usable range, position accuracy or battery life.

## Fixed radio settings

Both Wio-SX1262 radios use the same [Luna Link firmware](luna-link.md). The [Setup Station](pairing.md) can change the reporting period, not the modem settings.

| Parameter | Value |
|---|---|
| EU centre frequency | 869.525 MHz |
| LoRa modulation | SF7, 250 kHz bandwidth, coding rate 4/5 |
| Framing | 16-symbol preamble, explicit header, payload CRC enabled |
| Configured transmit power | 5 dBm |
| Datagram size | At most 40 bytes, including protocol overhead |
| Minimum transmit holdoff | 600 ms on each radio, including at boot and after each transmit attempt |

This is a direct link. There are no relays. Before arming, check local frequency, bandwidth, radiated power and duty-cycle rules for the installation. Account for antenna gain and losses. A power setting is not a measurement of radiated power, and a holdoff is not a compliance test.

## Airtime budget

At SF7 and 250 kHz, one symbol lasts `2^7 / 250000 = 0.512 ms`. With the framing above, a 40-byte datagram uses 68 payload symbols and `16 + 4.25` preamble symbols. The theoretical maximum airtime is **88.25 × 0.512 ms = 45.184 ms** per datagram.

The table assumes exactly one maximum-size report every **T** seconds for one hour. It counts only the Transmitter’s position or status reports.

| Profile | T | Reports per hour | Calculated airtime per hour | Share |
|---|---:|---:|---:|---:|
| `active` | 1 s | 3,600 | 162.6624 s | 4.5184% |
| `walk` (default) | 10 s | 360 | 16.2662 s | 0.4518% |
| `eco` | 300 s | 12 | 0.5422 s | 0.0151% |

Include profile requests, retries and acknowledgements when evaluating each radio’s total transmit time. The 600 ms holdoff also applies to that traffic. A queued change can take time because the Receiver waits for a report before sending a request. Count a change as confirmed only after a matching acknowledgement.

## What to measure

- **Radio:** record actual airtime per device, gaps between accepted reports, RSSI and SNR over a defined route. One reception does not establish reliable range. A counter gap alone is not a count of lost reports: other messages and restarts can also advance counters.
- **GNSS:** compare positions against known points. Millisecond timestamp resolution does not establish clock accuracy, spatial accuracy or the rate of new fixes. Track [fix age separately from contact](architecture.md#contact-and-fix-age).
- **Power:** measure Transmitter runtime and phone drain while the phone powers the Receiver. Report spacing alone does not determine either.

Use the [field checklist](field-test.md) to record results separately for each profile and mounting arrangement.
