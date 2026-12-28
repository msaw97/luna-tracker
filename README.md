# Luna Tracker · Luna RadioLink

Offline GPS for Luna's harness. The **Transmitter** sends independent, authenticated LoRa reports to the **Receiver**. An Android phone powers the Receiver over USB-C and plots fresh measurements on local maps. No internet, SIM, account, gateway or third-party app is needed for tracking.

**Experimental branch, not field-validated.** Build this branch's Android APK and the same Luna RadioLink image for both XIAO ESP32S3 boards. The previously released APK and existing radio installations are not compatible. Do not use the public Latest QR to test this branch. The first installation requires USB and a compatible [A/B layout](docs/luna-radiolink.md#ab-firmware-layout). With a trusted [factory package](docs/factory-package.md) and its independent SHA-256, use [Equipment → USB setup](docs/phone-setup.md) on Android to install and pair one board at a time. Choose an owner key **before** building for signed updates over [USB](docs/usb-update.md) or [Wi-Fi](docs/ota.md). A default build without this key disables both update paths.

## Quick start without devices

```sh
nix develop
luna status --offline
luna profiles
```

Run the portable firmware tests from the repository root in a separate shell:

```sh
nix develop .#link --command bash -ec '
  cmake -S firmware/tests -B firmware/build/host -G Ninja
  cmake --build firmware/build/host
  ctest --test-dir firmware/build/host --output-on-failure'
```

Use `nix flake check` for the Setup Station and USB rules. For Android, run `luna setup android` once, then `luna apk` in the default development shell. To try the app on the [Android emulator](docs/installation.md#android-emulator), run `luna setup emulator` once, then `luna emulator` to build and open the app. The app has no simulated tracking source. Automated tests use synthetic fixtures.

**Map → Settings** (Polish: **Ustawienia**) compares GPS sampling, LoRa reporting and speed vs range (SF5–10) offline. Moving the sliders sends nothing. Defaults remain 1 s / 10 s / SF7.

[Fast tracking (CFG2)](docs/faster-tracking.md) is in source, **not in the bundled signed 0.1.0 radio image**. It needs compatible firmware on both boards, a successful compatibility check and [explicit confirmation](docs/architecture.md#tracker-settings). Start [bench checks](docs/field-test.md#settings-bench-checks) at 0.2 s GPS / 1 s LoRa / SF7. The 0.2 s LoRa target is SF5 only, not a measured result. Restore `walk` and verify both boards before returning to CFG1.

## Documentation

| Task | Guide |
|---|---|
| Understand the roles, reporting periods and warning thresholds | [Architecture](docs/architecture.md) |
| Build ESP32-S3 firmware and review the binary radio and USB protocols | [Luna RadioLink](docs/luna-radiolink.md) |
| Prepare Linux, NixOS USB rules, Android tools, the emulator or APK release workflow | [Installation](docs/installation.md) |
| Install, pair, verify, configure a Wi-Fi password or update from a phone | [Android USB setup](docs/phone-setup.md) |
| Ship one offline factory image and its signed USB/Wi-Fi update with the APK | [Bundled radio firmware](docs/bundled-firmware.md) |
| Assign roles, verify a pair, arm it and select one of three presets from the computer | [Setup Station](docs/pairing.md) |
| Prepare the owner key, sign a `.luna` file and update one radio at a time | [Wi-Fi OTA](docs/ota.md) |
| Check transmission limits and power assumptions | [Radio timing](docs/radio-evidence.md) |
| Verify the real equipment before using it on a walk | [Field tests](docs/field-test.md) |
| Save and review Luna’s walks on the phone (off by default) | [Route history](docs/offline-maps.md#route-history) |
| Work on the app or prepare PMTiles | [Android](docs/plan.md) · [Offline maps](docs/offline-maps.md) |

**Before connecting hardware:** fit both antennas. Read the [firmware layout warning](docs/luna-radiolink.md) and [commissioning guide](docs/pairing.md). Keep keys, device exports and real locations outside the checkout and Nix store. Do not use a board's USB ID alone as evidence of its firmware or role.
