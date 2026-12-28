# Signed firmware updates over USB

[Documentation](../README.md#documentation) · [Android USB setup](phone-setup.md) · [Firmware in the APK](bundled-firmware.md) · [Wi-Fi updates](ota.md)

Use **Update over USB** for one paired, `ARMED` radio at a time. It writes the inactive application slot using the same [signed `.luna` file as Wi-Fi](ota.md#build-a-new-update). Android needs no Wi-Fi password, network or signing key.

This is not a pairing or recovery tool. **Install Luna RadioLink** erases the entire board. Reserve it for [first installation or supervised recovery](phone-setup.md#first-installation-and-recovery).

## Update from the phone

Both radios should already run compatible Luna RadioLink A/B firmware with the owner's public key. Older builds without the USB update protocol do not answer `VERSION`.

Stop tracking and close other USB clients. Work on a bench, never on an animal. Use one trusted board, fitted antennas, stable power and a data cable. Keep the board awake during the update and powered through restart.

> **Sleeping Transmitter (T):** on [current branch firmware](tracker-power.md#maintenance-while-asleep), neither USB nor BOOT wakes T from deep sleep. Leave the cable connected and wait for the timer, up to one 300 s cycle. If necessary, reconnect USB while T is awake. This power policy is not part of the APK's signed `0.1.0` radio release.

1. Open **Equipment → Firmware → USB → Open USB setup → Update over USB**. Use the bundled update or import a signed `.luna`. Select **Read radio over USB** with the board running normally, not in ROM mode.
2. Select **Review changes**. Check the physical board, role, `ARMED` state, running build and owner-key capability. Select **Confirm and write** only for the intended, strictly newer build.
3. **Wait for the prompt.** With the board awake, hold **BOOT for 1–2 seconds** and release within **30 seconds**. Never hold BOOT through reset or power-up. This authorizes one USB attempt. The longer hold (3–10 s) is for Wi-Fi. Normal radio processing pauses during upload.
4. Keep the cable connected. **`REBOOT` means selected for trial boot, not installed successfully.** After restart, read the same radio again. Verify the expected build, role and state, then test normal reception. A failed trial can roll back.

After an error, timeout, lost response or disconnect, keep power on and treat the result as **unconfirmed**. Check the running build before deciding what to do. Do not blindly retry, erase the board or restore old counters.

## Android contract

`UsbUpdate(port).check(): UsbInfo` reads status only. `install(expected: UsbInfo, image: FirmwarePackage, progress: (Int) -> Unit)` is a blocking operation that requires explicit approval. It rechecks `expected` before requesting physical consent. Use the same exclusively owned `ServicePort` (115200, USB Serial/JTAG, no modem-line reset).

| Callback | Meaning |
|---|---|
| `progress(0)` | Show the BOOT prompt now. |
| `1–99` | Transfer in progress. |
| `100` | The radio acknowledged a scheduled reboot, not a successful boot. |

Only normal return confirms the acknowledgement. The caller handles reconnection and the post-restart check. No automatic retries.

## Wire protocol

Use [LL1 framing](usb-protocol.md#framing): printable ASCII, one space between tokens, LF only. Only requested `DATA` frames use a separate reader and may exceed the 127-byte limit including LF. Build numbers are canonical positive decimal through `2147483647`.

`n` is a fresh, nonzero 16-digit lowercase hex nonce. It prevents stale replies from matching but does not authenticate the device or pair.

### Read and authorize

`LL1 VERSION <nonce>` → `LL1 VERSION <nonce> <T|R|N> <NEW|STAGED|ARMED> <build> <0|1>`

`N` occurs only with `NEW`; `T` and `R` occur with `STAGED` or `ARMED`. The final field reports owner-key capability independently of pairing state. The query requires no setup session and must not replace a station or live session.

- `check()` sends only `LL1 VERSION n`. `install()` repeats `VERSION` with a fresh nonce and requires an exact match to the reviewed information, `T` or `R`, `ARMED`, capability `1` and a strictly newer package.
- The board independently checks the owner-key capability, `ARMED` state, role and running build before replying `WAIT`. **Send no package bytes yet.** The physical check prevents a serial peer from erasing the inactive slot by replaying a signed header.

```mermaid
sequenceDiagram
    participant P as Android
    participant R as Radio
    P->>R: LL1 UPDATE n role running_build
    R-->>P: LL1 WAIT n
    Note over R: Require a fresh BOOT press and release
    loop One block per request
        R->>P: LL1 NEXT n offset count
        P->>R: LL1 DATA n offset base64
    end
    R-->>P: LL1 REBOOT n or LL1 ERROR n
```

After the request, the board must observe BOOT released, then pressed for 750–2500 ms and released before 30 seconds. Incoming bytes before approval cancel the pending gesture. Ordinary station processing continues while waiting. A short press without a pending request does nothing. Only approval gives the transfer exclusive USB access and suspends normal radio handling.

### Transfer one requested block at a time

Each `NEXT` grants one `DATA` frame from the exact `.luna` file. Offsets and counts are decimal **decoded bytes**. Use standard padded Base64 without wrapping.

| `offset count` in `NEXT` | Requested bytes |
|---|---|
| `0 112` | Signed header |
| `112 288` | ESP app prefix |
| From offset `400` | Consecutive 1024-byte body blocks, with a possibly shorter final block |

Never pipeline, repeat or resume. An unchanged offset, wrong nonce, malformed response or missing acknowledgement is not progress.

- **Android reads:** receiver reports may accompany `VERSION` or arrive while awaiting approval. `WAIT` and all or part of the first `NEXT` may share a read. Starting with that `NEXT`, each reply must end at the last byte of its read. An unexpected line or even a partial suffix after `NEXT` or `REBOOT` (including `ERROR` or `BOOT`) aborts the transfer without another block or a success report.
- **Flow control:** the 4096-byte receive ring fits the largest frame (under 1.5 KiB). The board requests no data during signature verification, flash erase, write or readback. Base64 prevents package bytes from becoming commands across a reset.
- **Deadlines:** firmware allows 10 seconds per frame and 600 seconds total from physical approval. Incoming bytes extend neither limit. Android bounds elapsed time and unsolicited input. The caller can impose a shorter deadline.

### Final status

Only `LL1 REBOOT n` after the last block confirms trial selection. On rejection during upload the board sends `LL1 ERROR n` if possible. If the driver accepts the complete final line, the board waits up to 500 ms for USB transmission to finish.

The board restarts after **either** outcome, even if the write fails or the wait times out. Losing the response does not undo slot selection. A `VERSION` query or an unapproved request does not trigger a restart.

## Flash and test boundaries

USB uses the [same update receiver as Wi-Fi](ota.md#what-the-checks-cover). No erase occurs before the owner signature, revision, descriptor, stable boot and A/B slot checks. After that, interruption **can leave the inactive slot erased or partially written**. The receiver withholds the bootable prefix until the signed digest matches the buffered prefix and flash readback. It selects only a validated image. Neither the running slot nor `llstate` is an upload target.

Protect USB access. The capability bit identifies neither the owner nor the board. Signed updates are not hardware secure boot.

[Host tests](../README.md#quick-start-without-devices) cover the parser, physical approval logic and actual receiver with a scripted USB peer and fake slots. `UsbUpdateTest` covers the JVM client with a fake `ServicePort`. These tests do not establish physical USB timing, flash behavior, radio operation or rollback on hardware.
