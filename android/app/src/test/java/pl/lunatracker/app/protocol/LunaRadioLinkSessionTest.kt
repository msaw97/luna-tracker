package pl.lunatracker.app.protocol

import org.junit.Assert.*
import org.junit.Test

private const val START = 1_800_000_000_123L

class LunaRadioLinkSessionTest {
    private val session = LunaRadioLinkSession()
    private val hello = session.hello().decodeToString()
    private val nonce = hello.removePrefix("LL1 HELLO ").removeSuffix("\n")
    private val ready = "LL1 READY $nonce\n"
    private val caps = "LL1 CAPS $nonce CFG1\n"
    private val caps2 = "LL1 CAPS $nonce CFG2\n"
    private val peer = "LL1 PEER $nonce CFG2\n"
    private val fast = LinkSettings(200, 800, 7)
    private val applied2 = "LL1 APPLIED $nonce M200:800:7\n"
    private val status = "LL1 S $nonce 10 1 -99 -35\n"
    private val custom = LinkSettings(5000, 15000, 9)
    private val queued = "LL1 QUEUED $nonce\n"
    private val applied = "LL1 APPLIED $nonce 5000:15:9\n"

    private fun feed(wire: String, offset: Long = 0) {
        session.feed(wire.toByteArray(), 100 + offset, START + offset)
    }

    @Test fun onlyAnExactReadyForThisProbeOpensTheSession() {
        assertTrue(Regex("LL1 HELLO [0-9a-f]{16}\n").matches(hello))
        assertNotEquals("0000000000000000", nonce)
        val previous = LunaRadioLinkSession().hello().decodeToString().replace("HELLO", "READY")
        assertNotEquals(previous, ready)
        feed("ESP-ROM\nLL1 BOOT\n" + hello + previous + status +
            "LL1 READY $nonce 10\nLL1  READY $nonce\nLL1 READY $nonce\r\nLL1 READY $nonce")
        assertEquals(Snapshot(), session.snapshot)
        feed("\n", 1)
        assertEquals(Snapshot(readyAtMs = 101), session.snapshot)
        feed(ready + "LL1 S 0000000000000000 1 10 -90 5\n", 20)
        assertEquals(Snapshot(readyAtMs = 101), session.snapshot)
    }

    @Test fun partialLinesAndMultipleEventsPerReadHaveTheSameMeaning() {
        val wire = status + ready + status + "LL1 P $nonce 1 2 $START -123456789 1790000000 -103 42\n"
        val expected = Snapshot(readyAtMs = 100, contactMs = 100, rssi = -103,
            snr = 4.2f, packets = 2, measurements = 1, recentFixes = listOf(Fix(-12.3456789, 179.0, START, 100)),
            settings = LinkSettings(radioMs = 1000))
        wire.toByteArray().forEach { session.feed(byteArrayOf(it), 100, START) }
        assertEquals(expected, session.snapshot)
        val other = LunaRadioLinkSession()
        val fresh = other.hello().decodeToString().substringAfterLast(' ').trimEnd()
        other.feed(wire.replace(nonce, fresh).toByteArray(), 100, START)
        assertEquals(expected, other.snapshot)
    }

    @Test fun historyGetsEveryAcceptedFixInABurstEvenBeyondTheLiveWindow() {
        feed(ready)
        val accepted = mutableListOf<Fix>()
        val wire = buildString {
            append(status)
            for (i in 2..17) append("LL1 P $nonce 10 $i ${START + i} 1 2 -80 1\n")
            append("LL1 P $nonce 10 18 ${START + 17} 2 3 -80 1\n") // duplicate GPS timestamp
            append("LL1 P $nonce 10 19 ${START + 18} 0 0 -80 1\n") // invalid position
            append("LL1 P 0000000000000000 10 20 ${START + 19} 1 2 -80 1\n")
            append("LL1 S $nonce 10 21 -80 1\n")
        }
        session.feed(wire.toByteArray(), 200, START + 100) { accepted.add(it) }
        assertEquals((2..17).map { START + it }, accepted.map { it.unixMs })
        assertEquals(accepted.takeLast(DEFAULT_RECENT_FIXES), session.snapshot.recentFixes)
    }

    @Test fun nativeRmcReportFollowedByStatusAdvancesOnlyContact() {
        // Same RMC measurement and output as reports() in firmware/tests/link_test.cpp.
        val stamp = 1_709_210_119_125L
        session.feed(ready.toByteArray(), 100, stamp - 100)
        session.feed("LL1 P $nonce 10 1 $stamp 481173000 115166667 -80 72\n".toByteArray(), 350, stamp + 150)
        session.feed("LL1 S $nonce 10 2 -80 72\n".toByteArray(), 10_350, stamp + 10_150)
        assertEquals(Snapshot(readyAtMs = 100, contactMs = 10_350,
            recentFixes = listOf(Fix(48.1173, 11.5166667, stamp, 350, 150)), rssi = -80, snr = 7.2f,
            packets = 2, measurements = 1, settings = LinkSettings()), session.snapshot)
    }

    @Test fun malformedOrOverlongLinesDiscardAllBytesThroughLf() {
        // An oversized field would otherwise parse as a valid integer with leading zeros.
        val padded = status.replace("-35", "-" + "0".repeat(128 - status.length) + "35")
        assertEquals(128, padded.length)
        feed(ready + padded)
        feed("x".repeat(20_000))
        feed(status + "\u0000" + status + "\u00ff" + status + "x".repeat(127) + status)
        assertEquals(Snapshot(readyAtMs = 100), session.snapshot)
        feed(padded.replaceFirst("-0", "-"))
        assertEquals(1, session.snapshot.packets)
    }

    @Test fun invalidWireCannotClaimACounterOrChangeContact() {
        feed(ready)
        val before = session.snapshot
        for (invalid in listOf(
            "LL2 S $nonce 1 1 -80 1", "LL1 X $nonce 1 1 -80 1", "LL1 S $nonce 1 1 -80",
            "LL1 S $nonce 1 1 -80 1 2", "LL1 S $nonce  1 1 -80 1", "LL1 S $nonce 1 1 -80 1 ",
            "LL1 S $nonce 1 1 -80 1\r", "LL1 S $nonce 1\t1 -80 1", " LL1 S $nonce 1 1 -80 1",
            "LL1 S $nonce 1 1 0 0", "LL1 S $nonce 1 1 12 -5", "LL1 S $nonce 1 1 -80 -3.2",
            "LL1 S $nonce 1 1 -80 2147483648", "LL1 S $nonce 1 1 -2147483649 0",
            "LL1 S $nonce 1 1 -201 0", "LL1 S $nonce 1 1 -80 -501", "LL1 S $nonce 1 1 -80 501",
            "LL1 P $nonce 1 1 $START -80 1", "LL1 P $nonce 1 1 $START 1 x -80 1",
            "LL1 P $nonce 1 1 9223372036854775808 1 2 -80 1", "LL1 P $nonce 1 1 $START 1 2 -80 1 extra",
        )) feed("$invalid\n")
        for (period in listOf("0", "2", "60", "301", "1.0", "-1", "+10", "5000:015:9", "1000:1:10",
            "200:10:7", "5000:15:9:", "5000:15", "5000:15:9x")) {
            feed("LL1 S $nonce $period 1 -80 1\n")
        }
        for (counter in listOf("0", "-1", "+1", "1e1", "0x11", "9223372036854775808")) {
            feed("LL1 S $nonce 10 $counter -80 1\n")
        }
        assertEquals(before, session.snapshot)
        feed(status, 1)
        assertEquals(before.copy(contactMs = 101, rssi = -99, snr = -3.5f,
            packets = 1, settings = LinkSettings()), session.snapshot)
    }

    @Test fun statusAndPositionShareOneStrictlyAdvancingLongCounter() {
        feed(ready + status)
        feed("LL1 P $nonce 1 1 $START 1 2 -50 1\n")
        assertNull(session.snapshot.fix)
        feed("LL1 P $nonce 300 4294967296 $START 1 2 -77 0\n", 25)
        val fixed = session.snapshot
        assertEquals(300000, fixed.settings?.radioMs)
        assertEquals(LinkSettings(300000, 300000), fixed.settings)
        assertEquals(2, fixed.packets)
        assertEquals(1, fixed.measurements)
        feed(ready + "LL1 S $nonce 1 4294967296 -81 1\nLL1 S $nonce 1 3 -90 1\n", 100)
        assertEquals(fixed, session.snapshot)
        feed("LL1 S $nonce 1 ${Long.MAX_VALUE} -81 1\n", 101)
        feed("LL1 P $nonce 10 ${Long.MAX_VALUE} ${START + 1} 3 4 -90 0\n" + status, 102)
        assertEquals(fixed.copy(packets = 3, contactMs = 201, rssi = -81, snr = 0.1f,
            settings = LinkSettings(radioMs = 1000)), session.snapshot)
    }

    @Test fun freshnessUsesMillisecondsAndOnlyANewMeasurementChangesAgeOrGap() {
        feed(ready)
        feed("LL1 P $nonce 1 1 ${START - 1} 1 2 -50 0\nLL1 P $nonce 1 2 ${START + 1} 1 2 -50 0\n")
        assertNull(session.snapshot.fix)
        feed("LL1 P $nonce 1 3 ${START + 2} 900000000 -1800000000 -50 0\n", 250)
        val first = Fix(90.0, -180.0, START + 2, 350, ageAtReceiptMs = 248)
        assertEquals(first, session.snapshot.fix)
        feed("LL1 P $nonce 1 4 ${START + 2} 1 2 -50 0\nLL1 P $nonce 1 5 ${START + 1} 1 2 -50 0\n", 260)
        assertEquals(first, session.snapshot.fix)
        assertEquals(1, session.snapshot.measurements)
        assertNull(session.snapshot.fixGapMs)
        feed("LL1 P $nonce 1 6 ${START + 3} 0 -123456789 -50 0\n", 400)
        feed("LL1 S $nonce 10 7 -67 120\n", 1000)
        val state = session.snapshot
        assertEquals(7, state.packets)
        assertEquals(2, state.measurements)
        assertEquals(150L, state.fixGapMs)
        assertEquals(1100L, state.contactMs)
        assertEquals(Fix(0.0, -12.3456789, START + 3, 500, ageAtReceiptMs = 397), state.fix)
        assertEquals(997L, state.fix!!.ageMs(1100))
    }

    @Test fun changingTheLiveLimitDuringReceptionDoesNotLoseHistoryOrReplayDiscardedPoints() {
        var limit = 50
        val live = LunaRadioLinkSession { limit }
        val id = live.hello().decodeToString().substringAfterLast(' ').trimEnd()
        live.feed("LL1 READY $id\n".toByteArray(), 100, START)
        val history = mutableListOf<Long>()
        fun send(i: Int) {
            val line = "LL1 P $id 1 $i ${START + i} 1 $i -80 1\n"
            live.feed(line.toByteArray(), 100L + i, START + i) { history.add(it.unixMs) }
        }
        (1..55).forEach(::send)
        val previous = live.snapshot
        limit = 3
        send(56)
        assertEquals((6..55).map { START + it }, previous.recentFixes.map { it.unixMs })
        assertEquals((54..56).map { START + it }, live.snapshot.recentFixes.map { it.unixMs })
        limit = 200
        (57..260).forEach(::send)
        assertEquals((61..260).map { START + it }, live.snapshot.recentFixes.map { it.unixMs })
        assertEquals((1..260).map { START + it }, history)
    }

    @Test fun lastTenMeasurementsSurviveBatchedReadsButNotAReceiverReboot() {
        feed(ready)
        fun position(i: Int) = "LL1 P $nonce 1 $i ${START + i} 1 $i -80 1\n"
        feed((1..10).joinToString("") { position(it) }, 10)
        val first = session.snapshot
        feed(position(11) + position(12), 12)
        val latest = session.snapshot
        assertEquals((1..10).map { START + it }, first.recentFixes.map { it.unixMs })
        assertEquals((3..12).map { START + it }, latest.recentFixes.map { it.unixMs })
        assertEquals(12, latest.measurements)
        assertEquals(START + 12, latest.fix!!.unixMs)

        feed("LL1 S $nonce 1 13 -80 1\n" +
            "LL1 P $nonce 1 14 ${START + 12} 1 2 -80 1\n" +
            "LL1 P $nonce 1 15 ${START + 4} 1 2 -80 1\n" +
            "LL1 P $nonce 1 16 ${START + 16} 0 0 -80 1\n", 16)
        assertEquals(16, session.snapshot.packets)
        assertEquals(latest.recentFixes, session.snapshot.recentFixes)
        feed("LL1 BOOT\n", 17)
        assertTrue(session.snapshot.recentFixes.isEmpty())
    }

    @Test fun wrongSessionOrBackwardsArrivalCannotSupplyAReportOrConsumeACounter() {
        feed(ready)
        feed("LL1 P 0000000000000000 1 1 $START 1 2 -80 1\n")
        session.feed(status.toByteArray(), 99, START)
        assertEquals(Snapshot(readyAtMs = 100), session.snapshot)
        feed(status, 200)
        val contact = session.snapshot
        assertEquals(1, contact.packets)
        feed("LL1 P $nonce 300 2 $START 1 2 -80 1\n", 199)
        assertEquals(contact, session.snapshot)
    }

    @Test fun invalidCoordinatesCannotPlaceAMarker() {
        feed(ready)
        for ((i, coords) in listOf("0 0", "-900000001 1", "900000001 1", "1 -1800000001", "1 1800000001").withIndex()) {
            feed("LL1 P $nonce 10 ${i + 1} $START $coords -80 20\n")
            assertNull(session.snapshot.fix)
        }
    }

    @Test fun compositeReportsAreStrictAndDoNotImplyCommandSupport() {
        feed(ready + "LL1 P $nonce 5000:15:9 1 $START 1 2 -90 0\n")
        assertEquals(custom, session.snapshot.settings)
        assertEquals(15000, session.snapshot.settings?.radioMs)
        assertEquals(1, session.snapshot.measurements)
        assertFalse(session.snapshot.configSupported)
        assertNull(session.configure(custom, 100))
        feed("LL1 S $nonce 300000:300:10 2 -80 1\n", 200)
        assertEquals(LinkSettings(300000, 300000, 10), session.snapshot.settings)
        assertEquals(300000, session.snapshot.settings?.radioMs)
        assertEquals(2, session.snapshot.packets)
    }

    @Test fun configureRequiresReadyExactCapabilityReportAndApplicableSettings() {
        feed(caps + status)
        assertNull(session.configure(custom, 100))
        feed(ready + "LL1 CAPS 0000000000000000 CFG1\nLL1 CAPS $nonce CFG2\nLL1 CAPS $nonce CFG1 extra\n")
        assertFalse(session.snapshot.configSupported)
        feed(caps)
        assertTrue(session.snapshot.configSupported)
        assertNull(session.configure(custom, 100))
        feed(status + queued + applied + "LL1 ERROR\n")
        assertNull(session.configure(LinkSettings(gpsMs = 200), 100))
        assertNull(session.configure(LinkSettings(1000, 1000, 10), 100))
        assertEquals(ChangeState.IDLE, session.snapshot.change)
        assertNull(session.snapshot.requested)
    }

    @Test fun onlyMatchingOrderedRepliesApplyWithoutInventingContact() {
        feed(ready + caps + status + queued.dropLast(1))
        val before = session.snapshot
        assertEquals("LL1 CONFIG $nonce 5000:15:9\n", session.configure(custom, 110)?.decodeToString())
        val pending = before.copy(change = ChangeState.PENDING, requested = custom)
        assertEquals(pending, session.snapshot)
        assertNull(session.configure(LinkSettings(), 111))
        feed("\n" + applied + queued.replace(nonce, "0000000000000000") + applied + "LL1 FAILED $nonce\n", 20)
        assertEquals(pending, session.snapshot)
        feed(queued + queued + "LL1 FAILED $nonce extra\nLL1 ERROR $nonce\n" +
            applied.replace(nonce, "0000000000000000") + "LL1 APPLIED $nonce 10\n" +
            "LL1 APPLIED $nonce 5000:15:8\nLL1 APPLIED $nonce 5000:15:9 extra\n", 30)
        assertEquals(pending, session.snapshot)
        feed(applied.dropLast(1), 40)
        assertEquals(pending, session.snapshot)
        feed("\n", 41)
        val confirmed = pending.copy(settings = custom, change = ChangeState.APPLIED)
        assertEquals(confirmed, session.snapshot)
        feed(queued + applied + "LL1 FAILED $nonce\nLL1 ERROR\n", 50)
        assertEquals(confirmed, session.snapshot)
    }

    @Test fun reportsMayInterleaveAndLegacyRepliesMustMatchAllFields() {
        feed(ready + caps + status)
        val eco = LinkSettings(300000, 300000, 7)
        assertEquals("LL1 CONFIG $nonce 300000:300:7\n", session.configure(eco, 100)?.decodeToString())
        feed(queued + "LL1 S $nonce 300 2 -79 -12\n", 300)
        assertEquals(eco, session.snapshot.settings)
        assertEquals(ChangeState.PENDING, session.snapshot.change)
        feed("LL1 APPLIED $nonce 300\n", 400)
        assertEquals(ChangeState.APPLIED, session.snapshot.change)
        assertEquals(400L, session.snapshot.contactMs)
        assertNotNull(session.configure(LinkSettings(1000, 300000, 7), 600))
        feed(queued + "LL1 APPLIED $nonce 300\n", 501)
        assertEquals(ChangeState.PENDING, session.snapshot.change)
        assertEquals(eco, session.snapshot.settings)
    }

    @Test fun failureOrErrorIsUnknownWithoutChangingLastReport() {
        feed(ready + caps + status)
        val unknown = session.snapshot.copy(change = ChangeState.UNKNOWN, requested = custom)
        for (response in listOf("LL1 ERROR\n", queued + "LL1 FAILED $nonce\n", queued + "LL1 ERROR\n")) {
            assertNotNull(session.configure(custom, 100))
            feed(response + queued + applied)
            assertEquals(unknown, session.snapshot)
        }
    }

    @Test fun silentUsbExpiresEvenWithoutInputAndLateRepliesCannotConfirmARetry() {
        feed(ready + caps + status)
        session.configure(custom, 100)
        session.tick(5_100)
        val expired = session.snapshot
        assertEquals(ChangeState.UNKNOWN, expired.change)
        assertEquals(custom, expired.requested)
        assertFalse(expired.configSupported)
        feed(caps + queued + applied, 6000)
        assertNull(session.configure(custom, 6200))
        assertEquals(expired, session.snapshot)
        feed("LL1 S $nonce 5000:15:9 2 -99 1\n", 7000)
        assertEquals(custom, session.snapshot.settings)
        assertEquals(ChangeState.UNKNOWN, session.snapshot.change)
    }

    @Test fun queuedDeadlineIsAbsoluteAndCheckedBeforeParsingLateAck() {
        feed(ready + caps + status)
        session.configure(custom, 100)
        feed(queued, 1000)
        feed(queued + "LL1 S $nonce 10 2 -99 1\n", 929_999)
        assertEquals(ChangeState.PENDING, session.snapshot.change)
        feed(applied, 930_000)
        assertEquals(ChangeState.UNKNOWN, session.snapshot.change)
        assertEquals(LinkSettings(), session.snapshot.settings)
        assertNull(session.configure(custom, 930_101))
    }

    @Test fun legacyReceiverCannotAdvertisePeerSupportOrReportFastProfiles() {
        feed(caps + caps2 + ready + caps2 + "LL1 CAPS $nonce CFG1 CFG2\n" + caps)
        feed("LL1 CAPS 0000000000000000 CFG2\nLL1 CAPS $nonce CFG2 extra\n" + queued + peer)
        feed("LL1 P $nonce M200:800:7 1 $START 1 2 -80 1\nLL1 S $nonce U200:800:7 1 -80 1\n")
        assertEquals(Snapshot(readyAtMs = 100, configSupported = true), session.snapshot)
        assertNull(session.probe(100))
        feed(status)
        assertNull(session.configure(fast, 100))
        assertEquals("LL1 CONFIG $nonce 5000:15:9\n", session.configure(custom, 100)?.decodeToString())
        feed(queued + caps2 + peer + applied2)
        assertEquals(ChangeState.PENDING, session.snapshot.change)
        assertFalse(session.snapshot.receiverCfg2)
        feed(applied)
        assertEquals(ChangeState.APPLIED, session.snapshot.change)
    }

    @Test fun receiverCapabilityAloneAllowsTelemetryButNotFastCommands() {
        feed(ready + caps + caps2 + queued + peer)
        assertTrue(session.snapshot.canProbe)
        assertEquals(ProbeState.UNCHECKED, session.snapshot.probe)
        for (invalid in listOf("200:800:7", "M200:500:6", "U200:500:6", "U10", "U1000:10:7")) {
            feed("LL1 S $nonce $invalid 1 -80 1\n")
        }
        feed("LL1 P $nonce U200:800:7 1 $START 1 2 -80 1\n")
        assertNull(session.snapshot.contactMs)
        feed("LL1 S $nonce U200:800:7 1 -80 1\n")
        assertEquals(fast, session.snapshot.settings)
        assertTrue(session.snapshot.gpsRateUnverified)
        assertEquals(800, session.snapshot.settings?.radioMs)
        assertEquals(ChangeState.IDLE, session.snapshot.change)
        feed("LL1 P $nonce M200:200:5 2 $START 1 2 -80 1\n", 20)
        assertEquals(200, session.snapshot.settings?.radioMs)
        assertFalse(session.snapshot.gpsRateUnverified)
        assertEquals(20L, session.snapshot.fix?.ageAtReceiptMs)
        feed("LL1 P $nonce M200:200:5 3 ${START + 200} 1 2 -80 1\n", 220)
        assertEquals(200L, session.snapshot.fixGapMs)
        assertNull(session.configure(fast, 320))
        assertEquals("LL1 CONFIG $nonce 1000:10:7\n", session.configure(LinkSettings(), 320)?.decodeToString())
        assertNull(session.probe(320))
        feed(queued + peer + "LL1 APPLIED $nonce 10\n", 300)
        assertEquals(ProbeState.UNCHECKED, session.snapshot.probe)
        assertEquals(ChangeState.APPLIED, session.snapshot.change)
    }

    @Test fun onlyExplicitProbeAndOrderedCurrentSessionPeerAllowConfig2WithBaseline() {
        feed(ready + caps + caps2 + queued + peer + queued.dropLast(1))
        assertEquals("LL1 PROBE $nonce\n", session.probe(110)?.decodeToString())
        val pending = session.snapshot
        assertEquals(ProbeState.PENDING, pending.probe)
        assertNull(session.probe(110))
        feed("\n" + peer + "LL1 FAILED $nonce\nLL1 QUEUED 0000000000000000\n" + peer, 11)
        assertEquals(pending, session.snapshot)
        feed(queued + applied + applied2 + "LL1 PEER $nonce CFG1\nLL1 PEER $nonce CFG2 extra\n" +
            peer.replace(nonce, "0000000000000000"), 12)
        assertEquals(pending, session.snapshot)
        feed(peer, 13)
        assertEquals(pending.copy(probe = ProbeState.COMPATIBLE), session.snapshot)
        assertNull(session.configure(fast, 113)) // No observed baseline yet.
        feed(status, 14)
        assertNull(session.configure(LinkSettings(200, 500, 6), 114))
        assertEquals("LL1 CONFIG2 $nonce 200:800:7\n", session.configure(fast, 114)?.decodeToString())
        feed(applied2 + queued + peer + applied + "LL1 APPLIED $nonce 200:800:7\n" +
            "LL1 APPLIED $nonce M200:1000:7\nLL1 APPLIED $nonce U200:800:7\n", 15)
        assertEquals(ChangeState.PENDING, session.snapshot.change)
        assertEquals(LinkSettings(), session.snapshot.settings)
        feed("LL1 S $nonce U200:800:7 2 -80 1\nLL1 APPLIED $nonce U200:800:7\n", 16)
        assertTrue(session.snapshot.gpsRateUnverified)
        assertEquals(ChangeState.PENDING, session.snapshot.change)
        feed("LL1 S $nonce M200:800:7 3 -80 1\n", 17)
        assertFalse(session.snapshot.gpsRateUnverified)
        assertEquals(ChangeState.PENDING, session.snapshot.change)
        feed(applied2, 18)
        assertEquals(ChangeState.APPLIED, session.snapshot.change)
        assertEquals(fast, session.snapshot.settings)
        assertEquals(117L, session.snapshot.contactMs)
        assertEquals("LL1 CONFIG $nonce 1000:10:7\n", session.configure(LinkSettings(), 119)?.decodeToString())
    }

    @Test fun oldPeerOrRejectedProbeLeavesLegacyCommandsAvailable() {
        feed(ready + caps + caps2 + status)
        for (response in listOf("LL1 ERROR\n", queued + "LL1 FAILED $nonce\n")) {
            assertNotNull(session.probe(100))
            assertNull(session.configure(custom, 100))
            feed(response + queued + peer)
            assertEquals(ProbeState.FAILED, session.snapshot.probe)
            assertEquals(ChangeState.IDLE, session.snapshot.change)
            assertNull(session.configure(fast, 100))
        }
        assertNotNull(session.configure(custom, 100))
        feed(queued + applied)
        assertEquals(ChangeState.APPLIED, session.snapshot.change)
    }

    @Test fun probeQueueTimeoutRequiresReconnectAndOldNonceCannotAuthorizeNewSession() {
        feed(ready + caps + caps2 + status)
        session.probe(100)
        session.tick(5099)
        assertEquals(ProbeState.PENDING, session.snapshot.probe)
        feed(queued + peer + caps + caps2, 5000)
        assertEquals(ProbeState.TIMED_OUT, session.snapshot.probe)
        assertFalse(session.snapshot.configSupported)
        assertNull(session.probe(5100))
        assertNull(session.configure(custom, 5100))
        val next = LunaRadioLinkSession()
        val fresh = next.hello().decodeToString().substringAfterLast(' ').trimEnd()
        next.feed((ready + caps + caps2 + status).replace(nonce, fresh).toByteArray(), 5200, START)
        assertEquals(ProbeState.UNCHECKED, next.snapshot.probe)
        assertNotNull(next.probe(5200))
        next.feed((queued.replace(nonce, fresh) + peer).toByteArray(), 5300, START)
        assertEquals(ProbeState.PENDING, next.snapshot.probe)
        next.feed(("LL1 BOOT\n" + peer.replace(nonce, fresh)).toByteArray(), 5400, START)
        assertEquals(Snapshot(rebooted = true), next.snapshot)
    }

    @Test fun queuedProbeUsesAbsoluteDeadlineAndPreservesReceiverTelemetryAfterTimeout() {
        feed(ready + caps + caps2 + status)
        session.probe(100)
        feed(queued, 100)
        feed(queued, 929_999)
        assertEquals(ProbeState.PENDING, session.snapshot.probe)
        feed(peer + caps + caps2 + queued + peer, 930_000)
        assertEquals(ProbeState.TIMED_OUT, session.snapshot.probe)
        assertNull(session.probe(930_101))
        assertNull(session.configure(fast, 930_101))
        feed("LL1 S $nonce M200:400:5 2 -80 1\n", 930_002)
        assertEquals(400, session.snapshot.settings?.radioMs)
    }

    @Test fun unverifiedReportAndLateAckCannotConfirmOrEnableRetryAfterConfig2Timeout() {
        feed(ready + caps + caps2 + status)
        session.probe(100)
        feed(queued + peer)
        assertNotNull(session.configure(fast, 100))
        feed(queued + "LL1 S $nonce U200:800:7 2 -80 1\n", 200)
        feed(applied2 + caps + caps2 + queued + peer, 930_000)
        assertEquals(ChangeState.UNKNOWN, session.snapshot.change)
        assertTrue(session.snapshot.gpsRateUnverified)
        assertEquals(fast, session.snapshot.settings)
        assertNull(session.configure(custom, 930_100))
        assertNull(session.configure(LinkSettings(200, 200, 5), 930_100))
        feed("LL1 BOOT\n", 930_001)
        assertEquals(Snapshot(rebooted = true), session.snapshot)
    }

    @Test fun rebootDropsPendingAndItsResult() {
        feed(ready + caps + status)
        session.configure(custom, 100)
        feed(queued + "LL1 BOOT\n" + applied)
        assertEquals(Snapshot(rebooted = true), session.snapshot)
        assertNull(session.configure(custom, 101))
    }

    @Test fun bootAfterReadyIsTerminalEvenWithinOneRead() {
        feed("LL1 BOOT\n" + ready + status + "LL1 BOOT extra\n")
        assertTrue(session.snapshot.ready)
        feed("LL1 BOOT\n" + ready + status)
        feed(ready + status)
        assertEquals(Snapshot(rebooted = true), session.snapshot)
    }
}
