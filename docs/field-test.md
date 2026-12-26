# Luna Link bench and field checks

**Not yet tested on hardware or released.** This is a checklist, not a test record. A USB handshake, a radio report and a fresh GNSS measurement are three different results. Record each separately.

## A/B bench checks

Use a dedicated test pair, a recovery plan, antennas and stable power. These checks require separate authorization and an update tool or test harness. The [firmware layout](luna-link.md#ab-firmware-layout) alone does not deliver updates.

- [ ] Verify first boot from A with blank OTA metadata and no dependency on a second image. Check that unarmed boards stay silent.
- [ ] Exercise A → B and B → A using compatible test images. Check confirmation after startup and persistence across reset and Eco wake. Verify pairing, profile and increasing counters without exporting secrets or positions.
- [ ] With a known-good previous slot, test a failed startup and a reset before confirmation. Confirm the previous slot boots and no unconfirmed image transmits. Test interrupted writing to the inactive slot separately.
- [ ] Check that an incompatible layout or unusable state stops normal operation without reinitializing the pair.

## Field checklist

Use a person to carry the Transmitter, not Luna. Start with `walk` (10 s). Keep a second person with the stationary Receiver. Stop at the first failure and change one thing at a time.

### 1. Prepare the pair

- [ ] With power off, check connectors and battery polarity. Fit an appropriate 868 MHz antenna to each radio before applying power. Check the L76K assembly on the Transmitter. Space the radios several metres apart.
- [ ] Follow the [firmware guide](luna-link.md) and [Setup Station guide](pairing.md). Identify the two USB sockets, provision fresh boards, verify the roles and pair, and check [local radio limits](radio-evidence.md) before arming. Recheck the pair after a restart.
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

Keep one aggregate record per run. Include date, build revisions, phone and Android version, profile, mounting, terrain, distances and duration. Record gaps between reports and between fixes, fix ages, position errors, locked-screen behavior, power use and recovery. Mark each check **pass**, **fail** or **not tested**; leave missing measurements unknown. Keep coordinates, routes, device identifiers, keys and raw traffic out of Git and public logs.
