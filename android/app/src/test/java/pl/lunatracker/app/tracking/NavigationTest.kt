package pl.lunatracker.app.tracking

import org.junit.Assert.*
import org.junit.Test
import pl.lunatracker.app.protocol.Fix
import pl.lunatracker.app.protocol.LinkSettings
import pl.lunatracker.app.protocol.Snapshot
import pl.lunatracker.app.transport.LinkState

class NavigationTest {
    private val point = Fix(0.0, 0.001, 1000, 7000, ageAtReceiptMs = 6000)
    private val walker = Walker(0.0, 0.0, 8f, 0)
    private val waiting = Snapshot(readyAtMs = 1000)
    private val link = LinkState("READY", waiting.copy(contactMs = 7000, recentFixes = listOf(point), reportSeconds = 10))

    @Test fun warnAtTwoAndThreeReportedIntervalsAndRecoverIndependently() {
        assertEquals(Reception.CURRENT, link.reception(20_999))
        assertEquals(Reception.STALE, link.reception(21_000))
        assertEquals(Reception.STALE, link.reception(36_999))
        assertEquals(Reception.SILENT, link.reception(37_000))
        val resumed = link.copy(radio = link.radio.copy(contactMs = 38_000, reportSeconds = 1))
        assertEquals(Reception.STALE, resumed.reception(38_000))
        val newFix = Fix(0.0, 0.002, 38_000, 38_000)
        val updated = resumed.radio.copy(recentFixes = listOf(point, newFix))
        assertEquals(Reception.CURRENT, resumed.copy(radio = updated).reception(38_000))
        assertEquals(Reception.OFFLINE, link.copy(status = "DETACHED").reception(38_000))
    }

    @Test fun slowSamplingDoesNotExtendRadioSilenceThreshold() {
        val radio = link.radio.copy(contactMs = 120000, settings = LinkSettings(60000, 10, 8))
        val connected = link.copy(radio = radio)
        assertEquals(Reception.CURRENT, connected.reception(120999))
        assertEquals(Reception.STALE, connected.reception(121000))
        assertEquals(Reception.SILENT, connected.reception(150000))
    }

    @Test fun noAssumedDeadlineUntilFirstPacket() {
        assertEquals(Reception.OFFLINE, LinkState().reception(1_000_000))
        assertEquals(Reception.WAITING, LinkState("READY", waiting).reception(1_000_000))
        val contact = LinkState("READY", waiting.copy(contactMs = 10_000, reportSeconds = 300))
        assertEquals(Reception.NO_FIX, contact.reception(909_999))
        assertEquals(Reception.SILENT, contact.reception(910_000))
    }

    @Test fun eastOfTheWalkerHeadingWrapAndMissingSensors() {
        val target = direction(walker, point, 350.0)!!
        assertEquals(111.2, target.distanceM, 0.1)
        assertEquals(90.0, target.bearing, 0.01)
        assertEquals(100.0, target.turn!!, 0.01)
        assertEquals(-10.0, direction(walker, point, 100.0)!!.turn!!, 0.01)
        assertNull(direction(walker, point, null)!!.turn)
        assertNull(direction(null, point, 90.0))
        assertNull(direction(walker, null, 90.0))
    }

    @Test fun avoidArrowWhenTooClose() {
        val near = direction(walker.copy(accuracyM = 30f), point.copy(lon = 0.0002), 0.0)!!
        assertTrue(near.near)
        assertNull(near.turn)
    }
}
