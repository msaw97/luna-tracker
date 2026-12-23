package pl.lunatracker.app.protocol

import java.io.IOException
import java.security.SecureRandom

data class Fix(
    val lat: Double,
    val lon: Double,
    val timestamp: Long,
    val receivedMs: Long,
    val precisionBits: Int? = null,
    val satellites: Int? = null,
    val pdopHundredths: Int? = null,
    val ageAtReceiptMs: Long = 0,
) {
    fun ageMs(elapsedMs: Long): Long = ageAtReceiptMs + (elapsedMs - receivedMs).coerceAtLeast(0)
}

data class Snapshot(
    val ready: Boolean = false,
    val candidate: Int? = null,
    val confirmed: Boolean = false,
    val contactMs: Long? = null,
    val fix: Fix? = null,
    val rssi: Int? = null,
    val snr: Float? = null,
    val packets: Int = 0,
    val error: String? = null,
)

/** A new request starts a new session, including selection. Transport owns timeouts and disconnects. */
class RadioSession {
    private val frames = SerialFrames()
    private val random = SecureRandom()
    private var nonce = 0
    private var setup = Setup()
    private var started = 0L
    private val seen = linkedSetOf<Int>()

    @Volatile
    var snapshot: Snapshot = Snapshot()
        private set

    @Synchronized
    fun request(): ByteArray {
        val previous = nonce
        do {
            nonce = random.nextInt()
        } while (nonce == 0 || nonce == 69420 || nonce == previous) // 69420 suppresses NodeInfo.
        frames.reset()
        setup = Setup()
        seen.clear()
        snapshot = Snapshot()
        return configRequest(nonce)
    }

    @Synchronized
    fun feed(bytes: ByteArray, elapsedMs: Long, epochSeconds: Long) {
        if (nonce == 0 || snapshot.error != null) return
        frames.feed(bytes, snapshot.confirmed) frame@{ buffer, length, liveAtSync ->
            if (snapshot.error != null) return@frame
            val event = try {
                Meshtastic(buffer, length).decode(liveAtSync, elapsedMs)
            } catch (_: IOException) {
                // A damaged startup record could hide another favorite. Don't approve a partial list.
                setup.damaged = true
                null
            }
            if (event != null) accept(event, elapsedMs, epochSeconds)
        }
        if (snapshot.error != null) frames.reset()
    }

    @Synchronized
    fun confirm(candidate: Int) {
        if (snapshot.ready && snapshot.candidate == candidate) snapshot = snapshot.copy(confirmed = true)
    }

    private fun accept(event: RadioEvent, elapsedMs: Long, now: Long) {
        if (event == RadioEvent.Reboot) {
            setup = Setup()
            if (snapshot.ready) snapshot = Snapshot(error = "REBOOTED")
        } else if (!snapshot.ready) {
            if (event is RadioEvent.Complete) {
                // A different completion terminates an older response, not our own.
                if (event.nonce == nonce) {
                    snapshot = setup.finish()
                    started = now
                }
                setup = Setup()
            } else setup.collect(event)
        } else when (event) {
            is RadioEvent.Local -> snapshot = Snapshot(error = "REBOOTED")
            is RadioEvent.Channel -> if (!event.valid) snapshot = Snapshot(error = "CHANNEL")
            is RadioEvent.Device -> if (!event.receiver) snapshot = Snapshot(error = "RECEIVER")
            is RadioEvent.Packet -> receive(event, elapsedMs, now)
            else -> Unit // Don't reselect from later node updates or duplicate completions.
        }
    }

    private fun receive(packet: RadioEvent.Packet, elapsedMs: Long, now: Long) {
        val state = snapshot
        if (!state.confirmed || state.candidate != packet.sender) return
        if (packet.rxTime != 0L && packet.rxTime < started) return
        if (elapsedMs < (state.contactMs ?: 0L) || !seen.add(packet.id)) return
        if (seen.size > 1024) seen.remove(seen.first())

        val fix = packet.fix?.takeIf {
            it.timestamp in started..now && it.timestamp > (state.fix?.timestamp ?: 0L)
        }?.let { it.copy(ageAtReceiptMs = (now - it.timestamp) * 1000) }
        snapshot = state.copy(
            contactMs = elapsedMs,
            fix = fix ?: state.fix,
            packets = state.packets + 1,
            rssi = packet.rssi,
            snr = packet.snr,
        )
    }

    private class Setup {
        private var local: RadioEvent.Local? = null
        private var receiver: Boolean? = null
        private var primary = false
        private var badChannel = false
        private val nodes = mutableMapOf<Int, Boolean>()
        var damaged = false

        fun collect(event: RadioEvent) {
            when (event) {
                is RadioEvent.Local -> {
                    if (local != null) damaged = true
                    local = event
                }
                is RadioEvent.Device -> receiver = event.receiver && receiver != false
                is RadioEvent.Channel -> {
                    if (!event.valid) badChannel = true
                    if (event.index == 0) primary = true
                }
                is RadioEvent.Node -> {
                    if (nodes.size >= 1024 && event.num !in nodes) damaged = true
                    else nodes[event.num] = event.favorite
                }
                else -> Unit
            }
        }

        fun finish(): Snapshot {
            val self = local
            if (damaged || self == null || self.num == 0 || self.num == -1 || receiver != true) {
                return Snapshot(error = "RECEIVER")
            }
            if (!primary || badChannel) return Snapshot(error = "CHANNEL")
            if (self.nodeCount != 0 && self.nodeCount != nodes.size) return Snapshot(error = "FAVORITE")
            val candidate = nodes.entries.singleOrNull { it.key != self.num && it.value }?.key
            if (candidate == null || candidate == 0 || candidate == -1) return Snapshot(error = "FAVORITE")
            return Snapshot(ready = true, candidate = candidate)
        }
    }
}
