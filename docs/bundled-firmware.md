# Luna RadioLink firmware in the APK

## On the phone

**Equipment → Firmware** shows the bundled Luna RadioLink release separately from the versions read from the transmitter and receiver. Both radios use the same image.

For the `0.1.x` release line, LL1 build `N` is displayed as `0.1.(N − 1)`: `ll1-1` is `0.1.0`, `ll1-2` is `0.1.1`. The signed ESP image retains `ll1-N`. USB, Wi-Fi and update comparisons use the positive integer `N`, not the display string.

Each role starts as **Not read**. The overview keeps the last version checked over USB or Wi-Fi in memory and compares it with the bundled package. It does not infer a version from a tracking connection or a trial boot. A reading is not proof of device identity or permission to write. If you choose a file manually, the update screen compares the radio with that file instead.

- **First installation or recovery:** [Open USB setup → Install Luna RadioLink](phone-setup.md#first-installation-and-recovery). Check the model, build, power and antennas. The app already has the factory package. Test the ROM before deciding whether to erase **all 8 MiB**. Migration requires a fresh pairing. Never use installation as a shortcut to update a working radio.
- **USB update:** Open USB setup → Update over USB → read one running radio. A version comparison also appears after reading a compatible radio on the USB overview. Only the update screen allows approval. Keep the physical BOOT gesture and restart check.
- **Wi-Fi update:** Select one role, [join that radio](ota.md#update-from-the-phone) and check its version. The app compares automatically after this read. Only a strictly newer build can be reviewed and sent. Recheck after restart: selection for trial boot is not success.

Version comparisons are relative to the selected package, not the latest source code. The role and build are not identity proofs. A compatible ARMED radio can still reject the signature if it was commissioned with a different owner key. No automatic retry or downgrade. Manual file import remains available for other owners; only **manual** factory imports need an independently obtained SHA-256.

## Publisher only: create a release

On the local NixOS build station with the ESP-IDF 5.5.2 toolchain, cached RadioLib, Nix Android shell and Gradle dependencies already installed, review the **current checkout**, then run privately at its root:

```sh
bash firmware/prepare_android.sh first
```

This creates a new encrypted owner key, builds `ll1-1`, asks for the password again to sign, writes the public release inputs and runs Android unit tests and both APK builds. **Never send passwords in chat.** Keep the password and back up `~/.local/share/luna-ota/{owner.pem,owner.pub}` securely. If keys already exist, do not use `first`; use `bash firmware/prepare_android.sh 1` for the first unpublished build with those keys. If only Gradle failed, use `bash firmware/prepare_android.sh apk` to reuse the existing signed inputs. The debug APK is for local testing; the release APK is unsigned until the separate Android signing step. The script does not use a device, commit or publish.

For a **new firmware release** keep the same keys, archive the previous `android/radio` directory outside the checkout and use the next unused build number, e.g. `bash firmware/prepare_android.sh 2`. The script requires a higher number than the release in HEAD. Account also for any releases on other branches or distributed privately. Never reuse a released number. App-only releases reuse the existing two public inputs without touching the owner key.

Alternatively, on any trusted ESP-IDF build station, use the [fresh owner-keyed build instructions](factory-package.md) and generate a new directory from the repo root:

```sh
keys="$HOME/.local/share/luna-ota"
python firmware/android_bundle.py --build-dir /path/to/fresh-idf-build \
  --private "$keys/owner.pem" --public "$keys/owner.pub" --out android/radio
(cd android && ./gradlew -PrequireBundledFirmware=true :app:testDebugUnitTest :app:assembleRelease)
```

Review and include **only** `android/radio/ll1.lunafactory` and `android/radio/release.properties` together for distribution. Both are public, including the public verification point in the ESP image. Compare the factory pin to the trusted publisher output independently before approving the release. Never commit the private key, build directory, password, test fixtures or any provisioning data. The Android workflow requires a bundle on `main`; a clean development checkout without `android/radio` still supports manual files. An incomplete bundle fails the build.

## Trust boundary

The publisher signs the exact application bytes in the validated factory package. Metadata contains the positive build, factory SHA-256 and 112-byte `LUNAOTA1` header, including the signature. Gradle checks both digests, build, sizes and signature with the embedded public point before copying just the factory asset. Android validates the pinned factory image and reconstructs the byte-identical `.luna` in memory from the header and app. The JVM suite exercises the real release when supplied. The radio authenticates the update independently before allowing it to boot.

**The trusted APK signer and publisher review authorize the factory image.** A self-consistent bundle alone does not establish trust. The OTA signature does not cover the bootloader, and an untrusted replacement APK could supply its own pins. Do not install unverified APKs. Verify physically on spare hardware before deployment; JVM and emulator tests cannot establish USB, Wi-Fi, radio, power-loss or rollback behavior.
