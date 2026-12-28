# Set up Luna RadioLink from Android

**Experimental. Not validated on physical boards.** The phone can perform installation, provisioning and maintenance without a PC attached. It does not build or sign firmware. Use a trusted [APK with bundled firmware](bundled-firmware.md). Only manual factory imports require a [factory package and independent SHA-256](factory-package.md). Do not copy the signing key to Android. The [Linux Setup Station](pairing.md) remains an alternative for commissioning and diagnostics.

## Choose the operation

| Goal | Equipment (Sprzęt) | Manual alternative to bundled firmware | Effect |
|---|---|---|---|
| First installation, migration or supervised recovery | USB setup → Install Luna RadioLink | `.lunafactory` + independent pin | **Erases the entire 8 MiB**, including keys and pairing |
| Assign roles, verify or change a Wi-Fi password | USB setup | None | One connected board per step |
| Update a commissioned radio by cable | USB setup → Update over USB | Newer signed `.luna` | Inactive application slot only |
| Update over Wi-Fi | Firmware → Wi-Fi | Same signed `.luna` | Inactive application slot only |

Use the branch APK and an Android 8+ USB host with a data cable. Work on a bench, not on the animal. Fit antennas before power, ensure stable power through reboot, label the GPS board **T** and the other board **R**, and keep a supervised recovery option available. Connect only one trusted XIAO ESP32S3 at a time. Never use a shared USB ID to identify a particular product. Other ESP32 boards can have identical USB descriptors.

## First installation and recovery

1. Back up the previous system privately before migration. There is no undo, automatic backup or previous image for rollback immediately after installation. Never restore an old pair key after resetting counters. Recovery of a paired board requires fresh commissioning of **both** boards.
2. Open **Equipment → Firmware → USB → Open USB setup** (**Sprzęt → Firmware → USB → Konfiguruj przez USB**). This stops tracking. Grant USB permission only to your own device. The app does not initiate a write on attach, permission grant or reconnection.
3. Choose **Install Luna RadioLink**. Confirm that the intended version is already shown as included in the app. **Only for manual imports**, enter the 64 hexadecimal digits from the trusted builder, then choose the `.lunafactory` via the Android document picker. A provider can download a document; prefer a verified local copy. The app checks and retains that exact package in memory. An invalid pin, layout or image is not usable. The checksum must not come from the same untrusted download.
4. With the board connected, hold **BOOT**, press and release **RESET**, then release **BOOT**. Select **Test ROM without writing flash**. This checks S3 ROM, native USB, security configuration, flash capacity and image revision compatibility using volatile controller operations. It cannot certify the wiring or the board model. For a test only, stop here and press RESET without BOOT to leave ROM.
5. For an authorized installation only, verify the physical board and build again. Review the destructive warning, type `LUNA`, then confirm. The app rechecks the ROM identity, flash capacity and compatibility with the chip and eFuse block revisions before erasing. It verifies the erased ranges and each image, writing the bootloader last. Keep the cable attached. **100% is not boot confirmation.** Press RESET only when prompted, without BOOT, and read the same radio. Require the expected build, owner key capability and `NEW` state. Repeat for the other board using the same file.
6. If power or transfer fails, stop. Do not assume either the old or the new image can boot. Keep both boards off the animal. Arrange supervised ROM recovery. Do not repeat a destructive operation to diagnose a missing permission or a delayed boot.

## Commission and maintain

- **Pair two new radios:** finish in one 10-minute session. Read the Receiver first, disconnect it and read the Transmitter. Both must be NEW with the same build and owner-key capability. Check the physical labels and confirm each write independently: stage T, stage R, activate R, then activate T. Do not move the cable during a step. Only activate when EU868 operation is safe and authorized. Both antennas must be fitted; real transmissions can start immediately. If a staged session expires, the process is killed, or any result is uncertain, stop and treat both boards as potentially active. No key is saved on the phone for resumption. See [pairing and recovery](phone-pairing.md).
- After both restarts, select **Verify a pair without writing**. Read T, then R. Proofs must match. This does not demonstrate a working radio path or a fresh GPS fix.
- To enable [Wi-Fi OTA](ota.md), choose **Set Wi-Fi password** for each ARMED radio separately. Use distinct random passwords, not the radio key or signing passphrase. The board stores this password unencrypted. This step is not required for [USB updates](usb-update.md).
- For a **USB update**, use the included signed update or choose a signed file and read the running board in normal mode. Check role, state, old and new builds. Confirm, then press BOOT for 1–2 seconds **only when prompted**. For **Wi-Fi** instead, leave USB setup and hold BOOT for 3–10 seconds. Check the running version after either update; the trial may roll back. The reported version/role is not proof of device identity.
- Leave setup and choose **Connection → Connect via USB** with the Receiver to resume tracking. USB service sessions do not automatically reconnect on exit.

## Bench validation

This checklist is pending, not a test record. Start on spare hardware. Test USB permission refusal, multiple candidates, wrong modes, cancelled selection, bad SHA-256, ROM-only probe, wrong role and board change after a probe. No flash write may start in those cases. Check that the normal app still boots after a probe. Separately authorize the destructive test; verify first boots, key provisioning and activation, unplug/replug between steps, rotation and screen lock. Test interruption and recovery only with a dedicated test identity, stable supplies and a recovery plan. Confirm no secrets in logs or saved state. Continue with the [radio and A/B checks](field-test.md).
