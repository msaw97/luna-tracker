package pl.lunatracker.app.protocol

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

private const val SELF = 0x1234
private val PEER = 0xdeadbeef.toInt()
private const val START = 1_800_000_000L

private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun proto(write: CodedOutputStream.() -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    CodedOutputStream.newInstance(bytes).apply { write(); flush() }
    return bytes.toByteArray()
}

private fun frame(payload: ByteArray) =
    hex("94c3") + byteArrayOf((payload.size shr 8).toByte(), payload.size.toByte()) + payload

private fun from(number: Int, write: CodedOutputStream.() -> Unit) =
    frame(proto { writeByteArray(number, proto(write)) })

private fun local(count: Int = 0) = from(3) { writeUInt32(1, SELF); writeUInt32(15, count) }
private fun node(num: Int, favorite: Boolean = true) = from(4) {
    writeUInt32(1, num)
    writeByteArray(3, position()) // A perfectly valid but cached point.
    writeBool(10, favorite)
}
private fun device(role: Int = 1) = from(5) { writeByteArray(1, proto { writeEnum(1, role) }) }
private fun positionConfig(reportSeconds: Int?) = from(5) {
    writeByteArray(2, proto {
        if (reportSeconds != null) writeUInt32(1, reportSeconds) // position_broadcast_secs
        writeUInt32(5, 120) // gps_update_interval
        writeUInt32(11, 90) // broadcast_smart_minimum_interval_secs
    })
}
private fun channel(
    name: String = "LUNA", key: ByteArray = ByteArray(32) { it.toByte() },
    role: Int = 1, index: Int = 0, forward: Int? = null,
) = from(10) {
    if (index != 0) writeInt32(1, index)
    writeByteArray(2, proto {
        writeString(3, name)
        writeByteArray(2, key)
        if (forward != null) writeBool(forward, true)
    })
    writeEnum(3, role)
}
private fun complete(nonce: Int) = frame(proto { writeUInt32(7, nonce) })
private fun setup(peer: Int = PEER) = local() + device() + channel() + node(SELF) + node(peer)

private fun position(
    timestamp: Long? = START, lat: Int? = -123456789, lon: Int? = 1790000000, source: Int = 2,
) = proto {
    if (lat != null) writeSFixed32(1, lat)
    if (lon != null) writeSFixed32(2, lon)
    writeFixed32(4, START.toInt()) // time is NOT the measurement timestamp.
    writeEnum(5, source)
    if (timestamp != null) writeFixed32(7, timestamp.toInt())
}

private fun packet(
    id: Int = 1, payload: ByteArray = position(), sender: Int = PEER, channel: Int = 0,
    mqtt: Boolean = false, port: Int = 3, rssi: Int? = -90, snr: Float? = null,
    rx: Long? = null, decoded: Boolean = true, pki: Boolean = false, transport: Int = 0,
) = from(2) {
    writeFixed32(1, sender)
    if (channel != 0) writeUInt32(3, channel)
    if (decoded) writeByteArray(4, proto { writeByteArray(2, payload); writeEnum(1, port) })
    else writeByteArray(5, payload)
    writeFixed32(6, id)
    if (rx != null) writeFixed32(7, rx.toInt())
    if (snr != null) writeFloat(8, snr)
    if (rssi != null) writeInt32(12, rssi)
    if (mqtt) writeBool(14, true)
    if (pki) writeBool(17, true)
    if (transport != 0) writeEnum(21, transport)
}

private fun RadioSession.begin(): Int {
    val bytes = request()
    assertTrue(bytes.take(4).toByteArray().contentEquals(hex("94c300") + (bytes.size - 4).toByte()))
    val input = CodedInputStream.newInstance(bytes, 4, bytes.size - 4)
    assertEquals(24, input.readTag())
    val nonce = input.readUInt32()
    assertNotEquals(0, nonce)
    assertNotEquals(69420, nonce)
    assertTrue(input.isAtEnd)
    return nonce
}

private fun live(start: Long = START) = RadioSession().apply {
    val nonce = begin()
    feed(setup() + complete(nonce), 100, start)
    assertTrue(snapshot.ready)
    assertEquals(Snapshot(readyAtMs = 100), snapshot)
}

class RadioSessionTest {
    @Test fun pythonDescriptorGoldenFramesOneByteAtATime() {
        // Serialized independently with meshtastic.protobuf.*_pb2 2.7.11 (synthetic values).
        val session = RadioSession()
        val nonce = session.begin()
        val config = frame(hex("1a0308b424")) + frame(hex("220808effdb6f50d5001")) +
            frame(hex("2a040a020801")) + frame(hex("522c12281220000102030405060708090a0b0c0d0e0f" +
                "101112131415161718191a1b1c1d1e1f1a044c554e411801")) + complete(nonce)
        config.forEach { session.feed(byteArrayOf(it), 100, START) }
        assertEquals(Snapshot(readyAtMs = 100), session.snapshot)
        val rf = frame(hex("12490defbeadde15ffffffff22230803121f0d15cd5b07151603c1cb2505d2496b" +
            "28023d01d2496b589601980109b8012035cdabbc9a3d0ad2496b450000b0c0609affffffffffffffff01"))
        rf.forEach { session.feed(byteArrayOf(it), 10_100, START + 10) }
        val fix = Fix(12.3456789, -87.654321, START + 1, 10_100, 32, 9, 150, 9000)
        assertEquals(Snapshot(readyAtMs = 100, contactMs = 10_100, fix = fix, rssi = -102,
            snr = -5.5f, packets = 1, measurements = 1), session.snapshot)
    }

    @Test fun onlyPacketsAfterValidatedCompletionCountInTheSameChunk() {
        val session = RadioSession()
        session.feed(setup() + complete(0) + packet(), 0, START)
        assertEquals(Snapshot(), session.snapshot)
        val nonce = session.begin()
        session.feed(setup() + packet(), 100, START)
        assertEquals(Snapshot(), session.snapshot)
        session.feed(packet(2) + complete(nonce) + packet(rssi = -75), 200, START)
        assertEquals(Snapshot(readyAtMs = 200, contactMs = 200, rssi = -75, packets = 1,
            fix = Fix(-12.3456789, 179.0, START, 200), measurements = 1), session.snapshot)
    }

    @Test fun newRequestDiscardsSelectionAndPartialFrame() {
        val session = RadioSession()
        val first = session.begin()
        session.feed(setup() + positionConfig(300) + complete(first) + packet(), 100, START)
        assertEquals(1, session.snapshot.packets)
        session.feed(packet().copyOf(14), 103, START)
        val next = session.begin()
        assertNotEquals(first, next)
        assertEquals(Snapshot(), session.snapshot)
        session.feed(setup() + complete(first) + packet(), 104, START)
        assertEquals(Snapshot(), session.snapshot)
        session.feed(setup(peer = 42) + complete(next) + packet(), 105, START)
        assertEquals(Snapshot(readyAtMs = 105), session.snapshot)
        session.feed(packet(sender = 42), 106, START)
        assertEquals(1, session.snapshot.packets)
        assertEquals(106L, session.snapshot.contactMs)
    }

    @Test fun fragmentedPacketsCountOnlyAfterCompletion() {
        val session = RadioSession()
        val nonce = session.begin()
        val rf = packet()
        session.feed(setup() + rf.copyOf(8), 400, START)
        session.feed(rf.copyOfRange(8, rf.size) + complete(nonce) + rf.copyOf(8), 500, START)
        assertEquals(Snapshot(readyAtMs = 500), session.snapshot)
        session.feed(rf.copyOfRange(8, rf.size), 600, START)
        assertEquals(1, session.snapshot.packets)
        assertEquals(600L, session.snapshot.contactMs)
    }

    @Test fun laterNodeUpdatesAndDuplicateCompletionCannotReplaceTheFavorite() {
        val session = RadioSession()
        val nonce = session.begin()
        session.feed(setup() + complete(nonce), 100, START)
        session.feed(node(PEER, false) + node(42) + packet(sender = 42), 200, START)
        assertEquals(Snapshot(readyAtMs = 100), session.snapshot)
        session.feed(complete(nonce) + packet(sender = 42), 300, START)
        assertEquals(Snapshot(readyAtMs = 100), session.snapshot)
        session.feed(packet(), 400, START)
        assertEquals(1, session.snapshot.packets)
        assertEquals(400L, session.snapshot.contactMs)
    }

    @Test fun staleSnapshotCannotSupplyMissingFavorite() {
        val session = RadioSession()
        val nonce = session.begin()
        session.feed(setup() + complete(nonce xor 1) + local() + channel() + device() +
            complete(nonce) + packet(), 0, START)
        assertEquals(Snapshot(error = "FAVORITE"), session.snapshot)
    }

    private fun finish(records: ByteArray): Snapshot {
        val session = RadioSession()
        val nonce = session.begin()
        session.feed(records + complete(nonce), 0, START)
        return session.snapshot
    }

    @Test fun warningsUseOnlyTheRegularPositionBroadcastIntervalWithinBounds() {
        for (seconds in listOf(60, 300, 1800)) {
            val state = finish(setup() + positionConfig(seconds))
            assertEquals(Snapshot(readyAtMs = 0, reportSeconds = seconds), state)
            assertEquals(seconds, state.warningPeriodSeconds)
        }
    }

    @Test fun missingOrOutOfRangeReportIntervalsFallBackTo60ForWarningsOnly() {
        for (config in listOf(byteArrayOf(), positionConfig(null), positionConfig(0),
            positionConfig(59), positionConfig(1801), positionConfig(-1))) {
            val state = finish(setup() + config)
            assertTrue(state.ready)
            assertNull(state.reportSeconds)
            assertEquals(60, state.warningPeriodSeconds)
        }
    }

    @Test fun onlyValidatedStartupCanSetTheReportInterval() {
        assertEquals(Snapshot(error = "RECEIVER"), finish(positionConfig(300)))
        val session = RadioSession()
        val nonce = session.begin()
        session.feed(setup() + positionConfig(300), 100, START)
        assertNull(session.snapshot.reportSeconds)
        session.feed(complete(nonce) + positionConfig(600), 200, START)
        assertEquals(Snapshot(readyAtMs = 200, reportSeconds = 300), session.snapshot)
        assertEquals(300, session.snapshot.warningPeriodSeconds)
    }

    @Test fun firmwareBelongsToTheValidatedReceiverOnly() {
        fun metadata(version: String) = from(13) { writeString(1, version) }
        val valid = metadata("2.7.15.567b8ea")
        assertEquals("2.7.15.567b8ea", finish(setup() + valid).receiverFirmware)
        assertNull(finish(valid).receiverFirmware)
        assertNull(finish(setup() + metadata("2.7.15\nnot a version")).receiverFirmware)
        assertNull(finish(setup() + metadata("2.7.15." + "a".repeat(80))).receiverFirmware)
        val session = live()
        session.feed(valid, 200, START)
        assertNull(session.snapshot.receiverFirmware)
    }

    @Test fun onlyNewMeasurementsUpdateTheArrivalGap() {
        val session = live()
        session.feed(packet(), 1000, START)
        session.feed(packet(2, port = 67), 2000, START + 1)
        session.feed(packet(3), 3000, START + 2)
        assertEquals(3, session.snapshot.packets)
        assertEquals(1, session.snapshot.measurements)
        assertNull(session.snapshot.fixGapMs)
        session.feed(packet(4, position(START + 54)), 61_400, START + 60)
        session.feed(packet(5, position(START + 53)), 62_000, START + 61)
        assertEquals(2, session.snapshot.measurements)
        assertEquals(60_400L, session.snapshot.fixGapMs)
        assertEquals(6000L, session.snapshot.fix?.ageAtReceiptMs)
        session.begin()
        assertEquals(0, session.snapshot.measurements)
        assertNull(session.snapshot.fixGapMs)
    }

    @Test fun selfAndDuplicatesDoNotMakeTwoFavorites() {
        val records = node(SELF) + node(PEER) + node(PEER) + node(4, false) +
            local(3) + channel() + channel(index = 1, role = 0) + device()
        val session = RadioSession()
        val nonce = session.begin()
        session.feed(records + complete(nonce), 0, START)
        assertEquals(Snapshot(readyAtMs = 0), session.snapshot)
        session.feed(packet(), 100, START)
        assertEquals(1, session.snapshot.packets)
    }

    @Test fun receiverAndCompleteFavoriteListRequired() {
        val config = local() + device() + channel()
        for (nodes in listOf(node(SELF), node(PEER, false), node(0), node(-1), node(PEER) + node(42))) {
            assertEquals(Snapshot(error = "FAVORITE"), finish(config + nodes))
        }
        assertEquals("FAVORITE", finish(local(2) + device() + channel() + node(PEER)).error)
        for (bad in listOf(device(), local(), local() + device(0), local() + device(5))) {
            assertEquals(Snapshot(error = "RECEIVER"), finish(bad + channel() + node(PEER)))
        }
    }

    @Test fun onlyPrivateLunaPrimaryIsAllowed() {
        for (bad in listOf(
            byteArrayOf(), channel("LongFast"), channel(key = byteArrayOf()), channel(key = byteArrayOf(1)),
            channel(key = ByteArray(32) { 5 }),
            channel(role = 2), channel(index = 1), channel(forward = 5), channel(forward = 6),
            channel() + channel(index = 1, role = 2),
        )) {
            assertEquals(Snapshot(error = "CHANNEL"), finish(local() + device() + bad + node(PEER)))
        }
    }

    @Test fun rebootAndChangedReceiverFailClosed() {
        for ((bytes, code) in listOf(frame(hex("4001")) to "REBOOTED", device(5) to "RECEIVER",
            channel("OTHER") to "CHANNEL")) {
            val session = live()
            session.feed(packet() + bytes + packet(2), 500, START)
            assertEquals(Snapshot(error = code), session.snapshot)
        }
    }

    @Test fun onlyNewRfPacketsCountAndRejectedIdsDoNotPoisonDeduplication() {
        val session = live()
        for (invalid in listOf(
            packet(sender = SELF), packet(sender = 9), packet(channel = 1), packet(mqtt = true),
            packet(decoded = false), packet(pki = true), packet(transport = 5), packet(transport = 7),
            packet(id = 0), packet(rssi = null), packet(rssi = 0), packet(rssi = 10), packet(rx = START - 1),
            node(PEER), from(6) { writeString(1, "log") },
        )) session.feed(invalid, 1000, START)
        assertNull(session.snapshot.contactMs)
        session.feed(packet(rx = START, snr = -3f, transport = 1), 1100, START)
        val first = session.snapshot
        assertEquals(1, first.packets)
        session.feed(packet(payload = position(START + 1), rssi = -42), 2200, START + 1)
        assertEquals(first, session.snapshot)
        session.feed(packet(2, port = 67, snr = Float.NaN), 2300, START + 2)
        assertEquals(first.copy(packets = 2, contactMs = 2300, snr = null), session.snapshot)
    }

    @Test fun badMeasurementsAdvanceOnlyRadioContact() {
        val session = live()
        val invalid = listOf(
            position(null), position(0), position(START - 1), position(START + 1), position(source = 1),
            position(lat = null), position(lon = null), position(lat = 0, lon = 0),
            position(lat = -900000001), position(lon = 1800000001), position(lat = Int.MIN_VALUE),
        )
        invalid.forEachIndexed { index, payload ->
            session.feed(packet(index + 1, payload), 1000L + index, START)
            assertNull(session.snapshot.fix)
            assertEquals(index + 1, session.snapshot.packets)
        }
        session.feed(packet(99, position(lat = 0, lon = -1800000000)), 2000, START)
        assertEquals(Fix(0.0, -180.0, START, 2000), session.snapshot.fix)
    }

    @Test fun staleLostAndRecoveredUseIndependentClocks() {
        val session = live()
        session.feed(packet(1, position(START + 5)), 10_000, START + 10)
        val first = session.snapshot.fix!!
        assertEquals(5000L, first.ageMs(10_000))
        session.feed(packet(2, position(START + 5, lat = 7)), 245_000, START + 245)
        session.feed(packet(3, position(START + 4)), 246_000, START + 246)
        assertEquals(first, session.snapshot.fix)
        assertEquals(241_000L, first.ageMs(246_000)) // stale despite recent contact
        session.feed(packet(1) + node(PEER), 606_000, START + 606)
        assertEquals(360_000L, 606_000 - session.snapshot.contactMs!!) // silence
        session.feed(packet(4, port = 67), 607_000, START + 607)
        assertEquals(first, session.snapshot.fix)
        assertEquals(607_000L, session.snapshot.contactMs)
        session.feed(packet(5, position(START + 608)), 608_000, START + 608)
        assertEquals(0L, session.snapshot.fix!!.ageMs(608_000))
        assertEquals(START + 608, session.snapshot.fix!!.timestamp)
    }

    @Test fun unsignedTimestampsAndPacketIdsSurviveSignBit() {
        val stamp = 0xfffffffeL
        val session = live(stamp)
        session.feed(packet(Int.MIN_VALUE, position(stamp), rx = stamp), 100, stamp)
        assertEquals(stamp, session.snapshot.fix?.timestamp)
    }

    @Test fun fragmentedNoiseInvalidLengthsAndMaximumSize() {
        val session = live()
        val noise = "debug\r\n".toByteArray() + hex("94ff94c3000094c3020194c3ffff94c394")
        val max = proto { writeByteArray(99, ByteArray(508)) }
        assertEquals(512, max.size)
        val stream = noise + frame(max) + packet(1, port = 67, payload = packet(7)) + packet(2)
        stream.asList().chunked(7).forEach { session.feed(it.toByteArray(), 110, START) }
        assertEquals(2, session.snapshot.packets)
        assertEquals(START, session.snapshot.fix?.timestamp)
    }

    @Test fun malformedWireNeverPartiallyCommitsOrBreaksNextFrame() {
        val session = live()
        val valid = packet().drop(4).toByteArray()
        for (bad in listOf(
            hex("00"), hex("12ffffffff0f"), hex("12010d"), ByteArray(512) { 0x0b },
            valid + hex("1c"), valid + hex("3801"), valid + hex("ffffffffffffffffffffff"),
        )) session.feed(frame(bad), 200, START)
        assertFalse(session.snapshot.packets > 0)
        session.feed(packet(), 201, START)
        assertEquals(1, session.snapshot.packets)
        assertEquals("RECEIVER", finish(setup() + frame(hex("22050801"))).error)
    }
}
