package pl.lunatracker.app.history

import org.junit.Assert.*
import org.junit.Test

class RouteTraceTest {
    @Test fun ordinaryWalkIsExactAndSnapshotsAreIndependentOfNewFixes() {
        val trace = RouteTrace(7)
        val points = List(RouteTrace.MAX_VERTICES) { 50.0 to it / 1000.0 }
        points.forEachIndexed { index, point -> trace.append(index + 1, point) }
        val previous = trace.snapshot()
        trace.append(points.size + 1, 49.0 to 10.0)
        assertEquals(points, previous)
        assertEquals(points.size + 1, trace.count)
        assertTrue(trace.snapshot().size < previous.size)
    }

    @Test fun repeatedCompactionRetainsChronologyBothEndsAndAllFourBounds() {
        val trace = RouteTrace(2)
        val points = List(100_000) { i ->
            when (i) {
                99 -> -80.0 to 10.0
                3021 -> 80.0 to 10.0
                3022 -> 0.0 to -40.0
                81_200 -> 0.0 to 40.0
                else -> (i % 7).toDouble() to i / 10_000.0
            }
        }
        points.forEachIndexed { index, point -> trace.append(index + 1, point) }
        val path = trace.snapshot()
        assertEquals(points.size, trace.count)
        assertTrue(path.size <= RouteTrace.MAX_VERTICES)
        assertEquals(points.first(), path.first())
        assertEquals(points.last(), path.last())
        assertEquals(-80.0, path.minOf { it.first }, 0.0)
        assertEquals(80.0, path.maxOf { it.first }, 0.0)
        assertEquals(-40.0, path.minOf { it.second }, 0.0)
        assertEquals(40.0, path.maxOf { it.second }, 0.0)
        val selected = path.toSet()
        assertEquals(path, points.filter { it in selected })
    }

    @Test fun missingOrUnprojectableFixDoesNotAdvanceTheCursor() {
        val trace = RouteTrace(4)
        assertThrows(IllegalArgumentException::class.java) { trace.append(2, 1.0 to 2.0) }
        assertThrows(IllegalArgumentException::class.java) { trace.append(1, Double.NaN to 2.0) }
        assertEquals(0, trace.count)
        trace.append(1, 1.0 to 2.0)
        assertEquals(1, trace.count)
    }
}
