# Signed firmware updates over USB

Use this for **one already paired, ARMED radio at a time**. It is not a first flash, pairing tool or recovery method. Both boards should already run a compatible Luna Link A/B build containing your owner public key. An older build without the USB update protocol will not answer `VERSION`. Use the same [signed `.luna` packages as for Wi-Fi](ota.md#build-a-new-update). No Wi-Fi password, network or signing key on Android is needed.

1. Stop tracking and other USB clients. Work on a bench with antennas fitted, stable power, one trusted board and a data cable. Keep the board awake and powered, including through restart.
2. Check the running role, state, build and owner-key capability. Confirm that this is the intended board, then explicitly select and confirm a **newer** package. A nonce prevents stale replies from matching; it is not device or pair authentication.
3. **When prompted**, press BOOT, hold for **1–2 seconds**, and release within **30 seconds**. Do not hold it during reset. This short gesture authorizes just one USB attempt; a serial peer alone must not be able to erase the inactive slot by replaying a signed header. The separate 3–10 second gesture is for Wi-Fi. Normal radio processing pauses during upload.
4. Keep the cable connected. `REBOOT` means selected for a trial boot, **not** installed successfully. After restart check the running build, role and state again, and test normal reception. A failed trial can roll back. After any error, timeout, lost response or disconnect the result is unconfirmed: check the running build before deciding what to do. Do not blindly retry, erase or restore old counters.

## Android contract

`UsbUpdate(port).check(): UsbInfo` only reads status. `install(expected: UsbInfo, image: FirmwarePackage, progress: (Int) -> Unit)` is a blocking, explicitly initiated operation on the same exclusively owned `ServicePort` (115200, USB Serial/JTAG, no modem-line reset). It rechecks `expected` before requesting consent. `progress(0)` means **show the BOOT prompt now**, 1–99 means transferring, and 100 means the board confirmed reboot scheduled. Only normal return confirms that acknowledgement. The caller handles reconnection and the post-restart check. No automatic retries.

`LL1 VERSION <nonce>` → `LL1 VERSION <nonce> <T|R|N> <NEW|STAGED|ARMED> <build> <0|1>`. The last field is owner-key capability, independent of pairing state. The query requires no setup session and must not replace a station or live session.

## Wire protocol

Use [LL1 framing](luna-link.md#local-usb-interface): printable ASCII, one space between tokens, LF only. `n` is a fresh, nonzero 16-digit lowercase hex nonce. Build numbers are canonical positive decimal through `2147483647`. `N` occurs only with `NEW`; `T` and `R` occur with `STAGED` or `ARMED`. The ordinary 127-byte line limit changes **only** for granted `DATA` frames, handled by a separate reader.

1. `check()` sends only `LL1 VERSION n`. `install()` performs another `VERSION` with a new nonce, requires an exact match to the reviewed information, `T` or `R`, `ARMED`, capability `1` and a strictly newer package. It then sends `LL1 UPDATE n role running_build`. The board independently requires an owner-keyed build, ARMED state and exact role and current build. It replies `LL1 WAIT n`. No package data yet.
2. The board must observe BOOT released after the request, then pressed for 750–2500 ms and released before 30 seconds. Bytes received before approval cancel the pending gesture. Ordinary station processing continues while waiting. A qualifying short press without a pending request does nothing. Only after approval does the board take exclusive ownership of the USB stream and suspend normal radio handling.
3. Board → phone `LL1 NEXT n offset count` requests **one** block of the exact `.luna` file, starting at offset 0. Phone → board `LL1 DATA n offset base64` supplies it. Offsets and lengths are decimal decoded bytes. Use standard padded Base64 with no wrapping. The first credits are `0 112` (signed header), `112 288` (app prefix), then consecutive 1024-byte blocks from offset 400 with a possibly shorter last block. Never pipeline, repeat or resume. An unchanged offset, wrong nonce, malformed response or missing acknowledgement is not progress.
4. After the last block, only `LL1 REBOOT n` confirms trial selection. Rejection during upload yields `LL1 ERROR n` if possible. If the driver accepts the complete final line, the board waits up to 500 ms for USB transmission to finish. It restarts after **either** outcome, even if the write fails or the wait times out. Losing the response does not undo slot selection. A mere `VERSION` or an unapproved request does not trigger a restart.

Android tolerates receiver reports alongside `VERSION` and while awaiting approval. `WAIT` and all or part of the first `NEXT` can arrive in one read. Starting with that `NEXT`, each reply must end at the last byte of its read. An unexpected line or even a partial suffix after `NEXT` or `REBOOT` (including `ERROR` or `BOOT`) aborts the transfer without sending another block or reporting success.

The 4096-byte RX ring accommodates the largest frame (<1.5 KiB). No credit is issued while verifying the signature, erasing or writing flash, or reading it back. Base64 prevents bytes of a package from becoming commands across a reset. The firmware limits reception to 10 seconds per frame and 600 seconds total from physical approval; incoming bytes do not extend either deadline. Android also bounds elapsed time and unsolicited input; the caller can impose a shorter deadline.

## Flash and test boundaries

USB uses the [same receiver as Wi-Fi](ota.md#what-the-checks-cover). No erase occurs before the owner's signature, revision, descriptor, stable boot and A/B slot checks. After that point an interruption **can leave the inactive slot erased or partially written**. The bootable prefix is withheld until the signed digest matches the buffered prefix and flash readback. Only a validated image is selected. Neither the running slot nor `llstate` is an upload target. Protect USB access: a capability bit does not identify a particular owner or attest the board, and signed updates are not hardware secure boot.

[Host tests](../README.md#quick-start-without-devices) cover the parser, physical gate and the actual receiver using a scripted USB peer and fake slots. `UsbUpdateTest` covers the JVM client with a fake `ServicePort`. These do not test physical USB timing, flash, radio operation or rollback on hardware.
