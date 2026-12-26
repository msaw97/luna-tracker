package pl.lunatracker.app.protocol

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.WireFormat
import java.io.IOException

internal fun configRequest(nonce: Int): ByteArray {
    val size = CodedOutputStream.computeUInt32Size(3, nonce)
    val frame = ByteArray(4 + size)
    frame[0] = 0x94.toByte()
    frame[1] = 0xc3.toByte()
    frame[3] = size.toByte()
    val output = CodedOutputStream.newInstance(frame, 4, size)
    output.writeUInt32(3, nonce) // ToRadio.want_config_id
    output.checkNoSpaceLeft()
    return frame
}

/** Only the allowlisted subset of FromRadio (Meshtastic Python 2.7.11) can escape the parser. */
internal sealed interface RadioEvent {
    class Local(val num: Int, val nodeCount: Int) : RadioEvent
    class Node(val num: Int, val favorite: Boolean, val mac: Long?) : RadioEvent
    class Device(val role: Int) : RadioEvent { val receiver get() = role == 1 }
    class Metadata(val firmware: String?, val model: Int?) : RadioEvent
    class ReportInterval(val seconds: Int?) : RadioEvent
    class Channel(val index: Int, val valid: Boolean) : RadioEvent
    class Complete(val nonce: Int) : RadioEvent
    data object Reboot : RadioEvent
    class Packet(
        val sender: Int, val id: Int, val rxTime: Long, val rssi: Int, val snr: Float?,
        val fix: Fix?,
    ) : RadioEvent
}

// Only display version labels, never arbitrary device-provided text.
private val FIRMWARE = Regex("""[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}(?:[.+-][a-zA-Z0-9._-]{1,28})?""")

private fun checkWire(valid: Boolean) {
    if (!valid) throw IOException()
}

/** Fixed call graph; no recursive group parsing, no copies of nested messages or keys. */
internal class Meshtastic(private val frame: ByteArray, length: Int, offset: Int = 0) {
    private val input = CodedInputStream.newInstance(frame, offset, length)

    private inline fun fields(read: (Int) -> Unit) {
        while (!input.isAtEnd) {
            val tag = input.readTag()
            val wire = WireFormat.getTagWireType(tag)
            checkWire(wire != WireFormat.WIRETYPE_START_GROUP && wire != WireFormat.WIRETYPE_END_GROUP)
            read(WireFormat.getTagFieldNumber(tag))
        }
    }

    private fun skip() {
        checkWire(input.skipField(input.lastTag))
    }

    private fun wire(type: Int) = checkWire(WireFormat.getTagWireType(input.lastTag) == type)

    private fun uint(): Int {
        wire(WireFormat.WIRETYPE_VARINT)
        val value = input.readUInt64()
        checkWire(value in 0..0xffffffffL)
        return value.toInt()
    }

    private fun fixed(): Int {
        wire(WireFormat.WIRETYPE_FIXED32)
        return input.readFixed32()
    }

    private fun size(): Int {
        wire(WireFormat.WIRETYPE_LENGTH_DELIMITED)
        val length = input.readUInt64()
        checkWire(length in 0..input.bytesUntilLimit.toLong())
        return length.toInt()
    }

    private inline fun message(read: (Int) -> Unit) {
        val previous = input.pushLimit(size())
        fields(read)
        input.popLimit(previous)
    }

    fun decode(live: Boolean, elapsedMs: Long, maintenance: Boolean = false): RadioEvent? {
        var result: RadioEvent? = null
        var variant = false
        fields { field ->
            if (field in 2..18) { // FromRadio.payload_variant is a oneof.
                checkWire(!variant)
                variant = true
            }
            when (field) {
                2 -> if (live) result = packet(elapsedMs) else skip()
                3 -> {
                    var num = 0
                    var count = 0
                    message {
                        when (it) {
                            1 -> num = uint()
                            15 -> count = uint()
                            else -> skip()
                        }
                    }
                    result = RadioEvent.Local(num, count)
                }
                4 -> {
                    var num = 0
                    var favorite = false
                    var mac: Long? = null
                    message {
                        when (it) {
                            1 -> num = uint()
                            2 -> if (maintenance) message { field ->
                                if (field == 4) {
                                    checkWire(mac == null && size() == 6)
                                    var value = 0L
                                    repeat(6) { value = (value shl 8) or (input.readRawByte().toLong() and 255) }
                                    mac = value
                                } else skip()
                            } else skip()
                            10 -> favorite = uint() != 0
                            else -> skip() // Includes cached NodeInfo.position.
                        }
                    }
                    result = RadioEvent.Node(num, favorite, mac)
                }
                5 -> {
                    var configVariant = false
                    message { config ->
                        if (config in 1..10) {
                            checkWire(!configVariant)
                            configVariant = true
                        }
                        if (config == 1) {
                            var role = 0
                            message { if (it == 1) role = uint() else skip() }
                            result = RadioEvent.Device(role)
                        } else if (config == 2) {
                            // Setup Station writes the same regular period to both boards.
                            // Neither GPS sampling nor the adaptive minimum is the report period.
                            var seconds: Int? = null
                            message { if (it == 1) seconds = uint().takeIf { n -> n in 60..1800 } else skip() }
                            result = RadioEvent.ReportInterval(seconds)
                        } else skip()
                    }
                }
                7 -> result = RadioEvent.Complete(uint())
                8 -> if (uint() != 0) result = RadioEvent.Reboot
                10 -> result = channel()
                13 -> {
                    var firmware: String? = null
                    var model: Int? = null
                    message {
                        if (it == 1) {
                            wire(WireFormat.WIRETYPE_LENGTH_DELIMITED)
                            firmware = input.readString().takeIf(FIRMWARE::matches)
                        } else if (maintenance && it == 9) {
                            checkWire(model == null)
                            model = uint()
                        } else skip()
                    }
                    result = RadioEvent.Metadata(firmware, model)
                }
                else -> skip()
            }
        }
        return result
    }

    private fun channel(): RadioEvent.Channel {
        var index = 0
        var role = 0
        var privateSettings = false
        message { field ->
            when (field) {
                1 -> index = uint()
                2 -> {
                    var named = false
                    var variedKey = false
                    var uplink = false
                    var downlink = false
                    message {
                        when (it) {
                            2 -> {
                                val length = size()
                                var different = false
                                val start = input.totalBytesRead
                                repeat(length) { if (input.readRawByte() != frame[start]) different = true }
                                variedKey = length == 32 && different
                            }
                            3 -> {
                                val length = size()
                                named = length == 4 && input.readFixed32() == 0x414e554c // ASCII LUNA
                                if (length != 4) input.skipRawBytes(length)
                            }
                            5 -> uplink = uint() != 0
                            6 -> downlink = uint() != 0
                            else -> skip()
                        }
                    }
                    privateSettings = named && variedKey && !uplink && !downlink
                }
                3 -> role = uint()
                else -> skip()
            }
        }
        val valid = if (index == 0) role == 1 && privateSettings else index in 1..7 && role == 0
        return RadioEvent.Channel(index, valid)
    }

    private fun packet(elapsedMs: Long): RadioEvent.Packet? {
        var sender = 0
        var id = 0
        var channel = 0
        var rxTime = 0L
        var snr: Float? = null
        var rssi = 0
        var mqtt = false
        var pki = false
        var transport = 0
        var decoded = false
        var port = 0
        var payloadStart = 0
        var payloadSize = 0
        message { field ->
            when (field) {
                1 -> sender = fixed()
                3 -> channel = uint()
                4 -> {
                    checkWire(!decoded)
                    decoded = true
                    message {
                        when (it) {
                            1 -> port = uint()
                            2 -> {
                                payloadSize = size()
                                payloadStart = input.totalBytesRead
                                input.skipRawBytes(payloadSize)
                            }
                            else -> skip()
                        }
                    }
                }
                5 -> return null // encrypted, not decoded
                6 -> id = fixed()
                7 -> rxTime = fixed().toUInt().toLong()
                8 -> snr = Float.fromBits(fixed()).takeIf { it.isFinite() }
                12 -> {
                    wire(WireFormat.WIRETYPE_VARINT)
                    rssi = input.readInt32()
                }
                14 -> mqtt = uint() != 0
                17 -> pki = uint() != 0
                21 -> transport = uint()
                else -> skip()
            }
        }
        if (!decoded || id == 0 || channel != 0 || mqtt || pki || rssi >= 0 || transport !in 0..4) return null
        // Data fields may arrive in either order. Never interpret another port's bytes as Position.
        val fix = if (port == 3 && payloadSize > 0) {
            Meshtastic(frame, payloadSize, payloadStart).position(elapsedMs)
        } else null
        return RadioEvent.Packet(sender, id, rxTime, rssi, snr, fix)
    }

    private fun position(elapsedMs: Long): Fix? {
        var lat: Int? = null
        var lon: Int? = null
        var source = 0
        var stamp = 0L
        var precision: Int? = null
        var satellites: Int? = null
        var pdop: Int? = null
        fields {
            when (it) {
                1 -> lat = fixed() // optional sfixed32, not zig-zag
                2 -> lon = fixed()
                5 -> source = uint()
                7 -> stamp = fixed().toUInt().toLong() // timestamp, NOT time (4)
                11 -> pdop = uint().takeIf { n -> n > 0 }
                19 -> satellites = uint().takeIf { n -> n > 0 }
                23 -> precision = uint().takeIf { n -> n in 1..32 }
                else -> skip()
            }
        }
        val x = lat ?: return null
        val y = lon ?: return null
        if (source != 2 || stamp == 0L || (x == 0 && y == 0)) return null // LOC_INTERNAL only
        if (x !in -900_000_000..900_000_000 || y !in -1_800_000_000..1_800_000_000) return null
        return Fix(x / 1e7, y / 1e7, stamp, elapsedMs, precision, satellites, pdop)
    }
}
