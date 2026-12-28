package pl.lunatracker.app.transport

import java.util.concurrent.atomic.AtomicReference
import pl.lunatracker.app.protocol.ChangeState
import pl.lunatracker.app.protocol.LinkSettings
import pl.lunatracker.app.protocol.LunaRadioLinkSession
import pl.lunatracker.app.protocol.ProbeState
import pl.lunatracker.app.protocol.Snapshot

data class LinkState(
    val status: String = "IDLE",
    val radio: Snapshot = Snapshot(),
)

/** One outstanding UI callback per USB attempt. The reader still processes every line. */
internal class LiveUpdates {
    data class Update(val state: LinkState, val handoff: Boolean)
    private val pending = AtomicReference<Update?>()

    // Snapshots are cumulative, but the settings mailbox release belongs to the whole batch.
    fun offer(state: LinkState, handoff: Boolean): Boolean = pending.getAndUpdate { previous ->
        Update(state, handoff || previous?.handoff == true)
    } == null

    fun take(): Update = checkNotNull(pending.getAndSet(null))
}

internal fun Snapshot.disconnected(): Snapshot = copy(
    readyAtMs = null, settings = null, gpsRateUnverified = false, configSupported = false,
    receiverCfg2 = false, probe = ProbeState.UNCHECKED, change = ChangeState.IDLE, requested = null,
)

internal sealed interface SettingsCommand {
    fun start(session: LunaRadioLinkSession, now: Long): ByteArray?

    data object Probe : SettingsCommand {
        override fun start(session: LunaRadioLinkSession, now: Long) = session.probe(now)
    }

    data class Apply(val value: LinkSettings, val baseline: LinkSettings, val unverified: Boolean) : SettingsCommand {
        override fun start(session: LunaRadioLinkSession, now: Long): ByteArray? {
            // A new report may have arrived after the main thread checked the confirmation.
            if (session.snapshot.settings != baseline || session.snapshot.gpsRateUnverified != unverified) return null
            return session.configure(value, now)
        }
    }
}

/** A single handoff per attempt. Only take() runs on the USB worker. */
internal class SettingsMailbox {
    private val outgoing = AtomicReference<SettingsCommand?>()
    private var submitting = false

    fun offer(state: LinkState, settings: LinkSettings) {
        val baseline = state.radio.settings ?: return
        if (submitting || state.status != "READY" || !state.radio.canRequest(settings)) return
        submitting = true
        outgoing.set(SettingsCommand.Apply(settings, baseline, state.radio.gpsRateUnverified))
    }

    fun offerProbe(state: LinkState) {
        if (submitting || state.status != "READY" || !state.radio.canProbe) return
        submitting = true
        outgoing.set(SettingsCommand.Probe)
    }

    fun take(): SettingsCommand? = outgoing.getAndSet(null)

    fun handoffPublished() {
        // Block double taps until the main thread sees PENDING or a changed baseline.
        submitting = false
    }
}

internal class LinkFailure(val status: String) : Exception()

internal fun selectReceiver(names: List<String>, expected: String? = null): String {
    if (expected != null && expected !in names) throw LinkFailure("DETACHED")
    if (names.isEmpty()) throw LinkFailure("MISSING")
    return names.singleOrNull() ?: throw LinkFailure("MULTIPLE")
}

// ESP32-S3 USB Serial/JTAG is shared with the ROM. Only a matching READY starts reception.
internal fun isLunaRadioLinkCandidate(vendor: Int, product: Int) = vendor == 0x303a && product == 0x1001

// Do not reopen after an explicit disconnect, denial or failed handshake on every resume.
internal fun LinkState.autoConnectAllowed() = status in setOf("IDLE", "MISSING", "DETACHED")

internal fun Snapshot.linkState(handshakeMs: Long): LinkState {
    val status = when {
        rebooted -> "REBOOTED"
        ready -> "READY"
        handshakeMs >= 30_000L -> "TIMEOUT"
        else -> "HANDSHAKE"
    }
    return LinkState(status, this)
}

internal fun LinkState.timerBaseMs(): Long? =
    if (status == "READY" && radio.ready) radio.contactMs ?: radio.readyAtMs else null

internal fun writeFully(size: Int, transfer: (offset: Int, remaining: Int) -> Int) {
    var offset = 0
    while (offset < size) {
        val remaining = size - offset
        val count = transfer(offset, remaining)
        if (count !in 1..remaining) throw LinkFailure("USB_ERROR")
        offset += count
    }
}
