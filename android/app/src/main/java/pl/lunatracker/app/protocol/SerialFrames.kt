package pl.lunatracker.app.protocol

/** Meshtastic stream API. Never interpret a sync word inside a length-delimited payload. */
internal class SerialFrames {
    private val payload = ByteArray(512)
    private var header = 0
    private var length = 0
    private var used = 0
    private var liveAtSync = false

    fun reset() {
        payload.fill(0, 0, used)
        used = 0
        header = 0
    }

    fun feed(bytes: ByteArray, live: Boolean, consume: (ByteArray, Int, Boolean) -> Unit) {
        for (byte in bytes) {
            val b = byte.toInt() and 0xff
            when (header) {
                0 -> if (b == 0x94) header = 1
                1 -> header = when (b) {
                    0xc3 -> 2
                    0x94 -> 1
                    else -> 0
                }
                2 -> {
                    length = b shl 8
                    header = when {
                        length <= payload.size -> 3
                        b == 0x94 -> 1
                        else -> 0
                    }
                }
                3 -> {
                    length += b
                    header = when {
                        length in 1..payload.size -> 4
                        b == 0x94 -> 1
                        else -> 0
                    }
                }
                else -> {
                    payload[used++] = byte
                    if (used == length) {
                        try {
                            consume(payload, used, liveAtSync)
                        } finally {
                            reset() // Channel and security configuration can contain secrets.
                        }
                    }
                }
            }
            if (header == 1) liveAtSync = live
        }
    }
}
