# Luna RadioLink bench and field checks

**Not yet tested on hardware or released.** This is a checklist, not a test record. The current NVS settings and OTA paths still need bench and field validation. A USB handshake, a radio report and a fresh GNSS measurement are three different results. Record each separately.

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
- [ ] With G = 60 s, T = 10 s, check cold acquisition, status-only reports, command reception while GNSS is in standby, and a switch to G = 1 s. Check that the wake lead shrinks only after four good cycles and grows on a miss. Test loss of fix, obscured sky, the continuous fallback at 30 s and 60 s, and recovery. Confirm no old position is repeated.
- [ ] For G = T = 60 s and 300 s, verify [timer sleep](luna-radiolink.md#sampling-and-power) without USB: time GPIO1, first valid fix, reboot, TX, command window and counter reservations over multiple cycles including a missed acquisition. Verify no premature sleep on a pending reply, active USB or held BOOT. Check attach/reconnect during sleep and handover after a reboot. Observe the actual light-sleep current with unequal G and T.
- [ ] Stress DIO1 timing and USB backpressure while writing flash and receiving UART at 5 Hz. Compare measured TX start/end, radio wake and command success for SF5–10. Verify the 2 ms launch margin on hardware. Check both USB and Wi-Fi maintenance entry with GNSS powered down. Restore **1 s / 10 s / SF7** and verify 1 Hz at 9600 before the field trial.

## Reception and latest position

- [ ] On an authorized bench pair, compare otherwise identical Receiver builds with normal and boosted RX gain. Keep the Transmitter, antennas, mounting, settings and path fixed. Repeat at weak signal. Compare reports received against reports actually sent, longest outage, p95 fix age and phone current. Check reverse commands separately. Verify boosted gain after reset, command TX and SF changes.
- [ ] Pause USB reads for several reports, then resume. Allow for data already in transit. Check that the Receiver does not replay a queue, unsent reports expire and no earlier position follows a newer one. Repeat across `HELLO` and a confirmed profile change. Check for no catch-up RF burst at a counter reservation boundary.
- [ ] With USB reading normally, stall just the Android UI. Verify the newest accepted point and actual age on resume, the full accepted count in enabled history, and no lost command result. Repeat with status after a fix and with the Receiver unplugged.

## Field checklist

Use a person to carry the Transmitter, not Luna. Start with `walk` (10 s). Keep a second person with the stationary Receiver. Stop at the first failure and change one thing at a time.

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

Keep one aggregate record per run. Include date, build revisions, phone and Android version, GPS and report intervals, SF, mounting, terrain, distances and duration. Record gaps between reports and between fixes, fix ages, position errors, locked-screen behavior, power use and recovery. Mark each check **pass**, **fail** or **not tested**; leave missing measurements unknown. Keep coordinates, routes, device identifiers, keys and raw traffic out of Git and public logs.
