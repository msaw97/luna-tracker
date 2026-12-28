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

enum class ChangeState { IDLE, PENDING, APPLIED, UNKNOWN }

internal const val DEFAULT_RECENT_FIXES = 10
internal val RECENT_FIX_COUNTS = 2..16_384

data class Snapshot(
    val readyAtMs: Long? = null,
    val reportSeconds: Int? = null,
    val contactMs: Long? = null,
    val recentFixes: List<Fix> = emptyList(), // Oldest first, scoped to this USB session.
    val rssi: Int? = null,
    val snr: Float? = null,
    val packets: Int = 0,
    val measurements: Int = 0,
    val fixGapMs: Long? = null,
    val rebooted: Boolean = false,
    val settings: LinkSettings? = null,
    val configSupported: Boolean = false,
    val change: ChangeState = ChangeState.IDLE,
    val requested: LinkSettings? = null,
) {
    val fix: Fix? = recentFixes.lastOrNull()
    val ready: Boolean get() = readyAtMs != null && !rebooted

    internal fun canRequest(value: LinkSettings): Boolean =
        ready && configSupported && settings != null && change != ChangeState.PENDING && value.canApply
}

private const val QUEUE_TIMEOUT_MS = 5_000L
private const val RESULT_TIMEOUT_MS = 930_000L
private val random = SecureRandom()

private fun newNonce(): String {
    var value: Long
    do {
        value = random.nextLong()
    } while (value == 0L)
    return java.lang.Long.toHexString(value).padStart(16, '0')
}

/** One session per open port, confined to the USB reader thread. */
internal class LunaRadioLinkSession(private val recentLimit: () -> Int = { DEFAULT_RECENT_FIXES }) {
    private val nonce = newNonce()
    private val line = ByteArray(127 - 1) // Reserve one byte for LF.
    private var length = 0
    private var startedUnixMs = 0L
    private var counter = 0L
    private var sentAtMs = 0L
    private var queued = false
    private var linePredatesCommand = false

    var snapshot = Snapshot()
        private set

    fun hello(): ByteArray = "LL1 HELLO $nonce\n".toByteArray(Charsets.US_ASCII)

    fun configure(settings: LinkSettings, elapsedMs: Long): ByteArray? {
        if (!snapshot.canRequest(settings)) return null
        sentAtMs = elapsedMs
        queued = false
        linePredatesCommand = length != 0
        snapshot = snapshot.copy(change = ChangeState.PENDING, requested = settings)
        return "LL1 CONFIG $nonce ${settings.wire}\n".toByteArray(Charsets.US_ASCII)
    }

    fun tick(elapsedMs: Long) {
        if (snapshot.change != ChangeState.PENDING) return
        val timeout = if (queued) RESULT_TIMEOUT_MS else QUEUE_TIMEOUT_MS
        if (elapsedMs - sentAtMs >= timeout) {
            // LL1 has no command ID. Only a fresh HELLO can distinguish a late reply from a retry.
            snapshot = snapshot.copy(change = ChangeState.UNKNOWN, configSupported = false)
        }
    }

    fun feed(bytes: ByteArray, elapsedMs: Long, unixMs: Long, onFix: (Fix) -> Unit = {}) {
        if (snapshot.rebooted) return
        tick(elapsedMs) // Check even if the first read after a long pause contains the ACK.
        for (byte in bytes) {
            when {
                byte == '\n'.code.toByte() -> {
                    if (length > 0) accept(String(line, 0, length, Charsets.US_ASCII), elapsedMs, unixMs, onFix)
                    line.fill(0)
                    length = 0
                    linePredatesCommand = false
                    if (snapshot.rebooted) return
                }
                length in line.indices && byte.toInt() in 32..126 -> line[length++] = byte
                else -> length = -1 // Discard the whole malformed line, including any valid-looking tail.
            }
        }
    }

    private fun acceptControl(fields: List<String>, elapsedMs: Long) {
        val state = snapshot
        val sessionMatches = fields.getOrNull(2) == nonce
        if (fields.size == 4 && fields[1] == "CAPS" && sessionMatches && fields[3] == "CFG1" &&
            state.change == ChangeState.IDLE
        ) {
            snapshot = state.copy(configSupported = true)
            return
        }
        if (state.change != ChangeState.PENDING || linePredatesCommand || elapsedMs < sentAtMs) return
        when {
            fields.size == 2 && fields[1] == "ERROR" -> snapshot = state.copy(change = ChangeState.UNKNOWN)
            !sessionMatches -> return
            fields.size == 3 && fields[1] == "QUEUED" -> queued = true
            !queued -> return
            fields.size == 3 && fields[1] == "FAILED" -> snapshot = state.copy(change = ChangeState.UNKNOWN)
            fields.size == 4 && fields[1] == "APPLIED" -> {
                val applied = LinkSettings.parse(fields[3]) ?: return
                if (applied != state.requested) return
                snapshot = state.copy(
                    settings = applied, reportSeconds = applied.radioSeconds, change = ChangeState.APPLIED,
                )
            }
        }
    }

    private fun accept(text: String, elapsedMs: Long, unixMs: Long, onFix: (Fix) -> Unit) {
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
            else -> return acceptControl(fields, elapsedMs)
        }
        if (fields[2] != nonce) return
        val settings = LinkSettings.parse(fields[3]) ?: return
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
            settings = settings,
            reportSeconds = settings.radioSeconds,
            contactMs = elapsedMs,
            rssi = rssi,
            snr = snr10 / 10f,
            packets = state.packets + 1,
            recentFixes = if (fix == null) state.recentFixes else {
                // Re-read the local limit on a new measurement, without reopening USB.
                val limit = recentLimit().coerceIn(RECENT_FIX_COUNTS)
                (state.recentFixes + fix).takeLast(limit)
            },
            measurements = if (fix == null) state.measurements else state.measurements + 1,
            fixGapMs = if (fix == null) state.fixGapMs else state.fix?.let { elapsedMs - it.receivedMs },
        )
        // A single USB read can contain multiple reports, even more than the live trail holds.
        if (fix != null) onFix(fix)
    }
}
