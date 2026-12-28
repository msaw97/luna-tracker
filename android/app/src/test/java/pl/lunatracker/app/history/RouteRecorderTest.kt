package pl.lunatracker.app.history

import org.junit.Assert.*
import org.junit.Test
import pl.lunatracker.app.protocol.Fix

class RouteRecorderTest {
    private val saved = mutableMapOf<Long, RouteSummary>()
    private val recorder = RouteRecorder { route, _ ->
        val id = if (route.id == 0L) saved.size + 1L else route.id
        saved[id] = route.copy(id = id)
        id
    }
    private val start = Fix(0.0, 1.0, 1000, 100)

    @Test fun distanceFollowsEveryLegAndDurationUsesGpsTimeNotArrivalTime() {
        recorder.record(start)
        recorder.record(start.copy(lon = 1.001, unixMs = 2000))
        recorder.record(start.copy(lon = 1.01, unixMs = 2000))
        recorder.record(start.copy(unixMs = 1500))
        recorder.record(start.copy(unixMs = 4000))
        val route = saved.values.single()
        assertEquals(222.39, route.meters, 0.01)
        assertEquals(3, route.count)
        assertEquals(3000L, route.endMs - route.startMs)
    }

    @Test fun ecoIntervalsStayTogetherButFifteenMinutesStartsAnotherRoute() {
        recorder.record(start)
        recorder.record(start.copy(unixMs = 301_000))
        recorder.record(start.copy(unixMs = 301_000 + ROUTE_GAP_MS - 1))
        recorder.record(start.copy(unixMs = 301_000 + 2 * ROUTE_GAP_MS - 1, lat = 2.0))
        assertEquals(listOf(3, 1), saved.values.map { it.count })
        assertTrue(saved.values.all { it.meters == 0.0 })
        assertEquals(2L, recorder.current?.id)
    }

    @Test fun sessionEndOrTurningSavingOffClosesEvenASinglePointRoute() {
        recorder.record(start)
        recorder.finish()
        assertNull(recorder.current)
        recorder.record(start.copy(lat = 0.05, unixMs = 2000))
        assertEquals(2, saved.size)
        assertEquals(RouteSummary(2, 2000, 2000, 0.0, 1), saved[2L])
    }

    @Test fun failedTransactionCannotAdvanceTheDisplayedRoute() {
        val subject = RouteRecorder { route, _ ->
            if (route.count > 1) error("Write failed")
            77L
        }
        subject.record(start)
        val before = subject.current
        assertThrows(IllegalStateException::class.java) { subject.record(start.copy(unixMs = 2000)) }
        assertEquals(before, subject.current)
    }

    @Test fun newMeasurementsOnlyInvalidateTheListAtRouteBoundaries() {
        val first = RouteSummary(1, 1000, 1000, 0.0, 1)
        val next = first.copy(endMs = 2000, count = 2)
        val active = HistoryState(enabled = true).withRoute(first).withRoute(next)
        assertEquals(1L, active.revision)
        assertEquals(next, active.active)
        assertEquals(2L, active.withRoute(first.copy(id = 2)).revision)
        val closed = active.withRoute(null).withRoute(null)
        assertEquals(2L, closed.revision)
        assertNull(closed.active)
    }

    @Test fun neverDrawsAcrossTheDateLineOrAnUnprojectablePoint() {
        recorder.record(start.copy(lon = 179.99))
        recorder.record(start.copy(lon = -179.99, unixMs = 2000))
        recorder.record(start.copy(lat = 90.0, unixMs = 3000))
        recorder.record(start.copy(unixMs = 4000))
        assertEquals(listOf(1, 1, 1), saved.values.map { it.count })
    }
}
