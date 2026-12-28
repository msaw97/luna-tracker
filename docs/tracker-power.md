# Transmitter power management

[Documentation](../README.md#documentation) · [Tracker settings](architecture.md#tracker-settings) · [Radio timing](radio-evidence.md#airtime-budget) · [Bench checks](field-test.md#power-and-wake)

**Source firmware, not the signed 0.1.0 bundle.** The Transmitter schedules work around your settings. It never moves the sliders, infers motion or switches spreading factor on its own. Battery life has not been measured.

## What the sliders control

| Android setting | Firmware decision | What stays unchanged |
|---|---|---|
| GPS interval **G** | When a position sample is due and whether there is time for GNSS standby | A report never includes an old point just to fill a gap. |
| LoRa interval **T** | When to report and open a command window | No extra reports to catch up after delays. |
| Spreading factor **SF** | Airtime, minimum time off air and command window length | RF output stays at 5 dBm. |

For **G ≥ 1 s**, the awake L76K normally outputs at 1 Hz. Only [0.2 and 0.5 s](faster-tracking.md#gnss) need faster output. Sampling more often than reporting does not create a route buffer.

### Examples at SF7

| GPS / LoRa | Expected behavior, not a runtime estimate |
|---|---|
| 1 s / 10 s | GNSS stays on. Each report can carry the newest fix. |
| 60 s / 10 s | GNSS can rest between samples. Radio contact continues every 10 s under normal conditions, usually with status only. |
| 60 s / 60 s | Timer sleep is possible if acquisition and the command window leave enough time. |
| 300 s / 300 s | The longest idle interval. A settings command may wait up to one report period for its first opportunity. |

## GNSS acquisition

```mermaid
flowchart TD
    A{"G at least 30 s?"} -->|No| B["Keep GNSS awake"]
    A -->|Yes| C["Check fix and update wake lead"]
    C --> E{"Over 5 s to rest?"}
    E -->|No| B
    E -->|Yes| F["Request standby on GPIO1"]
    F --> G["Wake before the next sample"]
    G --> C
```

**Cold start.** At G ≥ 30 s the initial budget is the shorter of G and 45 s. If T covers that budget, the first report may wait for a fix. If T is shorter, send status on schedule and keep trying through the first report at or after the budget. A status report still opens a command window. Later reports do not wait for acquisition.

**Warm wake.** The [scheduler](../firmware/main/node.cpp) measures the time to the first fresh RMC after wake. It also needs a fresh fix at the scheduled sample. The [wake lead](../firmware/main/power.hpp) is the time allowed for acquisition before the sample:

| Event | Decision |
|---|---|
| Start or change settings | Initialize all four entries to 20 s. |
| Successful wake | Add 2 s to the observed time, clamp to 5–60 s and replace the oldest entry. Use the largest of the four. |
| Miss | Double the lead, clamp to 45–60 s and fill all four entries. |
| Four good continuous samples after fallback | Retry with the initial 20 s lead. Continuous reception is not a wake measurement. |

GPIO1 requests standby, not a power cut. GNSS stays awake while the firmware verifies or restores the UART configuration. A sleeping GNSS does not prevent the radio from receiving a command after a report.

## CPU and radio sleep

The SX1262 sleeps between exchanges. While waiting for TX completion, the task can drain GNSS data. The ESP32-S3 scales from 80 MHz to the configured maximum. UART uses the crystal clock. A FreeRTOS queue set wakes the task on UART, DIO1 or maintenance events; timeouts also service USB and scheduler deadlines.

| Mode | Entry conditions |
|---|---|
| Light sleep allowed | Idle wait ≥ 20 ms, GNSS and radio asleep, no held maintenance button and no detected USB host for at least 1 s. |
| Timer deep sleep | Same quiet peripherals and USB/button guards; **G = T = 60 or 300 s**, aligned deadlines, no command window, pending reply, verification or restoration. More than 30 s must remain after subtracting the learned lead and a 2 s boot allowance. |
| Receiver | USB-powered. It listens continuously outside commands and retuning. It does not use this CPU sleep policy. |

### One timer cycle

```mermaid
sequenceDiagram
    participant T as Transmitter
    participant R as Receiver
    T->>R: Report
    Note over T,R: Command window closes with no request
    T->>T: Save timing hint and arm timer
    Note over T: Deep sleep
    T->>T: Reboot, reload state and acquire GNSS
    T->>R: Next eligible report or status
```

The RTC hint contains only a settings ID, acquisition history and the next report deadline. An incompatible or out-of-range hint is ignored. Every wake still runs startup checks, loads NVS, observes the full RF holdoff and reserves fresh counters before transmitting. Include these writes and boot time in endurance tests.

## Maintenance while asleep

**Only the timer wakes an already deep-sleeping Transmitter.** A cable or BOOT press does not. This differs from a host already detected before sleep, which prevents entry.

1. Connect the data cable and leave it attached for up to one configured cycle (at most 300 s under normal operation).
2. If the port does not enumerate, reconnect while the board is awake. Light sleep can also require a reconnect. Read the version and confirm the role.
3. Follow the [USB update](usb-update.md) or [Wi-Fi OTA](ota.md) procedure only while the application is running. **Do not hold BOOT across reset**: GPIO0 selects the boot mode.

If the port still fails, [isolate the fault](field-test.md#isolate-a-fault) rather than erasing a paired board. For power measurements, disconnect USB: its presence changes the sleep policy. [Boot-local counters](usb-protocol.md#bench-diagnostics) do not survive timer sleep.
