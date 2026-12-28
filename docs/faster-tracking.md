# Fast tracking from Android (CFG2)

**Source implementation, not a radio release.** The APK still contains signed Luna RadioLink 0.1.0, which cannot enable fast tracking. Both radios need a compatible build. There are no hardware measurements yet. Existing 1 s GPS / 10 s LoRa / SF7 defaults and all 188 CFG1 settings are unchanged.

## Settings

In **Map → Settings → Tracker**, choose the GPS interval, LoRa interval and spreading factor. Moving the sliders only previews the change. To unlock fast settings for this USB session, **check compatibility**: the Receiver must advertise CFG2 and get a matching authenticated reply from the paired Transmitter. The probe does not write settings. Then **Apply**, check the values and confirm. When starting from Eco, waiting for the next radio report can take five minutes per attempt. Only a matching `APPLIED` confirms the change. See [LL1](luna-radiolink.md#local-usb-interface) for the wire format.

The [extension table](../firmware/main/settings.hpp) uses only previously unused tail IDs. The phone and Setup Station recognize precisely these combinations in addition to legacy settings. Values below are targets, not measurements.

| ID | GPS | LoRa | SF | Reports/s | Report airtime |
|---:|---:|---:|---:|---:|---:|
| 244 | 0.2 s | 1 s | 7 | 1 | 4.5184% |
| 245 | 0.2 s | 0.8 s | 7 | 1.25 | 5.648% |
| 246 | 0.5 s | 1 s | 7 | 1 | 4.5184% |
| 247 | 0.5 s | 0.5 s | 6 | 2 | 5.1328% |
| 248 | 0.2 s | 0.4 s | 6 | 2.5 | 6.416% |
| 249 | 0.2 s | 0.2 s | 5 | 5 | 7.376% |
| 250 | 0.2 s | 1 s | 6 | 1 | 2.5664% |
| 251 | 0.2 s | 0.4 s | 5 | 2.5 | 3.688% |
| 252 | 0.2 s | 2 s | 8 | 0.5 | 4.2624% |
| 253 | 0.2 s | 3 s | 9 | 0.333… | 5.342% |
| 254 | 0.2 s | 5 s | 10 | 0.2 | 6.00064% |
| 255 | 0.2 s | 10 s | 7 | 0.1 | 0.45184% |

**Start at 0.2 s / 1 s / SF7.** This can reduce the wait from the latest fix to the next packet without increasing radio traffic relative to `active`. Then try 0.2 s / 0.8 s / SF7 for 25% more reports. A packet holds **at most one new fix**. Neither the map nor history interpolates missing positions. Faster sampling is not a guarantee of higher accuracy. Lower SF reduces link margin. A faster setting may consume more power or produce longer gaps in poor coverage.

## GNSS

[The XIAO L76K module](https://wiki.seeedstudio.com/get_start_l76k_gnss/#specification) defaults to 1 Hz and supports up to 5 Hz. [Quectel L76K protocol v1.1, §§2.3.1–2.3.3, pp. 22–24](https://files.waveshare.com/upload/d/dd/Quectel_L76K_GNSS_Protocol_Specification_V1.1.pdf) requires **one NMEA sentence type and 115200 baud** below 1000 ms. Longer settings remain sampling/power policy, not hardware output rates.

Verify the return wire (D6/GPIO43 → L76K RX) as well as L76K TX → D7/GPIO44. The [driver](../firmware/main/gnss.cpp) discovers 9600 or 115200 baud after boot or wake. For fast tracking it selects RMC only (`PCAS03`), changes baud (`PCAS01`) and checks reception before changing cadence (`PCAS02`). On return it measures 1 Hz before restoring 9600. Commands are volatile; there is no module flash save. An ordinary 1 Hz stream at 9600 requires no command.

The driver requires recent checksummed RMC and checks both delivery intervals and, for timed fixes, UTC increments. Require two matching intervals and their span; for fast, untimed evidence require four intervals and their span. Void sentences may verify cadence but cannot produce a position. Reject implausible forward UTC jumps against monotonic elapsed time from the previous accepted fix. A sustained unsupported cadence can trigger corrective commands with backoff. The UART loop drops stale batches after stalls. The [scheduler](../firmware/main/node.cpp) gives a rate change up to 15 seconds before reverting to the previous target. A write to the UART is never proof of application. T keeps an optional `restore1` marker in NVS across interrupted rate changes. A return to legacy settings requires measured 1 Hz at 9600 before clearing that marker. If recovery is still pending, even a subsequent legacy-to-legacy request must fail rather than claim success. While verifying, status reports keep the old SF and cannot resolve the Receiver's pending handover. On boot or loss of cadence, fast profiles report an unverified stream rather than inventing a position. A missing GPS stream, radio silence and a USB disconnect are different conditions.

### Baseline host study: how fresh could a fix be?

A temporary host probe fed synthetic RMC to the unmodified `dd6c048` parser and scheduler in `active`. With the first report at 1600 ms, it swept the first sentence offset from 0 to G−1 ms in 1 ms steps, using the same clock for fix and arrival. These are **phase-only** results, not measured GNSS-to-phone latency.

| RMC rate | Median wait at TX | 95th percentile | Maximum |
|---:|---:|---:|---:|
| 1 Hz | 499.5 ms | 949 ms | 999 ms |
| 2 Hz | 249.5 ms | 474 ms | 499 ms |
| 5 Hz | 99.5 ms | 189 ms | 199 ms |

This excludes module latency, UART delivery, airtime, flash, USB, clock error and rendering. At each rate an ideal simulated hour with 2 ms scheduler ticks, immediate successful delivery and no commands produced 3,600 distinct positions and 3,600 Receiver counter saves.

## Radio and recovery

The full authenticated 40-byte frame, 869.525 MHz, BW250, CR 4/5, preamble 16, explicit header, CRC and 5 dBm remain unchanged. The [8% regular report budget](radio-evidence.md#airtime-budget) is a project constraint, not regulatory certification. Check actual occupied bandwidth, radiated power, local rules and total TX per device including commands, replies and retries before RF operation.

- **SF7:** 45.184 ms on air. Every 200 ms would consume 22.592%; even 500 ms needs 9.0368%. The 600 ms holdoff starts after TX. 800 ms accommodates the holdoff, overlapping 400 ms listen window and four 200 ms sample periods.
- **SF6:** 25.664 ms, 360 ms post-TX holdoff, 300 ms listen window. Command starts 80–175 ms after reception. Pair 400 ms with 200 ms GPS and 500 ms with 500 ms GPS.
- **SF5:** 14.752 ms on air, 173 ms post-TX holdoff and 140 ms listen window. Commands start 45–90 ms after reception. A missed window is skipped, never extended. An ACK takes a TX opportunity and defers the next report. Neither ACKs for every position nor automatic SF changes on weak signal are used.

Changes use the old SF for the command and ACK. The Receiver retains both listening hints across a restart. `settings2` keeps CFG2 IDs out of `settings1`. Before changing back to CFG1 firmware or an older app, restore **1 s / 10 s / SF7** with the current app or the station's `walk` preset. Wait for `APPLIED`, then verify subsequent reports and GPS operation after a restart. An old slot cannot understand fast telemetry, SF5/6 or a UART left at 115200. Do not downgrade an unresolved handover, erase state or restore counters.

## Bench sequence

1. With separate approval, check the wiring, actual UART rates, cold boot, wake and recovery. Confirm a missing return wire cannot lead to a false `APPLIED`. Check an old Receiver, an old Transmitter, reconnect, dropped commands, lost ACKs, interrupted handover and power loss. Verify return to 1 Hz / 9600 and SF7 first.
2. Compare `active` against IDs 244 and 245; then evaluate SF6, then SF5 at short range. Measure TX duration, window alignment, flash stalls and wear. At 0.8 s the Receiver can commit 4,500 report counters/hour; at 0.2 s, 18,000. Persist each accepted counter before exposure to USB. Verify reception and optional history with the phone locked. Do not treat Meshtastic measurements as LL1 evidence.
3. [Field comparison](field-test.md) with a person and identical mounting: median and p95 fix age at phone receipt, longest gap, time without contact, command success and recovery time, RSSI/SNR, power and actual airtime. Compare loss using transmitted report counts, not raw counter gaps. Keep only aggregate diagnostics. Prefer a faster setting only if fresh fixes arrive sooner without worse outages or failed recovery.

[Receiver boosted gain](radio-evidence.md#rx-boosted-gain) and [latest-position priority](luna-radiolink.md#latest-position-priority) are independent of CFG2. Both apply to legacy and fast profiles in the new source, not the bundled 0.1.0 radio image. They do not increase TX power or authorize extra transmissions.
