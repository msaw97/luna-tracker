# Meshtastic timing and radio limits

[← Documentation](../README.md#documentation) · [Adaptive Reporting](#adaptive-reporting) · [Airtime](#airtime-budget) · [Power](#power-and-telemetry) · [Verification](#verification)

These notes describe [Meshtastic firmware 2.7.15.567b8ea](https://github.com/meshtastic/firmware/blob/567b8ea1c2b2d100c24b0d6cbc437ec89fae0a56/version.properties). They explain the firmware’s behavior, not measured performance. Follow the [Setup Station guide](pairing.md#setup-station-profiles) for supported CLI profiles and the [architecture guide](architecture.md#tracking-modes-on-the-phone) for simulator targets.

## Three different intervals

| Parameter | Meaning |
|---|---|
| `gps_update_interval` | Target time between local GNSS position updates. It does not schedule radio packets. |
| `position_broadcast_secs` | Regular reporting interval. A report can contain an older fix. |
| `broadcast_smart_minimum_interval_secs` | Earliest movement-triggered send, subject to displacement and a usable position. |

For example, the [original Transmitter settings](field-test.md#recorded-observations) do **not** imply a new position every 30 s. At 5 m/s, a minute-old point can already be 300 m behind Luna.

### GPS acquisition

Use explicit seconds. [Defaults](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/Default.h#L11-L21) are 120 s for GNSS and 900 s for regular reporting. Zero does not disable GPS: scheduling falls back to 120 s, while the [one-argument helper](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/Default.cpp#L5-L17) used in GPS power logic falls back to 900 s.

[Search scheduling](https://github.com/meshtastic/firmware/blob/567b8ea/src/gps/GPSUpdateScheduling.cpp#L30-L86) compensates for acquisition time. Its search timeout of at least 900 s is not a minimum reporting interval. [Intervals of 10 s or less](https://github.com/meshtastic/firmware/blob/567b8ea/src/gps/GPS.cpp#L1122-L1193) keep GNSS active but do not guarantee a fix rate. Longer intervals can add a post-lock hold of up to 20 s.

### Regular reports

The awake periodic loop normally checks every 5 s. This is not a delivery guarantee or a minimum for GPS callbacks. The three-minute [reply throttle](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.cpp#L278-L291) does not apply to broadcasts.

- `TRACKER` uses the requested interval without a separate 30 s or 60 s lower bound in this loop. The [CLI limits](../tools/presets.py) are deliberately more conservative.
- `CLIENT` and `CLIENT_MUTE` [scale the interval](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/Default.cpp#L38-L49) by [online node count](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/Default.h#L54-L85). With ten or fewer nodes the factor is 0.6: 60 s becomes 36 s, typically about 40 s on periodic checks. The Luna Receiver does not share positions or [relay floods](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/FloodingRouter.cpp#L129-L133).
- Periodic sends require channel use below [40% for a tracker or 25% for a client](https://github.com/meshtastic/firmware/blob/567b8ea/src/airtime.h#L70-L72). This channel occupancy check is separate from the per-radio transmit limit.

## Adaptive Reporting

The [decision diagram](architecture.md#when-to-send-a-report) shows when time **and** displacement allow an early report. The API still uses the original Meshtastic field names:

| CLI field | Firmware field |
|---|---|
| `smart` | `position_broadcast_smart_enabled` |
| `smart_s` | `broadcast_smart_minimum_interval_secs` |
| `smart_m` | `broadcast_smart_minimum_distance` |

**Set [both thresholds](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/generated/meshtastic/config.pb.h#L388-L395) even when disabled.** The [periodic loop](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.cpp#L393-L457) checks the switch, but [GPS publication](https://github.com/meshtastic/firmware/blob/567b8ea/src/gps/GPS.cpp#L1059-L1073) calls a [second path](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.cpp#L475-L512) without that check. Both share the last position and timer.

With Adaptive Reporting off, [pair.py](../tools/pair.py) sets the time threshold to the regular period. This prevents earlier movement attempts on `TRACKER`, not timing jitter. Zero thresholds fall back to [30 s and 100 m](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.h#L68-L76). Event builds impose a 300 s minimum.

## Airtime budget

The firmware’s [EU_868 region](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/RadioInterface.cpp#L42-L56) uses 869.400–869.650 MHz with a 10% duty limit: **360 s of transmission per hour per radio**, including retries and relays. Keep [duty enforcement](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/Router.cpp#L296-L315) enabled. Check Polish requirements and antenna gain separately.

- **Frequency:** [slot 1 with no offset or override](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/RadioInterface.cpp#L572-L598) gives a centre frequency of 869.525 MHz. The [supported presets](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/RadioInterface.cpp#L496-L510) use 250 kHz bandwidth and coding rate 4/5: SF11 for `LONG_FAST`, SF9 for `MEDIUM_FAST`.
- **Power:** use a low explicit value. [Zero requests the regional default of 27 dBm](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/RadioInterface.cpp#L559-L573), not zero output. The [SX126x default cap](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/SX126xInterface.cpp#L12-L19) is 22 dBm.

**Illustrative calculation:** with `LONG_FAST`, a [16-symbol preamble](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/RadioInterface.h#L90) and [55 bytes including the mesh header](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/RadioInterface.cpp#L233-L243), one report takes [about 0.64 s](https://github.com/meshtastic/firmware/blob/567b8ea/src/platform/portduino/SimRadio.cpp#L349-L364). Divide that duration by the reporting interval to estimate the duty share for positions alone.

| Report interval | Reports per hour | Estimated share |
|---:|---:|---:|
| 60 s | 60 | 1.1% |
| 30 s | 120 | 2.1% |
| 10 s | 360 | 6.4% |
| 5 s | 720 | **12.8% — over budget** |

This explains the simulator’s 10 s target for **Aktywny**: it is the shortest whole multiple of the nominal 5 s polling period that fits this example. Measure actual frame size, reception and Transmitter `air_util_tx` before considering faster profiles. The estimates do not justify relaxing CLI validation.

Earlier bench proposals with 10 s GPS and either a 30 s fixed report or a 120 s regular report with a 30 s / 50 m trigger are research ideas only. Neither is an accepted Setup Station profile.

## Power and telemetry

- **Sleep:** [normal initialization](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/NodeDB.cpp#L745-L769) uses 60 s Bluetooth wait, 300 s light sleep and 10 s minimum wake. These are not position timers. A [power-saving tracker](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.cpp#L375-L402) schedules deep sleep roughly 5 s after a send for the regular interval, plus wake and reacquisition time. Remote access can lapse.
- **Telemetry:** the [initial device interval](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/NodeDB.cpp#L928-L969) is `MAX_INTERVAL`. Changing the role to `TRACKER` sets 3600 s. The power interval starts at zero, which falls back to 3600 s before scaling. With the [default primary only](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/NodeDB.cpp#L323-L337), nonzero values are raised to at least 1800 s before scaling. [Device broadcasts require enablement](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/Telemetry/DeviceTelemetry.cpp#L19-L43). [60 s phone updates](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/Telemetry/DeviceTelemetry.h#L47-L50) are not Transmitter heartbeats.
- **Battery:** [power telemetry](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/Telemetry/PowerTelemetry.cpp#L50-L82) requires an enabled sensor. The [XIAO battery pin is −1](https://github.com/meshtastic/firmware/blob/567b8ea/variants/esp32s3/seeed_xiao_s3/variant.h#L39-L57). [101](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/Telemetry/DeviceTelemetry.cpp#L98-L103) is not a percentage. Measure runtime directly.

## Verification

**Configuration.** The [USB snapshot](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/PhoneAPI.cpp#L316-L334) describes the connected board and can substitute defaults such as `ls_secs`. Reading the Receiver does not confirm a Transmitter change. Set the role first, [preserve unrelated position fields](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/AdminModule.cpp#L632-L672) and [read the Transmitter back](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/AdminModule.cpp#L1001-L1021) after reboot. A delivery ACK is insufficient. Remote changes would require [explicit admin authorization](https://meshtastic.org/docs/configuration/remote-admin/) and a [valid session](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/AdminModule.cpp#L83-L141), not just channel membership.

**Position precision.** Automatic broadcasts use the [first channel with explicit nonzero precision](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.cpp#L330-L355). Only the Transmitter’s private primary should use `module_settings.position_precision=32` after activation. [Factory precision 13](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/Channels.cpp#L128-L141) means roughly 5.8 km latitude cells. [32 removes truncation](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.cpp#L192-L205), not GNSS error.

**Freshness.** [Coordinate validity](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/NodeDB.cpp#L1989-L1992) does not check age. The CLI includes `TIMESTAMP` alongside `DOP` and `SATINVIEW` rather than relying on [default flags](https://github.com/meshtastic/firmware/blob/567b8ea/src/mesh/NodeDB.cpp#L694-L698). Verify advancing [GNSS timestamps](https://github.com/meshtastic/firmware/blob/567b8ea/src/gps/GPS.cpp#L1754-L1763), not [packet `time`](https://github.com/meshtastic/firmware/blob/567b8ea/src/modules/PositionModule.cpp#L205-L252).

Meshtastic configuration guides: [Position](https://meshtastic.org/docs/configuration/radio/position/) · [LoRa region and modem presets](https://meshtastic.org/docs/configuration/radio/lora/). For version-specific behavior, use the firmware sources linked above.

[← Documentation](../README.md#documentation) · [Record a field test →](field-test.md#test-record)
