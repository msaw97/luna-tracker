# Luna RadioLink pairing over Android USB OTG

[Documentation](../README.md#documentation) · [Android USB setup](phone-setup.md) · [Luna RadioLink firmware](luna-radiolink.md) · [Radio safety](radio-evidence.md)

Use **Pair two new radios** only for two unassigned boards running the same compatible firmware. For an existing pair, [verify without writing](#verify-after-restart). Pairing does not flash, erase, back up, rekey or recover a board.

## First setup on a bench

### Prepare both boards

- Keep both boards off the animal. With power off, fit **both 868 MHz antennas**. Check the GPS (GNSS) assembly on the **Transmitter (T)**. Physically label T and the **Receiver (R)**.
- Check [EU868 authorization and radio safety](radio-evidence.md) before starting. An armed board can transmit real reports on boot. Use stable power, one trusted phone and a direct USB OTG data cable, **no hub**.
- Close USB monitors and stop capture and logging. The same fresh pairing key goes to both boards over **unencrypted USB**. Connect one trusted board at a time. Never switch tools or sessions mid-pairing.

### Inspect R first, then T

Go to **Equipment → Firmware → USB → Open USB setup**. Use normal startup, not ROM mode. Selecting **Pair two new radios** starts a **10-minute** limit, including cable swaps.

1. Connect **R** and select **Read radio over USB**. Wait for the prompt to change boards.
2. Disconnect R, connect **T** and read it. Leave T connected for the first write.
3. Proceed only if both boards are `N / NEW` (**Unassigned**) and the app confirms matching builds and owner-key capability. Check both labels: USB IDs, device addresses and `N` cannot distinguish two unassigned boards.

### Confirm four writes

```mermaid
flowchart LR
    R1["R: inspect"] -->|"Swap"| T1["T: inspect and assign"]
    T1 -->|"Swap"| R2["R: assign, then activate"]
    R2 -->|"Swap"| T2["T: activate"]
```

For each row, check the label and read the board for that step. Select **Review changes → Confirm and write** separately each time. **Never move the cable until the app verifies the result and prompts you to swap.**

Staging leaves the radio inactive. **Before step 3**, recheck both antennas and permission to transmit. Activation persists across restarts. Real position transmissions can begin immediately.

| Step | Connected board | Wait for |
|---|---|---|
| 1. Assign the Transmitter (`STAGE T`) | Keep **T** connected | `STAGED` and the prompt for R |
| 2. Assign the Receiver (`STAGE R`) | Swap to **R** | `STAGED`; keep R connected |
| 3. Activate the Receiver (`ARM R`) | Read **R** again and confirm separately | `ARMED` and the prompt for T |
| 4. Activate the Transmitter (`ARM T`) | Swap to **T** | `ARMED` and confirmation of both roles and keys |

If any write is uncertain, [stop immediately](#stop-conditions). Do not repeat the step.

### Verify after restart

After both radios restart, choose **Verify a pair without writing** in USB setup. Read **T first**, then **R**. Only the second successful read confirms matching states and key proofs for the expected roles.

| Result | What to do |
|---|---|
| Matching `ARMED` pair | [Resume tracking](phone-setup.md#resume-tracking). Test reception and a fresh GPS fix separately; USB verifies neither. |
| Matching `STAGED` pair | Tracking is inactive. Verification cannot authorize activation or resume interrupted pairing. |
| Mismatch or missing reply | Check labels and the connection. Investigate without changing either board. |

**If T does not respond:** firmware built from the current source can put an armed T into timer-based deep sleep. Leave it connected and allow up to one **300 s** cycle for it to wake. Then reconnect if needed. **BOOT is a strapping pin, not a deep-sleep wake button.** Pairing and verification need no button press.

### Stop conditions

- **Before any write:** if the app refuses a check, confirm the board, firmware, normal boot mode, cable and USB access. Close other serial clients and inspect again. Granting USB permission never authorizes a write.
- **During pairing, once a write is possible:** stop on a lost acknowledgement, failed readback, unexpected disconnect, cancellation, app termination or timeout. **Treat both boards as potentially active.** The phone has no recovery key.
- **Partial or uncertain pairing:** do not retry one board, rekey, restore a snapshot or mix boards. Arrange [supervised full clean provisioning of both boards](pairing.md#failure-and-recovery) before starting again with two `NEW` boards and a fresh key.

### Optional Wi-Fi password

1. Choose **Set Wi-Fi password**. Read one OTA-enabled, `ARMED` board and check its role and build. USB updates do not need this password.
2. Select **Enter new password**. Use a unique random WPA2 password per board: **16–63 ASCII letters or digits**, not all identical. Never reuse another password, the radio key or the signing passphrase.
3. Enter it twice in the hidden, non-persisted fields. Confirm each set or replacement separately. The password travels over plaintext USB and is **stored unencrypted on the board**.
4. Require **Wi-Fi password saved** (`SAVED`). If the reply is missing, the result is unknown. Stop; do not retry automatically. Saving does not start Wi-Fi. Follow the [physical activation and precautions](ota.md#update-from-the-phone) only while the application is awake.

## UI integration (`pl.lunatracker.app.firmware`)

Create one fresh `Pairing()` per flow, not per attachment. Keep it in memory only. Calls block: run them on one worker with exclusive use of a `ServicePort` for the whole call. Do not run a parallel serial reader.

### Calls and transitions

| `pairing.step` before | Call | `pairing.step` on success |
|---|---|---|
| `Pairing.Step.STAGE_T` (initial) | `pairing.stage(port, 'T')` | `STAGE_R` |
| `STAGE_R` | `pairing.stage(port, 'R')` | `ARM_R` |
| `ARM_R` | `pairing.arm(port, 'R')` | `ARM_T` |
| `ARM_T` | `pairing.arm(port, 'T')` | `DONE` |
| `STAGE_T` (new instance) | `pairing.verify(port, 'T'): String` | `VERIFY_R` |
| `VERIFY_R` | `pairing.verify(port, 'R'): String` | `DONE` |
| `STAGE_T` (new instance) | `pairing.wifi(port, role, password: CharArray)` | `DONE` |

- **Consent:** require separate human confirmation for every `STAGE`, `ARM` and `WIFI`. Never start a write automatically on attach, permission grant, step change or retry. `UsbUpdate(port).check()` reads `VERSION` for the preview; it cannot replace the fresh `INFO` inside an action.
- **Verification:** `verify` returns `"STAGED"` or `"ARMED"` on each call. Wait for the second success before reporting a match.
- **Password:** the controller checks `UsbInfo.ota`; LL1 `INFO` lacks that flag. Check both entries for equality and use `Pairing.validPassword(password)`. `wifi` consumes and clears the array on success or failure. Clear UI copies too.

### Session lifetime and errors

- The **10-minute** limit starts at `Pairing()` construction. Previews and swaps never extend it. The session schedules idle cleanup and checks time at I/O boundaries.
- Catch `Pairing.Failure`, an `IOException` with a fixed, non-sensitive message. Do not log exceptions or wire data. `pairing.mayHaveWritten: Boolean` stays true after any attempted change, even if the acknowledgement was lost.
- Failure, expiry or `pairing.close()` invalidates the session (`Pairing.Step.CLOSED`). Close on cancellation, unexpected in-flight detach or UI disposal. **Keep the session open across expected swaps between successful steps.** Discard closed sessions. Never retry or resume partial provisioning.
- `ServicePort` must bound synchronous writes (all bytes or throw), fail on disconnect and transfer ownership of read buffers. Release the port separately to abort blocked I/O. Closing the session prevents new operations but cannot retract a write already handed to the driver.

## LL1 checks and limits

### One assignment or activation

```mermaid
sequenceDiagram
    participant P as Pairing
    participant B as Connected board
    P->>B: INFO (challenge 1)
    B-->>P: Role, state and proof or dash
    P->>B: STAGE or ARM (challenge 1)
    B-->>P: STAGED or ARMED (challenge 1)
    P->>B: INFO (challenge 2)
    B-->>P: Role, new state and proof
```

- `STAGE` requires exactly `N NEW -`. `ARM` requires the expected staged role and a valid proof under this session’s key. There is no separate operation to arm arbitrary staged boards.
- Each change uses the same port and challenge as its fresh `INFO`. After the exact acknowledgement, a different challenge must confirm role, state and the full HMAC-SHA256 proof under the generated 32-byte key.

### Read-only checks and trust

`Pairing.verify` sends only `INFO`, which ends any live LL1 session. As in `tools/pair.py`, T and R receive the same fresh, nonzero challenge (16 lowercase hexadecimal digits). Both states and complete proofs must match.

Proofs cover the ASCII challenge, **not** role, state, build or physical identity. Wi-Fi setup checks a fresh challenge, expected role, armed state and proof syntax without possessing the radio key. These checks reject stale replies, not a malicious USB peer or active relay.

### Wire and secret handling

- Accept printable ASCII with LF only, at most **127 bytes including LF**, and **five seconds per exchange**. Allow one `LL1 BOOT` before the initial `INFO` on attachment, never before a write acknowledgement or its readback. Reject unexpected traffic, extra bytes, stale challenges and malformed replies.
- `SecureRandom` generates the key in memory. Neither the session nor the UI returns keys or proofs. The implementation uses byte buffers rather than secret strings, compares full proofs with `MessageDigest.isEqual` and clears owned buffers on completion or failure.
- Erasure is best effort. Runtime, cryptographic provider and driver copies may remain. Do not log, dump, persist or export this state.

`PairingTest` uses synthetic inputs and in-memory LL1 peers only. It does not validate physical provisioning, hardware timing, USB-host compatibility or RF behavior.
