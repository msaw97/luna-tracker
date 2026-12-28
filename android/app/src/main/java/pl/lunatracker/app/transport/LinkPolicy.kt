package pl.lunatracker.app.transport

import java.util.concurrent.atomic.AtomicReference
import pl.lunatracker.app.protocol.ChangeState
import pl.lunatracker.app.protocol.LinkSettings
import pl.lunatracker.app.protocol.Snapshot

data class LinkState(
    val status: String = "IDLE",
    val radio: Snapshot = Snapshot(),
)

internal fun Snapshot.disconnected(): Snapshot = copy(
    readyAtMs = null, reportSeconds = null, settings = null, configSupported = false,
    change = ChangeState.IDLE, requested = null,
)

/** A single handoff per attempt. Only take() runs on the USB worker. */
internal class SettingsMailbox {
    private val outgoing = AtomicReference<LinkSettings?>()
    private var submitting = false

    fun offer(state: LinkState, settings: LinkSettings) {
        if (submitting || state.status != "READY" || !state.radio.canRequest(settings)) return
        submitting = true
        outgoing.set(settings)
    }

    fun take(): LinkSettings? = outgoing.getAndSet(null)

    fun published(state: LinkState) {
        // Block double taps even between take() and the main thread seeing PENDING.
        if (state.radio.change == ChangeState.PENDING) submitting = false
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
