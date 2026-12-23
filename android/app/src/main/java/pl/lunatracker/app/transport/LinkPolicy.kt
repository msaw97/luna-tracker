package pl.lunatracker.app.transport

import pl.lunatracker.app.protocol.Snapshot

data class LinkState(
    val status: String = "IDLE",
    val radio: Snapshot = Snapshot(),
    val confirmedMs: Long? = null,
    val periodSeconds: Int? = null,
)

internal class LinkFailure(val status: String) : Exception()

internal fun selectReceiver(names: List<String>, expected: String? = null): String {
    if (expected != null && expected !in names) throw LinkFailure("DETACHED")
    if (names.isEmpty()) throw LinkFailure("MISSING")
    return names.singleOrNull() ?: throw LinkFailure("MULTIPLE")
}

internal fun isXiao(vendor: Int, product: Int) = vendor == 0x2886 && product == 0x0059

internal fun Snapshot.canConfirm(id: Int) = ready && error == null && !confirmed && candidate == id

internal fun Snapshot.linkState(handshakeMs: Long, confirmedMs: Long?): LinkState {
    val status = when {
        error != null -> "PROTOCOL_ERROR"
        ready -> "READY"
        handshakeMs >= 30_000L -> "TIMEOUT"
        else -> "HANDSHAKE"
    }
    return LinkState(status, this, confirmedMs.takeIf { confirmed && status == "READY" })
}

internal fun LinkState.timerBaseMs(): Long? = confirmedMs?.let { radio.contactMs ?: it }

internal fun writeFully(size: Int, transfer: (offset: Int, remaining: Int) -> Int) {
    var offset = 0
    while (offset < size) {
        val remaining = size - offset
        val count = transfer(offset, remaining)
        if (count !in 1..remaining) throw LinkFailure("USB_ERROR")
        offset += count
    }
}
