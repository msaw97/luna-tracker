# Android validation and release plan

**Luna Link is unreleased. No hardware tests have been performed.** The goal is to find Luna without mobile coverage: show the last known point, its age and the direction to it. The [architecture](architecture.md) describes the live path; the checks below are acceptance criteria, not results.

## Milestones

| Stage | Required evidence |
|---|---|
| Software checks | Build the [firmware](luna-link.md), run the Setup Station checks and build both Android variants. Check USB session handling, packet validation and warning thresholds. |
| Bench | [Provision and arm](pairing.md) two fresh boards. Verify both roles over USB, receive authenticated reports, confirm a profile change over radio and observe advancing GNSS measurements. |
| Physical phone | Use the branch APK and an OTG Receiver. Verify permission handling, unplug and reconnect, offline navigation and continued reception during screen lock. |
| Field | Run the [field checklist](field-test.md) with a human carrier. Compare measured coverage, fix age, position error and power use with targets agreed before each run. |
| Delivery | Verify a signed upgrade preserves offline maps and still connects to the pair. Check the public APK, manifest and QR only after publication from `main`. |

## Walking experience

- **Map** shows the last accepted position. **Connection** separates USB state, radio contact and GNSS fix age. A status report can restore contact without making a point current.
- On the map, **Mode** should show the three intervals and highlight only the last received profile. Check the unknown state before the first report and after a disconnect. The panel is read-only.
- **Find** uses the phone’s foreground location and heading. Check that the app shows a bearing instead of turn guidance when heading is unreliable, and no distance or arrow without both positions.
- **Equipment** includes the Android app updater. Firmware installation, provisioning and profile changes belong on the Setup Station, not the phone. There is no sample feed or saved walk history.

### Loss of contact

Test waiting for the first report, contact without a fix, stale position, radio silence and USB disconnection separately. Use the [period in each report](architecture.md#contact-and-fix-age), not a guessed interval. Check both sides of the **2T** and **3T** thresholds for all three profiles, including a change of period mid-session. Duplicate, out-of-order and wrong-session reports must not reset either clock.

## Offline maps

Test a cold start with a bundled, downloaded or imported [Shortbread PMTiles map](offline-maps.md), then with none. Check that rendering and reception need no network. Interrupt a pack download and confirm the previous map remains available. Keep real routes, coordinates and raw USB traffic out of build inputs and logs.

## Delivery

From the repository root, enter [the Nix shell](installation.md#nix-environment) and prepare the [Android tools](installation.md#android-tools). Run:

```sh
nix flake check
(cd android && ./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease)
```

`luna apk` builds and verifies the local debug APK. Use the [emulator](installation.md#android-emulator) for UI and map checks; it does not establish phone USB power, sensor performance or locked-screen reception. Repeat the physical checks with debugging off.

Keep the release package and signing key stable and increase `versionCode` for updates. Follow the [delivery instructions](installation.md#public-android-releases). Until this branch is merged and released, the public `install.png` and GitHub **Latest** point to the app for different firmware on `main`, not a Luna Link test build.
