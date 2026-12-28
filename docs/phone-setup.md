# Set up Luna RadioLink from Android

[Documentation](../README.md#documentation) · [Android pairing](phone-pairing.md) · [Bundled firmware](bundled-firmware.md) · [Linux Setup Station](pairing.md)

**Experimental. Not validated on physical boards.** Use a trusted APK from this branch and an Android 8+ USB host (OTG). No PC is needed. The phone cannot build or sign firmware. **Keep the private signing key off Android.**

Check **Equipment → Firmware**. The **0.1.0** bootstrap in local and PR APKs does **not** include CFG2. [CI releases](bundled-firmware.md) may contain a newer approved image.

## Choose the operation

| Goal | Select in USB setup unless noted | Effect |
|---|---|---|
| First installation, migration or supervised recovery | [Install Luna RadioLink · erase flash](#first-installation-and-recovery) | **Erases all 8 MiB**, including keys and pairing |
| Commission two `NEW` boards | [Pair two new radios](phone-pairing.md#first-setup-on-a-bench) | Assigns roles, shares a fresh key and activates each board |
| Check an existing pair | [Verify a pair without writing](phone-pairing.md#verify-after-restart) | Checks roles, states and key proofs |
| Set or replace a Wi-Fi password | [Set Wi-Fi password](phone-pairing.md#optional-wi-fi-password) | Changes one `ARMED` board’s password |
| Update a working radio | [Update over USB](usb-update.md) or [Equipment → Firmware → Wi-Fi](ota.md) | Writes the new image to the inactive application slot only |

### Prepare the bench

1. Keep both boards off the animal. Label the GPS board **T** (Transmitter) and the other **R** (Receiver). Fit both 868 MHz antennas before power. For Wi-Fi, also fit the 2.4 GHz antenna. Plan for stable power through restart and supervised recovery.
2. Close other USB clients. Connect **one trusted XIAO ESP32S3** at a time with a direct data cable. Check the physical board: USB IDs can be shared, and reported roles and versions do not prove identity.
3. Go to **Equipment → Firmware → USB → Open USB setup** (Polish: **Sprzęt → Firmware → USB → Konfiguruj przez USB**). This stops tracking and automatic reconnection. Grant access only to your board. Connecting, granting permission or reconnecting never starts a write.

## First installation and recovery

**Do not use installation to update a working radio.** Back up the previous system privately before migration. Installation removes firmware, settings, keys and counters. There is no automatic backup, undo or previous image for immediate rollback.

Recovering one member of a pair requires fresh commissioning of **both** boards. Never restore an old pair key after resetting counters.

### Select the factory image

Choose **Install Luna RadioLink · erase flash**. Use only a stock 8 MiB board, not one with secure boot, flash encryption or other modifications.

- **Bundled package:** check the displayed version. No checksum entry is needed.
- **Manual import:** obtain the [`.lunafactory` file and independent SHA-256](factory-package.md). Never take the checksum from the same untrusted download. If a bundle is present, tap **Choose a package from a file**. Enter the trusted builder’s **64 hexadecimal digits**, then select the file in Android’s document picker. Prefer a verified local copy; a provider may download the document. Stop if the checksum, layout or image is invalid.

### Test ROM mode without erasing

1. With the board connected, hold **BOOT**, press and release **RESET**, then release **BOOT**. This enters the chip’s ROM installer, not the running application.
2. Select **Test ROM without writing flash**. This cannot certify the board model or wiring. Check both yourself.
3. For a test only, stop here and press **RESET without BOOT** to leave ROM.

```mermaid
flowchart TD
    Test{"ROM test passed?"} -->|"No"| Stop["Stop and check the board and package"]
    Test -->|"Yes"| Goal{"Authorized to erase this board?"}
    Goal -->|"No"| Reset["Leave ROM without writing"]
    Goal -->|"Yes"| Review["Review the board, build and erase warning"]
```

### Install and confirm the first boot

1. Only for an authorized installation, recheck the physical board and build. Select **Review changes**, read the warning, type `LUNA` and select **Erase and install**. Keep the cable attached.
2. **100% is not boot confirmation.** Wait for the reset prompt. Press **RESET without BOOT**, wait for startup and select **Read radio over USB** on the same board.
3. Require the expected build, **owner key present** and **Unassigned / `NEW`**. Only then repeat with the same package on the other board.

**If power or transfer fails during installation, stop.** Do not assume either image can boot. Keep both boards off the animal and arrange supervised ROM recovery. Never repeat an erase to diagnose a missing permission or delayed boot.

## Commission and maintain

### Pair and verify

1. Follow the [pairing guide](phone-pairing.md) in one **10-minute** session. Read **R then T**. Require two `NEW` boards with matching builds and owner-key capability.
2. Confirm each write separately: assign **T**, assign **R**, activate **R**, activate **T**. Never move the cable during a step. Activation can start real transmissions. Require both antennas and safe, authorized EU868 operation.
3. After both restarts, select **Verify a pair without writing**. Read **T then R**. A matching `ARMED` pair does not prove radio reception or a fresh GPS fix.

**Interrupted or uncertain pairing after a possible write?** Stop and treat both boards as potentially active. The phone saves no recovery key. Follow the [stop conditions](phone-pairing.md#stop-conditions).

### If the board does not respond before the first write

- **T may be asleep.** Firmware built from the current source can put an armed Transmitter into timer-based deep sleep. Leave it connected and allow up to one **300 s** cycle for it to wake. Then reconnect if needed. **BOOT is a strapping pin, not a deep-sleep wake button.**
- Check the data cable, USB permission and power. Use ROM mode only for installation. For other tasks, start Luna RadioLink normally and select **Read radio over USB**.

### Update one radio at a time

Stop tracking. Use a compatible `ARMED` radio with the matching owner public key and a **strictly newer** signed update, bundled or imported as a `.luna` file. Use these **BOOT gestures only while the application is awake**, never during reset or power-up.

- **USB:** choose **Update over USB**, select the package and read the running board. Check role, state and both builds. Confirm, then **only when prompted** hold **BOOT for 1–2 seconds** and release within 30 seconds. Keep the cable attached. No Wi-Fi password is needed.
- **Wi-Fi:** [set a unique random password](phone-pairing.md#optional-wi-fi-password) over USB on each board. Never reuse the radio key or signing passphrase. The board stores the password unencrypted. Exit USB setup. Choose **Equipment → Firmware → Wi-Fi**, select the role, hold **BOOT for 3–10 seconds** and release. Follow the [Wi-Fi update steps](ota.md#update-from-the-phone) to join, check and upload.

### Check the update after restart

A trial boot can roll back. After restart, read the **same board** again. For Wi-Fi, reactivate the access point, rejoin and check the version. After an interruption or missing reply, keep power on and check before doing anything else. Do not blindly retry or erase.

```mermaid
flowchart TD
    Read{"Running build after update?"} -->|"Expected build"| Check["Check role, ARMED state and reception"]
    Read -->|"Previous build"| Old["Investigate rejection or rollback"]
    Read -->|"No reply"| Wait["Check power, wake and connection"]
    Wait -->|"Neither image boots"| Stop["Stop and arrange supervised recovery"]
```

### Resume tracking

Select **Exit USB setup**, connect only **R** and choose **Connection → Connect via USB**. The app does not reconnect automatically on exit.

## Bench validation

Pending checklist, not a test record. Start on spare hardware.

- [ ] **No writes:** deny USB access, connect multiple candidates, use the wrong mode or role, cancel file selection, supply a bad SHA-256 and swap boards after a probe. No flash write may start.
- [ ] **ROM test only:** confirm normal startup after RESET without BOOT.
- [ ] **Separately authorized erase:** verify first boots, key provisioning and activation. Check unplug/replug between steps, rotation and screen lock. Confirm no secrets in logs or saved state.
- [ ] **Interruption and recovery:** use only a dedicated test identity, stable supplies and a recovery plan. Continue with the [radio and A/B checks](field-test.md).

### What the installer checks

The app keeps the validated package in memory. The ROM test uses volatile controller operations to check ESP32-S3 ROM, native USB, security settings, flash capacity and image compatibility. Before erasing, the installer rechecks board identity, capacity and compatibility with the chip and eFuse block revisions. It verifies each erased range and image, writing the bootloader last.
