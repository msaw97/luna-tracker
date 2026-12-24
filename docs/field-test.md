# Evidence and field tests

[← Documentation](../README.md#documentation) · [Observations](#recorded-observations) · [Integration](#field-checklist) · [Android](#4-test-android-over-usb) · [Field trials](#5-measure-range-and-endurance) · [Interface checks](#interface-checks) · [Test record](#test-record)

A successful configuration readback, a received radio message and a fresh GPS fix are three different results. Record each separately.

## Recorded observations

| Check | Evidence | What remains unknown |
|---|---|---|
| Transmitter over USB | `SEEED_XIAO_S3`, Meshtastic `2.7.15.567b8ea`. `LOC_INTERNAL`, `gps_mode=ENABLED`, `fixed_position=false`. The local snapshot reported `time`, not a measurement timestamp. No coordinates were recorded. | A snapshot alone cannot establish GPS freshness. |
| Live GNSS · 2026-12-23 | During a 310 s [tracker observation](pairing.md#live-observation), two valid locked GPS publications arrived at +82.6 s and +206.7 s, each reporting 7 satellites. GNSS timestamps advanced by **124 s**. USB remained connected throughout. | One interval confirms updating GPS, not sustained cadence, accuracy, movement, battery operation or LoRa delivery. |
| Original settings | Factory `CLIENT`, GNSS 120 s, regular report 900 s, Adaptive Reporting enabled with minima of 30 s and 100 m. `LONG_FAST`, `region=UNSET`, `tx_enabled=true`. | These are the initial factory settings, not the later `walk` test. |
| Setup Station USB · 2026-12-24 | `luna status` and `luna inspect` read both distinct XIAOs (`2886:0059`): `SEEED_XIAO_S3`, firmware `2.7.15.567b8ea`, factory `CLIENT`, `UNSET`, `LONG_FAST`, GPS enabled, intervals 120/900 s. Two factory primaries, no external favorite on the intended Receiver. No settings changed. | USB aliases follow sockets, not roles. This readback is not a pairing or RF test. |
| Pairing and RF · 2026-12-24 | `walk`, EU_868 slot 1, LONG_FAST, 5 dBm. Three direct messages each way. At the Receiver: −25 dBm, SNR 5.8–6.0 dB. At the Transmitter: −26 to −25 dBm, SNR 6.5–6.8 dB. After `TRACK` and USB re-enumeration, `luna verify` confirmed both profiles, private channel, GPS on Transmitter only and one external favorite. | Bench check, not range or endurance. |
| Live positions over LoRa · 2026-12-24 | Only the Receiver on USB. Shortened `luna watch receiver` run: six position reports, **four** with increasing in-session GNSS timestamps. For those four: 59.7–60.4 s between arrivals, median fix age at arrival 9 s (3–20 s), 15–19 satellites reported. | Two startup measurements did not pass the time check. Estimated move ~10 m, reported displacement 31 m. Neither accuracy nor the controlled 50 m test is established. |
| Android builds and offline tests | Debug and unsigned release builds; offline tests for [protocol](meshtastic-protocol.md), USB policy, two independent clocks, search geometry and PMTiles. The Kotlin archive reader accepted a [public Łódź pack](offline-maps.md). | Builds and tests alone do not prove live reception. Walk persistence is not implemented. |
| Android USB and LoRa · 2026-12-24 | [Android 16 USB Host AVD](installation.md#isolated-usb-host-image-experimental): boot, debug install, Polish navigation and missing-Receiver state checked. With supervised passthrough of one physical XIAO Receiver, the app automatically selected the sole non-self favorite without UI confirmation, received fresh GNSS fixes over LoRa and showed radio contact and fix age separately. | Not a physical phone test. OTG power, heading, screen lock and field accuracy remain unverified. |
| Android maps · 2026-12-24 | The same guest rendered bundled Pomorskie with Luna’s marker, then downloaded and activated the real Gdańsk pack from BBBike. | This does not establish coverage or accuracy in the field. |

## Field checklist

**First end-to-end test:** L76K → battery-powered Transmitter → private LoRa → Receiver → USB → Android reference client. Prove the radio path on the Setup Station first, then change only the USB host. The [native Luna client](plan.md#milestones) gets a separate acceptance run. The browser simulator cannot receive live packets.

Use a person to carry the Transmitter, not Luna. Stop at the first failed check and [resolve it](pairing.md#failure-and-recovery) before changing another part of the system.

### 1. Inspect the Transmitter alone

- [ ] Follow the [antenna and USB checks](pairing.md#before-usb). Label the board and its USB socket. Close other serial clients and [read the local snapshot](pairing.md#inspect-one-board-on-linux). USB detection alone does not identify the firmware or test GPS.
- [ ] Confirm `SEEED_XIAO_S3`, firmware `2.7.15.567b8ea`, GPS enabled and no fixed position. For a first pairing expect `region=UNSET`. Record the original intervals without writing a profile or selecting a region.
- [ ] Outdoors, point the ceramic antenna skyward. Check for `internal_position_candidate=true` with `luna status tracker --json`. A snapshot can be cached: use `luna watch tracker --seconds 300` to confirm at least two advancing measurement timestamps.

### 2. Pair and check both radio directions

- [ ] Identify the Receiver separately with the same probe and a second data cable. Check the board and firmware match. Reconnect both to distinct, verified ports, secure backups and run `inspect`. Do not assume port numbers survive a restart.
- [ ] Use the [supervised sequence](pairing.md#supervised-sequence) in an interactive terminal. Keep [profile `walk`](pairing.md#setup-station-profiles) throughout: GPS 30 s, regular report 60 s, Adaptive Reporting off. Stage the private pair and read it back before enabling `EU_868`. Restart both boards after each write phase.
- [ ] Require **3/3 direct non-location messages in each direction**. Record RSSI/SNR. Only then approve `TRACK` in the same test session. After restart, require `verify` to confirm both configurations and the Receiver’s single external favorite.

### 3. Prove live positions on the Setup Station

Use [`luna watch receiver --seconds 600`](pairing.md#live-observation) after verification. Unlike `luna status` and `luna verify`, it listens for live packets and does not count startup node records as new fixes. Keep the Setup Station clock synchronized.

- [ ] Leave only the stationary Receiver connected by USB. Run the Transmitter on its own battery outdoors. Accept only unique, live `POSITION_APP` packets from the selected Transmitter on the private channel. Exclude local heartbeats, cached nodes and duplicates.
- [ ] Wait for a baseline fix. Move only the Transmitter at least 50 m in a known direction and hold it there for another fix. Require two positions consistent with that movement and **advancing GNSS timestamps**. Check `precision_bits` and record reception gaps. Without trustworthy measurement times, report reception only and leave freshness unverified.
- [ ] Switch off the Transmitter while keeping the Receiver connected. Verify that the time since its last packet increases. Restore power and distinguish the first new packet from the first new GPS measurement. Neither USB activity nor a repeated measurement timestamp proves a new fix.

### 4. Test Android over USB

- [ ] Close the desktop client. Connect the Receiver directly to the phone with a USB data cable. In airplane mode, grant USB access to one compatible reference client. Repeat the 50 m test. No Setup Station, Bluetooth or network should be needed.
- [ ] Lock the screen for ten minutes. Verify several distinct packets **received during the lock**, not just a point on unlock. If the client cannot show that evidence, mark the result unknown. Record the phone model, Android version and client.
- [ ] Test USB permission denial, cable removal and reconnection separately from Transmitter power loss. Require recovery without duplicate points. If only Android fails, recheck OTG power, cable and client before changing either radio.

### 5. Measure range and endurance

- [ ] Agree on the required range, maximum position age, longest tolerable outage and minimum runtime before scoring a route. Keep the same profile and mounting. Have one person stay with the Receiver and another carry the Transmitter out and back.
- [ ] Start nearby, then stop at marked distances in open terrain and forest. Observe several reporting periods at each stop, including the return leg. Repeat with the final enclosure and antenna placement. A single distant packet is not evidence of reliable coverage.
- [ ] Repeat the locked-screen test for a full walk and at low phone charge. Measure Transmitter runtime from full charge and phone drain while powering the Receiver. Allow a reserve beyond the longest planned walk. The [board has no validated charge measurement](radio-evidence.md#power-and-telemetry).
- [ ] Save an aggregate [test record](#test-record) per run. Check actual transmit airtime before any faster experiment. Change one variable at a time on the same route, keeping [duty enforcement](radio-evidence.md#airtime-budget) enabled.

### 6. Repeat with the native Luna client

- [ ] Check [automatic USB connection](installation.md#connect-the-receiver) on resume and attachment. Grant USB access. Expect automatic selection of the sole external favorite on each startup, including after reattachment. After USB denial, failed startup or **Rozłącz**, require explicit retry.
- [ ] After [replay tests](plan.md#milestones), repeat steps 4–5 with the Luna APK on the same phone and route. Compare position age, reception gaps and phone drain. Verify distinct USB, radio and stale GPS warnings and recovery without duplicate alerts. For `walk` (60 s), expect a stale fix at 120 s of age and radio silence at 180 s [without a packet](plan.md#loss-of-contact).
- [ ] Rotate the screen during reception. Once walk storage exists, restart after saving and check that the last known point, trail gaps and position age survive.
- [ ] Cold-start in airplane mode with a bundled or saved [offline map](offline-maps.md). Check forest paths, roads, water and Polish labels at walking scale. Test without a pack: the last point and compass should still work. Separately, interrupt an explicit pack download and verify that the previous map remains usable.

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
