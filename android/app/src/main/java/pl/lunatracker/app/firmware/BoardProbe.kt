package pl.lunatracker.app.firmware

import java.security.SecureRandom
import pl.lunatracker.app.protocol.Meshtastic
import pl.lunatracker.app.protocol.RadioEvent
import pl.lunatracker.app.protocol.SerialFrames
import pl.lunatracker.app.protocol.configRequest

/** Only live for the current process. No identifiers in notifications, UI labels, files or logs. */
internal class Board(
    val receiver: Boolean,
    val version: String,
    private val mac: Long,
    private val node: Int,
    private val favorite: Int?,
    private val period: Int,
) {
    fun checkRom(bytes: ByteArray) {
        require(bytes.size == 6 && bytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 255) } == mac)
    }

    fun checkReadback(other: Board, expectedVersion: String) {
        require(other.version == expectedVersion && other.mac == mac && other.node == node &&
            other.receiver == receiver && other.favorite == favorite && other.period == period)
    }
}

/** Separate from walk startup: accept TRACKER as well, never produce live packets or retain keys. */
internal class BoardProbe {
    private val frames = SerialFrames()
    private val nonce = SecureRandom().nextInt(0x70000000) + 0x10000000
    private var records = Records()
    fun request() = configRequest(nonce)
    fun clear() = frames.reset()

    fun feed(bytes: ByteArray): Board? {
        var result: Board? = null
        frames.feed(bytes) frame@{ buffer, length ->
            if (result != null) return@frame
            when (val event = Meshtastic(buffer, length).decode(false, 0, maintenance = true)) {
                is RadioEvent.Complete -> {
                    if (event.nonce == nonce) result = records.board()
                    records = Records()
                }
                RadioEvent.Reboot -> records = Records()
                else -> records.add(event)
            }
        }
        return result
    }

    private class Records {
        private var local: RadioEvent.Local? = null
        private var metadata: RadioEvent.Metadata? = null
        private var role: Int? = null
        private var interval: Int? = null
        private var primary = false
        private var invalid = false
        private val nodes = mutableMapOf<Int, RadioEvent.Node>()

        fun add(event: RadioEvent?) {
            when (event) {
                is RadioEvent.Local -> if (local == null) local = event else invalid = true
                is RadioEvent.Metadata -> if (metadata == null) metadata = event else invalid = true
                is RadioEvent.Device -> if (role == null) role = event.role else invalid = true
                is RadioEvent.ReportInterval -> if (interval == null) interval = event.seconds else invalid = true
                is RadioEvent.Channel -> {
                    if (!event.valid || (event.index == 0 && primary)) invalid = true
                    if (event.index == 0) primary = true
                }
                is RadioEvent.Node -> if (nodes.size >= 1024 || nodes.put(event.num, event) != null) invalid = true
                else -> Unit
            }
        }

        fun board(): Board {
            val self = requireNotNull(local)
            require(!invalid && primary && self.num != 0 && self.num != -1 && metadata?.model == 81)
            require(role == 1 || role == 5) // CLIENT_MUTE or TRACKER
            require(self.nodeCount == 0 || self.nodeCount == nodes.size)
            val mac = requireNotNull(nodes[self.num]?.mac)
            require(mac in 1 until 0xffffffffffffL && mac and 0x010000000000L == 0L)
            val favorite = if (role == 1) {
                nodes.values.single { it.num != self.num && it.favorite }.num.also { require(it != 0 && it != -1) }
            } else null
            return Board(role == 1, requireNotNull(metadata?.firmware), mac, self.num, favorite, requireNotNull(interval))
        }
    }
}
