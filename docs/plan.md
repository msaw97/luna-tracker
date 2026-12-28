# Android validation and release plan

[Documentation](../README.md#documentation) · [Architecture](architecture.md) · [Field checklist](field-test.md) · [Android releases](installation.md#public-android-releases)

**Luna RadioLink is unreleased. No hardware tests have been performed.** These are acceptance criteria, not results. Without mobile coverage, a walker must be able to see Luna’s last known point, its age and the direction to it.

**The [signed 0.1.0 radio bundle](bundled-firmware.md) predates the current source.** Record the build on each radio. Use compatible source builds on both boards to test [CFG2](faster-tracking.md), [adaptive power management](luna-radiolink.md#sampling-and-power), [RX Boosted Gain](radio-evidence.md#rx-boosted-gain) and [latest-position priority](luna-radiolink.md#latest-position-priority).

## Milestones

| Stage | Required evidence |
|---|---|
| Software checks | Build the [firmware](luna-radiolink.md), run the Setup Station checks and build both Android variants. Check USB sessions, packet validation and warning thresholds. |
| Bench | Fit antennas before applying power. [Provision and arm](pairing.md) two fresh boards. Verify both roles over USB. Check that GNSS timestamps advance, then test [settings changes and SF recovery](field-test.md#settings-bench-checks). |
| Physical phone | Use the branch APK and an OTG Receiver. Test permission denial and retry, unplug and reconnect, offline navigation and continued reception during screen lock. |
| Field | Run the [field checklist](field-test.md) with a human carrier, not Luna. Compare coverage, fix age, position error and power use with targets agreed before each run. |
| Delivery | Verify a signed upgrade preserves offline maps and still connects to the pair. Check the public APK, manifest and QR only after publication from `main`. |

## Walking experience

There is no sample feed. Use a physical phone for USB, sensor and locked-screen checks.

| Screen | Acceptance criteria |
|---|---|
| **Map** | Show the last accepted position. A status report must not move the marker or make an old point current. |
| **Connection** | Distinguish the USB session, radio contact and GNSS fix age. Test each [loss and recovery state](#loss-of-contact) separately. |
| **Find** | Use the phone’s foreground location and heading. Show a bearing instead of turn guidance when heading is unreliable. Without both positions, show neither distance nor arrow. |
| **Equipment** | Keep the Android app updater separate from [USB setup](phone-setup.md) and [Wi-Fi OTA](ota.md). Test clean installation, pairing, verification and password rotation, then signed updates over [USB](usb-update.md) and Wi-Fi separately. |
| **History** | Saving is local and off by default. Opt in with the live trail hidden. Save from the next accepted, mappable measurement, never phone fixes, duplicates or status reports. |

For **History**, verify [route boundaries](offline-maps.md#route-history), restart, offline previews, single points, map gestures, return to the same list position and confirmed deletion.

### Tracker settings

Open **Map → Settings → Tracker** (**Mapa → Ustawienia → Lokalizator**). Android uses three sliders: GPS sampling interval (G), LoRa report interval (T) and spreading factor (SF). Defaults are **1 s / 10 s / SF7**. The optional Setup Station can restore [three presets](pairing.md#setup-station-profiles).

1. **Preview offline.** Try 0.2 s on each interval slider. Check airtime and alignment warnings. **Defaults** and the **Try: …** suggestion must edit only the draft. Incoming reports should update the comparison without overwriting edits.
2. **Check eligibility.** Enable **Apply** only with `READY`, `CFG1`, a report, a valid change and no pending request. For fast tracking, the Receiver must also announce `CFG2` and receive a matching authenticated reply from the Transmitter after **Check compatibility** in this USB session. Slider moves must never trigger the probe.
3. **Test confirmation.** Cancel, reconnect during confirmation and double-tap. Only explicit confirmation of a still-valid change should send one `CONFIG` or `CONFIG2`.
4. **Test replies.** Try missing, late and mismatched acknowledgements. Require `QUEUED` within 5 s and a matching `APPLIED` within 930 s of sending. Reports alone never confirm a request.

```mermaid
flowchart TD
    Sent["Request sent"] --> Queue{"QUEUED within 5 s?"}
    Queue -->|"Yes"| Result{"Matching APPLIED in time?"}
    Queue -->|"No"| Unknown["Outcome unknown"]
    Result -->|"No"| Unknown
    Result -->|"Yes"| Verify["Verify subsequent reports"]
    Unknown --> Recover["Reconnect and check the next report before retrying"]
```

### Loss of contact

Use the [reported intervals](architecture.md#contact-and-fix-age), not the draft. Test just below, at and just above both thresholds: **fix age ≥ 2 × max(G, T)** and **time since last contact ≥ 3T**. Repeat with GPS slower than LoRa and with a mid-session settings change.

```mermaid
flowchart TD
    Wait["USB ready, waiting for first report"] -->|"Status"| Missing["Contact without a fix"]
    Missing -->|"New valid fix"| Current["Current position"]
    Current -->|"Only status until age limit"| Stale["Stale position"]
    Stale -->|"No reports for 3T"| Silent["Radio silence"]
    Silent -->|"Status only"| Stale
    Silent -->|"Unplug Receiver"| Offline["USB disconnected"]
```

- At the defaults, expect a stale fix at **20 s of measurement age** and radio silence at **30 s since the last accepted report**. These clocks start at different times.
- Restore contact with status alone. The old point must keep aging. Only a newer valid measurement can refresh it.
- Reject duplicate, out-of-order and wrong-session reports without resetting either clock. Unplugging the Receiver must show USB disconnection, not radio silence.

## Offline maps

1. Cold-start with a bundled, downloaded or imported [Shortbread PMTiles map](offline-maps.md), then with none. Check rendering and reception without a network.
2. Interrupt a pack download. Confirm the previous map remains available.
3. Keep real routes, coordinates and raw USB traffic out of build inputs and logs.

## Delivery

### Local checks

From the repository root, enter [the Nix shell](installation.md#nix-environment) and prepare the [Android tools](installation.md#android-tools). Run:

```sh
nix flake check
(cd android && ./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease)
```

`luna apk` builds and verifies the local debug APK. Use the [emulator](installation.md#android-emulator) for UI and map checks. It cannot establish phone USB power, sensor performance or locked-screen reception. Repeat the physical checks with debugging off.

### Release checks

Keep the release package and signing key stable and increase `versionCode` for updates. Follow the [delivery instructions](installation.md#public-android-releases).

**Do not use the public QR to test this branch.** [The QR code](install.png) targets GitHub **Latest**, not the app built from this checkout.
