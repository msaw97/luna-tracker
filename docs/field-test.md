# Evidence and field tests

[← Documentation](../README.md#documentation) · [Observations](#recorded-observations) · [Field checklist](#field-checklist) · [Interface checks](#interface-checks) · [Test record](#test-record)

A successful configuration readback, a received radio message and a fresh GPS fix are three different results. Record each separately.

## Recorded observations

| Check | Evidence | What remains unknown |
|---|---|---|
| Transmitter over USB | `SEEED_XIAO_S3`, Meshtastic `2.7.15.567b8ea`. Startup initially showed only a clock. Two later local snapshots contained coordinates with `LOC_INTERNAL`, `gps_mode=ENABLED` and `fixed_position=false`. No coordinates were recorded. | USB re-enumerated before a full follow-up interval. The L76K delivered a position, but accuracy, satellite count and updates during movement are unverified. |
| Original settings | GNSS 120 s, regular report 900 s, Adaptive Reporting enabled with a 30 s minimum. `LONG_FAST`, `region=UNSET`, `tx_enabled=true`. | This was not a 30 s reporting test. No Luna profile has been applied to the physical pair. |
| Pairing and radio link | The CLI has tests with simulated peers. The [board definition](https://github.com/meshtastic/firmware/blob/567b8ea/variants/esp32s3/seeed_xiao_s3/variant.h) selects the SX1262 and L76K drivers. | Neither proves two-way RF. Physical pairing, reception, field range and runtime are pending. |
| Android | The [browser simulator](luna-lab.html) uses synthetic observations. | Native USB, screen lock, background tracking, map packs and persisted walks are untested. |

## Field checklist

**Test without a dog first.** Start with the [Setup Station guide](pairing.md), not a faster simulator mode. Use the same `walk` profile throughout the baseline run. Agree on a maximum acceptable position age and a minimum walk duration before comparing setups.

### 1. Check both radio directions

- [ ] Complete the [supervised sequence](pairing.md#supervised-sequence). Require three direct non-location messages in each direction and successful post-restart verification. Investigate any miss before proceeding.
- [ ] Record the profile, firmware on both radios, antennas, mounting, power and any reported RSSI/SNR. Keep the Receiver stationary for the next test.

### 2. Verify movement and range

- [ ] Outdoors, orient the ceramic GNSS antenna skyward. Move only the Transmitter by at least 50 m. Check for two independently timed internal positions and a matching direction of movement at the Receiver.
- [ ] Verify advancing measurement timestamps and received `precision_bits`. Measure the gaps between reports rather than assuming the configured period was achieved. Without trustworthy timestamps, report reception gaps only.
- [ ] Repeat in open terrain and forest, then with the final enclosure and antenna placement. Record distance and losses by terrain. A single distant packet is not evidence of reliable coverage.
- [ ] Measure Transmitter runtime from full charge and phone drain while powering the Receiver. Allow a reserve beyond the longest planned walk. The [board has no validated charge measurement](radio-evidence.md#power-and-telemetry); a USB flag is not a percentage.
- [ ] Check actual transmit airtime before any faster experiment. Compare one variable at a time on the same route, keeping [duty enforcement](radio-evidence.md#airtime-budget) enabled.

### 3. Check Android and USB

Use a compatible reference client to test the phone and Receiver before the Luna APK exists. Repeat with the native client when available. Run only one serial client at a time.

- [ ] Record the phone model, Android version and client. In airplane mode, verify USB data and power with the screen locked for ten minutes, then for a whole walk. Repeat with low phone charge.
- [ ] Test permission denial, cable removal and reconnection. Distinguish loss of USB from radio silence and GPS loss. Verify that reconnecting does not duplicate positions or alerts.
- [ ] With the native app, rotate the screen during a walk and restart the app after saving. Check that the last known point, trail gaps and position age survive.
- [ ] Cold-start with empty caches in airplane mode. Check forest paths, roads, water and Polish labels at walking scale. Remove the map pack: the last point and compass should still work. Interrupt a pack update and verify recovery.

## Interface checks

Use **Symulacja** in the [offline prototype](luna-lab.html) for the scenarios below. These are checks of the displayed state, not tests of real sensors, elapsed time or the radio link.

| Scenario | Expected result |
|---|---|
| Normal contact | **Mapa** shows GPS age and radio contact separately. **Szukaj** distinguishes the turn from the absolute bearing. |
| Stale GPS, recent radio packet | The last known point remains visible and clearly historical. No invented movement. |
| Radio loss or USB disconnect | The warning identifies the affected link. Mode details remain available, but changes cannot be applied. |
| Missing phone position or first GPS fix | No distance or directional arrow without both positions. |
| Unreliable heading | Show a numeric azimuth instead of a turning arrow. |
| Mode confirmation timeout | Preserve the last confirmed settings as historical. Show the current mode as unknown and allow a manual retry. |

For **each** [tracking mode](architecture.md#tracking-modes-on-the-phone), preview and cancel a change. Then enable Adaptive Reporting and use the example sliders: test one second early, one metre short, both thresholds met and the regular deadline with no movement. Check that only a confirmed change persists when switching modes. Interrupt a pending change by disconnecting USB.

For outdoor usability, ask someone unfamiliar with the app to identify the last position, its age and the direction to turn within five seconds, one-handed in full sun. Repeat with stale GPS and after reconnection. Check TalkBack, 200% text and 48 dp touch targets on Android.

## Test record

Keep only aggregate results in Git. Exclude real routes, coordinates, identifiers, private configuration and raw packets. Leave unavailable measurements explicitly unknown.

| Record | Include |
|---|---|
| Conditions | Date, terrain, distance, antenna placement, enclosure, profile, firmware versions, phone and client |
| Radio | Unique reports sent and received where measurable, longest reception gap, RSSI/SNR and `air_util_tx` |
| Position | Median and 95th-percentile fix age, longest gap between fresh fixes, trusted time source |
| Endurance | Transmitter runtime, phone drain, locked-screen duration, interruptions and recovery |
| Decision | Pass, fail or not tested against the agreed age and runtime targets; next change to try |

[← Documentation](../README.md#documentation) · [Interpret radio results →](radio-evidence.md) · [Development milestones →](plan.md#milestones)
