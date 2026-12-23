package pl.lunatracker.app.tracking

import org.junit.Assert.*
import org.junit.Test
import pl.lunatracker.app.protocol.Fix
import pl.lunatracker.app.protocol.Snapshot
import pl.lunatracker.app.transport.LinkState

class NavigationTest {
    private val point = Fix(0.0, 0.001, 1000, 7000, ageAtReceiptMs = 6000)
    private val walker = Walker(0.0, 0.0, 8f, 0)
    private val waiting = Snapshot(ready = true, confirmed = true)
    private val link = LinkState("READY", waiting.copy(contactMs = 7000, fix = point), 1000)

    @Test fun warnAtTwoAndThreeIntervalsAndRecoverIndependently() {
        assertEquals(Reception.CURRENT, link.reception(120999, 60))
        assertEquals(Reception.STALE, link.reception(121000, 60))
        assertEquals(Reception.STALE, link.reception(186999, 60))
        assertEquals(Reception.SILENT, link.reception(187000, 60))
        val resumed = link.copy(radio = link.radio.copy(contactMs = 188000))
        assertEquals(Reception.STALE, resumed.reception(188000, 60))
        assertEquals(Reception.CURRENT, resumed.copy(radio = resumed.radio.copy(fix = Fix(0.0, 0.002, 1187, 188000))).reception(188000, 60))
        assertEquals(Reception.CURRENT, link.reception(187000, 120))
        assertEquals(Reception.OFFLINE, link.copy(status = "DETACHED").reception(188000, 60))
    }

    @Test fun silenceAlsoAppliesBeforeFirstPacket() {
        assertEquals(Reception.SELECT, link.copy(radio = waiting.copy(confirmed = false)).reception(190000, 60))
        assertEquals(Reception.WAITING, link.copy(radio = waiting).reception(180999, 60))
        assertEquals(Reception.SILENT, link.copy(radio = waiting).reception(181000, 60))
        assertEquals(Reception.NO_FIX, link.copy(radio = waiting.copy(contactMs = 170000)).reception(181000, 60))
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
