package pl.lunatracker.app.firmware

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

internal data class UsbInfo(val role: Char, val state: String, val build: Int, val ota: Boolean)

/** Blocking, exclusive use of a running LL1 board's port. No retries or port resets. */
internal class UsbUpdate(private val port: ServicePort) {
    private enum class Phase { QUERY, WAIT, FIRST_CREDIT, EXCLUSIVE }

    private val random = SecureRandom()
    private var afterWait: ByteArray? = null

    private fun nonce(): String {
        var value: Long
        do { value = random.nextLong() } while (value == 0L)
        return java.lang.Long.toHexString(value).padStart(16, '0')
    }

    fun check(): UsbInfo = query(nonce())

    private fun query(n: String): UsbInfo {
        send("LL1 VERSION $n")
        val response = reply(n, now() + 5_000, Phase.QUERY)
        val fields = VERSION.matchEntire(response)?.groupValues ?: throw IOException()
        val role = fields[1].single()
        val state = fields[2]
        if ((role == 'N') != (state == "NEW")) throw IOException()
        return UsbInfo(role, state, fields[3].toIntOrNull() ?: throw IOException(), fields[4] == "1")
    }

    /** Call only after explicit user confirmation. 0 prompts for a fresh BOOT gesture,
     * 1..99 is transfer progress, 100 confirms trial selection, not a successful boot. */
    fun install(expected: UsbInfo, image: FirmwarePackage, progress: (Int) -> Unit) {
        if (expected.role !in "TR" || expected.state != "ARMED" || !expected.ota ||
            expected.build <= 0 || image.build <= expected.build) {
            throw IOException()
        }
        val n = nonce()
        if (query(n) != expected) throw IOException()
        val bytes = ByteArrayOutputStream().also(image::writeTo).toByteArray()
        send("LL1 UPDATE $n ${expected.role} ${expected.build}")
        if (reply(n, now() + 5_000, Phase.WAIT) != "LL1 WAIT $n") throw IOException()
        val approval = now() + 32_000
        progress(0)

        // The board grants exactly one frame. It can stop granting credit for a
        // signature check, erase, write or readback, or reject before any erase.
        val deadline = approval + 600_000
        var offset = 0
        var percent = 0
        while (offset < bytes.size) {
            val until = if (offset == 0) approval else minOf(deadline, now() + 45_000)
            val count = when (offset) {
                0 -> 112 // signed header
                112 -> 288 // ESP descriptor prefix
                else -> minOf(1024, bytes.size - offset)
            }
            val phase = if (offset == 0) Phase.FIRST_CREDIT else Phase.EXCLUSIVE
            if (reply(n, until, phase) != "LL1 NEXT $n $offset $count") throw IOException()
            val next = 1 + (offset * 99 / bytes.size)
            if (next != percent) {
                progress(next)
                percent = next
            }
            val payload = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, offset + count))
            if (now() >= deadline) throw IOException()
            send("LL1 DATA $n $offset $payload")
            offset += count
        }
        if (reply(n, minOf(deadline, now() + 45_000), Phase.EXCLUSIVE) != "LL1 REBOOT $n") throw IOException()
        progress(100)
    }

    private fun send(line: String) {
        afterWait?.fill(0)
        afterWait = null
        val bytes = "$line\n".toByteArray(Charsets.US_ASCII)
        try {
            port.write(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    // Never extend the absolute deadline. An invalid or oversized line cannot contribute a suffix.
    private fun reply(n: String, deadline: Long, phase: Phase): String {
        val line = StringBuilder()
        var budget = 8192
        var idleBudget = deadline - now()
        while (true) {
            val remaining = minOf(deadline - now(), idleBudget)
            if (remaining <= 0) throw IOException()
            val timeout = minOf(250L, remaining).toInt()
            val bytes = afterWait.also { afterWait = null } ?: port.read(timeout)
            if (bytes == null || bytes.isEmpty()) {
                idleBudget -= timeout
                continue
            }
            try {
                if (now() >= deadline || bytes.size > budget) throw IOException()
                for ((i, byte) in bytes.withIndex()) {
                    if (--budget < 0) throw IOException()
                    if (byte != 10.toByte()) {
                        if (byte.toInt() !in 32..126 || line.length == 126) throw IOException()
                        line.append(byte.toInt().toChar())
                        continue
                    }
                    val text = line.toString()
                    line.clear()
                    if (phase == Phase.QUERY || phase == Phase.WAIT) {
                        // VERSION can share a read with normal station traffic. Keep
                        // even a partial first credit following WAIT for the next call.
                        if (text == "LL1 ERROR" || (phase == Phase.WAIT && text == "LL1 BOOT")) throw IOException()
                        if (!text.startsWith("LL1 ") || text.split(' ', limit = 4).getOrNull(2) != n) continue
                        if (phase == Phase.WAIT && text == "LL1 WAIT $n" && i < bytes.lastIndex) {
                            afterWait = bytes.copyOfRange(i + 1, bytes.size)
                        }
                    } else {
                        // Station reports can precede approval. From the first NEXT on,
                        // require exactly one reply, with no bytes ahead of the next DATA.
                        if (phase == Phase.FIRST_CREDIT && STATION_EVENT.matches(text)) continue
                        if (i != bytes.lastIndex) throw IOException()
                    }
                    return text
                }
            } finally {
                bytes.fill(0)
            }
        }
    }

    private fun now() = System.nanoTime() / 1_000_000

    private companion object {
        val VERSION = Regex("LL1 VERSION [0-9a-f]{16} ([TRN]) (NEW|STAGED|ARMED) ([1-9][0-9]{0,9}) ([01])")
        val STATION_EVENT = Regex("LL1 (?:P|S|APPLIED|FAILED) [0-9a-f]{16}(?: .+)?")
    }
}
