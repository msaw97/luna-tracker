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
enum class ProbeState { UNCHECKED, PENDING, COMPATIBLE, FAILED, TIMED_OUT }

internal const val DEFAULT_RECENT_FIXES = 10
internal val RECENT_FIX_COUNTS = 2..16_384

data class Snapshot(
    val readyAtMs: Long? = null,
    val contactMs: Long? = null,
    val recentFixes: List<Fix> = emptyList(), // Oldest first, scoped to this USB session.
    val rssi: Int? = null,
    val snr: Float? = null,
    val packets: Int = 0,
    val measurements: Int = 0,
    val fixGapMs: Long? = null,
    val rebooted: Boolean = false,
    val settings: LinkSettings? = null,
    val gpsRateUnverified: Boolean = false,
    val configSupported: Boolean = false,
    val receiverCfg2: Boolean = false,
    val probe: ProbeState = ProbeState.UNCHECKED,
    val change: ChangeState = ChangeState.IDLE,
    val requested: LinkSettings? = null,
) {
    val fix: Fix? = recentFixes.lastOrNull()
    val ready: Boolean get() = readyAtMs != null && !rebooted

    val reportMs: Int? get() = settings?.radioMs
    internal val pending: Boolean get() = change == ChangeState.PENDING || probe == ProbeState.PENDING
    internal val canProbe: Boolean get() = ready && configSupported && receiverCfg2 && !pending &&
        (probe == ProbeState.UNCHECKED || probe == ProbeState.FAILED)

    internal fun canRequest(value: LinkSettings): Boolean =
        ready && configSupported && !pending && settings != null && value != settings && value.canApply &&
            (!value.cfg2 || (receiverCfg2 && probe == ProbeState.COMPATIBLE))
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
        snapshot = snapshot.copy(change = ChangeState.PENDING, requested = settings)
        val verb = if (settings.cfg2) "CONFIG2" else "CONFIG"
        return begin("LL1 $verb $nonce ${settings.commandValue}\n", elapsedMs)
    }

    fun probe(elapsedMs: Long): ByteArray? {
        if (!snapshot.canProbe) return null
        snapshot = snapshot.copy(probe = ProbeState.PENDING)
        return begin("LL1 PROBE $nonce\n", elapsedMs)
    }

    private fun begin(command: String, elapsedMs: Long): ByteArray {
        sentAtMs = elapsedMs
        queued = false
        linePredatesCommand = length != 0
        return command.toByteArray(Charsets.US_ASCII)
    }

    private fun failPending(timeout: Boolean = false) {
        val supported = snapshot.configSupported && !timeout
        snapshot = if (snapshot.probe == ProbeState.PENDING) {
            snapshot.copy(probe = if (timeout) ProbeState.TIMED_OUT else ProbeState.FAILED, configSupported = supported)
        } else {
            snapshot.copy(change = ChangeState.UNKNOWN, configSupported = supported)
        }
    }

    fun tick(elapsedMs: Long) {
        if (!snapshot.pending) return
        val timeout = if (queued) RESULT_TIMEOUT_MS else QUEUE_TIMEOUT_MS
        if (elapsedMs - sentAtMs >= timeout) {
            // LL1 has no command ID. Only a fresh HELLO can distinguish a late reply from a retry.
            failPending(timeout = true)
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
        if (fields.size == 4 && fields[1] == "CAPS" && sessionMatches &&
            state.change == ChangeState.IDLE && state.probe == ProbeState.UNCHECKED
        ) {
            when (fields[3]) {
                "CFG1" -> snapshot = state.copy(configSupported = true)
                "CFG2" -> if (state.configSupported) snapshot = state.copy(receiverCfg2 = true)
            }
            return
        }
        if (!state.pending || linePredatesCommand || elapsedMs < sentAtMs) return
        when {
            fields.size == 2 && fields[1] == "ERROR" -> failPending()
            !sessionMatches -> return
            fields.size == 3 && fields[1] == "QUEUED" -> queued = true
            !queued -> return
            fields.size == 3 && fields[1] == "FAILED" -> failPending()
            state.probe == ProbeState.PENDING -> {
                if (fields.size == 4 && fields[1] == "PEER" && fields[3] == "CFG2") {
                    snapshot = state.copy(probe = ProbeState.COMPATIBLE)
                }
            }
            fields.size == 4 && fields[1] == "APPLIED" -> {
                val applied = LinkSettings.parse(fields[3], state.receiverCfg2) ?: return
                if (applied != state.requested) return
                snapshot = state.copy(settings = applied, gpsRateUnverified = false, change = ChangeState.APPLIED)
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
        // Only a status can describe an unverified GPS rate. U is never an acknowledgement.
        val unverified = !position && fields[3].startsWith('U')
        val token = if (unverified) "M" + fields[3].drop(1) else fields[3]
        val settings = LinkSettings.parse(token, state.receiverCfg2) ?: return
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
            gpsRateUnverified = unverified,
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
