# Luna RadioLink bench and field checks

[Documentation](../README.md#documentation) · [Hardware](luna-radiolink.md#board-connections) · [Power policy](tracker-power.md) · [Bench diagnostics](usb-protocol.md#bench-diagnostics)

[Commissioning](#android-commissioning) · [Updates](#ab-bench-checks) · [Settings](#settings-bench-checks) · [Power](#power-and-wake) · [Reception](#reception-and-latest-position) · [Field trial](#field-checklist) · [Record](#test-record)

**Checklist, not evidence of a pass.** The current firmware, including NVS and updates, needs physical validation. Start on an authorized test pair. [Prepare both boards](#1-prepare-the-pair) before applying power. Stop at a failed check and change one variable at a time.

## Isolate a fault

```mermaid
flowchart TD
    A{"USB READY?"} -->|No| B["Check port, permission and role"]
    A -->|Yes| C{"New report?"}
    C -->|No| D["Check power, pairing, antennas and period"]
    C -->|Yes| E{"New P fix?"}
    E -->|No| F["Check GPS interval, sky, UART and clock"]
    E -->|Yes| G["Check age, map and marker separately"]
```

| Symptom | Next check |
|---|---|
| USB setup cannot see a sleeping Transmitter | [Leave the cable connected and wait for timer wake](tracker-power.md#maintenance-while-asleep). `READY` applies to live reception on R only. |
| `S` reports continue but the point ages | Compare GPS and LoRa intervals. `S` is not a new fix. A `U` token indicates unverified fast output or configuration. |
| `QUEUED` but no matching `APPLIED` | [Reconnect and read state](usb-protocol.md#changing-settings). Never assume either success or rollback. |
| Reports stop under load | Compare RF and USB separately. Check [LINK and SAVE counters](usb-protocol.md#bench-diagnostics) on R before restarting it. |

## Android commissioning

- [ ] Follow the [phone checklist](phone-setup.md#bench-validation) on a dedicated test pair, first without any flash writes. Confirm USB grant denial, cancellation, target change rejection, reset and recovery before supervised commissioning.
- [ ] Verify a new pair after both restarts, then check separate Wi-Fi passwords. Exercise [signed USB maintenance](usb-update.md) independently of Wi-Fi.

## A/B bench checks

Use a dedicated test pair, a recovery plan, antennas and stable power. These checks require separate authorization. Use the [A/B layout](luna-radiolink.md#ab-firmware-layout), [signed updates](ota.md) with a test identity and this branch's Android APK.

- [ ] Verify first boot from A with blank OTA metadata and no dependency on a second image. Check that unarmed boards stay silent.
- [ ] Confirm Wi-Fi stays off with no password, on short presses and on ordinary boots. Check BOOT activation on each armed board, WPA2, role and read-only version display. Verify expiry after 180 seconds, restart and return to tracking.
- [ ] Test wrong role, same or older version, damaged file and a different signing key. Confirm the running build stays unchanged and there is no automatic retry. Check that no upload uses mobile data or a VPN.
- [ ] Exercise A → B and B → A using compatible test images. Check confirmation after startup and persistence across reset and deep-sleep wake. Verify pairing, settings and increasing counters without exporting secrets or positions.
- [ ] With a known-good previous slot, test a failed startup and a reset before confirmation. Confirm the previous slot boots and no unconfirmed image transmits. Test interrupted writing to the inactive slot separately.
- [ ] Check that an incompatible layout or unusable state stops normal operation without reinitializing the pair.

## Settings bench checks

Use an authorized [test pair](#1-prepare-the-pair) with **both boards updated**. Never downgrade to pre-CFG1 after custom changes. Stop on an unknown result; reconnect and check reports before another change.

- [ ] In **Map → Settings** (**Ustawienia**), preview offline. Try 0.2 s on each slider, mismatched intervals and an over-budget SF. Check warnings and disabled **Apply**. Suggestions should select a complete compatible combination without sending it.
- [ ] Follow the [CFG2 bench sequence](faster-tracking.md#bench-sequence). Check missing capabilities, the explicit probe with an old peer, boot at both UART speeds, a missing return wire, ongoing status without a fix and rollback to 1 Hz / 9600. Measure command slots and actual duty cycle before testing the fastest setting.
- [ ] Check that missing `CFG1`, no report, unchanged values and a pending request block changes. Cancel the confirmation and verify nothing changed.
- [ ] From `walk`, try GPS 30 s, LoRa 10 s, SF10. Confirm **Apply** and wait for `APPLIED`, not just `QUEUED`. Verify status between samples, a stale fix at 60 s of age with status continuing, and silence after 30 s without reports.
- [ ] Check [timing](radio-evidence.md#airtime-budget) at each SF and the ACK on the old SF. Test a lost command, lost ACK and Receiver reset during handover. Verify recovery on the actual SF after USB loss, no false confirmation from a report, and no scanning on ordinary signal loss.
- [ ] Verify startup from the legacy `profile` when `settings1` is absent, then persistence of custom settings across reset. With the phone disconnected, check `luna watch receiver` and `luna profile get` show custom values. Confirm a preset `SET` restores all three values.
- [ ] For fast GNSS, check a mixed RMC/GGA stream. A correct RMC cadence alone must not confirm fast mode. Require clean RMC-only output before accepting the change. Verify the legacy 1 Hz path separately.

## Power and wake

Measure the Transmitter at the battery **without USB charging**. USB changes the [sleep decision](tracker-power.md#cpu-and-radio-sleep). In this section G is the GPS interval and T is the LoRa period.

- [ ] **G = 60 s, T = 10 s:** confirm cold acquisition continues across early status reports. Check commands while GNSS is in standby and a switch back to G = 1 s. Measure light-sleep current.
- [ ] **Obscured sky:** check that the wake lead grows on a miss and an old slow lead ages out after four good wake cycles. Test continuous fallback at G = 30 s and 60 s, then recovery. No old position should repeat.
- [ ] **G = T = 60 s, then 300 s:** record GPIO1, first valid fix, reboot, TX, command window and counter reservations over multiple [timer cycles](tracker-power.md#one-timer-cycle), including a miss. Check handover after reboot.
- [ ] **Maintenance:** check that a pending reply, detected USB host or held maintenance button prevents deep sleep. Attach a cable after sleep entry, wait for the timer and test reconnection. Verify USB and Wi-Fi maintenance quiesce GNSS. Do not hold BOOT through reset.
- [ ] **Timing:** stress DIO1 and USB backpressure during flash writes and 5 Hz UART reception. Compare measured TX start/end, radio wake and command success for SF5–10. Verify the 2 ms launch margin on hardware.

## Reception and latest position

- [ ] On an authorized bench pair, compare otherwise identical Receiver builds with normal and boosted RX gain. Keep the Transmitter, antennas, mounting, settings and path fixed. Repeat at weak signal. Compare reports received against reports actually sent, longest outage, p95 fix age and phone current. Check reverse commands separately. Verify boosted gain after reset, command TX and SF changes.
- [ ] Pause USB reads for several reports, then resume. Allow for data already in transit. Check that the Receiver does not replay a queue, unsent reports expire and no earlier position follows a newer one. Repeat across `HELLO` and a confirmed settings change. Check for no catch-up RF burst at a counter reservation boundary.
- [ ] Force a full USB queue on a supervised bench. Verify no RF command starts if `QUEUED` cannot enter the driver. Delay terminal replies across the 2.5 s expiry. Compare `refusedUsb` and `expiredUsb` with the actual events.
- [ ] During a long NVS save, deliver a second packet. Verify continuous reception and the second packet’s own timestamp. Check a missed command slot before SPI staging and one after staging.
- [ ] With USB reading normally, stall just the Android UI. Verify the newest accepted point and actual age on resume, the full accepted count in enabled history, and no lost command result. Repeat with status after a fix and with the Receiver unplugged.

## Field checklist

Use a person to carry the Transmitter, not Luna. Keep a second person with the stationary Receiver. Restore **1 s / 10 s / SF7** (CLI: `walk`) and verify 1 Hz at 9600 before the trial. Agree on [acceptance criteria](#measure-range-and-endurance) first.

### 1. Prepare the pair

- [ ] With power off, check connectors and battery polarity. Fit an appropriate 868 MHz antenna to each radio before applying power. Check the L76K assembly on the Transmitter. Space the radios several metres apart.
- [ ] Follow the [firmware guide](luna-radiolink.md) and [Setup Station guide](pairing.md). Identify the two USB sockets, provision fresh boards, verify the roles and pair, and check [local radio limits](radio-evidence.md) before arming. Recheck the pair after a restart.
- [ ] With the Receiver on Setup Station USB, run `luna watch receiver`. Status (`S`) establishes radio contact without a position. Position (`P`) carries a measurement. Check the reported period, RSSI and SNR. The station summary does not show coordinates.
- [ ] After monitoring ends, check the return path with `luna profile get`. Test a change with `luna profile set active`, wait for the Transmitter’s acknowledgement and confirm the new period in subsequent reports. Restore and confirm `walk` with `luna profile set walk`. Stop on timeout: the outcome is unknown.

### 2. Test Android over USB

- [ ] Install the [local branch APK](installation.md#android-apk), check the phone clock and prepare an [offline map](offline-maps.md). Disconnect the computer. Use airplane mode with Wi-Fi off and a physical USB host phone. Close other serial clients and [connect only the Receiver](installation.md#connect-the-receiver).
- [ ] Test permission denial and explicit retry. Require a matching `READY` before reception. With the Transmitter off, a new USB session should wait for its first radio report, not show a live point or assume a period.
- [ ] Power the Transmitter outdoors with the GNSS antenna facing the sky. Distinguish the first radio contact from the first accepted fix. In **Connection**, check for at least two accepted measurements, which require advancing GNSS timestamps. Status alone can raise the packet count but must not move the marker.
- [ ] Move only the Transmitter at least 50 m in a known direction. Hold it there for another fix. Compare the displayed displacement and direction with the known movement. Record the error rather than assuming a tolerance.

### 3. Check loss and recovery

- [ ] After a fresh fix, turn off the Transmitter but leave USB connected. With `walk`, expect a stale fix at **20 s of measurement age** and radio silence at **30 s since the last accepted report**. These timers have different starting points. See [all thresholds](architecture.md#contact-and-fix-age).
- [ ] Restore power. A new status report can end radio silence but must not refresh the previous fix. Check that an advancing valid measurement restores the position independently.
- [ ] Unplug the Receiver. Expect a USB disconnect, not radio silence. Reattach and grant permission as needed. Check for a fresh handshake and no replayed points. Test deliberate disconnect and manual reconnect separately.
- [ ] Lock the screen for ten minutes. Look for evidence of multiple reports **during** the lock, not just an update on unlock. Mark the result unknown if the timing cannot be established. Repeat at low phone charge.

## Interface checks

- [ ] Cold-start offline with a saved map, then without one. Check marker placement, fix age and radio contact in both cases. Separately, interrupt an explicit pack download and confirm the previous map remains usable.
- [ ] Check Find outdoors. Without both positions, there should be no distance or arrow. Without reliable heading, use the numeric bearing rather than a turn instruction. Check the last point and its age in full sun, with large text and with TalkBack.

## Measure range and endurance

Agree on acceptable fix age, outage duration, coverage and runtime **before** the trial. Carry the Transmitter out and back, stopping for several periods at marked distances in open terrain and forest. Repeat with the final enclosure and antenna placement. Measure Transmitter runtime and phone drain with the Receiver attached for a full walk. A single distant reception is not a range result.

## Test record

Keep one aggregate record per run. Mark each check **pass**, **fail** or **not tested**. Unknown is not zero. Keep coordinates, routes, device identifiers, keys and raw traffic out of Git and public logs.

| Section | Record |
|---|---|
| Setup | Date, firmware and app revisions, phone model, Android version, G / T / SF |
| Conditions | Mounting, terrain, distances, duration, screen lock and phone charge |
| Contact | Reports sent and received, longest report gap, time without contact, RSSI and SNR |
| Position | Fix count, longest fix gap, median and p95 age at phone receipt, position error |
| Recovery | Command results, time to recover, reconnect behavior, observations during screen lock |
| Endurance | Transmitter energy per hour and per fresh fix, phone drain with Receiver, measured airtime per device |
