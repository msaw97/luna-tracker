# Android design and roadmap

[← Documentation](../README.md#documentation) · [Milestones](#milestones) · [Walking experience](#walking-experience) · [Android client](#android-client) · [Offline maps](#offline-maps) · [Delivery](#delivery)

**Live Android reception demonstrated; physical phone and field acceptance pending.** The app contains the [USB and Meshtastic client](meshtastic-protocol.md), [offline map library](offline-maps.md), search and equipment screens. No walking history, remote writes or simulated positions in this build. The app must answer three questions without mobile coverage: where was Luna last seen, how old is that position, and which way should I turn? The [Polish prototype](luna-lab.html) demonstrates the interaction, not the native implementation.

## Milestones

| Stage | Pass condition |
|---|---|
| M0 · Hardware | Complete the [physical checks](field-test.md#field-checklist) for two-way RF, moving fixes and locked-screen USB using a reference client. |
| M1 · Desktop Android | The native debug app in the emulator shows real packets from the USB Receiver and a Polish offline map. Automated tests cover stale, lost, recovered, duplicate and out-of-order observations. |
| M2 · Real walk | The USB service records a trail while locked. Compare position age, reception gaps and power use with the reference client on the same route. |
| M3 · Personal release | A signed upgrade preserves local data. Offline Poland works after reboot, interrupted map updates roll back, and GPX export and deletion work. |
| M4 · Radio decision | Keep stock Meshtastic if the agreed field goals pass. Otherwise compare an alternative on identical hardware. |

**M1 bench evidence · [2026-12-24](field-test.md#recorded-observations).** With supervised passthrough of a physical XIAO, the [Android 16 USB Host guest](installation.md#isolated-usb-host-image-experimental) received fresh GNSS fixes over LoRa, showed separate radio and fix ages, plotted Luna on bundled Pomorskie and downloaded and activated Gdańsk. This does not establish M0, screen lock or field accuracy. Require M0 and M1 before accepting M2.

### Next steps

1. **Prove USB under lock on a physical phone.** Use a person, not Luna. Run the [ten-minute lock and reconnect tests](field-test.md#4-test-android-over-usb) with the reference client, then Luna. Check packet counts and times during lock, not just an update on unlock.
2. **Record and replay a real walk locally.** Keep real tracks on the phone. Check that the saved trail preserves gaps and survives restart. Compare with the reference client before optimizing modes.

## Walking experience

Start on the map, not a setup wizard. Android USB access is required for reception; sender selection is automatic. Before **Start walk**, show receiver status, map coverage and date, and the last known position. Allow a walk without maps or phone location, explaining only the affected functions. Never mix simulation and real walks.

| Surface | Required behavior |
|---|---|
| **Mapa** | Distinct markers for Luna and the walker, timestamped trail with gaps, uncertainty when known, fit-both and recenter controls. Pause auto-follow during manual pan. Keep distance, bearing, GPS age, radio contact and **Szukaj** within reach. |
| **Szukaj** | Show distance to the last known point, fix age and direction. Separate the turn relative to the phone from the absolute bearing. With unreliable heading show a numeric azimuth; without either position hide distance and arrow. Near the uncertainty radius, indicate proximity instead of rotating the arrow. |
| **Sprzęt** | Show the [offline hardware card](architecture.md#hardware-and-firmware). Keep catalog values, time of verification and field measurements distinct. No Setup Station connection is needed on a walk. |
| **Łączność** on the map | Show phone sensors, USB state, packet and fix counts, their separate ages, and the warning period and its source. No Transmitter battery indicator, placeholder or charge warning. |
| **Tryb** on the map | Preview [three modes and Adaptive Reporting](architecture.md#tracking-modes-on-the-phone), including energy and airtime trade-offs. Do not expose pairing, the profile editor or modem configuration. |

Use concise, professional Polish with an English fallback in Android string resources. Explain non-obvious measurements and failures in context. Use text and shape as well as color, high contrast and touch targets of at least 48 dp. See the [interface checks](field-test.md#interface-checks) for outdoor and accessibility tests.

### Loss of contact

1. Prioritize a detached Receiver, then radio silence, then stale GPS despite recent packets, then a pending first fix. Name the affected link and suggest the next action. Silence alone does not identify a hardware fault.
2. Set **T** from the Receiver’s `position_broadcast_secs` (60–1,800 s). The Setup Station writes the same period to both boards. If missing or outside that range, use **60 s for warnings only**. This is not a manual setting, measured cadence, GNSS sampling period or Adaptive Reporting minimum. A fix is stale at age **≥2T**. Radio silence takes priority at **≥3T** since the last accepted packet, or since startup validation before the first packet.
3. Label stale points as historical, preserve gaps and never animate guessed movement. Recover only on relevant new evidence. Suppress repeated alerts with a cooldown and acknowledgement; keep the age visible on the lock screen.

### Mode changes

The prototype simulates changes. A real request would need a working USB and radio link, [authorized administration and Transmitter readback](radio-evidence.md#verification). Limit changes to GPS timing, reporting intervals and the preset’s Adaptive Reporting switch and thresholds. Keep region, frequency, channel keys and modem settings on the Setup Station.

Previewing must not write anything. After explicit confirmation, show **pending** until the Transmitter returns matching settings. On timeout, mark the current mode **unknown**, retain the last confirmation as historical and allow a manual retry. Do not assume remote rollback can reach a disconnected device.

## Android client

Use one Kotlin app module, one activity, Jetpack Compose, Material 3, AndroidX Navigation, ViewModels, coroutines and lifecycle-aware StateFlow. Keep `transport`, `protocol`, `tracking`, `storage`, `maps` and `ui` separate. Inject `MeshtasticUsb` as the live `TrackerSource`. Keep replay fixtures in tests, not in the live UI. Implement the [packet flow](architecture.md#3-android-from-a-packet-to-the-map) as follows:

1. **USB ownership.** On resume or attachment while visible, try to connect from idle, missing or detached states only. Require exactly one XIAO and an Android USB grant. A foreground service owns CDC ACM via `UsbManager`, with no third-party serial driver. After disconnect by the user, denial or failed startup, wait for [explicit retry](installation.md#connect-the-receiver).
2. **Protocol.** Decode a bounded [subset of the pinned Meshtastic Protobuf schemas](meshtastic-protocol.md) using the JVM lite runtime. Follow the [Client API](https://meshtastic.org/docs/development/device/client-api/): `0x94 0xC3`, two-byte big-endian size, at most 512 payload bytes. Match `ToRadio.want_config_id` with `FromRadio.config_complete_id`. Never treat the startup snapshot as live `POSITION_APP` data.
3. **Selection and freshness.** On each successful startup, automatically select the sole favorite other than the Receiver. Reject missing, invalid or ambiguous favorites. Filter sender and channel, deduplicate packet IDs and prevent late packets from moving the marker backwards. Store receipt time, monotonic elapsed time, trustworthy GNSS timestamps and available precision, quality and link metrics. Missing values remain unknown.
4. **Lifecycle.** Start the visible service while the activity is foregrounded. Declare `connectedDevice` and the required permissions. Add `location` and its runtime requirements only for the phone’s own position. Request notification permission as appropriate. Do not require always-on location. Stop on user action; save interrupted walks. Reserve WorkManager for deferred work, not serial I/O.
5. **Storage.** A bounded queue separates decoding from rendering. Expose typed state, never raw packets or secrets. Store sessions and observations in Room, preferences in DataStore. Keep history out of logs, analytics and automatic cloud backup. Support explicit export and deletion of one or all sessions. Show owner and dog distances separately; sparse points underestimate distance.

## Offline maps

[MapLibre](https://maplibre.org/maplibre-native/android/examples/data/PMTiles/) renders local Shortbread PMTiles with packaged styles and glyphs. Local debug and unsigned release APKs bundle **Pomorskie (88 MB)** when [generated locally](../tools/pomorskie.py); CI omits it.

**Import mapy → Mapy offline** opens the [map library](offline-maps.md). **Pobierz** downloads a BBBike pack for a city, Polish province or European country, including Ukraine. **Użyj** switches maps; **Z pliku** imports a local archive. Preview before activation and keep packs in app-private storage. Only explicit downloads and [app update checks](installation.md#in-app-updates) use `INTERNET`, not tracking or tile rendering. Retain © OpenStreetMap contributors and respect ODbL and asset licenses.

## Delivery

### Local development

Use one checkout and one `nix develop` shell. Prepare the [Android tools](installation.md#android-tools) with `luna setup android` and check them with `luna status android`. Run `nix flake check` locally for the Setup Station. Local development works independently of [GitHub Actions](installation.md#github-actions), which builds Android PRs and publishes signed releases from `main`. Keep code, technical docs and commit messages in English.

Run `luna apk` for the [debug APK](installation.md#android-apk) and `luna emulator install` to install it on the running Luna AVD. The Gradle Wrapper, Android Gradle Plugin, Kotlin and Compose BOM are pinned. From `android/`:

- Run `./gradlew lintDebug testDebugUnitTest assembleDebug` for lint, framing and replay tests and a debug APK. Use synthetic data only.
- Run `./gradlew installDebug` and `./gradlew connectedDebugAndroidTest` on a test phone. Cover navigation, rotation, offline startup, Room persistence and migrations. Use [wireless ADB](https://developer.android.com/tools/adb) on a trusted LAN when the Receiver occupies the USB port.
- Repeat the [native client checklist](field-test.md#6-repeat-with-the-native-luna-client) with debugging and networking off. Verify OTG power, USB recovery and live packets during screen lock.

### Personal releases

Debug builds have a `.debug` application ID suffix. Configure the [release workflow](installation.md#github-actions) once to publish on `main`. The [local alternative](installation.md#public-android-releases) prepares an APK and QR without uploading. Keep the application ID and [signing key](https://developer.android.com/studio/publish/app-signing) stable across updates. Increase `versionCode` and back up the key offline. Keep signing material, radio backups and real tracks out of Git, logs and the Nix store.

Install a signed update with `adb install -r <signed.apk>` and verify history, preferences and offline maps. Do not uninstall the working app to resolve a signature mismatch. An app update must not reconfigure the radios.

## Decisions and alternatives

- Use stock Meshtastic first: it already handles GNSS, LoRa and USB. The official app is a test reference, not a runtime dependency. Review schema and library licenses before distribution. A single USB stream needs neither a WebSocket server nor [Zenoh](https://zenoh.io/docs/overview/what-is-zenoh/). Revisit an IP bridge only for several live clients.
- If a phone cuts USB power under lock, test an independently powered BLE Receiver behind the same interface. If measured freshness or endurance fails, compare a faster compliant preset before replacing both firmware images. A direct LoRa experiment could use ESP-IDF, RadioLib and versioned authenticated packets; budget airtime, retries and provisioning separately.
- Later work: saved parking position, return trail, explicit last-point sharing, vibration cues and optional radius alerts with fresh fixes, hysteresis and persistence. Defer social features and multiple dogs.

### Design references

[Garmin Alpha](https://www8.garmin.com/manuals/webhelp/GUID-B322F27B-2AC8-4348-B41A-57D0E7142B69/EN-US/GUID-E98A723A-7DAF-4788-B1A3-C488C465C686.html) separates map and compass. [Rescue mode](https://www8.garmin.com/manuals/webhelp/GUID-B322F27B-2AC8-4348-B41A-57D0E7142B69/EN-US/GUID-DBC25C56-648B-4CD8-8BA3-A5277BF55F4B.html) and [Tractive LIVE](https://help.tractive.com/hc/en-us/articles/360001691699-How-to-activate-and-use-LIVE-Tracking-with-Tractive) illustrate energy trade-offs, not guaranteed LoRa timing. [Find My](https://support.apple.com/en-us/109021) illustrates a focused direction screen, not the accuracy available from two GNSS fixes.

[Android architecture](https://developer.android.com/topic/architecture/recommendations) · [Foreground services](https://developer.android.com/develop/background-work/services/fgs/service-types) · [USB host](https://developer.android.com/develop/connectivity/usb/host) · [ADB](https://developer.android.com/tools/adb)

[← Documentation](../README.md#documentation) · [Check the design in the field →](field-test.md#interface-checks)
