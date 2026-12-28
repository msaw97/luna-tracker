# Android validation and release plan

**Luna RadioLink is unreleased. No hardware tests have been performed.** The goal is to find Luna without mobile coverage: show the last known point, its age and the direction to it. The [architecture](architecture.md) describes the live path; the checks below are acceptance criteria, not results.

## Milestones

| Stage | Required evidence |
|---|---|
| Software checks | Build the [firmware](luna-radiolink.md), run the Setup Station checks and build both Android variants. Check USB session handling, packet validation and warning thresholds. |
| Bench | [Provision and arm](pairing.md) two fresh boards. Verify both roles over USB, advancing GNSS measurements and [settings changes and SF recovery](field-test.md#settings-bench-checks). |
| Physical phone | Use the branch APK and an OTG Receiver. Verify permission handling, unplug and reconnect, offline navigation and continued reception during screen lock. |
| Field | Run the [field checklist](field-test.md) with a human carrier. Compare measured coverage, fix age, position error and power use with targets agreed before each run. |
| Delivery | Verify a signed upgrade preserves offline maps and still connects to the pair. Check the public APK, manifest and QR only after publication from `main`. |

## Walking experience

- **Map** shows the last accepted position. **Connection** separates USB state, radio contact and GNSS fix age. A status report can restore contact without making a point current.
- **Map → Settings** (Polish: **Ustawienia**) replaces Modes. Check the GPS, LoRa interval and SF sliders offline, including 0.2 s previews, airtime and alignment warnings. **Adjust LoRa packets** edits only the draft. Incoming reports should update the comparison without overwriting edits.
- Require `CFG1`, a report and a valid change before **Apply**. Check cancellation, reconnect during confirmation and double taps. Only explicit confirmation should send one `CONFIG`. Test missing, late and mismatched acknowledgements; reports alone never confirm a request.
- **Find** uses the phone’s foreground location and heading. Check that the app shows a bearing instead of turn guidance when heading is unreliable, and no distance or arrow without both positions.
- **Equipment** separates the Android app updater from [USB setup](phone-setup.md) and [Wi-Fi OTA](ota.md). Test clean installation, pairing, verification and password rotation, then signed updates by USB and Wi-Fi separately. The optional Setup Station can also restore the three presets. There is no sample feed.
- **History** is local and off by default. Check that opt-in starts with the next accepted measurement, even when the live trail is hidden. Verify [route boundaries](offline-maps.md#route-history), restart, offline previews, single points, map gestures, return to the same list position and confirmed deletion. No phone fixes, duplicates or status reports should be stored.

### Loss of contact

Test waiting for the first report, contact without a fix, stale position, radio silence and USB disconnection separately. Use the [reported intervals](architecture.md#contact-and-fix-age), not the draft. Check both sides of **2 × max(G, T)** for fix age and **3T** for radio silence, including slower GPS than LoRa and a mid-session settings change. Duplicate, out-of-order and wrong-session reports must not reset either clock.

## Offline maps

Test a cold start with a bundled, downloaded or imported [Shortbread PMTiles map](offline-maps.md), then with none. Check that rendering and reception need no network. Interrupt a pack download and confirm the previous map remains available. Keep real routes, coordinates and raw USB traffic out of build inputs and logs.

## Delivery

From the repository root, enter [the Nix shell](installation.md#nix-environment) and prepare the [Android tools](installation.md#android-tools). Run:

```sh
nix flake check
(cd android && ./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease)
```

`luna apk` builds and verifies the local debug APK. Use the [emulator](installation.md#android-emulator) for UI and map checks; it does not establish phone USB power, sensor performance or locked-screen reception. Repeat the physical checks with debugging off.

Keep the release package and signing key stable and increase `versionCode` for updates. Follow the [delivery instructions](installation.md#public-android-releases). Until this branch is merged and released, the public `install.png` and GitHub **Latest** point to the app for different firmware on `main`, not a Luna RadioLink test build.
