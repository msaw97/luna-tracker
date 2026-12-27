package pl.lunatracker.app.firmware

import java.nio.ByteBuffer

/** LL1 setup only. Never decode a reply to String: even a malformed line may echo a secret. */
internal class PairWire(
    private val port: ServicePort,
    private val nowMs: () -> Long,
    private val beforeIo: (changing: Boolean) -> Unit,
) {
    fun stageRequest(nonce: ByteArray, role: Char, key: ByteArray) = frame("STAGE", nonce, 67) {
        put(SPACE).put(role.code.toByte()).put(SPACE)
        for (byte in key) put(hex(byte.toInt() ushr 4)).put(hex(byte.toInt()))
    }

    fun armRequest(nonce: ByteArray) = frame("ARM", nonce)

    fun wifiRequest(nonce: ByteArray, password: CharArray) = frame("WIFI", nonce, password.size + 1) {
        put(SPACE)
        for (c in password) put(c.code.toByte())
    }

    private fun frame(
        verb: String, nonce: ByteArray, extra: Int = 0, args: ByteBuffer.() -> Unit = {},
    ): ByteArray {
        val header = "LL1 $verb ".toByteArray(Charsets.US_ASCII)
        val buffer = ByteBuffer.allocate(header.size + nonce.size + extra + 1)
        buffer.put(header).put(nonce)
        buffer.args()
        buffer.put(LF)
        return buffer.array()
    }

    fun info(
        nonce: ByteArray, role: Char, allowBoot: Boolean = true,
        inspect: (state: String, proof: ByteArray) -> Unit = { _, _ -> },
    ): String = exchange(frame("INFO", nonce), nonce, "INFO", allowBoot) { reply ->
        if (role == 'N') {
            check(reply.take(" N NEW -") && reply.done())
            "NEW"
        } else {
            check(reply.take(" $role "))
            val state = when {
                reply.take("STAGED ") -> "STAGED"
                reply.take("ARMED ") -> "ARMED"
                else -> error("Invalid board state")
            }
            val proof = ByteArray(32)
            try {
                reply.readProof(proof)
                inspect(state, proof)
                state
            } finally {
                proof.fill(0)
            }
        }
    }

    fun change(request: ByteArray, nonce: ByteArray, ack: String) =
        exchange(request, nonce, ack, allowBoot = false) { check(it.done()) }

    private fun <T> exchange(
        command: ByteArray, nonce: ByteArray, expected: String, allowBoot: Boolean, parse: (Reply) -> T,
    ): T {
        val start: Long
        try {
            start = nowMs()
            beforeIo(expected != "INFO")
            port.write(command)
        } finally {
            command.fill(0)
        }

        val line = ByteArray(126) // 127 including LF
        var used = 0
        var bootAllowed = allowBoot
        try {
            while (true) {
                beforeIo(false)
                val elapsed = nowMs() - start
                check(elapsed in 0L until TIMEOUT_MS)
                val bytes = port.read(minOf(200L, TIMEOUT_MS - elapsed).toInt()) ?: continue
                try {
                    beforeIo(false)
                    check(nowMs() - start in 0L until TIMEOUT_MS)
                    for (i in bytes.indices) {
                        val byte = bytes[i]
                        if (byte != LF) {
                            check(byte.toInt() in 32..126 && used < line.size)
                            line[used++] = byte
                            continue
                        }
                        val reply = Reply(line, used)
                        if (bootAllowed && reply.take("LL1 BOOT")) {
                            check(reply.done())
                            bootAllowed = false
                            used = 0
                            continue
                        }
                        // No pipelining, duplicate replies or partial trailing lines.
                        check(i == bytes.lastIndex && reply.take("LL1 $expected "))
                        reply.requireNonce(nonce)
                        return parse(reply)
                    }
                } finally {
                    bytes.fill(0)
                }
            }
        } finally {
            line.fill(0)
        }
    }

    private class Reply(private val line: ByteArray, private val length: Int) {
        private var position = 0
        fun done() = position == length

        fun take(text: String): Boolean {
            if (length - position < text.length || text.indices.any { line[position + it].toInt() != text[it].code }) {
                return false
            }
            position += text.length
            return true
        }

        fun requireNonce(nonce: ByteArray) {
            check(length - position >= nonce.size && nonce.indices.all { line[position + it] == nonce[it] })
            position += nonce.size
        }

        fun readProof(out: ByteArray) {
            check(length - position == out.size * 2)
            for (i in out.indices) out[i] = (digit() * 16 + digit()).toByte()
        }

        private fun digit(): Int {
            val c = line[position++].toInt().toChar()
            return when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                else -> error("Invalid LL1 proof")
            }
        }
    }

    companion object {
        private const val TIMEOUT_MS = 5_000L
        private const val SPACE: Byte = 32
        private const val LF: Byte = 10
        private fun hex(value: Int) = "0123456789abcdef"[value and 15].code.toByte()
        fun nonce(value: Long) = ByteArray(16) { i -> hex((value ushr (60 - 4 * i)).toInt()) }
    }
}
