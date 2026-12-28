# Luna RadioLink pairing over Android USB OTG

Use **one trusted phone, one direct USB OTG data cable and two physically labelled boards**, not a hub. Both boards should already run the same compatible [Luna RadioLink firmware](luna-radiolink.md). This procedure does not flash, erase, back up, rekey or recover a board.

## First setup on a bench

1. With power off, fit **both 868 MHz antennas**. Check the GNSS assembly on the Transmitter (tracker, **T**). Keep the Receiver (**R**) separate and labelled. Do not use an animal for setup. An armed board can transmit real reports on boot.
2. Stop any USB monitor, capture or logging. In **Pair two new radios**, read **R** first, unplug it, then read **T**. Expect `N / NEW` for both. The app checks matching build numbers and owner-key capability before allowing the first write. Check the physical labels yourself. Do not proceed with only one known-new board. USB identifiers, the device address and `N` cannot distinguish two unassigned boards.
3. Keep **T** connected, check the label again, then confirm **STAGE T**. Wait for `STAGED` and the prompt for R **before** unplugging. Connect **R**, check and confirm **STAGE R**. Neither step starts the radio. The same fresh key is sent to both boards over **plaintext USB**.
4. Check [EU868 authorization and radio safety](radio-evidence.md). Keep **R** connected and confirm **ARM R** separately. After its `ARMED` readback, reconnect **T**, check it and confirm **ARM T**. Never move the cable during an operation. Arming persists; actual position transmissions can begin now.
5. After a restart, use the separate **verify** flow: T then R. Expect a matching `ARMED` pair. This is a USB key/role/state check, **not an RF test**. Verification can also check an existing `STAGED` pair but never authorizes an ARM or resumes an interrupted setup.

### Stop conditions

- Before any modifying command, a refusal can mean a wrong board, busy port, ROM, incompatible firmware or cable problem. Correct the setup before a fresh inspection. Never accept a USB permission prompt as consent to write.
- **If pairing is partial or uncertain, stop.** A lost acknowledgement, failed readback, disconnect, cancellation, process death or expiry after the first possible change can leave either board provisioned or armed. Treat both as potentially active. Do not retry one board, rekey, restore a snapshot or mix boards. Follow the [external full clean provisioning requirement](pairing.md#failure-and-recovery) for **both** before starting again. No recovery key exists on the phone.
- A mismatch in a read-only check is not permission to change either device. Confirm the physical labels and investigate separately.

### Optional Wi-Fi password

Use the separate password operation on **one OTA-enabled, ARMED** board at a time after checking its role and build. Explicitly confirm each set or replacement. Use a unique random WPA2 password per board: 16–63 ASCII letters or digits, not all identical. Never reuse any other key or password. Enter it twice in hidden, non-persisted fields. It travels over plaintext USB and is **unencrypted on the board**. Only `SAVED` confirms the change. A missing reply means the result is unknown; stop without an automatic retry. This does not start Wi-Fi; see [physical activation and precautions](ota.md#update-from-the-phone).

## UI integration (`pl.lunatracker.app.firmware`)

Use a **fresh** `Pairing()` per flow. Keep it in memory only, across sequential USB connections. Each call is blocking: use one worker, one exclusive `ServicePort` for the whole call, and no parallel serial reader. Never automatically start a modifying call on attach, permission grant, step change or retry. Get a separate human confirmation for **each** STAGE, ARM and WIFI. `UsbUpdate(port).check()` may be used for a preview; it cannot substitute for the fresh INFO inside the action.

| `pairing.step` before | Call | `pairing.step` on return |
|---|---|---|
| `Pairing.Step.STAGE_T` (initial) | `pairing.stage(port, 'T')` | `STAGE_R` |
| `STAGE_R` | `pairing.stage(port, 'R')` | `ARM_R` |
| `ARM_R` | `pairing.arm(port, 'R')` | `ARM_T` |
| `ARM_T` | `pairing.arm(port, 'T')` | `DONE` |
| `STAGE_T` (new instance) | `pairing.verify(port, 'T'): String` | `VERIFY_R` |
| `VERIFY_R` | `pairing.verify(port, 'R'): String` | `DONE` |
| `STAGE_T` (new instance) | `pairing.wifi(port, role, password: CharArray)` | `DONE` |

`verify` returns `"STAGED"` or `"ARMED"` each time. **Only the second successful call confirms a match.** WIFI consumes and clears the password array on success or failure; ask for it twice and check equality in the UI first. `Pairing.validPassword(password)` checks the character and length policy. Clear UI copies as well. The controller checks `UsbInfo.ota` for Wi-Fi; LL1 `INFO` itself does not include that flag.

Catch `Pairing.Failure` (an `IOException` with a fixed, non-sensitive message). Do not log exceptions or wire data. `pairing.mayHaveWritten: Boolean` stays true after any attempted board change, even if its acknowledgement was lost. Any failure, expiry or `pairing.close()` invalidates the session (`Pairing.Step.CLOSED`). Close on cancellation, unexpected in-flight detach or disposal, and release the port separately to abort blocked I/O. **Do not close the session on the expected unplug between successful steps.** Discard closed sessions; no retries or resumption of partial provisioning.

The hard limit is **10 minutes from `Pairing()` construction**, not extended by swaps or previews. The session schedules cleanup even if idle and checks time again at I/O boundaries. Stop sooner on UI abandonment. `ServicePort` must provide bounded, synchronous writes (all bytes or throw), fail on disconnect and transfer ownership of read buffers. Closing the session prevents new operations; it cannot retract a write already handed to the driver.

## LL1 checks and limits

- Each STAGE requires a fresh `INFO` with exactly `N NEW -`. Each ARM requires a fresh `INFO` for the expected staged role **and** a proof under this session's key. Only that port and that challenge are used for the corresponding change. After each exact `STAGED` or `ARMED` acknowledgement, a different challenge must confirm role, state and full HMAC-SHA256 under the generated 32-byte key. There is no separate way to arm arbitrary staged boards.
- Read-only verification sends only `INFO` (which ends any live LL1 session). It uses the **same fresh nonzero 16-lowercase-hex challenge** for T and R as in `tools/pair.py`, and compares both complete proofs and states. Proofs cover the ASCII challenge, **not** role, state, build or physical identity. Wi-Fi setup checks a fresh challenge, expected role, armed state and proof syntax but does not have the radio key. These checks reject stale replies, not a malicious USB peer or an active relay. Use trusted boards, cables and a trusted phone.
- Strict printable ASCII and LF only, 127 bytes including LF, five seconds per exchange. One `LL1 BOOT` can precede the initial `INFO` on an attachment, never a write acknowledgement or its readback. Unexpected traffic, extra bytes in a reply, stale challenges and malformed responses fail closed.
- The key is generated in memory with `SecureRandom`. Neither the session nor the UI contract returns key material or proofs. The implementation uses byte buffers rather than secret strings, compares full proofs with `MessageDigest.isEqual`, and clears owned buffers on completion or failure. Erasure is best effort; runtime, cryptographic provider and driver copies cannot be guaranteed scrubbed. Do not log, dump, persist or export this state.

`PairingTest` uses in-memory LL1 peers and synthetic inputs only. No physical provisioning, hardware timing, USB-host compatibility or RF behavior is established by these tests.
