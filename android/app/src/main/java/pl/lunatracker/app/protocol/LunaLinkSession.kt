package pl.lunatracker.app.protocol

import java.security.SecureRandom

// Only the GNSS timestamp is Unix time. Contact, arrival and ageing use elapsed realtime.
data class Fix(
    val lat: Double,
    val lon: Double,
    val unixMs: Long,
    val receivedMs: Long,
    val ageAtReceiptMs: Long = 0,
) {
    fun ageMs(elapsedMs: Long): Long = ageAtReceiptMs + (elapsedMs - receivedMs).coerceAtLeast(0)
}

data class Snapshot(
    val readyAtMs: Long? = null,
    val reportSeconds: Int? = null,
    val contactMs: Long? = null,
    val fix: Fix? = null,
    val rssi: Int? = null,
    val snr: Float? = null,
    val packets: Int = 0,
    val measurements: Int = 0,
    val fixGapMs: Long? = null,
    val rebooted: Boolean = false,
) {
    val ready: Boolean get() = readyAtMs != null && !rebooted
}

private val random = SecureRandom()

private fun newNonce(): String {
    var value: Long
    do {
        value = random.nextLong()
    } while (value == 0L)
    return java.lang.Long.toHexString(value).padStart(16, '0')
}

/** One session per open port, confined to the USB reader thread. */
internal class LunaLinkSession {
    private val nonce = newNonce()
    private val line = ByteArray(127 - 1) // Reserve one byte for LF.
    private var length = 0
    private var startedUnixMs = 0L
    private var counter = 0L

    var snapshot = Snapshot()
        private set

    fun hello(): ByteArray = "LL1 HELLO $nonce\n".toByteArray(Charsets.US_ASCII)

    fun feed(bytes: ByteArray, elapsedMs: Long, unixMs: Long) {
        if (snapshot.rebooted) return
        for (byte in bytes) {
            when {
                byte == '\n'.code.toByte() -> {
                    if (length > 0) accept(String(line, 0, length, Charsets.US_ASCII), elapsedMs, unixMs)
                    line.fill(0)
                    length = 0
                    if (snapshot.rebooted) return
                }
                length in line.indices && byte.toInt() in 32..126 -> line[length++] = byte
                else -> length = -1 // Discard the whole malformed line, including any valid-looking tail.
            }
        }
    }

    private fun accept(text: String, elapsedMs: Long, unixMs: Long) {
        val state = snapshot
        if (state.readyAtMs == null) {
            if (text == "LL1 READY $nonce") {
                startedUnixMs = unixMs
                snapshot = Snapshot(readyAtMs = elapsedMs)
            }
            return
        }
        if (text == "LL1 BOOT") {
            snapshot = Snapshot(rebooted = true)
            return
        }
        if (elapsedMs < (state.contactMs ?: state.readyAtMs)) return
        if (!text.startsWith("LL1 ") || '+' in text) return
        val fields = text.split(' ', limit = 11)
        val position = when {
            fields.size == 7 && fields[1] == "S" -> false
            fields.size == 10 && fields[1] == "P" -> true
            else -> return
        }
        if (fields[2] != nonce) return
        val period = when (fields[3]) {
            "1" -> 1
            "10" -> 10
            "300" -> 300
            else -> return
        }
        val next = fields[4].toLongOrNull() ?: return
        if (next <= counter) return
        val rssi = fields[fields.lastIndex - 1].toIntOrNull() ?: return
        val snr10 = fields.last().toIntOrNull() ?: return
        if (rssi !in -200..-1 || snr10 !in -500..500) return

        var fix: Fix? = null
        if (position) {
            val stamp = fields[5].toLongOrNull() ?: return
            val lat = fields[6].toIntOrNull() ?: return
            val lon = fields[7].toIntOrNull() ?: return
            // A live packet can carry an old measurement. Never refresh its age or arrival gap.
            if (stamp in startedUnixMs..unixMs && stamp > (state.fix?.unixMs ?: 0L) &&
                lat in -900_000_000..900_000_000 && lon in -1_800_000_000..1_800_000_000 &&
                (lat != 0 || lon != 0)
            ) {
                fix = Fix(lat / 1e7, lon / 1e7, stamp, elapsedMs, unixMs - stamp)
            }
        }
        counter = next
        snapshot = state.copy(
            reportSeconds = period,
            contactMs = elapsedMs,
            rssi = rssi,
            snr = snr10 / 10f,
            packets = state.packets + 1,
            fix = fix ?: state.fix,
            measurements = if (fix == null) state.measurements else state.measurements + 1,
            fixGapMs = if (fix == null) state.fixGapMs else state.fix?.let { elapsedMs - it.receivedMs },
        )
    }
}
